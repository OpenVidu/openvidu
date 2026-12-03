#!/usr/bin/env python3
"""
Extracts Google Chrome for Android (Chrome.apk, and TrichromeLibrary.apk, the
static library it runs on in the images that split it out) from a Google APIs
system image of the Android SDK, for the emulator of
openvidu/openvidu-test-e2e-android, whose plain AOSP system image has no
browser.

Google publishes Chrome for Android through Google Play only: a Google APIs
system image, which ships it preinstalled, is the one official source of its
APK that needs no Google account. Only the APKs are kept (about 300 MB), not
the image: an emulator booted from it ran Google Play services, which kept its
CPUs busy (see the Dockerfile).

    extract-chrome.py <system image package> <output directory>

The package is an Android SDK path such as
"system-images;android-37.0;google_apis;x86_64", which may have "*" wildcards:
of the packages of the SDK repository that match it, the last one in
alphabetical order is taken, at its newest revision. So
"system-images;android-canary-*;google_apis_ps16k;x86_64" takes the newest
monthly Canary image (android-canary-YYYYMMDD), whose Chrome is the newest of
all the system images. The archive is checked against the SHA-1 the repository
gives. The APKs are in the image's product partition, an ext4 file system
inside the dynamic partitions ("super") of system.img, which this script
locates (GPT, then the liblp metadata) and debugfs reads.
"""

import fnmatch
import gzip
import hashlib
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import urllib.request
import xml.etree.ElementTree as ET
import zipfile

REPOSITORY = "https://dl.google.com/android/repository/sys-img/google_apis/"
REPOSITORY_INDEX = REPOSITORY + "sys-img2-4.xml"
SECTOR = 512
# The APKs, in the product partition, compressed (Android installs them
# decompressed on first boot) or not, and whether the image must have it: the
# Chrome of some images is a single APK, with no Trichrome library (the
# Dockerfile checks that a Chrome that needs one has it)
APKS = {
    "chrome.apk": ("/app/Chrome/Chrome.apk", True),
    "trichrome-library.apk": ("/app/TrichromeLibrary/TrichromeLibrary.apk", False),
}


def newest_archive(pattern):
    """URL and SHA-1 of the newest revision of the last package that matches"""
    with urllib.request.urlopen(REPOSITORY_INDEX) as response:
        root = ET.fromstring(response.read())
    candidates = []
    for remote in root.iter():
        if not remote.tag.endswith("remotePackage"):
            continue
        package = remote.get("path")
        if not fnmatch.fnmatchcase(package, pattern):
            continue
        revision = tuple(
            int(remote.findtext("revision/" + part) or 0) for part in ("major", "minor", "micro")
        )
        archive = remote.find("archives/archive/complete")
        candidates.append(
            (package, revision, REPOSITORY + archive.findtext("url"), archive.findtext("checksum"))
        )
    if not candidates:
        sys.exit("No package " + pattern + " in " + REPOSITORY_INDEX)
    package, revision, url, sha1 = max(candidates)
    print("Using revision", ".".join(map(str, revision)), "of", package, flush=True)
    return url, sha1


def download(url, sha1, path):
    digest = hashlib.sha1()
    with urllib.request.urlopen(url) as response, open(path, "wb") as out:
        while chunk := response.read(1 << 20):
            digest.update(chunk)
            out.write(chunk)
    if digest.hexdigest() != sha1:
        sys.exit("SHA-1 of " + url + " is " + digest.hexdigest() + ", not " + sha1)


def read_at(stream, offset, size):
    """Reads from a member of a zip file, which only seeks forward cheaply"""
    stream.seek(offset)
    return stream.read(size)


def super_offset(system):
    """Byte offset of the "super" partition in the GPT disk of system.img"""
    header = read_at(system, SECTOR, 92)
    if header[:8] != b"EFI PART":
        sys.exit("system.img has no GPT")
    entries_lba, count, entry_size = struct.unpack_from("<QII", header, 72)
    table = read_at(system, entries_lba * SECTOR, count * entry_size)
    largest = None
    for i in range(count):
        entry = table[i * entry_size:(i + 1) * entry_size]
        first, last = struct.unpack_from("<QQ", entry, 32)
        name = entry[56:128].decode("utf-16-le").rstrip("\0")
        if first == 0:
            continue
        if name == "super":
            return first * SECTOR
        if largest is None or last - first > largest[1] - largest[0]:
            largest = (first, last)
    # Unnamed partitions: super is by far the largest one
    return largest[0] * SECTOR


def logical_partition(system, base, wanted):
    """Byte offset and size of a logical partition of super (liblp, one extent)"""
    geometry = read_at(system, base + 4096, 52)
    if struct.unpack_from("<I", geometry)[0] != 0x616C4467:
        sys.exit("No liblp geometry in super")
    header = read_at(system, base + 3 * 4096, 128)
    magic, _, _, header_size, _, tables_size = struct.unpack_from("<IHHI32sI", header)
    if magic != 0x414C5030:
        sys.exit("No liblp metadata in super")
    partitions, extents = (struct.unpack_from("<III", header, 80 + 12 * i) for i in range(2))
    tables = read_at(system, base + 3 * 4096 + header_size, tables_size)
    for i in range(partitions[1]):
        name, _, first, count, _ = struct.unpack_from(
            "<36sIIII", tables, partitions[0] + i * partitions[2]
        )
        if name.rstrip(b"\0").decode() != wanted:
            continue
        if count != 1:
            sys.exit("Partition " + wanted + " has " + str(count) + " extents, not 1")
        sectors, _, start, _ = struct.unpack_from("<QIQI", tables, extents[0] + first * extents[2])
        return base + start * SECTOR, sectors * SECTOR
    sys.exit("No partition " + wanted + " in super")


def debugfs(image, command):
    return subprocess.run(
        ["debugfs", "-R", command, image], check=True, capture_output=True, text=True
    ).stdout


def main():
    package, output = sys.argv[1], sys.argv[2]
    os.makedirs(output, exist_ok=True)
    with tempfile.TemporaryDirectory() as work:
        url, sha1 = newest_archive(package)
        archive = os.path.join(work, "image.zip")
        download(url, sha1, archive)
        product = os.path.join(work, "product.img")
        with zipfile.ZipFile(archive) as image:
            member = next(n for n in image.namelist() if n.endswith("/system.img"))
            with image.open(member) as system:
                base = super_offset(system)
                offset, size = logical_partition(system, base, "product")
                system.seek(offset)
                with open(product, "wb") as out:
                    left = size
                    while left:
                        chunk = system.read(min(left, 1 << 24))
                        out.write(chunk)
                        left -= len(chunk)
        os.remove(archive)
        for name, (path, required) in APKS.items():
            listing = debugfs(product, "ls " + os.path.dirname(path))
            stored = path + ".gz" if os.path.basename(path) + ".gz" in listing else path
            if os.path.basename(stored) not in listing:
                if required:
                    sys.exit("No " + path + "[.gz] in the product partition: " + listing)
                print("No", path + "[.gz] in the product partition", flush=True)
                continue
            target = os.path.join(output, name)
            subprocess.run(["debugfs", "-R", "dump " + stored + " " + target + ".tmp", product],
                           check=True, capture_output=True)
            if stored.endswith(".gz"):
                with gzip.open(target + ".tmp") as compressed, open(target, "wb") as out:
                    shutil.copyfileobj(compressed, out)
                os.remove(target + ".tmp")
            else:
                os.rename(target + ".tmp", target)
            print("Extracted", stored, "as", target, os.path.getsize(target), "bytes", flush=True)


if __name__ == "__main__":
    main()
