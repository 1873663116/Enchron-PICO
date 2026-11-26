# Enchron-PICO 仓库指引

本仓库是 Enchron 在 PICO OS 6 平台的独立工程实现，面向 PICO Space Pro 与 PICO Emulator 6.2.x。

## 文档导航

- 迁移执行方案与波次门禁 `docs/EXECUTION_PLAN.md`
- Gradle 模块边界与依赖方向 `ARCHITECTURE.md`
- 用户可见行为承诺 `regression/promises/`
- TLA+ 形式化模型 `formal/`

## 工具链与环境

全部工具链与缓存位于外置盘 `PicoToolchain`。执行构建、测试或模拟器命令前先加载外置环境脚本 `source /Volumes/Cortisol/DevSpace/PicoToolchain/env.sh`。

## 验证入口

所有静态检查、构建、单元测试、TLA+ 模型检验与模拟器端到端回归均经由统一入口 `python3 scripts/pico_console.py` 触发。

- `python3 scripts/pico_console.py tier static`
- `python3 scripts/pico_console.py tier build`
- `python3 scripts/pico_console.py tier unit`
- `python3 scripts/pico_console.py tier e2e`
- `python3 scripts/pico_console.py merge check`

## 代码与仓库纪律

- 产品源码目录内禁止编写代码注释。
- 业务界面不得绕过 `:core:design-system` 中的 `DesignTokens` 使用裸视觉字面量。
- 诊断探针与测试指令入口全部隔离于 `app/src/debug/`，不得进入 `src/main/` 或 Release 包。
- 禁止在仓库内硬编码私网 IP、个人账号或本机设备标识。
