# HuayuAgent（花雨智能体）

> 独立自研的 Rust 核心 + Android 原生（Kotlin + Jetpack Compose）编排型 Agent App，隶属 **HuayuOS** 生态。

## 核心定位
- **架构与工程规范**：1:1 对齐 `HuayuOS`（四层单向 DAG、三面物理隔离、`DawnUI` + `zh-CN/en-US` 双语、零 SQLite 红线、`Expand-Contract` 演进、机械化 CI 门禁）。
- **核心能力**：对标 Orca 编排体验（`Bot / Chat / Item / Decision / Run / Turn / ToolCall / Worker / Automation / Artifact`），首版聚焦独立 Android App，控制面走统一 `core-rpc` 协议（预留未来 PC 端与 CLI 接入）。
- **薄宿主 + 外置能力**：内置标准 MCP Client、外部 Shizuku / Termux 适配与 Markdown Skills；不内置 Ubuntu/proot 容器、QuickJS/WASM 沙箱或角色卡体系。
- **一等公民测试接口**：内置无头 `com.huayu.agent.debug-api` ContentProvider（直通 `core-rpc`），配套 `huayu_agent_bench.py` 声明式真机验收与 120Hz `FrameMetrics` 卡顿归因体系。
- **合规边界**：100% 独立仓库，零 `rikka` 遗留代码，零 GPL/AGPL 传染。
