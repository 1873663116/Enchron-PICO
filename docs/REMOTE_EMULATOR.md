# 远程 Windows PICO 模拟器运行规程

`Enchron-PICO` 采用**开发与测试编排留在 Mac、PICO Emulator 6.3.x 运行在局域网 Windows 节点**的分离拓扑：Mac 本地 `adb server` 直连 Windows 模拟器的 `adbd` 端口，使仓库内全部验证脚本（`pico_console.py`、`transport.py`、`pico-cli`、`DebugProbeServer` 正向转发与 `FaultableWebDAVServer` 反向隧道）保持原样生效。

## 拓扑与职责边界

```mermaid
flowchart LR
    subgraph Mac["Mac 开发与测试主控"]
        REPO["Enchron + Enchron-PICO 双仓\nGradle / pico_console.py / pico-cli"]
        ADB["本地 adb server\nforward :18765 · reverse WebDAV"]
        CTRL["pico-remote-emu\n外置生命周期 CLI"]
        REPO --> ADB
    end

    subgraph Win["Windows 远程渲染节点"]
        PROXY["netsh portproxy\nLAN :5555 -> 127.0.0.1:5555"]
        EMU["PICO Emulator 6.3 (WHPX x86_64)\nInteractive Session 1 · Houdini arm64-v8a"]
        PROXY --> EMU
    end

    ADB -- "局域网裸 TCP :5555（数据面）" --> PROXY
    CTRL -- "SSH + 计划任务（控制面）" --> Win
```

- **数据面直连 `:5555`**：Mac 本地 `adb server` 拥有设备连接，确保 `adb forward tcp:18765` 与 `adb reverse` 随机端口绑定在 Mac 环回口。
- **控制面隔离仓外**：主机地址、SSH 账号、主机公钥指纹、WoL 网卡与子网配置及 Vulkan GPU 配置集中存放于仓外 `$ENCHRON_REMOTE_EMULATOR_CONFIG`（由 `source /Volumes/Cortisol/DevSpace/PicoToolchain/env.sh` 注入），仓库内保留零私网与设备标识字面量。
- **视觉观察面**：Windows 端通过交互式桌面会话（Session 1）渲染模拟器窗口，人工查看与手动操作通过局域网桌面串流（如 Moonlight / Sunshine）接入。

## 程序化路由与回退策略

所有模拟器启动与 E2E 执行入口均统一收口至外置策略引擎 `pico-remote-emu`（默认 `PICO_EMULATOR_TARGET=auto`），执行确定性状态机：**已有在线设备直接复用 → 校验是否位于目标局域网子网（非目标子网时毫秒级 Fast-Fail 直接回退）→ 1 秒 TCP `:22` 快速探活 → 不可达时发送 UDP 9/7 WoL 魔术包并每 2 秒补发、轮询等待最多 15 秒唤醒 → 可达后拉起或自愈恢复 Windows 独显模拟器 → 仅在超时无响应时自动回退启动 Mac 本机 PICO Emulator 6.3**。

- **只读与停止不唤醒**：`status`、`stop`、`disconnect`、`logs`、`keepalive` 以及本地 `tier static` / `tier build` / `tier unit` 均不发送 WoL 魔术包。
- **动作期防休眠、闲置照常休眠**：Windows 端模拟器进程不持有常驻防休眠锁，长期闲置时允许系统按电源策略正常进入 S3 休眠；仅在 Mac 侧测试与控制指令活跃执行期间，`transport.py` 以 5 分钟节流异步触发 `pico-remote-emu keepalive` 发送单次 `SetThreadExecutionState(ES_SYSTEM_REQUIRED)` 脉冲重置空闲倒计时，动作结束后自动归还休眠倒计时。S3 唤醒后若检测到旧模拟器连接僵死，`start`/`ensure` 会自动清理并重新拉起。

| 触发入口 | 程序化拦截与路由机制 |
| :--- | :--- |
| `python3 scripts/pico_console.py tier e2e` / `run ... --tier e2e` / `op` / `probe` | `scripts/console/cli.py` 检测无在线模拟器时自动调用 `transport.ensure_emulator_online()` → `pico-remote-emu ensure`（合成 `--machine` 与 `static`/`build`/`unit`/`doctor` 不触发冷启） |
| `pico-cli emulator start\|stop\|status\|log` | `PicoToolchain/tools/bin/pico-cli` 透明垫片位于 `PATH` 首位，拦截 `emulator` 生命周期子命令并转发至 `pico-remote-emu`；其余 `pico-cli` 命令原样透传 |
| `scripts/emulator/launch_pico_emulator.sh` | 默认转发至 `pico-remote-emu start`；仅传 `--local` 或 `PICO_EMULATOR_TARGET=local` 时直接执行本机 Mac 模拟器 |
| `pico-remote-emu start\|ensure\|wake\|keepalive\|stop\|status` | 统一策略引擎；支持 `--target auto\|remote\|local` 或环境变量 `PICO_EMULATOR_TARGET` 显式覆写 |

## 标准操作步骤

1. 加载外置工具链环境（将 `pico-cli` 垫片、`pico-remote-emu`、`adb` 与 `NO_PROXY=127.0.0.1,localhost` 注入当前 Shell）：
   ```bash
   source /Volumes/Cortisol/DevSpace/PicoToolchain/env.sh
   ```
2. 直接执行仓库标准 E2E 命令（无在线模拟器时自动按 Windows 优先策略拉起并等待就绪）：
   ```bash
   python3 scripts/pico_console.py run <unit> --case <key> --tier e2e
   python3 scripts/pico_console.py tier e2e
   ```
   若需提前单独拉起或确认后端归属（`activeBackend` 为 `windows-remote` 或 `mac-local`）：
   ```bash
   pico-remote-emu start --json
   ```
   若本机同时连接了物理 PICO 设备，显式绑定远端序列号：
   ```bash
   ENCHRON_ADB_SERIAL="$(pico-remote-emu serial)" python3 scripts/pico_console.py tier e2e
   ```
3. 结束会话或回收资源：
   ```bash
   pico-remote-emu stop --json
   ```

## `pico-remote-emu` 命令参考

| 命令 | 作用 |
| :--- | :--- |
| `pico-remote-emu status [--json]` | 检查 Windows SSH 连通性、QEMU 进程、`127.0.0.1:5555` 监听、`portproxy` 规则、远端空闲内存与 Mac 本地 `adb` 状态 |
| `pico-remote-emu start [--no-wait] [--timeout N] [--json]` | 按子网预检、快速探活与 WoL 按需唤醒策略连接 Windows，确保 `portproxy` 存在并在交互式会话拉起（或从 S3 僵死态自愈重拉）模拟器，随后连接 Mac `adb` 并等待 `sys.boot_completed=1` |
| `pico-remote-emu wake [--no-wait] [--timeout N] [--json]` | 按需发送 UDP 9/7 WoL 魔术包唤醒 Windows 节点并轮询 `:22` 至可达（`--no-wait` 仅发包用于异步预热） |
| `pico-remote-emu keepalive [--json]` | 仅在 Windows 已在线时发送单次 `ES_SYSTEM_REQUIRED` 脉冲重置空闲休眠倒计时（不触发 WoL、不持有常驻锁） |
| `pico-remote-emu connect [--json]` | 幂等执行 Mac 侧 `adb connect <host>:5555` |
| `pico-remote-emu disconnect [--json]` | 断开 Mac 侧远程 ADB 连接（不关闭 Windows 模拟器） |
| `pico-remote-emu stop [--json]` | 通过 `adb emu kill` 与远端进程清理停止 Windows 模拟器并断开本地连接 |
| `pico-remote-emu logs [--tail N]` | 拉取 Windows 端最新模拟器启动与运行日志 |
| `pico-remote-emu serial` | 输出 `<host>:<adbPort>` 供环境变量注入 |

## 运行约束与排障指引

- **Windows 路径与会话要求**：Windows 端安装目录与 AVD 统一位于纯 ASCII 路径 `C:\PicoRemote\`（规避非 ASCII 路径导致 AVD `.ini` 解析失败）；启动依赖目标用户在 Windows 控制台处于已登录交互会话（`query session` 显示 `console` 为活动态），以获得完整 WDDM/Vulkan 上下文。
- **主机代理与环回访问**：`PicoToolchain/env.sh` 自动导出 `NO_PROXY=127.0.0.1,localhost`，防止宿主机 HTTP 代理拦截 `DebugProbeServer`（`127.0.0.1:18765`）请求。
- **GPU 后端与驱动约束**：`$ENCHRON_REMOTE_EMULATOR_CONFIG` 中的 `vulkanGpu` 固定指向独立 GPU（透传至 `ANDROID_EMU_VK_SELECT_GPU`），启动脚本同步注入 `VK_LOADER_LAYERS_DISABLE=~implicit~` 以隔离宿主机第三方 Vulkan 隐式层（OBS、Steam Overlay/Fossilize）。Windows 节点 NVIDIA 驱动固定使用 **R615 分支（实测 617.42 WHQL，Vulkan 1.4.351）**；R620 分支（`621.01` / `621.47`）的 `nvgpucomp64.dll` 在 `spatialEngine` 并发调用 `vkCreateComputePipelines` 时会触发 `FAST_FAIL_INVALID_ARG`（`0xC0000409`）崩退，升级驱动前须先以 `pico-remote-emu start` 复验启动后 60 秒稳定性。
- **架构与解码边界**：Windows 模拟器为 `x86_64` 客机，通过 `libhoudini.so` 转译执行 `arm64-v8a` 原生库；视频硬解声明受 `vendor.img` `dm-verity` 锁定为最高 `4096x4096` / `2,073,600 blocks/s`，超 4K 高分视频实测需在 PICO Space Pro 真机完成。
- **ADB 授权免弹窗**：Windows 节点 `C:\PicoRemote\dot-pico\adbkey.pub` 与用户目录 `.android\adbkey.pub` 需与 Mac 侧 `~/.android/adbkey.pub` 保持一致；若更换开发机后出现 `unauthorized`，同步新的公钥并重启模拟器即可。
