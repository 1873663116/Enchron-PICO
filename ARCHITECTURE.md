# Enchron-PICO 代码结构与模块所有权

本仓库运行于 Android API 35 与 PICO Spatial SDK 6.2.8，目标指令集统一为 `arm64-v8a`。

## 模块列表与职责

- `:core:media-source` 公共来源身份、凭据抽象、明文公网判定、证书信任边界、统一 `MediaByteSource` 与剧集级轨道偏好作用域。纯 Kotlin JVM 模块，不依赖 Android UI。
- `:core:environment-contract` 观影环境场景契约、屏幕静止位姿与反射采样配置。纯 Kotlin JVM 模块。
- `:core:design-system` 三层 `DesignTokens`、`EnchronTheme`、PICO Spatial UI 材质适配、Enchron 定制空间组件与封面缓存。
- `:core:native-media` Android NDK `arm64-v8a` 原生 C/C++ 库与 JNI `DirectByteBuffer` 桥接层，覆盖 `FFmpeg 9.0.1`、`libass 0.17.4` 套件、`libbluray` 与 `libudfread`、`libsmb2`、`moonlight-common-c`、`OpenSSL` 与 `Opus`。
- `:core:playback-core` Kotlin 播放引擎、`MediaCodec` 视频硬解、FFmpeg 软解多声道 PCM 加 `AudioTrack` 主时钟与 `SpatialAudioTrackExtension`、字幕时序发布。
- `:scene:quiet-room` 与 `:scene:tidal` 观影环境场景包，采用 `.usda` 与 MaterialX `ND_videoreflectiontexture_color4` 打包 `.bundle`。
- `:feature:media-library` 本地 SAF 与 POSIX 文件描述符、SMB、WebDAV、蓝光目录与 ISO 识别、文件导航栈、排序与虚拟媒体库。
- `:feature:playback` 播放状态策略、四态呈现状态机、双窗口与沉浸舞台承载、字幕叠加平面、空间控件与观看进度。
- `:feature:media-server` Emby、Jellyfin 与 Plex 统一客户端、浏览与详情、续播与连播桥。
- `:feature:game-streaming` Moonlight 主机发现、配对、输入转发与低延迟外部视频会话。
- `:app` 薄装配壳、容器声明、8 语字符串资源以及严格隔离在 `src/debug/` 的诊断探针。

## 依赖方向约束

`:core:media-source` 与 `:core:environment-contract` 不依赖任何本仓模块。`:feature:media-library` 与 `:feature:media-server` 互不依赖。`:feature:game-streaming` 依赖 `:feature:playback` 以复用外部视频会话、影厅与零拷贝反射。`:app` 是唯一负责全局装配的模块。
