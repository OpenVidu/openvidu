# Docker images of openvidu-test-browsers, one stage per image. Never built:
# PinnedImages reads each image by its stage name, and Dependabot (.github/dependabot.yml)
# keeps the tags and digests up to date.

# ffmpeg and ffprobe (Ffmpeg): a static build with libdav1d, libvpx, libx264, libaom and
# libopus. Pinned with its multi-arch digest, which Dependabot bumps with the tag: an
# image moved under the same tag could decode differently. Its WHIP muxer is the WHIP
# client of openvidu-test-e2e (OpenViduTestE2e.startWhipPublisher): run the whipIngress*
# tests on a pull request that bumps it
FROM mwader/static-ffmpeg:9.1@sha256:dd09509d8c2152bfa601c8c20e3dd166bde906d37951b9f7e8bbd922267f5ac9 AS ffmpeg
