# HuayuAgent（花雨智能体）仓根总纲（Harness² 3-Layer 索引）

隶属 **`HuayuOS`（花雨OS）** 生态的独立编排型 Agent 应用，首版交付独立 Android 原生 App（内部统一走 **`core-rpc`** 协议，预留未来 PC 端与 `hyagent` CLI 同源接入）。

- **协议与命名空间**：主线协议 **`HuayuAgent/1`**、HTTP/RPC 头 **`X-HuayuAgent-*`**、环境变量 **`HUAYUAGENT_*`**、Rust crates 前缀 **`huayu-agent-*`**、Android 包名 **`com.huayu.agent`**（Debug：**`com.huayu.agent.debug`**）、CLI 拟名 **`hyagent`**。
- **合规基线**：100% 独立仓库，**零 `rikka` 遗留代码/包名/历史**，零 GPL/AGPL 传染（由 `deny.toml` 与 CI 门禁拦截）。

## 1. 仓库地图与主线边界

- `crates/`：14 个 Rust 核心 crates，按四层单向 DAG 组织（`types`、`events`、`ports` -> `chat`、`orchestration`、`workers`、`automations`、`artifacts`、`skills` -> `storage`、`providers`、`mcp`、`rpc` -> `ffi`）。
- `android/`：Android 原生工程（Kotlin + Jetpack Compose + `DawnUI/DawnPalette`），含 12 个模块化子工程（`app`、`design-dawn`、`core-bridge`、`feature-*`、`platform-*`、`debug-api`）。
- `scripts/ci/`：机械化 CI 门禁（`check_no_sqlite.py`、`check_no_gpl.py`、`check_dag_boundaries.py`、`deny.toml`）。
- `scripts/`：无头真机控制与验收工具（`huayu_agent_ctl.py`、`huayu_agent_bench.py`、`build-rust-android.ps1`）。
- `docs/architecture/`：核心架构蓝图（首版全功能图纸 [`v1-full-blueprint.md`](docs/architecture/v1-full-blueprint.md)）。
- `docs/rules/`：专题强制规范（分层/存储/许可、测试/Debug API）。
- `docs/rfds/`：轻量架构决策记录（变更跨模块边界、持久化格式或 ABI 前必须先立项冻结）。

## 2. 专题规则路由（动对应模块前必读）

- **Rust 分层、模块封装、`redb` + JSONL、`Expand-Contract`、零 SQLite、零 GPL/AGPL** → [`docs/rules/rust-standards-and-architecture.md`](docs/rules/rust-standards-and-architecture.md)
- **无头测试接口 `com.huayu.agent.debug-api` 与 `huayu_agent_bench.py` 七条测试铁律** → [`docs/rules/testing-and-debug-api.md`](docs/rules/testing-and-debug-api.md)
- **首版 8 大功能完整施工蓝图、Crate DAG、`redb` 表、`core-rpc`、UniFFI 与并行 Wave** → [`docs/architecture/v1-full-blueprint.md`](docs/architecture/v1-full-blueprint.md)
- **冷终审铁闸清单（P0 一票否决 + P1 质量门禁）** → [`REVIEW.md`](REVIEW.md)
- **鸟瞰架构总图、三面隔离、核心数据流与多赛道边界** → [`ARCHITECTURE.md`](ARCHITECTURE.md)

## 3. 全局七条硬红线（`H₀` 红区）

1. **零 SQLite 与零 WorkManager**：Rust 侧严禁 `rusqlite` / `libsqlite3-sys` / `sqlx-sqlite`；Android 侧严禁 `androidx.room` / `androidx.work` / `WorkManager` / `media3-database`；运行时目录严禁出现 `.sqlite` / `.sqlite3` / `.db` / `-wal` / `-shm`。持久化统一采用 **`redb` + JSONL 追加事件流**；后台保活统一采用 **`specialUse` Foreground Service + 引用计数 WakeLock + `AlarmManager`**。
2. **四层单向 DAG 与 `#![forbid(unsafe_code)]`**：严格执行 `L3 -> L2 -> L1 -> L0`，严禁反向依赖或循环依赖。Layer 0（`huayu-agent-types`、`huayu-agent-events`、`huayu-agent-ports`）零 DB/HTTP/OS 框架依赖且强制 `#![forbid(unsafe_code)]`；`unsafe` 仅允许 UniFFI 生成代码在 `huayu-agent-ffi` 内隔离。
3. **三面物理隔离与唯一协议层**：`AuthzPlane::Admin`（配置/调度/策略/凭据引用）、`AuthzPlane::Data`（流式对话/事件流/产物传输）、`AuthzPlane::Pair`（外部桥接/MCP 接入配对）物理隔离。UI、CLI、`debug-api` ContentProvider 与未来 PC 端必须共用同一 **`core-rpc`** 协议面，严禁绕过 `core-rpc` 直调内部表或状态锁。
4. **薄宿主边界与外置能力**：首版仅内置标准 **MCP Client**、外部 **Shizuku** 薄桥、外部 **Termux** 薄桥与 **Markdown Skills** 剧本；坚决禁止内置 Ubuntu/proot 容器、QuickJS/WASM 脚本沙箱、内置完整浏览器、角色卡/酒馆体系。
5. **一等公民无头测试与禁盲点测数据**：`com.huayu.agent.debug-api` ContentProvider 直通 `core-rpc`，严禁靠点屏幕测业务数据；Debug 自动开放，Release 下强制「五击 + 设备凭据」双门禁。真机测试必经跨进程设备独占锁与独立脱敏日志归档，严禁未获当轮授权执行 `adb/pm uninstall` 或 `pm clear`。
6. **密钥零明文与 `Parse, Don't Validate`**：API Key / Token 仅通过 `CredentialRef` 引用保存于 Android Keystore AES-GCM，**严禁明文落入 `redb`、JSONL、日志、异常消息或 `ProblemDetails`**；外部输入在边界一次性解析为强类型，错误统一映射 RFC 9457 `ProblemDetails`，确定性 4xx 错误零重试。
7. **`DawnUI` 权威控件库、双语、构建纪律与分级冷审**：强制对齐 [`DawnUI`](https://dawnui.csuyincs.dpdns.org/)（`android/design-dawn` 按 HuayuOS `DawnControls.kt` / `DawnTopBarControls.kt` / `DawnOverlayControls.kt` 同源 Token、弹簧曲线 `cubic-bezier(.34, 1.56, .64, 1)` 与微交互状态机原生还原，严禁退回粗糙默认控件、深蓝黑套娃或裸异常栈）与 `zh-CN / en-US` 双语；Rust 构建锁定 NDK **`28.2.13676358`**（API 26，`0x4000` 16 KB LOAD 对齐），禁用 `utils`/`common`/`helper`/`manager`/`misc` 垃圾桶模块；日常存储打开仅 `OpenExisting`（禁静默重建），Schema 变更必走 `Expand-Contract`。中等改动（`>3` 业务文件）必过冷 `Pi 6.3 medium` 审查，高危改动（`unsafe`/FFI/锁/持久化/鉴权）必过冷 `Pi 6.3 high+` 审查。
