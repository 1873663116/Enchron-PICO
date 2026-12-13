# Enchron PICO OS 6 平台迁移执行方案

## 1. 文档定位与总目标

本文档是 Enchron 向 PICO OS 6 平台迁移的权威执行蓝图，定义产品终态目标、模块所有权、核心技术契约、形式化验证范围、测试基础设施设计与分波次交付门禁。所有里程碑以工程可验证状态为推进判据，不绑定日历日期。

### 1.1 目标平台与运行约束

- **目标硬件。** PICO Space Pro。旧款 PICO 4 系列与 Neo3 不在支持范围内。
- **目标系统与工具链。** PICO OS 6、PICO Spatial SDK 6.2.8、Android API 35、Kotlin 2.0 以上、Android Gradle Plugin 8.8 以上、Temurin JDK 21、Android NDK 与 CMake。
- **统一指令集。** PICO Space Pro 真机与 macOS Apple Silicon 宿主上的 PICO Emulator 均运行 `arm64-v8a`，原生 C/C++ 库单次交叉编译即可同时覆盖模拟器与真机。
- **硬性架构底线。** 主屏幕视频解码、色彩空间转换与色调映射完全保留在 `MediaCodec` 与系统合成器 `PICO Spatial Engine` 内部，应用代码不读取主屏帧像素，也不自写主屏色彩管线。

### 1.2 v1.0 终态目标与排除边界

Enchron PICO OS 6 v1.0 的终态目标是与当前 visionOS Enchron 实现全量功能对齐，通过 `Regression/promises/` 定义的全部 16 份用户承诺与 14 条核心端到端路径，以及 Moonlight 的 18 条 Windows Sunshine 验收场景。

| 类别 | 范围清单 | 处置策略 |
| :--- | :--- | :--- |
| v1.0 全量交付范围 | 播放引擎、FFmpeg 解复用与软解多声道音频、`libass` 特效与位图字幕、蓝光 ISO 与 BDMV、四态呈现、暗色影厅、`QuietRoom` 与 `Tidal` 场景、零拷贝同帧反射、本地文件、SMB、WebDAV、虚拟媒体库、Emby、Jellyfin、Plex、安全基座、Moonlight 串流、三层 DesignSystem、8 语本地化与四层测试基建 | 按 Wave 0 至 Wave 4 垂直波次逐项交付并过门禁 |
| 主动延后至 v1.1 | `Ocean` 观影环境场景及其海面模拟计算管线 | 独立图形专项处理，不阻塞 v1.0 发布 |
| 真机就位后补齐项 | PICO 双 6DoF 手柄的虚拟 Xbox 手柄按键映射与振感回传 | 在无真机阶段仅保留激光鼠标与界面交互，待真机到位后基于实测手柄数据补齐 |
| 平台物理边界项 | Apple Immersive Video 专属格式不适用；真机 10-bit HDR 输出与 4K/8K 90 Hz 解码上限以真机实测为准 | 遵循 PICO OS 6 硬件与合成器实际能力，不强行模拟 |
| PICO 平台本地化移植项 | 播放窗口底部系统 Window Bar 关闭按钮直接退出应用并返回系统主菜单；仅播放窗口左上角返回按钮重新打开浏览主页 | 遵循 PICO OS 6 `WindowContainer` 生命周期与原生进退场过渡语义，不与 visionOS 对齐 |

## 2. 仓库格局、外置盘规范与模块架构

### 2.1 独立仓库与外置盘目录格局

PICO OS 6 端建立完全自包含的独立仓库 `Enchron-PICO`，与 visionOS 主仓、共享测试媒体、共享测试服务以及 3D 源场景仓库平级存放于外置盘工作空间。visionOS 主仓保持零改动，不采用 Git Submodule 或第三共享仓。

```mermaid
flowchart LR
    DevRoot["外置盘开发根目录"] --> Workspace["EnchronWorkspace"]
    DevRoot --> Toolchain["PicoToolchain 长期外置工具链"]
    Workspace --> VisionRepo["Enchron visionOS 主仓"]
    Workspace --> PicoRepo["Enchron-PICO 独立新仓"]
    Workspace --> TestMedia["TestMedia 共享测试媒体库"]
    Workspace --> TestServices["test-services 共享本地测试服务"]
    Workspace --> SceneSource["Xrplay_scene 原始 3D 场景工程"]
```

- **外置工具链隔离。** `pico-cli`、Temurin JDK 21、Android NDK、CMake、PICO Spatial Editor、本地缓存与远程模拟器控制脚本 `pico-remote-emu` 在外置盘独立目录 `PicoToolchain` 中统一管理，通过环境加载脚本以及 `~/.pico`、`~/.pico-cli` 符号链接重定向，避免占用 macOS 内置系统盘空间。端到端 PICO Emulator 6.3.x 运行在局域网 Windows 节点，经 `pico-remote-emu` 管控生命周期并由 Mac 本地 `adb` 直连 `:5555`（详见 `docs/REMOTE_EMULATOR.md`）。
- **跨仓资产迁移方式。** 起步时将本仓高纯度 C 引擎源码、`QuietRoom` 与 `Tidal` 原始场景素材、16 份 Promise 合同、纯 Python 回归核心 `Scripts/regression/core` 以及 8 语字符串目录一次性迁入 `Enchron-PICO` 独立演进。运行期仅在仓库外部共享 `TestMedia`、本地测试服务与 Windows Sunshine 验收主机。
- **包身份与签名。** Release 构建使用 `applicationId = "com.xiongzhipeng.enchron"`，Debug 构建通过 `applicationIdSuffix = ".debug"` 产出 `com.xiongzhipeng.enchron.debug`，支持正式版与调试版同机共存。Debug 构建使用本地调试密钥自动签名，保证 Android Keystore 身份跨覆盖安装持续稳定。

### 2.2 Gradle 多模块所有权与依赖方向

`Enchron-PICO` 保持与 `ARCHITECTURE.md` 同构的清晰单向依赖图，禁止跨层回环引用。

```mermaid
flowchart LR
    MS["core media-source"]
    DS["core design-system"]
    NM["core native-media NDK"]
    PC["core playback-core"]
    EC["core environment-contract"]
    QR["scene quiet-room"]
    TD["scene tidal"]
    ML["feature media-library"]
    PB["feature playback"]
    SV["feature media-server"]
    GS["feature game-streaming"]
    APP["app 装配壳与 src/debug 探针"]

    PC --> NM
    PC --> MS
    QR --> EC
    TD --> EC
    ML --> MS
    ML --> DS
    ML --> NM
    PB --> MS
    PB --> DS
    PB --> PC
    PB --> EC
    PB --> QR
    PB --> TD
    SV --> MS
    SV --> DS
    SV --> PB
    GS --> DS
    GS --> PB
    GS --> NM
    APP --> ML
    APP --> PB
    APP --> SV
    APP --> GS
    APP --> MS
    APP --> DS
    APP --> PC
```

| Gradle 模块 | 职责边界 | 关键产出 |
| :--- | :--- | :--- |
| `:core:media-source` | 来源身份、凭据抽象、证书信任、明文公网判定、统一 `MediaByteSource` 字节读接口与剧集级轨道偏好作用域 | 纯 Kotlin 领域层，无 Android UI 依赖，可在宿主 JVM 秒级单测 |
| `:core:design-system` | 三层 `DesignTokens.kt`、`PicoTheme` 适配、空间材质包装、五类 Enchron 定制组件与透明通道感知的 `ArtworkStore` | 跨 feature 唯一视觉原语来源 |
| `:core:native-media` | Android NDK `arm64-v8a` 交叉编译产物与 JNI `DirectByteBuffer` 封装层 | `FFmpeg 9.0.1`、`libass 0.17.4` 套件、`libbluray` 与 `libudfread`、`libsmb2`、`moonlight-common-c`、`OpenSSL` 与 `Opus` |
| `:core:playback-core` | 播放会话引擎、`MediaCodec` 视频调度、FFmpeg 软解多声道音频与 `AudioTrack` 主时钟同步、字幕时序发布、跳转与滞后恢复 | 对外暴露独立于 UI 的播放驱动与结构化诊断快照 |
| `:core:environment-contract` | 观影环境场景契约、屏幕静止位姿、反射采样配置与浅深色外观切换协议 | 解耦 `:feature:playback` 与各独立场景包 |
| `:scene:quiet-room` 与 `:scene:tidal` | Spatial Editor `.usda` 场景、MaterialX 零拷贝反射材质与编译后的 `.bundle` 资产包 | 统一使用 `ND_videoreflectiontexture_color4` 实现地板与环境反射 |
| `:feature:playback` | 播放领域策略、四态呈现状态机、窗口与沉浸舞台承载、字幕平面、控件自动隐藏与停靠几何、观看进度持久化 | 共享于常规播放与 Moonlight 外部视频会话 |
| `:feature:media-library` | 本地 SAF 与 POSIX `fd`、SMB、WebDAV、蓝光目录与 ISO 识别、文件导航栈、排序规则与虚拟媒体库 | 维护统一的文件浏览页与来源管理 |
| `:feature:media-server` | Emby、Jellyfin 与 Plex 统一浏览模型、鉴权、详情页、多版本选择、续播同步与连播桥 | 完整继承三大服务器的全部接口差异契约 |
| `:feature:game-streaming` | Moonlight 主机发现与管理、配对加密、低延迟 `MediaCodec` 推流、蓝牙手柄与键鼠捕获以及外部会话对接 | 复用 `:feature:playback` 的全部影厅与零拷贝反射呈现 |
| `:app` | 容器入口声明、主导航、`WindowContainer` 与 `Stage` 协调、8 语字符串资源、`src/debug/` 诊断探针与测试指令通道 | 保持薄装配壳，不沉淀领域逻辑 |

## 3. 核心架构与技术契约

### 3.1 空间容器与四态播放呈现拓扑

应用采用双窗口加沉浸舞台架构，完整保留 `window`、`portal`、`docked` 与 `panorama` 四种播放呈现态。

```mermaid
flowchart LR
    Browse["浏览页 BrowseWindowContainer Planar 16 比 9"] -->|"平面视频"| WinPlay["播放窗 PlayerWindowContainer Planar 锁定比例"]
    Browse -->|"180 度或 360 度视频"| PortalPlay["播放窗 PlayerWindowContainer SpatialView 加 PortalComponent"]
    WinPlay -->|"进入影厅或 Docked"| StageDock["沉浸舞台 ImmersiveStage PROGRESSIVE 加 QuietRoom 或 Tidal"]
    PortalPlay -->|"进入全景沉浸"| StagePano["沉浸舞台 ImmersiveStage FULL 加半球或球面网格"]
    StageDock -->|"退出沉浸"| WinPlay
    StagePano -->|"退出沉浸"| PortalPlay
    WinPlay -->|"关闭播放"| Browse
    PortalPlay -->|"关闭播放"| Browse
```

- **窗口交接纪律（PICO 平台本地化移植）。** 从浏览页进入播放窗时，先打开 `PlayerWindowContainer` 并等待窗口就绪，再调用 `closeWindowContainer` 关闭 `BrowseWindowContainer`，由系统为双窗触发原生进退场动画。通过播放窗左上角返回按钮退出播放时，先打开 `BrowseWindowContainer` 再关闭 `PlayerWindowContainer`，保证主页继承直立朝向并播放原生进场动画。通过播放窗底部系统 Window Bar 关闭按钮退出时，停止播放并刷盘进度后直接返回系统主菜单，不自动弹出浏览主页。进入 `ImmersiveStage` 时通过 `minimizeWindowContainer` 收起播放窗，退出沉浸按原路恢复。
- **视频网格驱动契约。** PICO `VideoComponent` 按网格渲染视频，平面与 Docked 挂载平面 `MeshResource`，180 度与 360 度全景挂载半球或整球 `MeshResource`，立体打包通过 `VideoDimensionMode` 与 `DisplayMode` 配置。
- **沉浸度与手部控制。** `QuietRoom` 与 `Tidal` 采用 `StageStyle.PROGRESSIVE` 并接入 `StageImmersionManager` 与 `SurroundingsEffect`，全景播放默认 `StageStyle.FULL`。

### 3.2 音视频解码、空间音频、字幕与零拷贝反射管线

```mermaid
flowchart LR
    Source["统一 MediaByteSource 六大来源与蓝光"] --> AVIO["FFmpeg 自定义 AVIO 共享解复用源"]
    AVIO -->|"视频压缩包"| VCodec["MediaCodec 硬解 支持 setOutputSurface"]
    AVIO -->|"音频压缩包"| ACodec["FFmpeg 软解多声道 Float32 PCM"]
    AVIO -->|"字幕包"| Sub["libass 字幕渲染器 绑定 Android 字体"]
    VCodec --> Surf["SurfaceRenderTexture"]
    Surf --> MainScreen["VideoComponent 主银幕 系统色彩与 HDR 映射"]
    Surf --> Mipmap["引擎 AhbMipmapUserPass 零拷贝 Mipmap 链"]
    Mipmap --> Reflect["ND_videoreflectiontexture_color4 影厅地板反射"]
    ACodec --> AT["Android AudioTrack 加 SpatialAudioTrackExtension"]
    AT -->|"AudioTrack 时间戳主时钟"| Sync["A/V 同步调度器"]
    Sync -->|"纳秒级呈现时间"| VCodec
    Sub -->|"RGBA DirectByteBuffer"| SubPlane["3D 无深度写入字幕叠加平面"]
```

- **零拷贝同帧反射契约。** 在主银幕 `VideoComponent` 上配置 `VideoTextureSampleMode.RAW_AND_BLURRED`、`textureSampleName = "MainVideo"` 与 `VideoBlurConfig(true, 128, 72, 1)`，由系统渲染引擎基于同一 `AHardwareBuffer` 产出零拷贝清晰纹理与模糊 Mipmap 链，场景材质通过 MaterialX 节点 `ND_videoreflectiontexture_color4` 采样并按需执行纵向镜像翻转 `1.0 - uv.y`。
- **统一 FFmpeg 软解多声道音频与空间音频。** 复用现有 `PlaybackFFmpegBridge.c` 中的 `libavcodec` 与 `libswresample` 软解链路，将 TrueHD、DTS、DTS-HD、E-AC-3、AC-3、FLAC、Opus 与 AAC 统一输出为多声道 Float32 PCM 送入 Android `AudioTrack`，并通过 PICO 原生 `SpatialAudioTrackExtension.attachToEntityWithAudioTrack` 或 `attachToContainerWithAudioTrack` 绑定到银幕实体或窗口，支持最高 `7.1` 与 `5.1.2` 空间声场。`AudioTrack.getTimestamp` 作为全局 A/V 同步主时钟。
- **跨容器换屏与降级路径。** 在 `WindowContainer` 与 `Stage` 之间切换呈现时，优先调用 `MediaCodec.setOutputSurface` 动态交接新 `Surface` 以实现无黑屏切屏；若编解码器拒绝动态切换，立即按受控路径执行解码器 `flush` 并从最近关键帧回填。
- **完整 ASS 与位图字幕。** 交叉编译 `libass 0.17.4`、`HarfBuzz 14.2.0`、`FriBidi 1.0.16` 与 `FreeType 2.14.3`，替换 `SubtitleFrameRenderer.c` 中 16 处 Apple 字符串封装，字体查找绑定 Android `/system/fonts`、内置兜底字体与 MKV 内嵌附件字体。渲染出的 RGBA 位图经 `DirectByteBuffer` 上传至不写入深度的 3D 字幕叠加平面。保留 `SubtitleTrackOutcome` 六态机与 100 毫秒挂钟节拍重算契约。
- **蓝光读取复用。** `BluRayDiscBridge.c` 本身无 Apple 框架依赖，直接以 `arm64-v8a` 链接 `libbluray` 与 `libudfread`，整片播放列表通过 `MediaByteSource` 经自定义 `AVIO` 接入共享解复用源。

### 3.3 前端 DesignSystem、Kotlin Token 与八语本地化

- **三层 `DesignTokens.kt` 全量对齐。** 完整平移原始值层 `Spacing`、`Radius`、`Stroke`，语义层 `Surface`、主题强调色 `#F4E0E8`、`Typography`、`AnimationToken`、`Interactive`，以及组件尺寸定义。保持同心圆角派生公式 `Radius.concentric(outer, padding)`，并由静态规则拦截产品源码中绕过 Token 的裸尺寸、裸圆角与裸颜色字面量。
- **PICO Spatial UI 原生底座。** 主题根使用 `PicoTheme`，玻璃材质基于 `com.pico.spatial.ui.platform.Material` 的五档材质与 `MaterialHighlight`，跨行与卡片注视悬停反馈基于 `SpatialHoverEffectGroup` 与 `ClipHoverEffect` 交给系统合成器渲染，浏览导航、工具条、窗外附着与确认弹窗基于 `TabBar`、`SideNavigation`、`Toolbar`、`Subwindow`、`SpatialPopup` 与 `AlertDialog`。彻底舍弃专属于 visionOS SwiftUI 玻璃层和系统 `Menu` 的历史绕过代码。
- **五类 Enchron 高辨识定制组件。** 在 Compose 侧保留定制实现，包括两端对齐固定卡宽的 `FlowGridLayout` 卡片网格、平滑多段采样渐变遮罩的 `GridCard` 悬停说明块、带就绪门控防闪烁的 `LevelContent` 层级过渡、播放控制器的多级锚定菜单，以及共享轨道几何的 `CenterSlider`、`RangeSlider` 与 `DetentedRangeSlider` 三族滑块。
- **八语自动迁移。** Wave 0 编写转换脚本，将本仓现有 `.xcstrings` 词库按 `Scripts/localization/rules.json` 定义的基准英文及德、法、日、韩、俄、简中、繁中共 8 种语言与复数规则自动生成 Android `res/values*/strings.xml`，并纳入 `static` 静态完整性检查。

### 3.4 六大媒体来源、安全基座与三大媒体服务器

- **统一字节流通道。** 本地文件、SMB、WebDAV、Emby、Jellyfin、Plex 与蓝光 ISO 均实现同一接口 `MediaByteSource`，直接挂入 FFmpeg 自定义 `AVIO` 回调与中断句柄，彻底移除本地回环 HTTP 代理端口，消除 Android 后台冻结监听端口的失效模式，同时保持静默读取 30 秒重试 1 次后切入 10 秒降档超时的网络韧性契约。
- **本地与远程适配器。** 本地文件与目录使用 Android Storage Access Framework 配合 `takePersistableUriPermission` 持久授权，大文件通过 `ParcelFileDescriptor` 传递 POSIX 文件描述符供 C 层 `pread` 随机读取。SMB 交叉编译与 visionOS `AMSMB2` 同源的 `libsmb2` NDK 引擎，过滤以 `$` 结尾的管理共享。WebDAV 使用 OkHttp 实现 `PROPFIND` 与 Range 读取，严格保留集合路径尾斜杠语义。
- **三大媒体服务器契约。** 使用 Kotlin、OkHttp 与 `kotlinx.serialization` 重写 `MediaBrowserClient` 与 `PlexClient`，逐条继承已验证的服务端差异契约。Emby 仅接纳直连播放流且流地址不带扩展名，不以自述编码预拒播放。Jellyfin 12.2 使用标准 `Authorization: MediaBrowser` 鉴权头并正确换算外挂字幕索引偏移。Plex PIN 授权轮询允许中途 404 直到过期时间，timeline 强制携带毫秒级 `duration`，区分 `onDeck` 与 `continueWatching`。远程封面缓存 `ArtworkStore` 按透明通道区分 PNG 与 JPEG 落盘。
- **安全与隐私基座。** `AndroidManifest.xml` 关联 `network_security_config.xml` 放行局域网与 CGNAT 明文流量，同时由 `CleartextExposurePolicy` 在向公网明文地址发送凭据前弹出一次确认。远程凭据通过 Android Keystore 硬件级 `AES-256-GCM` 加密持久化并关闭系统备份。自签名 HTTPS 证书由 OkHttp 自定义 `X509TrustManager` 按 DER SHA-256 指纹执行首次信任钉扎，仅在连接批准窗口内弹窗，证书变更时立刻暂停播放并锁定 `ServerCertificateChanged` 专用错误状态直至停播。

### 3.5 Moonlight 串流架构

- **原生 C 核心复用与零第三方 App 依赖。** 直接以 NDK `arm64-v8a` 编译本仓已有的纯 C 核心 `moonlight-common-c`、`OpenSSL` 与 `Opus`，不引入或依赖 `moonlight-android` 应用代码。仅在需要核对高通芯片低延迟 `MediaFormat` 私有键名或 Android `KeyEvent` 到 Windows 虚拟键码映射表时将其作为只读参考资料。
- **低延迟推流与呈现复用。** `moonlight-common-c` 输出的 Annex-B 视频帧直接送入配置了 `KEY_LOW_LATENCY` 的 Android `MediaCodec`，出帧即刻渲染至 `SurfaceRenderTexture`，音频经 `Opus` 解码直出低延迟 `AudioTrack`。串流会话经 `PlaybackRuntime` 外部视频会话入口接入，直接共享 Enchron 的窗口、Docked 影厅、零拷贝地板反射与统计浮层。
- **v1.0 输入矩阵。** 支持蓝牙与有线标准游戏手柄含 Android `VibratorManager` 振感回传、蓝牙键盘与鼠标含 `View.requestPointerCapture` 相对鼠标捕获与捕获期间召唤播放控制条、以及裸手射线与捏合交互。PICO 双 6DoF 手柄的虚拟手柄映射在真机就位后再基于 `ControllerTrackingProvider` 与 `SpatialHandControllerHaptic` 补齐。

## 4. 形式化验证边界

TLA+ 形式化验证聚焦高并发与状态机竞态边界，在编写对应 Kotlin 状态机前先通过 TLC 模型检验器穷尽状态空间，每次校验控制在秒级，纳入 `unit` 验证层持续回归。

| TLA+ 模型 | 覆盖对象 | 必须证明的核心不变量 |
| :--- | :--- | :--- |
| `PlaybackLanes.tla` | C 层 `PBFFmpegDemuxSource` 共享多轨解复用源 | 音频或字幕车道接管流时从播放头起播而非旧缓冲包；流所有者与订阅者一致；无订阅者留存队列绝不耗尽前向预算导致读线程死锁 |
| `PlaybackPipeline.tla` | 解复用线程、`MediaCodec` 队列、音频主时钟与跳转冲刷 | 每次 `seek` 递增代次号，旧代次已解码帧绝不刷上屏幕；连续跳转、暂停步进与滞后恢复之间不存在队列死锁或时钟悬挂 |
| `SpatialSurfaceOwnership.tla` | `WindowContainer` 与 `Stage` 切换时的 `SurfaceRenderTexture` 生命周期 | 同一时刻至多只有一个活动容器持有输出 `Surface`；绝不向已关闭或离场 `Surface` 提交解码帧；`setOutputSurface` 拒绝后必能回退至干净重建 |

## 5. 测试、回归与静态守卫基础设施

测试基础设施的目标架构、与 visionOS 的对齐规则、移植波次与退出条件以 `docs/TEST_INFRASTRUCTURE.md` 为准。本节保留四层入口与外部测试资源的总体约定。

### 5.1 统一入口 `pico-console` 与四层验证体系

建立无常驻守护进程的轻量命令行入口 `pico-console`，按四层执行验证，完全替代 visionOS 的 XCUITest 传输层与进程守护框架。

| 验证层 | 执行机制与运行环境 | 覆盖内容 | 典型耗时 |
| :--- | :--- | :--- | :--- |
| `static` | Python 静态守卫、detekt、ktlint，任意主机可运行 | 6 条 Wave 0 核心守卫加各波次增量结构规则，挂载于 `pre-commit`、`pre-push` 与 Gradle 构建前阶段 | 秒级 |
| `build` | NDK CMake、Spatial Editor 无头打包脚本、Gradle，macOS 宿主运行 | 编译 `arm64-v8a` `.so`、打包 `.bundle` 场景、构建 Debug 与 Release APK | 分钟级 |
| `unit` | `./gradlew testDebugUnitTest`、C 宿主单测、TLC 模型检验，无需模拟器 | 全量纯 Kotlin 领域与协议单测、C 桥接单测、三份 TLA+ 规格检验 | 十秒级 |
| `e2e` | `pico-cli`、`adb` 与 `src/debug/` 应用内诊断探针，驱动 PICO Emulator 或 Space Pro | 16 份 `Regression/promises/` 合同、14 条核心路径、18 条 Windows Sunshine 场景与帧同步校验 | 按单条场景执行 |

### 5.2 Wave 0 六条核心静态守卫与合并门禁

Wave 0 起步阶段立刻启用六条跨平台核心守卫，后续每个波次在引入新架构约束时同步追加对应规则，不搬运 visionOS 私有补丁规则。

1. 产品源码零注释检查，禁止业务 Kotlin 与 C 文件出现注释残留。
2. DesignSystem 裸视觉值检查，禁止产品页面绕过 `DesignTokens.kt` 编写裸颜色、裸圆角与裸间距。
3. Debug 隔离边界检查，校验诊断探针与测试指令入口全部位于 `src/debug/` 且不泄露至 Release 面。
4. 网络安全配置检查，核验 `network_security_config.xml` 放行策略与 `CleartextExposurePolicy` 完整生效。
5. 隐私与私网字面量检查，禁止将私网地址、个人账号或本机设备标识硬编码进源码、脚本与合同。
6. 八语本地化覆盖检查与代码风格检查，确保每个字符串键覆盖全部 8 种语言且无未声明缺项。

合并到主分支沿用 `green`、`yellow`、`override`、`red` 四态裁决机制。已知失败项必须登记在主分支清单且数量只减不增，任何未登记或过期失败自动阻断合并。

### 5.3 复用外部测试基础设施与应用内探针

- **共享测试片源。** 复用外置盘 `EnchronWorkspace/TestMedia` 下的多编码、多音轨、字幕与蓝光测试集，按需通过 `adb push` 或测试服务供给模拟器。
- **共享本地测试服务。** 直接复用宿主机上的 `test-services` 与 `ensure_test_services.py` 拉起的 Emby、Jellyfin、Plex、SMB 与 WebDAV 服务。PICO Emulator 通过虚拟网关地址访问宿主机服务，避免重复维护服务端实例。
- **Windows Sunshine 验收主机。** 直接复用现有 Windows Sunshine 服务端与 `moonlight_acceptance.py` 及 `moonlight_loopback_proxy.py` 编排逻辑，仅将客户端适配器替换为 `pico-cli` 加 `adb` 探针。主机地址、SSH 账号与公钥指纹通过本机环境配置文件注入，不硬编码进仓库文件。
- **轻量 `src/debug/` 诊断探针。** 在 Debug 变体内置本地回环控制与查询端点，经 `adb forward` 与 `am broadcast` 供测试脚本直接执行 `resetState`、`playMedia`、证书固件注入以及读取播放时钟、轨道状态、`SubtitleTrackOutcome` 与容器驻留态 JSON，确保每条用例无需冷启应用即可秒级复位。

## 6. 五波次垂直执行路线图与退出门禁

```mermaid
flowchart LR
    W0["Wave 0 底座与基础设施"] --> W1["Wave 1 播放核心与影厅场景"]
    W1 --> W2["Wave 2 全量来源与三大服务器"]
    W1 --> W3["Wave 3 Moonlight 串流"]
    W2 --> W4["Wave 4 全量回归与真机门禁"]
    W3 --> W4
```

### Wave 0 工程底座、NDK 四合一编译、DesignSystem 与测试骨架

- **核心工作项。** 规整外置盘 `PicoToolchain` 目录并安装 Android NDK 与 CMake，清理一次性白盒原型；初始化 `Enchron-PICO` 多模块 Gradle 工程与包身份配置；打通 `FFmpeg 9.0.1`、`libass` 套件、`libbluray` 套件、`libsmb2`、`moonlight-common-c`、`OpenSSL`、`Opus` 的 `arm64-v8a` 自动化构建脚本；完成三层 `DesignTokens.kt`、`PicoTheme` 与基础空间材质组件；运行 `.xcstrings` 转换脚本生成 8 语 Android XML；搭建 `pico-console` 四层入口、6 条静态守卫、合并门禁与 `src/debug/` 探针骨架；完成 `PlaybackLanes.tla`、`PlaybackPipeline.tla` 与 `SpatialSurfaceOwnership.tla` 三份 TLA+ 建模并通过 TLC 检验。
- **退出门禁。** `pico-console tier static`、`build` 与 `unit` 全绿；空壳 Debug APK 可在 PICO Emulator 6.2.1 自动安装启动，`pico-cli` 与 `adb` 探针双向通讯畅通，加载全部 `.so` 动态库无符号缺失崩溃。

### Wave 1 播放核心、字幕蓝光、四态呈现与 QuietRoom 及 Tidal 场景

- **核心工作项。** 落地 `PlaybackFFmpegBridge`、`SubtitleFrameRenderer` 与 `BluRayDiscBridge` 的 JNI `DirectByteBuffer` 桥接与 C 宿主单测；实现 `:core:playback-core` 的 `MediaCodec` 硬解、`FFmpeg` 软解多声道 PCM、`AudioTrack` 主时钟与 `SpatialAudioTrackExtension`、A/V 同步、seek 代次冲刷、滞后恢复与 `libass` 字幕调度；实现双窗口加沉浸舞台架构与 `window`、`portal`、`docked`、`panorama` 四态平滑切换含 `setOutputSurface` 与回退路径；在 PICO Spatial Editor 中重制 `QuietRoom` 与 `Tidal` 的 `.usda` 场景及 MaterialX 零拷贝反射材质并打包 `.bundle`；实现播放控制栏、多级锚定菜单、三族滑块、观看进度与剧集级音轨字幕偏好。
- **退出门禁。** 本地 `TestMedia` 覆盖的 SDR、多音轨、ASS 与位图字幕、蓝光 ISO 与 180/360 全景片源在模拟器全部正常起播、跳转与换轨；`QuietRoom` 与 `Tidal` 地板反射通过帧同步互相关零滞后校验；通过 `clean-state-playback`、`controls-summon`、`format-editing`、`format-support`、`mode-transitions`、`picture-interpretation`、`playback-queue`、`track-selection` 与 `viewing-state` 等播放类 Promise 模拟器回归。

### Wave 2 全量媒体来源、安全基座与三大媒体服务器

- **核心工作项。** 落地 `:core:media-source` 的 Android Keystore 凭据存储、OkHttp TOFU 证书钉扎与 `ServerCertificateChanged` 播放边界、公网明文确认策略与统一 `MediaByteSource`；落地 `:feature:media-library` 的本地 SAF 与 POSIX `fd` 浏览、`libsmb2` NDK 适配器、WebDAV 适配器、目录导航栈、排序规则、虚拟媒体库与 `FlowGridLayout`、`LevelContent` 定制界面；落地 `:feature:media-server` 的 Emby、Jellyfin 与 Plex 完整浏览、详情、续播、连播与透明通道感知 `ArtworkStore`；验证同一媒体文件经本地、SMB、WebDAV、Emby、Jellyfin 与 Plex 送入播放核心产生完全一致的流元信息与起播落点。
- **退出门禁。** 接入宿主机 `test-services` 跑通 `cache-and-artwork`、`emby-library`、`issue-surface`、`library-management`、`media-import`、`network-resilience` 与 `remote-source-connection` 全部 Promise 模拟器回归，完成六来源一致性断言。

### Wave 3 Moonlight 串流与 Windows Sunshine 端到端验收

Wave 3 仅依赖 Wave 1 的外部视频会话与呈现层，可与 Wave 2 并行推进。

- **核心工作项。** 落地 `moonlight-common-c`、`OpenSSL` 与 `Opus` 的 JNI 封装；在 `:feature:game-streaming` 中实现主机发现、配对、应用列表、设置持久化与 `StreamSessionCoordinator`；打通 `KEY_LOW_LATENCY` 的 `MediaCodec` 推流至 `SurfaceRenderTexture` 与低延迟 `AudioTrack` 音频输出；实现蓝牙与有线游戏手柄及振感、蓝牙键鼠含 `View.requestPointerCapture` 相对鼠标捕获与捕获中召唤控件、裸手指针交互；迁移 `moonlight_acceptance.py` 客户端驱动层至 `pico-cli` 与 `adb` 探针。
- **待排期移植层。** 对齐上游 Moonlight 串流体验的后续分层：`StreamingCapsuleDeck`、`StreamingPlaybackInformation`、`StreamSessionContentView`、`/appasset` 应用封面缓存、5 秒主机可达性轮询与 Wake-on-LAN 唤醒、STUN 外网地址探测、后台挂起恢复以及手柄双马达振感回传。
- **退出门禁。** 对接 Windows Sunshine 验收主机与弱网代理，全量跑通 18 条 Moonlight 无人值守验收场景，确认窗口与 Docked 影厅均支持低延迟画面与零拷贝反射且退出后资源完全释放。

### Wave 4 全量回归收口与 Space Pro 真机硬件门禁

- **核心工作项。** 在 PICO Emulator 上完成全部 16 份 Promise、14 条核心路径与 18 条 Sunshine 场景的联合全量回归，确认合并门禁无红项。拿到 PICO Space Pro 真机后执行专属硬件门禁并标定真实运行时常数。
- **Space Pro 真机硬性门禁清单。**
  1. **解码能力与高码率上限实测。** 实测 4K 60p、4K 10-bit、8K 立体 SBS 以及 HEVC 与 AV1 的 `MediaCodec` 硬解吞吐、发热与内存曲线，确立真机缓冲与帧率上限。
  2. **零拷贝反射真机帧预算标定。** 在 90 Hz 刷新率下测量 `VideoBlurConfig(true, 128, 72, 1)` 开启时的单帧 GPU 耗时，标定 `QuietRoom` 与 `Tidal` 的最佳模糊分辨率与刷新间隔。
  3. **SDR 与 HDR 光学色彩核验。** 实测 BT.709 色彩矩阵、Limited/Full Range 与伽马曲线排查 sRGB 双转换问题；播放真实 HDR10 与 HLG 片源核验主屏与反射纹理在真机 Micro-OLED 上的色调映射与亮度一致性。
  4. **空间音频与交互手感实测。** 核验 `SpatialAudioTrackExtension` 绑定银幕实体后的头动声像定位、多声道下混，以及真机眼手注视悬停、沉浸控件距眼距离与蓝光大文件连续拖拽体验。
  5. **Release 包签名与端到端安装核验。** 验证签名 Release APK 无调试探针残留，Keystore 凭据跨覆盖安装保持有效。

## 7. 后续版本延后清单

- **v1.1 场景专项。** 迁移 `OceanEnvironment` 的海面物理与着色器管线至 PICO Spatial Engine 材质或计算管线，并在真机上达成 90 Hz 帧时间预算。
- **真机输入扩展。** 基于 Space Pro 真机实测 `ControllerTrackingProvider` 按键与摇杆数据，为 Moonlight 补齐双 6DoF 手柄虚拟 Xbox 手柄模式与 `SpatialHandControllerHaptic` 振感映射。

## 8. 风险登记簿与验证落点

| 风险项 | 潜在影响 | 归属波次 | 缓解与验证手段 |
| :--- | :--- | :--- | :--- |
| FFmpeg `extradata` 到 `MediaCodec` `csd-0`/`csd-1` 格式差异 | H.264、HEVC、AV1 或 Dolby Vision 基础层初始化失败或花屏 | Wave 1 | 复用 `PlaybackFFmpegBridge.c` 拆包逻辑并针对 `TestMedia` 全编码矩阵建立 JVM 与模拟器自动化用例 |
| B 帧、VFR、负 PTS 与连续 seek 导致旧帧串屏或死锁 | 跳转错位、卡帧或停止响应 | Wave 1 | 先用 `PlaybackPipeline.tla` 穷尽并发状态空间，再用模拟器逐帧跳转回归锁死行为 |
| `MediaCodec.setOutputSurface` 在跨容器切换时被厂商实现拒绝 | 窗口与沉浸舞台互切时黑屏或崩溃 | Wave 1 与 Wave 4 | `SpatialSurfaceOwnership.tla` 同时建模动态切换与冲刷重建两条路径，真机复测两条分支 |
| Android 空间窗口内 `View.requestPointerCapture` 焦点竞争 | Moonlight 键鼠捕获丢失或无法唤出控制条 | Wave 3 与 Wave 4 | 通过 Sunshine 验收脚本 `scenario_07` 与 `scenario_08` 在模拟器与真机双端实测 |
| Space Pro 8K 立体与 HDR10/HLG 色彩映射未文档化 | 高规格片源超限或 SDR/HDR 偏色 | Wave 4 | 纳入 Space Pro 真机硬性门禁首轮必测，依据实测数据更新 PICO 平台约束文档 |
| `libass` 在 Android 缺少中英日韩字体导致字幕方块 | 亚洲语言 ASS 字幕渲染乱码或回退异常 | Wave 1 | 显式扫描 `/system/fonts` 并随 APK 内置精简兜底字体，配合多语种 ASS 样本验证渲染位图 |
