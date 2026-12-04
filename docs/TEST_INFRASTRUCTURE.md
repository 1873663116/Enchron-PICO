# Enchron-PICO 测试基础设施全量对齐执行文档

## 1. 文档定位与基准

本文是 `Enchron-PICO` 测试基础设施的单一权威执行规范。它定义目标五层双轨架构、与上游 `Enchron`（visionOS）的逐层对齐规则、PICO OS 6 原生移植边界、四重防伪完工门禁，以及 T0 至 T5 六个执行波次的机械退出条件。

- **上游权威基准**：`/Volumes/Cortisol/DevSpace/EnchronWorkspace/Enchron`，锁定提交 `713877baf6604a46611a811365dddd904f4194f9`。
- **下游目标工程**：`/Volumes/Cortisol/DevSpace/EnchronWorkspace/Enchron-PICO`，当前基线提交 `a4da2a0aee7abfe71950ef9c1977495270600783`（含工作区未提交变更）。
- **仓库权威落位**：经用户最终确认后，本规范直接覆写并取代 `Enchron-PICO/docs/TEST_INFRASTRUCTURE.md`，保持 `docs/EXECUTION_PLAN.md` 第 5 节对其的唯一引用。
- **范围边界**：本规范覆盖全部五层测试与验证基础设施、可跨平台静态与合同守卫、坏样本变异自测门禁、以及原生 C/JNI 宿主单测执行框架。对标上游 1,362+ 用例的 Kotlin JVM 与 C/JNI 产品领域单测全量补齐拆为紧随 T5 之后的独立波次，不在 T0 至 T5 交付阻塞项内，但其发现与运行框架在 T3 就位。

---

## 2. 目标架构与三层对齐模型

### 2.1 三层对齐原则与护栏

为避免逐字节拷贝导致的平台不可执行，同时防止自由重写导致的语义漂移，全部测试基础设施代码按三类归属管理，由清单 `config/upstream/parity.json` 与守卫 `scripts/rules/verify_upstream_parity.py` 强制闭合：

| 类别 | 定义 | 覆盖范围 | 护栏机制 |
| :--- | :--- | :--- | :--- |
| 逐字节层 | 与上游锁定提交逐字节一致 | `scripts/regression/core/`（24 文件）、`scripts/regression/tools/` 纯模块（10 文件）、`scripts/regression/` 纯作者评审模块（5 文件）、`scripts/verification/harness/`（14 模块 + `CONTRACT.md`） | `parity.json` 记录逐文件 SHA-256，任一字节变化导致 `tier static` 失败 |
| 声明差异层 | 保留上游结构与状态机语义，仅替换平台常量、路径与泳道 | `regression/` 合同集、`scripts/console/` 命令面与引擎、`config/console/` 翻译单元与策略表、评审与身份适配模块、跨平台守卫、合并治理模块 | 每项差异必须在 `parity.json` 登记理由与影响面，清单外差异或漏项即失败 |
| 平台本地层 | PICO OS 6 原生实现 | `scripts/console/transport.py`、三个 regression 适配器、`app/src/debug/` 探针扩展、`scripts/fixtures/` 与 `adb reverse` 本地故障源、C/JNI 宿主单测运行器、`next`/`evidence pack`/`contract` 命令投影 | 仅允许经登记接口被上层调用，受 `harness_primitives_gate.py` 约束 |

当本机存在上游 `Enchron` 检出目录时，`verify_upstream_parity.py` 额外比对 `parity.json` 中的逐字节 SHA-256 与上游源文件实测哈希，阻断清单与上游基线脱节。

### 2.2 五层双轨目标架构

`Enchron-PICO` 采用与上游同构的双轨执行架构：合同账本工具链负责 64 条承诺的编译、评审回执、三值逻辑与 L0/L1/L2 裁决；Console 翻译单元层通过 `catalog_units.py` 生成可单点复现的 Units 与 Feature Maps，驱动日常 `pico-console run <unit> --case <key>` 与四层门禁。两条执行轨底层共用同一套 `harness`、`transport.py` 与 PICO 原生适配器。

```mermaid
flowchart TB
    subgraph L1["L1 合同与语义权威层 regression/"]
        CAT["16 Promise / 64 承诺 / 10 Fact / 18 Preparation\n35 Operation / 11 Oracle / 107 Rubric\n14 Journey / 70 Scenario"]
        SA["semantic-authority.json\n24 项持久化决策"]
        REV["三类内容寻址评审回执\nDeterministic / AgentOperability / HumanCoverage"]
    end

    subgraph L2["L2 编译内核与工具层 scripts/regression/"]
        CORE["core/ 24 文件 逐字节锁定\nDraft -> Schema -> Reviewed -> RunPlan -> replay"]
        TOOLS["tools/ 12 模块\nsession / op / bundle / ledger / receipt\nL0 字段谓词 + L1 像素启发 + L2 异常包"]
    end

    subgraph L3["L3 控制台与翻译单元层 scripts/console/ + config/console/"]
        TRANS["catalog_units.py 翻译器\n生成 units/ + features/ + cold-start / skipped / verified"]
        CLI["pico-console CLI 退出码 0-7 / --json\nplan / run / inspect / tier / merge / op / next / evidence pack"]
        GOV["merge_gate 四态主干隔离 + merge_authority W0-W3 RunReceipt"]
    end

    subgraph L4["L4 Harness、原生传输与服务夹具层"]
        HAR["verification/harness/ 逐字节锁定\n2 类产品失败 / 10 类仪器故障 / 实测 p95×1.5 预算"]
        TR["transport.py 单一出口 + flock 单设备锁\npico-cli 0.7.0 + DebugProbeServer + adb"]
        ADAPT["operation / oracle / preparation 三个 PICO 适配器"]
        SVC["fixtures/ 媒体蓝光夹具 + 本地故障源 adb reverse\n+ .env 真实 Emby / SMB / Jellyfin / Plex / Sunshine"]
    end

    subgraph L5["L5 守卫、坏样本自测与自动执法层"]
        RULES["verify_upstream_parity + 16 跨平台守卫 + 8 仓内静态守卫"]
        MUT["config/guard_selftests.json\n100% 守卫坏样本变异拒绝自测"]
        ENF["Gradle preBuild 缓存门禁 + 3 Git Hooks + GitHub Workflows\n+ JVM 单测 + C/JNI 宿主单测 + 3 产品 TLA+"]
    end

    CAT --> SA --> REV --> CORE
    CORE --> TOOLS --> GOV
    CAT --> TRANS --> CLI --> GOV
    TOOLS --> HAR
    CLI --> HAR
    HAR --> TR
    ADAPT --> TR
    TR --> SVC
    RULES --> CLI
    MUT --> RULES
    ENF --> CLI
```

### 2.3 核心模块映射表

| 上游 Enchron 路径 | Enchron-PICO 目标路径 | 对齐类别 | 移植与改造说明 |
| :--- | :--- | :--- | :--- |
| `Regression/`（281 合同 + 6 协议） | `regression/` | 声明差异 | 经 `import_catalog.py` 导入，执行泳道重映射、locator 替换与目录小写注入 |
| `Config/regression/` | `config/regression/` | 声明差异 | 含 `scenario-port.json`、`semantic-authority-decisions.tsv`、`known_defects.json` |
| `Scripts/regression/core/*`（24 文件） | `scripts/regression/core/*` | 逐字节 | 已就位，SHA-256 锁定并接入全部调用方，移植 14 个内核自测文件 |
| `Scripts/regression/tools/*`（12 模块） | `scripts/regression/tools/*` | 逐字节(10) / 差异(2) | 纯算法与账本收据模块逐字节移植；`session_tool`/`op_tool` 适配无 Daemon 与 PICO 适配器 |
| `Scripts/regression/*.py`（13 模块） | `scripts/regression/*.py` | 逐字节(5) / 差异(8) | `reviewctl`/`writectl`/`rubric_compiler`/`write_set`/`review_io` 逐字节；`execution_identity`/`completion`/`materialize_catalog` 改写为 APK、NDK、AVD 与 PICO 身份 |
| `Scripts/console/*`（19 模块 + 11 单测） | `scripts/console/*` | 声明差异 / 本地 | 删除 `daemon.py`；重写 `transport.py`；保留全部命令与 `C000` 到 `C019` 拒绝码；新增 `next`、`evidence pack`、`contract init\|audit`；替换旧 227 行 `pico_console.py` 为薄分发入口 |
| `Config/console/*` | `config/console/*` | 声明差异 | 移植 `units/`、`features/`、`cold-start-cases.json`、`skipped-scenarios.json`、`verified-scenarios.json`、`known-failures.md`、`merge-overrides/` |
| `Scripts/verification/harness/*` | `scripts/verification/harness/*` | 逐字节 | 全量逐字节移植失败模型、实测预算、等待原语、证据作用域、恢复策略；定时样本分 `controller_timings.{emulator,device,host}.json` |
| `Scripts/verification/regression_{operation,oracle,preparation}_adapter.py` | 同名 | 平台本地 | 保留 35 条 Operation 规格、参数与证据形状合同，处理器全部改为 PICO 原生驱动 |
| `Scripts/fixtures/*` + 本地故障源 | `scripts/fixtures/*` + `scripts/services/*` | 声明差异 / 本地 | 移植字幕、媒体、蓝光 BDMV/MPLS 生成器与 `range-http-server.py`、故障 WebDAV 服务器，经 `adb reverse` 接入模拟器 |
| `Scripts/rules/*` + `Config/guard_selftests.json` | `scripts/rules/*` + `config/guard_selftests.json` | 声明差异 | 移植 16 条跨平台合同/基建/门禁守卫 + `merge_authority.py` + `merge_evidence_tier.py` + `verify_guard_selftests.py`；新增 `verify_upstream_parity.py`；保留 8 条仓内静态守卫并补齐全部坏样本 |
| `Apps/Enchron/DebugSupport/*` | `app/src/debug/*` | 平台本地 | 扩展 `DebugProbeServer.kt`，补齐转场轨迹、PCM 出口采样、存储/缓存诊断、菜单枚举与选择等动词，严格隔离于 Debug 变体 |
| `Packages/PlaybackCore/Tests/` | `core/native-media/host-tests/` | 平台本地 | 建立独立 CMake/host clang 原生 C 宿主测试运行器并接入 `tier unit` |
| `.githooks/` + `.github/workflows/` + Xcode Run Script | `.githooks/` + `.github/workflows/` + Gradle `preBuild` | 平台本地 | 修复本地钩子大小写缺陷；接入 Gradle `preBuild` 指纹缓存静态门禁；建立宿主与模拟器分离 CI 工作流 |

---

## 3. L1 合同层移植与泳道重映射规范

### 3.1 确定性合同导入器

新增 `scripts/regression/import_catalog.py`，执行四项可重复、幂等的机械变换并输出变换报告：

1. **目录与路径注入**：保持本仓小写 `regression/` 根目录，由调用方注入 Catalog 根路径，不改写逐字节内核。
2. **实现定位替换**：将全部 Operation 与 Oracle 的 `implementation.locator` 指向本仓适配器路径，并在 T2 完成后重新计算实现摘要。
3. **泳道按 PICO 真实能力重映射**：不再机械保留上游的 52 个 `device` 标签（上游因 visionOS 模拟器打开播放挂起才将播放与网络场景划归真机）。具体规则如下：
   - 原 `simulator`（8 个场景）统一改写为 `emulator`。
   - 原 `device`（52 个场景）中所有播放、呈现、投影、字幕/音轨、网络恢复、媒体库与远端服务器场景改写为 `either`（在 PICO Emulator 6.2.1 全量执行，PICO Space Pro 真机到位后同套合同直接复用）。
   - 仅物理硬件面板独占项（真实面板 HDR/Dolby Vision 硬件显示输出验证与真机 90Hz 性能追踪）保留为 `device` 泳道；在无真机环境下编译可校验，执行时返回能力缺失退出码 4，禁止跳过判绿。
   - 原 `either`（9 个）与 `both`（1 个）保留，其中 `both` 的两个分支为 `emulator` 与 `device`。
4. **场景归属闭环表**：生成 `config/regression/scenario-port.json`，为全部 70 个 Scenario 逐一登记归属（`ported`、`adapted`、`excluded`）、重映射后的泳道、操作替换及理由。未覆盖全部 70 个场景时编译门直接拒绝。

### 3.2 平台硬缺口 5 场景精确处置

实测上游 70 个场景中仅有 5 个触及 `pico-cli 0.7.0` 缺失能力，按以下规则逐项处理：

| 场景 ID | 覆盖承诺 | 上游缺失操作 | PICO 原生处置规则 |
| :--- | :--- | :--- | :--- |
| `scenario:dynamic-range-interpretation:docked-hlg-audio-integrity` | `promise:track-selection:c02` | `evidence.capture-audio@2` | 由 `app/src/debug/` 在 `AudioTrackClockOutput` 出口挂载只读 PCM 采样探针，采集真实渲染音频能量、活跃帧、声道与主频特征，产出闭合 `audio.measurement` 证据 |
| `scenario:local-media-lifecycle:audio-track-switch-same-session` | `promise:track-selection:c01` | `evidence.capture-audio@2` | 同上，通过真实渲染 PCM 出口探针验证音轨切换前后的音频特征跃迁与连续性 |
| `scenario:library-management:files-picker-import-route` | `promise:media-import:c01` | `input.device-hub-prepare@1`、`input.device-hub-pinch@2` | 优先实测 `pico-cli interact` 与 Android SAF / `adb shell input` 驱动；若实测确认系统文件选择器在无障碍与输入通道完全不可达，则登记至 `config/console/skipped-scenarios.json` 并在对应 Promise 标记 `automation.scope: excluded` 且附实测证据 |
| `scenario:presentation-tour:spatial-controls-summon` | `promise:controls-summon:c02` | `input.device-hub-prepare@1`、`input.device-hub-pinch@2` | 优先实测 `pico-cli interact act`（作用于带 `testTag` 的空间可点击节点）与 `adb shell input tap`；确经实测不可达时按同上规则显式排除并留证 |
| `scenario:window-spatial-input:window-surface-controls-toggle-and-autohide` | `promise:controls-summon:c01` | `input.device-hub-pinch@2` | 同上，优先实测真实系统输入驱动，确不可达时显式排除并留证 |

16 份 Promise 的承诺正文保持逐字节不变。任何最终落入 `excluded` 的项仅允许修改对应条目的 `automation.scope` 与 `reason`，禁止隐瞒排除项。

### 3.3 语义权威重制与三类评审闭环

- 重制 `config/regression/semantic-authority-decisions.tsv` 与 `regression/semantic-authority.json`，保留 `HC-000` 至 `HC-023` 全部 24 条编号与政策语义，将证据路径替换为 `Enchron-PICO` 等价路径，`runtimeHumanActorAllowed` 保持 `false`。
- 泳道与实现摘要变更后，按顺序全量重跑并闭合三类评审回执：`DeterministicCatalogReceipt`（机械检查） -> `AgentOperabilityReceipt`（逐包单包上限 12 单元 / 32,000 input tokens，总上限 4,096 单元 / 2,000,000 input tokens） -> `HumanCoverageReceipt`（由 `reviewctl derive-human` 从语义权威机械派生）。

---

## 4. L2 至 L3 内核、工具层、控制台与合并治理规范

### 4.1 内核与上游 13 项已知缺口处置

`scripts/regression/core/` 的 24 个文件保持与上游逐字节一致，不改写内核源码。针对上游 `Regression/README.md` 登记的 13 项工具层未闭合缺口，执行分层处置：

- **在外围门禁与守卫层强制闭合的 3 项防伪关键缺口**：
  1. **过期校验**：在 `merge_gate.py` 与 `known_defects` 加载前置守卫中强制校验 ISO 日期字段 `expiresOn`，已过期声明一律视为无效并转红。
  2. **已知缺陷只减不增守卫**：新增 `scripts/rules/check_known_defects_ratchet.py`，限制 `config/regression/known_defects.json` 与 `config/console/known-failures.md` 的声明条目只减不增，阻断以扩大豁免掩盖回归。
  3. **`merge check` 强制覆盖 `e2e`**：`pico-console merge check` 必须校验包含 `e2e` 摘要的证据结果，消除旧 `pico_console.py` 仅跑宿主三层而放行设备回归的漏洞。
- **保持与上游同构、登记在案的其余 10 项缺口**：裁决签名未落账、`failed(known)` 阻塞子树传播、`failed` 与 `failed(known)` 收据层等价、`field_value` 无锚点首命中、`negativeControls` 不进编译器、人类轮询回路（PICO 无人类运行时泳道）、仪器故障完整字典入账、异常包前帧跨操作、人类收据三字段校验、`plan.json` 只写不读。另通过一次注入 Catalog 根直接消除上游第 10 项（Catalog 根与摘要路径分歧）。

### 4.2 控制台命令面、翻译单元与退出码

以 `scripts/console/` 全量替代旧 `scripts/pico_console.py`（保留 `scripts/pico_console.py` 作为转发至 `scripts/console/cli.py` 的薄入口，兼容既有文档与钩子调用）。

- **命令面**：`plan compile|show|check`、`run <unit> [--case <key>]`、`inspect <unit>`、`list`、`doctor`、`tier static|build|unit|e2e`、`merge check`、`op <verb>`、`replay <session>`、`unit scaffold <session>`、`probe <verb>`，以及面向 Agent 循环的只读状态投影命令 `next`、`evidence pack`、`contract init|audit`。
- **结构约束**：`run` 与 `plan compile` 每次仅接受单个 unit（传多个返回退出码 2）；缺失 `terminal` 在加载期即拒绝（`C001`，不可覆盖）；完整保留 `C000` 至 `C019` 拒绝码；所有命令支持 `--json` 输出稳定机器结构。
- **退出码词表**：`0` 成功、`1` 终态失败、`2` 用法错误、`3` 计划拒绝、`4` 能力缺失、`5` 护栏中止、`6` 引擎错误、`7` 已知失败。
- **翻译单元层**：移植 `scripts/console/catalog_units.py`，将 `regression/journeys/` 翻译为 `config/console/units/` 与 `config/console/features/`，维护 `cold-start-cases.json`（显式声明哪些用例需要冷启动，其余用产品命令 `resetState` 隔离）、`skipped-scenarios.json` 与 `verified-scenarios.json`。

### 4.3 合并门禁与 `RunReceipt` 治理

- **`merge_gate.py`**：四态判定（`green`、`yellow`、`override`、`red`），严格仅从主干 `HEAD` 读取 `known-failures.md` 与 `merge-overrides/*.json`（分支自加豁免无效），校验 `expiresOn` 未过期与 `yellow` 只减不增，写入 `TestEvidence/console/merges/<stamp>/summary.json`。
- **`merge_evidence_tier.py` 与 `merge_authority.py`**：按最长前缀映射将 `Enchron-PICO` 路径划分为 W0 至 W3 四级证据阶梯，绑定 8 种闭合 `ChangeKind`（`behavior-preserving-refactor`、`bug-fix` 为 `AutoMergeEligible`，其余 6 种为 `HumanReviewRequired`），生成并复验规范化 JSON 回执 `enchron.merge-run-receipt/v1`：

| 证据 Tier | Enchron-PICO 路径前缀 | 最低必需证据 |
| :--- | :--- | :--- |
| W0 | `docs/`、`.agents/` | `tier static` 通过的 `summary.json` |
| W1 | `regression/`、`scripts/`、`config/`、`formal/`、各模块 `src/test/`、`core/native-media/host-tests/` | W0 + 对应单测与守卫自测通过 |
| W2 | `core/design-system/`、`core/media-source/`、`feature/media-library/`、`feature/media-server/`、`feature/game-streaming/`、`app/src/main/`（非播放呈现） | W1 + PICO Emulator 端到端产物 |
| W3 | `core/native-media/`、`core/playback-core/`、`core/environment-contract/`、`feature/playback/`、`scene/`、未映射路径 | W2 + 播放与空间呈现端到端证据包（含 `--spatial` 帧序列、探针快照与转场轨迹） |

---

## 5. L4 Harness、原生传输、App 探针与服务夹具规范

### 5.1 Harness 与无 Daemon 单设备串行锁

- `scripts/verification/harness/` 逐字节移植自上游：所有动作结果收束为正向证据成功、强类型 `ProductFailure`（`assertion-mismatch`、`app-crashed`，记录后继续）或异常 `InstrumentFault`（10 类仪器故障，立刻中止段落并进入 `RecoveryPolicy`）。
- 超时预算禁止手写字面量：由 `BudgetProvider` 从 `controller_timings.{emulator,device,host}.json` 的 40 条 FIFO 样本导出 `p95 × 1.5` 并夹在 `[5s, 600s]`；样本不足 5 条时取 `provisional_budgets.json`，未声明 verb 抛出 `budget-undeclared`。
- PICO 侧只有单模拟器或单真机执行面，无并行设备操作：不移植 `daemon.py`，不新增控制台 TLA+ 模型；在 `transport.py` 中对每个目标设备序列号加跨进程文件锁（`flock`），检测到并发占用立刻失败退出，避免交错输入与端口冲突。

### 5.2 原生传输层 `scripts/console/transport.py`

`transport.py` 是全仓唯一允许调用 `pico-cli`、`adb` 与 `DebugProbeServer` 的出口，暴露与上游 `ControllerClient.invoke(verb, arguments)` 一致的 JSON 协议与退出码契约（0 成功、1 未捕获异常、2 `success: false`）。由 `scripts/rules/harness_primitives_gate.py` 强制禁止其他脚本直接调用 `subprocess`、`timeout=`、`time.sleep`、`time.monotonic`、`adb` 或 `pico-cli`。

关键平台纠偏约束：

1. **录屏参数修正**：统一使用 `pico-cli capture record -t <seconds> -o <out>`（修正旧脚本错误的 `--duration` 参数及静默回退 `adb shell screenrecord`）。
2. **空间截图强制参数**：所有涉及空间播放面、QuietRoom 与 Tidal 场景的截图必须带 `--spatial --size 1920x1080`；缺参直接判为 `InstrumentFault`。
3. **就绪判定非固定睡眠**：`app launch` 后轮询探针 `ping` 成功且 `pico-cli interact query` 返回非空节点集，全程由 `harness/waits.py` 统一记样本与控预算。
4. **文本输入前置实测**：T2 首个传输层实测覆盖 `pico-cli interact perform --action-id 2097152 --arguments`，验证 Compose 文本框输入可用性。
5. **环境身份冻结**：冻结源码 Git 修订与树摘要、Debug/Release APK SHA-256 与签名摘要、工具链版本（Gradle/AGP/JDK 21/NDK 27.3/PICO SDK 6.2.8/Spatial Editor 6.2.7/`pico-cli 0.7.0`/`adb 37.0.3`）、泳道镜像与 AVD 或 `ro.build.fingerprint`、以及 Agent Oracle 身份。

### 5.3 App 侧最小配合边界与 Release 隔离

在严格遵守 Release 隔离红线的前提下，授权两项最小产品侧配合：

1. **UI 无障碍可寻址（`src/main/` 标准无障碍属性）**：在 `app/src/main/` 界面根容器启用 Jetpack Compose 官方标准属性 `Modifier.semantics { testTagsAsResourceId = true }`，使现有 47 处及补充的 `testTag` 全部进入 Android 系统无障碍树，供 `pico-cli interact act --semantic-id` 直接驱动真实 UI；同步通过 `pico-cli accessibility contract init` 生成并维护 `.pico/accessibility/contract.json`，纳入 `project-audit` 与 `runtime-audit`。
2. **核心模块只读观察口 + `app/src/debug/` 探针补齐**：
   - 在 `:core:playback-core`（`AudioTrackClockOutput`、`PlaybackSessionController`）与 `:feature:playback`（`PlaybackRuntime`、查看存储与菜单状态）中，仅暴露默认值为 `null`、零调试依赖的只读观察回调接口，不引入任何测试指令或调试类引用。
   - 在 `app/src/debug/DebugProbeServer.kt` 中挂接观察者，补齐对标上游 `TestCommandChannel` 所需的核心诊断动词：`armTransitionTrace`、`disarmTransitionTrace`、`fetchTransitionTraceSnapshot`、`audioOutputProbe`（真实 `AudioTrack` 出口 PCM RMS/峰值/声道/主频采样）、`viewingStorageProbe`、`artworkProbe`、`listMenuItems`、`selectMenuItem`、`setSourceReadDelay`、`importStagedFiles`、`importStagedFolder`、`clearMediaLibrary`、`listLibrary`、`embySignIn`、`trustCertificate`。
   - 继续由 4 道防线锁死 Release 隔离：`verify_debug_boundary.py`、Release `AndroidManifest` 校验、Release APK DEX 零调试符号扫描（扩展扫描全部新增探针类名与观察者实现类名）、以及 `verify_no_private_literals.py`。

### 5.4 测试服务与媒体夹具供给

- **确定性本地夹具与故障源**：移植 `scripts/fixtures/`（字幕 `.ass`/`.srt`、媒体合成脚本、蓝光 BDMV/MPLS 夹具作者工具、`range-http-server.py`）与本地可故障注入 WebDAV/TLS 证书轮换/读延迟超时配方服务器；通过 `adb reverse tcp:<port> tcp:<port>` 将宿主机服务统一映射进 PICO Emulator 回环，禁止硬编码宿主机私网 IP。
- **真实外部媒体服务**：建立 `config/test_service_identities.json` 注册表（登记变量名，绝不存值），与 `scripts/rules/verify_test_service_identities.py` 联动校验；真实 Emby、SMB、Jellyfin、Plex、Sunshine 凭据与端点由本机未入库 `.env` 注入。任一必需变量缺失或服务不可达时，必须返回明确 `InstrumentFault` 或退出码 4，严禁跳过断言判绿。

---

## 6. L5 守卫体系、坏样本自测、单测框架与自动执法点

### 6.1 守卫清单与坏样本变异门禁

- **新增对齐守卫**：`scripts/rules/verify_upstream_parity.py`（检查 `parity.json` 闭合与逐字节 SHA-256）。
- **移植上游跨平台守卫（16 条）**：
  - 内核与防伪：`verify_regression_core_layering.py`、`check_known_defects_ratchet.py`
  - 合同闭合：`verify_regression_fact_provenance.py`、`verify_regression_oracle_producers.py`、`verify_regression_related_results_arity.py`、`verify_regression_element_targeting.py`、`check_rubric_predicate_coverage.py`、`check_preparation_no_judgement.py`、`check_precondition_contract_alignment.py`、`verify_operation_evidence_payloads.py`
  - 基建完整性：`harness_primitives_gate.py`、`verify_scripts_inventory.py`、`verify_guard_selftests.py`、`check_orphan_verbs.py`、`check_one_verb_one_action.py`、`verify_test_service_identities.py`
  - 合并治理：`merge_evidence_tier.py`、`merge_authority.py`
- **保留并强化本仓 8 条静态守卫**：保留 `verify_zero_product_comments.py`、`verify_design_tokens.py`、`verify_gaze_hover_only.py`、`verify_glass_usage.py`、`verify_debug_boundary.py`、`verify_network_security_config.py`、`verify_no_private_literals.py`、`verify_localization_coverage.py`，补齐原本缺失的 5 条负例。
- **100% 坏样本变异门禁**：建立 `config/guard_selftests.json` 与 `scripts/rules/verify_guard_selftests.py`，在工作树隔离副本上对**每一条**静态与合同守卫注入坏样本，验证它确实拒绝且报错理由匹配。新增守卫未登记坏样本直接让 `tier static` 失败。

### 6.2 原生 C/JNI 宿主单测框架

在 `core/native-media/host-tests/` 建立基于 CMake 与宿主编译器的 C/C++ 原生测试入口（覆盖 Annex-B 切分、FFmpeg 桥接边界、demux/轨道解析与蓝光清单解析），并接入 `pico-console tier unit`，与 Python 守卫自测、内核 14 项自测、Gradle JVM 单测以及 3 个产品 TLA+ 模型（`PlaybackLanes.tla`、`PlaybackPipeline.tla`、`SpatialSurfaceOwnership.tla`）统一在 `tier unit` 执行。

### 6.3 三处自动执法点

1. **Gradle `preBuild` 构建期门禁**：在根/应用 Gradle 构建流程接入带文件指纹缓存的 `pico-console tier static --code-only --gate`（跳过未变化文件树，秒级响应），防止注释违规或裸视觉字面量进入编译产物。
2. **本地 Git Hooks（`.githooks/`）**：修复 `pre-commit` 的路径大小写缺陷（`Scripts/` 改 `scripts/`），补全 `pre-commit`（`plan check` + 变更范围 `tier static`）、`pre-push`（`plan check` + `tier static` + `tier unit`）与 `pre-merge-commit`（仅 `main` 分支触发 `pico-console merge check`）。
3. **持续集成（`.github/workflows/`）**：拆分宿主侧工作流（`plan check`、`tier static`、`tier build`、`tier unit`）与自托管 PICO 模拟器工作流（`tier e2e`），互不阻塞且门禁统一。

---

## 7. 四重不可伪造完工门禁与审计交付物

本工程不以“脚本写完”或“全绿通过”作为完工判据。宣告测试基础设施完工并移交用户审计前，必须同时通过以下四道机器证伪门禁：

| 门禁 | 检验目标 | 机械通过条件 |
| :--- | :--- | :--- |
| M1 对齐闭包 | 防止静默删减、私改内核或与上游漂移 | `verify_upstream_parity.py` 返回 0；逐字节层 SHA-256 100% 命中；声明差异层与平台本地层闭合 |
| M2 坏样本与负例杀伤 | 防止写出永不失败的空守卫与空断言 | `verify_guard_selftests.py` 100% 覆盖并全绿；核心 E2E 适配器与 L0 Oracle 经故障注入负例测试，证明破坏响应/输入时准确报出 `ProductFailure` 或对应 `InstrumentFault` |
| M3 跨子系统真 Bug 金丝雀 | 证明测试基建能抓出真实产品后端缺陷而非自嗨 | 不修改任何产品后端代码，跑通模拟器全量可执行基线，以准确 `ProductFailure`（非 `InstrumentFault`、非伪绿）稳定复现**至少 3 个跨子系统真实后端 Bug**：(1) 已观测到的 VR180/360 自动投影识别失效；(2) 远端源或媒体服务器子系统至少 1 项；(3) 轨道选择或播放控制子系统至少 1 项。每项产出独立红灯证据包（账本事件、L0 谓词失败读数、探针快照、截图）与单条 `pico-console run <unit> --case <key>` 复现命令 |
| M4 机器签名审计交付 | 使人类无需逐行审阅数万行脚本即可裁决放行 | `merge_authority.py verify` 通过 `RunReceipt`（`enchron.merge-run-receipt/v1`）；自动生成一页式只读审计摘要，汇总 64 条承诺与 70 场景落位矩阵、差异与显式排除清单、L0 谓词覆盖率、坏样本拒绝率及金丝雀红灯证据索引 |

用户审阅一页式审计摘要与 M3 金丝雀红灯证据包并放行后，才解锁下一阶段的产品后端 Bug 修复与产品领域单测补齐波次。

---

## 8. 执行波次与机械退出门禁（T0 至 T5）

严格按依赖顺序推进六个波次。上一波次的退出脚本未返回 0 且未产生可复验产物前，禁止进入下一波次。

```mermaid
flowchart LR
    T0["T0 冻结、护栏与内核自测"] --> T1["T1 合同导入、泳道重映射与编译"]
    T1 --> T2["T2 Harness、传输、探针与服务夹具"]
    T2 --> T3["T3 双轨引擎、治理与单测/执法接入"]
    T3 --> T4["T4 坏样本、负例注入与评审闭合"]
    T4 --> T5["T5 全量基线、金丝雀红灯与审计签收"]
```

| 波次 | 核心交付物 | 零豁免机械退出条件 |
| :--- | :--- | :--- |
| **T0** 冻结与护栏 | 覆写 `docs/TEST_INFRASTRUCTURE.md`；建立 `config/upstream/parity.json` 与 `verify_upstream_parity.py`；移植内核 14 项自测与 `verify_regression_core_layering.py`；修复 `.githooks/pre-commit` 大小写；建立证据保留策略（保留最近 10 次运行与全部封存回执）并清理历史 609 MB 冗余缓存 | `verify_upstream_parity.py` 退出 0；内核自测 14/14 通过；`tier static` 全绿；工作区无未跟踪生成垃圾 |
| **T1** 合同与编译 | 实现 `import_catalog.py` 导入 7 类合同；完成 70 场景泳道重映射与 `config/regression/scenario-port.json`；重制 24 条语义权威 TSV 与 `semantic-authority.json`；移植物化、编译器与评审基础模块；跑通 `DeterministicCatalogReceipt` | `plan check` 全量编译通过；64 条承诺引用闭合；70 场景 100% 归属无漏项；确定性回执被内核接收 |
| **T2** 传输、探针与夹具 | 逐字节移植 `verification/harness/`；实现单设备 `flock` + `pico-cli 0.7.0` 原生 `transport.py`（修 `-t` 录屏、强校验 `--spatial`、实测 `2097152` 文本输入）；在 `src/main/` 根容器开启 `testTagsAsResourceId = true` 并为音频/转场/存储加默认 `null` 只读观察口；扩展 `DebugProbeServer.kt` 动词；重写 3 个 regression 适配器；移植 `fixtures/` 与 `adb reverse` 本地故障 WebDAV/RangeHTTP；建立 `test_service_identities.json` | 单场景经完整适配器链路端到端通过并落账留图；注入仪器故障产出精确分类；Release APK DEX 审计 0 调试符号；每个实测超时预算样本数 >= 5；`harness_primitives_gate.py` 退出 0 |
| **T3** 双轨控制台、治理与执法 | 移植 `scripts/regression/tools/` 与 `scripts/console/`（含 `catalog_units.py` 翻译生成 `config/console/units` & `features`、`cold-start-cases`、`skipped`/`verified`）；实现全部命令与退出码 0 到 7；移植 `merge_gate.py`、`merge_authority.py`、`merge_evidence_tier.py` 并补齐 `expiresOn`/`known_defects` 只减不增/`merge check` 含 `e2e`；搭建 C/JNI 宿主单测框架接入 `tier unit`；接入 Gradle `preBuild` 缓存门禁、完整 3 个 `.githooks/` 与 `.github/workflows/` | `pico-console doctor` 全绿；`plan check --all` 与单旅程 `run --case` 跑通；四态合并门禁（含过期拦截与主干隔离）自测全过；`merge_authority.py verify` 通过；`tier unit` 覆盖 Python+JVM+C/JNI+3 TLA+ 全绿 |
| **T4** 坏样本、负例与评审闭合 | 移植全部 16 条上游跨平台守卫与本仓 8 条守卫的完整坏样本至 `config/guard_selftests.json`；跑通 `verify_guard_selftests.py`；生成 `.pico/accessibility/contract.json` 并通过 `project-audit`/`runtime-audit`；对核心 E2E 适配器与 L0 Oracle 执行故障注入负例校验；跑通 `AgentOperabilityReceipt` 与 `HumanCoverageReceipt` 派生 | 100% 守卫坏样本变异拒绝通过；E2E 负例注入全部产出预期红灯；三类评审回执全部闭合接收；`check_rubric_predicate_coverage.py` 达标 |
| **T5** 全量基线与金丝雀交付 | 在 PICO Emulator 6.2.1 执行全量可执行基线与对照组验证（`scripts/verification/run_emulator_baseline.py`）；收集并验证跨子系统金丝雀红灯证据包（4 项，覆盖 VR180/360 投影失效 + WebDAV HTTP 404 错误面 + 嵌入式 ASS 字幕渲染）；签发基线 `RunReceipt` 与一页式人类审计摘要 | M1、M2、M3、M4 四重门禁同时通过；全仓所有 E2E 流量经由 `pico-console` 与 `transport.py` 收口；一页式审计摘要与金丝雀红灯包交付用户验收 |
