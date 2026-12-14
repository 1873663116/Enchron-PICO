# Enchron-PICO

[简体中文](README.md) | English

[![License: GPL-3.0](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)

Enchron-PICO is the PICO OS 6 implementation of [Enchron](https://github.com/1873663116/Enchron), targeting PICO Space Pro and PICO Emulator 6.3.x. It plays local and remote videos in spatial windows, docked cinema environments, and panoramic views, and includes a low-latency Moonlight game streaming client.

## Install

Download the signed release APK from [GitHub Releases](../../releases) and install it on PICO Space Pro using `adb` or the headset file manager:

```sh
adb install -r Enchron-PICO-v1.0.0.apk
```

## Features

- Play videos in a spatial window, in immersive cinema environments (Quiet Room and Tidal), or in 180°, 360°, and custom-angle panorama modes.
- Browse local files and Blu-ray directories, or connect to SMB, WebDAV, Emby, Plex, and Jellyfin servers.
- Decode and render media with MediaCodec and FFmpeg, Dolby Vision and HDR pipelines, libass subtitles, multiple audio tracks, and a precision timeline.
- Stream PC games over Moonlight (experimental) with LAN host discovery, Sunshine pairing, low-latency decode, and gamepad, keyboard, mouse, and hand input.
- Localize all interface copy across 8 languages (English, Simplified Chinese, Traditional Chinese, Japanese, Korean, Russian, French, and German).

## Build

Building requires JDK 11 or later, Android SDK 35, Android NDK 27.3.13750724, CMake 3.31.6, and Git LFS. After cloning, pull the LFS scene bundles:

```sh
git lfs pull
```

Before running Gradle, build the native third-party static libraries into `core/native-media/prebuilt/arm64-v8a` (FFmpeg, libass, FreeType, HarfBuzz, FriBidi, libbluray, libudfread, libsmb2, OpenSSL, and Opus):

```sh
./scripts/ndk/build_all_arm64.sh
./gradlew :app:assembleDebug
```

To produce a signed release APK, supply signing credentials through environment variables:

```sh
ENCHRON_RELEASE_STORE_FILE=/path/to/release.jks \
ENCHRON_RELEASE_STORE_PASSWORD=... \
ENCHRON_RELEASE_KEY_ALIAS=... \
ENCHRON_RELEASE_KEY_PASSWORD=... \
./gradlew :app:assembleRelease
```

See [`ARCHITECTURE.md`](ARCHITECTURE.md) for module boundaries and [`AGENTS.md`](AGENTS.md) for verification commands.

## Privacy and network access

Enchron-PICO does not run a media service or send media files, playback history, or server credentials to its developer. The app connects directly to servers and streaming hosts configured by you, and encrypts credentials locally with Android Keystore. See [`PRIVACY.md`](PRIVACY.md) for details.

## License and third-party software

Enchron-PICO source code is released under the GNU General Public License v3.0. See [`LICENSE`](LICENSE) for the full text and [`NOTICE`](NOTICE) for third-party libraries and licenses. The Quiet Room and Tidal environment bundles stored in this repository are tracked with Git LFS. Future paid environment packs distributed separately are not covered by GPLv3 and remain All Rights Reserved.

## External contributions

External contributions are not currently accepted. This repository is published for source inspection, reproducible builds, and license compliance. CI, signing, and release infrastructure are not open to external contributors.
