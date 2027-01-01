# HuayuAgent（花雨智能体）仓根总纲（Harness² 3-Layer `H₀`）

隶属 **`HuayuOS`** 生态的独立编排型 Agent Android App，统一 **`core-rpc`**（预留未来 PC / `hyagent` CLI 接入）。

- **命名与合规**：协议 `HuayuAgent/1`、头 `X-HuayuAgent-*`、环境变量 `HUAYUAGENT_*`、crates `huayu-agent-*`、包名 `com.huayu.agent`（Debug `com.huayu.agent.debug`）。**内部能力全系 `Hy*` 命名**：`Hyzuku` / `HyShell` / `HySandbox` / `HyVm` / `HyExtBridge` / `HyExecRouter` / `hyagent`。100% 独立仓，**零 `rikka`、零 GPL/AGPL**。

## 1. 仓库地图与规则路由

- `crates/`：14 个 Rust crates，四层单向 DAG（L0 `types/events/ports` -> L1 `chat/orchestration/workers/automations/artifacts/skills` -> L2 `storage/providers/mcp/rpc` -> L3 `ffi`）。
- `android/`：12 个模块（`app`、`design-dawn`、`core-bridge`、`feature-*`、`platform-*`、`debug-api`）。
- `scripts/ci/`：`check_no_sqlite.py`、`check_no_gpl.py`、`check_dag_boundaries.py`、`check_harness2.py`、`gate.py`、`deny.toml`。
- **架构与存储规范** → [`docs/rules/rust-standards-and-architecture.md`](docs/rules/rust-standards-and-architecture.md)
- **无头测试接口与七条铁律** → [`docs/rules/testing-and-debug-api.md`](docs/rules/testing-and-debug-api.md)
- **全功能施工蓝图** → [`docs/architecture/v1-full-blueprint.md`](docs/architecture/v1-full-blueprint.md)
- **架构总图 / 冷终审 / 经验库** → [`ARCHITECTURE.md`](ARCHITECTURE.md)、[`REVIEW.md`](REVIEW.md)、[`references/EXPERIENCE.md`](references/EXPERIENCE.md)（`.harness2/config.json`）

## 2. 七条硬红线（`H₀` 冻结核心）

1. **零 SQLite 与零 WorkManager**：Rust 禁 `rusqlite`/`libsqlite3-sys`/`sqlx-sqlite`；Android 禁 `androidx.room`/`androidx.work`/`media3-database`；运行期禁 `.sqlite`/`.db`/`-wal`/`-shm`。持久化统一 **`redb` + JSONL**（日常仅 `OpenExisting`，变更走 `Expand-Contract`），保活与定时任务（`NotifyModel`/`RunScript`/`ScriptThenNotify`）走 **`specialUse` FGS + 引用计数 WakeLock + `AlarmManager`**。
2. **四层 DAG 与 `#![forbid(unsafe_code)]`**：严格 `L3 -> L2 -> L1 -> L0`，禁反向/循环依赖。L0 零 DB/HTTP/OS/异步依赖且强制 `#![forbid(unsafe_code)]`；禁 `utils/common/helper/manager/misc` 垃圾桶模块。
3. **三面隔离与 Harness² 全层路由**：`Admin`/`Data`/`Pair` 物理隔离，UI/CLI/`debug-api` 共用 **`core-rpc`**。仅 `H₀` 写死，模型、规则上下文、工具 MCP、执行沙箱、自动化、编排全走路由表；`Loop-2` 只写绿区经验库，禁改 `H₀`。
4. **自有 `Hy*` 双层执行、三层沙箱与 `Hyzuku`**：
   - **`HyExecRouter`**：`HyShell`（内置 `RustNative` + `nativeLibraryDir` 宽松 `.so`）/ `HySandbox`（`Wasmtime` WASI 零默认权限 + fuel/内存上限）/ `HyVm`（系统 `AVF/pKVM` `crosvm` + 定制 `HyRuntime` 镜像）/ `HyExtBridge`（可选外接 Appine/Termux，零源码混入、零 AGPL）。
   - **`Hyzuku`**：内置免 Root 双模特权（无线调试 `uid=2000` + 官方 API `Device Owner` `HyAdminReceiver`），**零检测外部 Shizuku/Dhizuku、零 GPL**。禁内置 Ubuntu/proot/QEMU 镜像、浏览器、角色卡。
5. **全局持久权限与密钥零明文**：文件/特权采用 `全局默认 -> 项目可选覆写` 存入 `redb`（授一次 `MANAGE_EXTERNAL_STORAGE` 永久记住免逐次弹窗，禁碰 `redb` 主库与 Keystore）。凭据仅存 `CredentialRef`（AES-GCM），禁明文落盘/日志/`ProblemDetails`；确定性 4xx 零重试。
6. **一等无头测试**：`com.huayu.agent.debug-api` 直通 `core-rpc`（Debug 自开，Release 五击+凭据双门禁）；禁点屏幕测数据，禁未授权 `adb/pm uninstall` 与 `pm clear`。
7. **`DawnUI`、WorkBuddy 布局与构建冷审**：整体布局对齐 **WorkBuddy**（原云电脑位做 `Projects` 本地开发工作区），控件强制使用权威 [`DawnUI`](https://dawnui.csuyincs.dpdns.org/)（弹簧曲线 `cubic-bezier(.34,1.56,.64,1)`、原地加载/成功/报错按钮等，禁深蓝黑套娃与裸异常栈）+ `zh-CN / en-US` 双语；Rust 锁 NDK `28.2.13676358`（API 26、`0x4000` 对齐）。`>3` 文件过冷 `Pi 6.3 med` 终审。
