# Enchron-PICO

简体中文 | [English](README.en.md)

[![License: GPL-3.0](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)

Enchron-PICO 是 [Enchron](https://github.com/1873663116/Enchron) 在 PICO OS 6 平台的独立工程实现，面向 PICO Space Pro 与 PICO Emulator 6.3.x。应用可在空间窗口、沉浸式停靠影厅和全景模式中播放本地与远程视频，并支持 Moonlight 低延迟游戏串流。

## 安装

直接从本仓库的 [GitHub Releases](../../releases) 页面下载已签名的正式 APK，通过 `adb install -r` 或头显文件管理器安装到 PICO Space Pro：

```sh
adb install -r Enchron-PICO-v1.0.0.apk
```

## 功能

- 在空间窗口、沉浸式环境（静室、潮汐力）和 180° / 360° / 自定义视角全景中播放视频。
- 浏览本地文件与蓝光目录，或连接 SMB、WebDAV、Emby、Plex 和 Jellyfin 媒体库。
- 支持软硬件解码、Dolby Vision / HDR 管线渲染、libass 特效字幕、多音轨与精确时间轴。
- 内置 Moonlight 串流客户端（实验性功能），支持局域网自动发现 Sunshine 主机、配对、低延迟解码与手柄/键鼠/裸手输入。
- 完整支持 8 种界面语言（简体中文、繁体中文、English、日本語、한국어、Русский、Français、Deutsch）。

## 构建

本项目需要 JDK 11+、Android SDK 35、Android NDK 27.3.13750724、CMake 3.31.6 以及 Git LFS。克隆仓库后，请确认已拉取 LFS 场景资源：

```sh
git lfs pull
```

在首次执行 Gradle 构建前，先通过 `scripts/ndk/build_all_arm64.sh` 编译 `core/native-media/prebuilt/arm64-v8a` 所需的第三方原生静态库（FFmpeg、libass、FreeType、HarfBuzz、FriBidi、libbluray、libudfread、libsmb2、OpenSSL、Opus）：

```sh
./scripts/ndk/build_all_arm64.sh
./gradlew :app:assembleDebug
```

如需构建正式签名 Release APK，通过环境变量提供签名密钥库：

```sh
ENCHRON_RELEASE_STORE_FILE=/path/to/release.jks \
ENCHRON_RELEASE_STORE_PASSWORD=... \
ENCHRON_RELEASE_KEY_ALIAS=... \
ENCHRON_RELEASE_KEY_PASSWORD=... \
./gradlew :app:assembleRelease
```

验证入口与模块架构说明见 [`ARCHITECTURE.md`](ARCHITECTURE.md) 与 [`AGENTS.md`](AGENTS.md)。

## 隐私与网络

Enchron-PICO 不运营任何媒体服务，也不向开发者发送媒体文件、播放历史或远程凭据。应用仅直接连接用户配置的服务器与主机，凭据通过设备 Android Keystore 加密保存于本地。完整说明见 [`PRIVACY.md`](PRIVACY.md)。

## 开源许可与第三方组件

Enchron-PICO 源码以 GNU General Public License v3.0 发布，完整许可证见 [`LICENSE`](LICENSE)，第三方组件与许可证清单见 [`NOTICE`](NOTICE)（应用内「设置 > 关于 > 开源许可证」同样提供）。本仓库随附的静室（Quiet Room）与潮汐力（Tidal）免费环境包通过 Git LFS 托管；未来单独发行的付费环境包不包含在 GPLv3 开源授权范围内。

## 外部贡献

目前本项目暂不接受外部贡献。本仓库用于源码查阅、构建复现与许可证履行；CI、签名与发布基础设施不向外部开放。
