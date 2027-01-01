# Rust 工程标准与架构治理规范（`docs/rules/rust-standards-and-architecture.md`）

本文档承接仓根 [`AGENTS.md`](../../AGENTS.md) 与 [`ARCHITECTURE.md`](../../ARCHITECTURE.md)，与 `HuayuOS` 企业级架构纪律 1:1 对齐，定义 `HuayuAgent` Rust 核心与跨端契约的强制工程标准。

---

## 1. 四层单向 DAG 与模块封装

依赖严格单向无环（由 `scripts/ci/check_dag_boundaries.py` 基于 `cargo metadata` 机械拦截）：

1. **Layer 0（`huayu-agent-types`、`huayu-agent-events`、`huayu-agent-ports`）**：
   - 强制 `#![forbid(unsafe_code)]`。
   - **零 DB / HTTP / OS / Async Runtime 依赖**（允许 `serde`、`thiserror` 等纯数据/错误 crate；Port Trait 使用明确返回类型与 `Send + Sync` 边界）。
   - 强类型 ID 与协议常量唯一真源（SSOT）。
2. **Layer 1（`chat`、`orchestration`、`workers`、`automations`、`artifacts`、`skills`）**：
   - 纯领域逻辑、状态机收敛核、策略与计算。
   - 仅依赖 Layer 0 与纯算法 crate；在内存 Port Mock 下毫秒级运行单元测试，零磁盘/网络依赖。
3. **Layer 2（`storage`、`providers`、`mcp`、`rpc`）**：
   - 实现 Layer 0 定义的 Port Trait，封装 `redb`、JSONL、`rustls` HTTP/SSE、MCP 客户端与统一 `core-rpc` 协议门面。
   - **基础设施零穿透**：`redb::ReadTransaction`、`WriteTransaction`、`hyper::Response`、`reqwest::Error` 等原始句柄与类型严禁出现在 Layer 1 或 Layer 3 公开签名中。
4. **Layer 3（`huayu-agent-ffi`）**：
   - 极薄 UniFFI 绑定层，仅装配 `core-rpc` 门面与事件订阅流，严禁承载业务逻辑。
   - `unsafe` 仅允许由 UniFFI 宏生成并隔离于此 crate。

### 门面模式与命名洁癖
- 每个 crate 对外仅暴露薄门面（`pub`），内部表结构、锁分片、缓冲与编解码实现一律 `pub(crate)` 或私有。
- **严禁新建或膨胀 `utils`、`common`、`helper`、`manager`、`misc` 万能垃圾桶模块**；按业务子域命名（如 `framing.rs`、`pruner.rs`、`retry_policy.rs`、`cascade.rs`、`cron_expr.rs`）。
- 单文件原则上控制在 `<= 600` 行；超 `800` 行或职责分裂时先拆子域再继续新增功能。

---

## 2. `Parse, Don't Validate` 与错误处理

- **边界一次性解析**：所有外部输入（RPC 参数、JSONL 帧、SSE chunk、Cron 表达式、产物路径、MCP schema）在入口立即解析为合法强类型（如 `NormalizedRelPath`、`CredentialRef`、`IdempotencyKey`、`EventCursor`），核心逻辑内严禁到处判空或字符串拼接。
- **穷尽状态机**：所有生命周期状态使用 Rust `enum` + 显式转移函数 `transition(current, event) -> Result<(next, Vec<Effect>), TransitionError>`，编译期穷尽匹配，禁 `_ =>` 吞未知变体。
- **统一错误分类（RFC 9457 `ProblemDetails`）**：
  - 内部错误使用 `thiserror` 明确枚举；跨越 `core-rpc` / UniFFI 边界统一映射为 `ProblemDetails { type_uri, title, status, code, detail, retryable, user_action, instance, extensions }`。
  - 构造、序列化与反序列化双向执行脱敏（屏蔽密钥、Token、宿主真实路径与敏感扩展键）。
  - 禁止将 `UpgradeRequired` 映射为 HTTP `426`。
- **确定性 4xx 零重试**：`400 / 401 / 403 / 404 / 409 / 422` 标记 `retryable = false`，上层严禁重试；仅 `429`（尊重 `Retry-After`）、瞬时网络中断与 `5xx` 进入有限指数退避。

---

## 3. 持久化规范：`redb` + JSONL（零 SQLite）

### 3.1 零 SQLite 硬门禁
- 禁止引入任何 SQLite 系列 crate：`rusqlite`、`libsqlite3-sys`、`sqlite`、`sqlite3-sys`、`sqlite3-src`、`sqlx-sqlite`。
- 禁止在 Android 工程引入 `androidx.room`、`RoomDatabase`、`androidx.work`、`WorkManager`、`media3-database`、`FrameworkSQLiteOpenHelperFactory`。
- 运行时数据目录严禁出现 `.sqlite`、`.sqlite3`、`.db`、`-wal`、`-shm` 文件。
- 机械拦截脚本：`scripts/ci/check_no_sqlite.py`（镜像 `HuayuOS` 拦截规则，覆盖 `Cargo.toml`、`Cargo.lock`、`build.gradle.kts`、`libs.versions.toml`、源码与运行快照）。

### 3.2 `redb` 使用纪律
- 版本在根 `Cargo.toml` `[workspace.dependencies]` 统一锁定（对齐 `HuayuOS` 的 `redb = "=5.0.1"` 或经清权的最新稳定小版本）。
- **日常启动仅 `OpenExisting`**：除显式「首次初始化空库」入口外，日常打开必须走 `OpenExisting`；遇 schema 版本高于当前版本或文件校验失败时返回 `STORAGE_SCHEMA_MISMATCH` / `STORAGE_CORRUPTED`，严禁静默删库重建。
- **短事务与锁分离**：`redb` 写事务必须尽量短小且仅在阻塞线程池（`tokio::task::spawn_blocking`）内执行，**严禁在 `async` 上下文中跨越 `.await` 持有读/写事务句柄**。
- **投影可重建性**：`redb` 保存权威当前态索引、元数据、自动化期望态与幂等记录；对话与运行事件真相源为按作用域分片的 JSONL 追加日志。

### 3.3 JSONL 追加事件流
- 每行一帧 UTF-8 JSON，携带 `schema_version`、`seq`（严格单调 `u64`）、`ts_ms`、`scope_id`、`event_type`、`payload`、`crc32`（用于启动尾恢复）。
- 写入经单作用域串行 writer 批处理并按事件重要性执行 `flush` / `sync_data`（`RunCreated` / `DecisionRequested` / `DecisionAnswered` / `RunCompleted` 强刷盘；高频流式 `TextDelta` 按微批或合并窗口落盘，避免拖垮 I/O 与闪存寿命）。
- **启动崩溃尾恢复**：扫描尾部发现半写行或 `crc32` 不匹配时，先记录诊断事件再截断至最后有效帧偏移量（保留坏尾字节切片至 `.corrupt-tail` 备份供排查），严禁静默丢失已确认事件。

---

## 4. `Expand-Contract` 滚动兼容演进

持久化 `redb` 表、JSONL 事件帧、`core-rpc` 接口与 UniFFI ABI 一律遵守：
1. **Expand（扩）**：先新增可选字段、新版本表或新 RPC 方法，新版同时兼容读取旧格式与新格式。
2. **Migrate（迁）**：提供显式幂等迁移步骤（带备份前置校验与可中断续跑水位），禁止在 UI 主线程启动期执行长时间全量重写。
3. **Contract（收）**：确认兼容窗口内无旧版调用方与旧数据后再标记 `Deprecated` 并于后续版本移除。
- 每个对外 RPC 方法与持久化 Schema 必须标注成熟度：`Experimental | Beta | Stable | Deprecated`。

---

## 5. 并发锁与取消纪律

- **零全局大锁**：严禁把所有业务域状态塞进单一 `Arc<Mutex<AppState>>`。按域采用 Actor channel（如单写者存储/单会话运行器）或分片并发容器（`DashMap` / 细粒度 `RwLock` 仅包纯内存快照）。
- **零跨 `.await` 持同步锁**：`std::sync::Mutex` / `RwLock` 只用于微秒级纯内存字段读写，严禁跨 `.await`、文件 I/O 或网络调用。
- **取消令牌全链路传播**：每个 `Run`、`Worker`、SSE 流与 MCP 调用绑定层级 `CancellationToken`（`child_token()`），取消时立刻终止在途请求并按 `GracefulStopStage` 清理状态。
- **有界背压**：一切事件广播、Worker 邮箱与工具输出缓冲均须设显式容量上限，严禁无界 `mpsc::unbounded_channel()` 造成内存失控。

---

## 6. 依赖供应链、许可证与测试金字塔

- **统一 Workspace 锁定**：根 `Cargo.toml` 集中管理 `[workspace.dependencies]` 与 `[workspace.lints]`（禁止私自引进同库多版本分叉）。
- **零 GPL/AGPL 传染**：通过 `deny.toml` 严格白名单放行 `MIT`、`Apache-2.0`、`BSD-2-Clause`、`BSD-3-Clause`、`ISC`、`MPL-2.0`、`Unicode-3.0`、`Zlib`、`CC0-1.0`；显式拦截 `GPL-*`、`AGPL-*`、`SSPL-*`、`LGPL-*`（静态链接）。
- **测试金字塔**：
  1. Layer 1 纯内存 Port 毫秒级单元测试（状态机、裁剪器、4xx 零重试、Cron、级联取消）；
  2. Layer 2 隔离临时目录 `redb` + JSONL 崩溃尾恢复、幂等回放、Loopback SSE/MCP 集成测试；
  3. Golden Snapshot 锁死 `core-rpc` 方法签名、错误码表与 JSONL 帧格式；
  4. `debug-api` + `huayu_agent_bench.py` 真机声明式验收与 120Hz `FrameMetrics` 回归。

---

## 7. 机械化 CI 门禁

每次 PR / 合并前必须通过：
- `cargo fmt --all -- --check`
- `cargo clippy --workspace --all-targets -- -D warnings`
- `python -B scripts/ci/check_no_sqlite.py --scope all`
- `python -B scripts/ci/check_no_gpl.py`
- `python -B scripts/ci/check_dag_boundaries.py`
- `cargo deny check licenses bans`（安装 `cargo-deny` 后全量执行）
