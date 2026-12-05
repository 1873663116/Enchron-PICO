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

## 移植对齐

本仓库是 Enchron visionOS 实现的 PICO 平台移植。缺陷与逻辑问题的判定顺序固定，不跳步。

1. 上游语义。读 `/Volumes/Cortisol/DevSpace/EnchronWorkspace/Enchron` 的对应实现与类型，写出该功能的对象、状态转换、持久化与副作用。
2. 本仓对照。逐项标为一致、偏离、缺失。
3. 分类处置。偏离是缺陷，按上游语义修正；缺失是未移植的层，登记到 `docs/EXECUTION_PLAN.md` 并等排期，不自行设计替代行为。
4. 结论顺序。先上游语义，再本仓差异，最后移植方案。顺序颠倒视为分析未完成。

判定依据：

- 领域对象以类型定义为准。界面文案是待验证的断言，不是规范。
- 本仓现有代码是待检验对象，不是行为依据。
- 名词无法落到本仓类型时，先读上游或提问，不进入设计。
- 新增副作用必须有上游依据；上游没有的副作用是设计错误，不是功能。
- 平台能力差异只在移植方案阶段引入，不参与上游语义的判定。
- 契约、rubric 与 parity 分类是移植决策的产物，与实现冲突时先上报，不自行改写。
- 验证对准需求的状态转换，不对准实现自洽。

## 代码与仓库纪律

- 产品源码目录内禁止编写代码注释。
- 业务界面不得绕过 `:core:design-system` 中的 `DesignTokens` 使用裸视觉字面量。
- 诊断探针与测试指令入口全部隔离于 `app/src/debug/`，不得进入 `src/main/` 或 Release 包。
- 禁止在仓库内硬编码私网 IP、个人账号或本机设备标识。
