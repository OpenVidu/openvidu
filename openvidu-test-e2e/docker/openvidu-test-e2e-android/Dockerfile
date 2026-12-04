# syntax=docker/dockerfile:1
# Android emulator + Appium for the Android tests of openvidu-test-e2e: the Android app built
# with the LiveKit Android SDK, and openvidu-testapp in Chrome and Firefox for Android. The same
# image also builds that app (src/test/resources/android-app): it has a JDK and the SDK
# platform, so the tests need no other Android tooling. The emulator needs /dev/kvm.
#
# Dependabot (.github/dependabot.yml, group "android-test-environment") keeps up to date the
# versions pinned here and in appium/package-lock.json: the base image and the Node.js image
# below, and Appium with its drivers. The Android SDK packages are not in any ecosystem it
# knows: API and CMDLINE_TOOLS are bumped by hand, and so is GECKODRIVER (the other SDK
# packages, Chrome and Firefox are the latest at build time).

# Node.js for Appium, taken from the official image so that its version is pinned here. Only
# its binary and npm are copied, which run on any glibc distribution, so the tag names no
# Debian release (Dependabot updates the version of a tag, never its suffix)
FROM node:26.13.1-slim AS node

# Google Chrome for Android, which the plain AOSP system image of the emulator lacks: its APK
# (with the Trichrome library it runs on, in the images that split it out), extracted from a
# Google APIs system image (browsers/extract-chrome.py explains why there). By default the
# newest monthly Canary image (android-canary-YYYYMMDD; Google publishes it with 16 KB memory
# pages only, which the APK does not care about), whose Chrome is the newest of all the system
# images, though still behind the stable release: 154 when Android's stable Chrome was 159
# (December 2026). CHROME_SYSTEM_IMAGE may name another package ("sdkmanager --list"), or a
# pattern with "*". The extraction is a stage of its own so that the 2 GB image it downloads
# and its 2 GB partition stay out of the final image
FROM ubuntu:26.04 AS chrome
ARG CHROME_SYSTEM_IMAGE="system-images;android-canary-*;google_apis_ps16k;x86_64"
RUN apt-get update && apt-get install -y --no-install-recommends python3 e2fsprogs ca-certificates \
 && rm -rf /var/lib/apt/lists/*
COPY browsers/extract-chrome.py /usr/local/bin/extract-chrome.py
RUN python3 /usr/local/bin/extract-chrome.py "$CHROME_SYSTEM_IMAGE" /browsers

FROM ubuntu:26.04

# The API level of the platform, the build tools and the emulator's system image. Since API 36.1
# the platform and the system image carry a minor (android-37.0), the build tools do not (37.0.0)
ARG API=37
# The command-line tools 22.0, the last ones whose sdkmanager is the classic Java tool: since
# 23.0 it hands every command to the new Android CLI, which unpacks about 340 MB under
# /root/.android, keeps a spool of usage metrics and checks for updates of itself
ARG CMDLINE_TOOLS=15859902
# No host audio for the emulator (QEMU's null driver): its microphone records silence, and
# the test app mixes a tone into it instead, as the fake microphone of a browser produces
# one. A PulseAudio sine wave as the microphone did not work reliably: whenever an app
# recorded, the guest's audio HAL failed most reads (pcm_readi: I/O error) or got zeros
ENV ANDROID_HOME=/opt/android-sdk \
    APPIUM_HOME=/opt/appium \
    JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 \
    QEMU_AUDIO_DRV=none \
    QEMU_AUDIO_IN_DRV=none \
    QEMU_AUDIO_OUT_DRV=none
ENV PATH=$PATH:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$APPIUM_HOME/node_modules/.bin

# JDK (Gradle builds of the apps, SDK tools, Appium), emulator runtime libs. JDK 17, the
# toolchain that React Native's Gradle plugin compiles itself with (jvmToolchain(17)): with
# only a newer JDK in the image, Gradle would download that one at every build of the app
RUN apt-get update && apt-get install -y --no-install-recommends \
      openjdk-17-jdk-headless curl unzip ca-certificates \
      libdbus-1-3 libfontconfig1 libgl1 libnss3 libx11-6 libxcb1 libxcomposite1 \
      libxcursor1 libxdamage1 libxext6 libxfixes3 libxi6 \
 && rm -rf /var/lib/apt/lists/*

# Android SDK (with the platform the test app compiles against), x86_64 system image and AVD.
# The plain AOSP image ("default"), not "google_apis": the Google apps and Play services of
# the latter kept the 4 vCPUs busy and swapping long after boot, and the app under test got
# frames out at 1-2 fps. 4 GB of RAM instead of the device's 2 GB, which swapped as well
RUN curl -fsSL -o /tmp/tools.zip https://dl.google.com/android/repository/commandlinetools-linux-${CMDLINE_TOOLS}_latest.zip \
 && mkdir -p $ANDROID_HOME/cmdline-tools \
 && unzip -q /tmp/tools.zip -d $ANDROID_HOME/cmdline-tools \
 && mv $ANDROID_HOME/cmdline-tools/cmdline-tools $ANDROID_HOME/cmdline-tools/latest \
 && rm /tmp/tools.zip \
 && yes | sdkmanager --licenses > /dev/null \
 && sdkmanager platform-tools emulator "build-tools;${API}.0.0" "platforms;android-${API}.0" \
      "system-images;android-${API}.0;default;x86_64" \
 && echo no | avdmanager create avd -n e2e -d pixel_7 -k "system-images;android-${API}.0;default;x86_64" \
 && sed -i 's/^hw.ramSize=.*/hw.ramSize=4G/' /root/.android/avd/e2e.avd/config.ini

# Node.js and npm for Appium, laid out as in the official image (after the Android SDK, so
# that a new Node.js does not download the SDK again), and the library its binary links
COPY --from=node /usr/local/bin/node /usr/local/bin/node
COPY --from=node /usr/local/lib/node_modules/npm /usr/local/lib/node_modules/npm
RUN apt-get update && apt-get install -y --no-install-recommends libatomic1 \
 && rm -rf /var/lib/apt/lists/* \
 && ln -s ../lib/node_modules/npm/bin/npm-cli.js /usr/local/bin/npm \
 && ln -s ../lib/node_modules/npm/bin/npx-cli.js /usr/local/bin/npx \
 && node --version && npm --version

# Appium with its UiAutomator2 driver (the Android app, and Chrome through chromedriver) and its
# Gecko driver (Firefox, through geckodriver), at the versions of appium/package-lock.json.
# Appium finds the drivers among the npm dependencies of APPIUM_HOME, with no "appium driver
# install"
COPY appium/package.json appium/package-lock.json $APPIUM_HOME/
RUN cd $APPIUM_HOME && npm ci --no-audit --no-fund \
 && appium driver list --installed 2>&1 | grep -q "uiautomator2@" \
 && appium driver list --installed 2>&1 | grep -q "gecko@"

# The browsers, in /opt/browsers, which the tests that use them install in the emulator: Chrome
# (above), with the chromedriver of its build from Chrome for Testing, and the newest release of
# Firefox for Android (Mozilla publishes its APKs) unless FIREFOX names one, with geckodriver,
# which Appium's Gecko driver runs. /opt/browsers/versions names them for the tests' logs.
# Chromedriver links GLib. The UiAutomator2 driver runs only the chromedrivers whose SHA-256 is
# on the allowlist of its appium-chromedriver package or in that package's trust store (since
# version 10), and the allowlist of the locked version need not have the build of a Canary
# Chrome: so chromedriver is installed with that package's installDriverFromCdn, which
# downloads it from Chrome for Testing and records it in the trust store, under $HOME as the
# server runs. Not the server feature chromedriver_allow_any_executable, which, together with
# the chromedriverArgs capability, would let anyone who reaches port 4723 run any program here
ARG FIREFOX=latest
ARG GECKODRIVER=0.37.1
COPY --from=chrome /browsers /opt/browsers
RUN set -e \
 && apt-get update && apt-get install -y --no-install-recommends libglib2.0-0t64 \
 && rm -rf /var/lib/apt/lists/* \
 && chrome=$($ANDROID_HOME/build-tools/${API}.0.0/aapt2 dump badging /opt/browsers/chrome.apk \
      | sed -n "s/^package: .*versionName='\([^']*\)'.*/\1/p") \
 && if $ANDROID_HOME/build-tools/${API}.0.0/aapt2 dump badging /opt/browsers/chrome.apk \
      | grep -q "^uses-static-library: name='com.google.android.trichromelibrary'"; then \
      test -f /opt/browsers/trichrome-library.apk \
        || { echo "Chrome $chrome needs the Trichrome library, which its system image lacks"; exit 1; }; \
    else rm -f /opt/browsers/trichrome-library.apk; fi \
 && chromedriver=$(curl -fsSL https://googlechromelabs.github.io/chrome-for-testing/latest-patch-versions-per-build-with-downloads.json \
      | node -e 'const build = JSON.parse(require("fs").readFileSync(0)).builds[process.argv[1]]; if (!build || !build.downloads.chromedriver.some(d => d.platform === "linux64")) { console.error("No chromedriver for Chrome " + process.argv[1]); process.exit(1); } console.log(build.version);' "${chrome%.*}") \
 && (cd $APPIUM_HOME/node_modules/appium-uiautomator2-driver \
      && node --input-type=module -e 'import {installDriverFromCdn} from "appium-chromedriver"; await installDriverFromCdn({browser: "chrome", version: process.argv[1], destination: "/opt/browsers/chromedriver"});' "$chromedriver") \
 && { test -n "$(find "$HOME" -type f -name "$(sha256sum /opt/browsers/chromedriver | cut -d' ' -f1)" -print -quit)" \
      || { echo "chromedriver $chromedriver is not in appium-chromedriver's trust store"; exit 1; }; } \
 && test "$(/opt/browsers/chromedriver --version | cut -d' ' -f2)" = "$chromedriver" \
 && firefox=$FIREFOX \
 && if [ "$firefox" = latest ]; then firefox=$(curl -fsSL https://product-details.mozilla.org/1.0/mobile_versions.json \
      | node -p 'JSON.parse(require("fs").readFileSync(0)).version'); fi \
 && curl -fsSL -o /opt/browsers/firefox.apk \
      "https://ftp.mozilla.org/pub/fenix/releases/${firefox}/android/fenix-${firefox}-android-x86_64/fenix-${firefox}.multi.android-x86_64.apk" \
 && curl -fsSL "https://github.com/mozilla/geckodriver/releases/download/v${GECKODRIVER}/geckodriver-v${GECKODRIVER}-linux64.tar.gz" \
      | tar -xz -C /usr/local/bin geckodriver \
 && printf 'chrome=%s\nchromedriver=%s\nfirefox=%s\ngeckodriver=%s\n' "$chrome" "$chromedriver" "$firefox" \
      "$GECKODRIVER" > /opt/browsers/versions \
 && cat /opt/browsers/versions

# The toolchains of the React Native and Flutter apps (src/test/resources/react-native-app and
# flutter-app), which the tests build at test time like the native app, each with the NDK its
# framework asks for, since both compile C/C++ code. React Native: the NDK, CMake, platform and
# build tools of its template, which the app's android/build.gradle copies (keep RN_NDK, CMAKE
# and RN_API equal to it). Flutter: the stable release FLUTTER names ("latest" takes the newest;
# pinned, so that a new one comes in a reviewable change), with the artifacts of its release
# builds for Android and the NDK and platform of its Gradle plugin's defaults (flutter.ndkVersion
# and flutter.compileSdkVersion), plus the platform that some of the app's plugins compile
# against (FLUTTER_PLUGINS_API: the jni plugins that path_provider_android uses). And the build
# tools that the Android Gradle plugin uses for a module that names none (AGP_BUILD_TOOLS, the
# default of AGP 9: the native app, @livekit/react-native and the Flutter app). A package that
# an app asks for and the image lacks is downloaded by the Android Gradle plugin every time the
# app is built, which only takes longer. /opt/flutter/versions names them for the tests' logs
ARG RN_NDK=27.1.12297006
ARG CMAKE=3.22.1
ARG RN_API=37
ARG FLUTTER=3.50.1
ARG FLUTTER_PLUGINS_API=35
ARG AGP_BUILD_TOOLS=36.0.0
ENV PATH=$PATH:/opt/flutter/bin
RUN set -e \
 && apt-get update && apt-get install -y --no-install-recommends git xz-utils \
 && rm -rf /var/lib/apt/lists/* \
 && releases=https://storage.googleapis.com/flutter_infra_release/releases \
 && archive=$(curl -fsSL "$releases/releases_linux.json" \
      | node -e 'const d = JSON.parse(require("fs").readFileSync(0)); const v = process.argv[1]; const r = d.releases.find(r => r.channel === "stable" && (v === "latest" ? r.hash === d.current_release.stable : r.version === v)); if (!r) { console.error("No stable Flutter release " + v); process.exit(1); } console.log(r.archive);' "$FLUTTER") \
 && curl -fsSL "$releases/$archive" | tar -xJ -C /opt \
 && git config --system --add safe.directory /opt/flutter \
 && flutter --disable-analytics \
 && flutter config --no-cli-animations \
 && flutter precache --android --no-ios --no-web --no-linux --no-windows --no-macos --no-fuchsia --no-universal \
 && defaults=/opt/flutter/packages/flutter_tools/gradle/src/main/kotlin/FlutterExtension.kt \
 && flutter_ndk=$(sed -n 's/.*val ndkVersion: String = "\([^"]*\)".*/\1/p' $defaults) \
 && flutter_api=$(sed -n 's/.*val compileSdkVersion: Int = \([0-9]*\).*/\1/p' $defaults) \
 && test -n "$flutter_ndk" && test -n "$flutter_api" \
 && sdkmanager "ndk;${RN_NDK}" "ndk;${flutter_ndk}" "cmake;${CMAKE}" "platforms;android-${RN_API}.0" \
      "build-tools;${RN_API}.0.0" "platforms;android-${flutter_api}" "platforms;android-${FLUTTER_PLUGINS_API}" \
      "build-tools;${AGP_BUILD_TOOLS}" \
 && printf 'flutter=%s\nflutter-ndk=%s\nreact-native-ndk=%s\n' \
      "$(node -p 'require("/opt/flutter/bin/cache/flutter.version.json").frameworkVersion')" \
      "$flutter_ndk" "$RN_NDK" > /opt/flutter/versions \
 && cat /opt/flutter/versions

COPY --chmod=755 <<'EOF' /start.sh
#!/bin/bash
set -e

# Software GPU (renders remote video), synthetic cameras
emulator -avd e2e -no-window -no-boot-anim -no-snapshot -gpu swiftshader_indirect \
  -camera-front emulated -camera-back emulated &

adb wait-for-device
# No crash or ANR dialogs (the process is restarted instead): the system UI may not answer
# in time while the emulator boots, and its dialog would cover the app under test. Set as
# soon as the settings service answers, before the system UI starts
until adb shell settings put global hide_error_dialogs 1 2> /dev/null; do sleep 1; done
until [ "$(adb shell getprop sys.boot_completed | tr -d '\r')" = 1 ]; do sleep 2; done
for s in window_animation_scale transition_animation_scale animator_duration_scale; do
  adb shell settings put global "$s" 0
done
touch /tmp/ready

exec appium --address 0.0.0.0 --port 4723
EOF

EXPOSE 4723
HEALTHCHECK --interval=5s --start-period=120s --retries=60 \
  CMD test -f /tmp/ready && adb get-state > /dev/null && curl -sf http://localhost:4723/status
CMD ["/start.sh"]
