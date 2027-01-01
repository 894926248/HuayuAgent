# HuayuAgent 架构总图（`ARCHITECTURE.md`）

本文档是仓根极简活地图，承接 [`AGENTS.md`](AGENTS.md) 与 [`docs/rules/rust-standards-and-architecture.md`](docs/rules/rust-standards-and-architecture.md)。**仅描述鸟瞰目录、分层边界、主数据流、系统不变量与多赛道归属，不引用易过期源码行号。** 新增 Crate、Android 模块或变更跨模块边界时必须同步更新。

---

## 1. 鸟瞰目录布局

| 路径 | 层级 / 定位 | 说明 |
| :--- | :--- | :--- |
| `crates/types/` | Layer 0 共享契约 | `huayu-agent-types`：强类型 ID、`AuthzPlane`、`ScopeTuple`、`ProblemDetails`、协议常量（`#![forbid(unsafe_code)]`） |
| `crates/events/` | Layer 0 事件与状态机 | `huayu-agent-events`：`core-events` 信封、单调水位与全套穷尽状态机（`#![forbid(unsafe_code)]`） |
| `crates/ports/` | Layer 0 抽象端口 | `huayu-agent-ports`：存储、传输、密钥、产物、保活、Shizuku、Termux、MCP 与遥测 Port Trait（`#![forbid(unsafe_code)]`） |
| `crates/chat/` | Layer 1 对话核 | `huayu-agent-chat`：多模型流式对话、上下文裁剪、推理块、Tool Loop、确定性 4xx 零重试策略 |
| `crates/orchestration/` | Layer 1 编排核 | `huayu-agent-orchestration`：`Bot` / `Chat` / `Item` / `Needs you` 决策卡与幂等收敛引擎 |
| `crates/workers/` | Layer 1 异步子代理 | `huayu-agent-workers`：并发槽位、独立上下文、消息邮箱/唤醒、级联取消树 |
| `crates/automations/` | Layer 1 自动化调度 | `huayu-agent-automations`：事件触发 / Cron / `--once` 一次性等待与退避计算 |
| `crates/artifacts/` | Layer 1 产物领域 | `huayu-agent-artifacts`：Markdown / 代码 / Diff / 图片 / 导出索引与路径安全策略 |
| `crates/skills/` | Layer 1 剧本核 | `huayu-agent-skills`：Markdown Skills 解析、元数据索引与按需注入（零脚本沙箱） |
| `crates/storage/` | Layer 2 持久化适配 | `huayu-agent-storage`：`redb`（日常仅 `OpenExisting`）+ JSONL 追加事件流与崩溃尾恢复 |
| `crates/providers/` | Layer 2 模型适配 | `huayu-agent-providers`：OpenAI 兼容 / Anthropic / Gemini / OpenRouter SSE 流（纯 Rust `rustls` TLS 1.3） |
| `crates/mcp/` | Layer 2 MCP 适配 | `huayu-agent-mcp`：标准 MCP Client、能力协商、工具目录缓存、超时/取消与熔断 |
| `crates/rpc/` | Layer 2 协议门面 | `huayu-agent-rpc`：唯一 `core-rpc` 分发门面、鉴权栅栏、事件订阅与错误映射 |
| `crates/ffi/` | Layer 3 FFI 边界 | `huayu-agent-ffi`：UniFFI `libhuayu_agent_core.so` 与 host-only `uniffi-bindgen` |
| `android/` | Layer 3 Android 主线 | 12 模块：`app`、`design-dawn`、`core-bridge`、`feature-*`(5)、`platform-*`(3)、`debug-api` |
| `scripts/ci/` | 机械化 CI 门禁 | `check_no_sqlite.py`、`check_no_gpl.py`、`check_dag_boundaries.py`、`deny.toml` |
| `scripts/` | 构建与测试工具 | `build-rust-android.ps1`、`huayu_agent_ctl.py`、`huayu_agent_bench.py` |
| `docs/` | 蓝图与专题规范 | `docs/architecture/v1-full-blueprint.md`、`docs/rules/*.md`、`docs/rfds/*.md` |

---

## 2. 四层单向 DAG

依赖关系严格单向无环，**严禁下层反向引用上层、跨模块循环依赖或绕过 `core-rpc` 门面直调兄弟模块内部实现**：

```mermaid
flowchart TD
    subgraph L3["Layer 3: 入口装配与原生宿主"]
        APP["android/app + feature-* + platform-* + debug-api"]
        BRIDGE["android/core-bridge (UniFFI Kotlin)"]
        FFI["huayu-agent-ffi (cdylib + bindgen)"]
    end

    subgraph L2["Layer 2: 基础设施适配器与协议门面"]
        RPC["huayu-agent-rpc (core-rpc 唯一门面)"]
        STORAGE["huayu-agent-storage (redb + JSONL)"]
        PROVIDERS["huayu-agent-providers (SSE / rustls)"]
        MCP["huayu-agent-mcp (MCP Client)"]
    end

    subgraph L1["Layer 1: 纯领域核心与状态机"]
        CHAT["huayu-agent-chat"]
        ORCH["huayu-agent-orchestration"]
        WORKERS["huayu-agent-workers"]
        AUTO["huayu-agent-automations"]
        ART["huayu-agent-artifacts"]
        SKILLS["huayu-agent-skills"]
    end

    subgraph L0["Layer 0: 共享契约 (#![forbid(unsafe_code)])"]
        PORTS["huayu-agent-ports"]
        EVENTS["huayu-agent-events"]
        TYPES["huayu-agent-types"]
    end

    APP --> BRIDGE
    BRIDGE --> FFI
    FFI --> RPC
    RPC --> CHAT & ORCH & WORKERS & AUTO & ART & SKILLS
    RPC --> STORAGE & PROVIDERS & MCP
    STORAGE --> PORTS & EVENTS & TYPES
    PROVIDERS --> PORTS & EVENTS & TYPES
    MCP --> PORTS & EVENTS & TYPES
    CHAT & ORCH & WORKERS & AUTO & ART & SKILLS --> PORTS & EVENTS & TYPES
    PORTS --> EVENTS & TYPES
    EVENTS --> TYPES
```

- **Layer 0**：零 DB / HTTP / OS 框架依赖，全量 `#![forbid(unsafe_code)]`，所有类型满足 `Parse, Don't Validate`。
- **Layer 1**：纯业务逻辑、策略与状态机收敛核；不直接触碰磁盘、网络或 Android 系统 API，在内存 Port 中支持毫秒级单测。
- **Layer 2**：`redb`、JSONL、`rustls` HTTP/SSE、MCP 与 `core-rpc` 门面；底层事务句柄与 HTTP 响应类型严禁穿透到 Layer 1。
- **Layer 3**：`huayu-agent-ffi` 与 Android 12 模块；UI 仅消费 `core-rpc` 契约与 `core-events` 增量流。

---

## 3. 三面物理隔离（`AuthzPlane`）

| 平面 | 枚举变体 | 职责边界 | 硬隔离约束 |
| :--- | :--- | :--- | :--- |
| 控制面 | `AuthzPlane::Admin` | 模型配置、密钥引用、自动化启停、MCP 注册、权限策略、备份恢复 | 唯一允许 `allows_admin_mutation()`；变更操作受 `ScopeTuple` 与 `IdempotencyKey` 栅栏约束 |
| 数据面 | `AuthzPlane::Data` | 流式对话、`core-events` 增量拉取、Worker 消息、产物读写与性能遥测 | 唯一允许 `allows_telemetry_read()`；禁止反向修改控制面配置或凭据引用 |
| 配对面 | `AuthzPlane::Pair` | 外部 Shizuku/Termux 授权握手、MCP Server 接入配对、Debug API 门禁解锁 | 禁止直接执行管理写变更，禁止直接读写对话正文与密钥存储 |

---

## 4. 核心数据流

### 4.1 流式对话与工具循环（Chat & Tool Loop）

```mermaid
sequenceDiagram
    participant UI as Android UI / debug-api
    participant RPC as core-rpc (L2)
    participant CHAT as huayu-agent-chat (L1)
    participant PROV as huayu-agent-providers (L2)
    participant MCP as huayu-agent-mcp (L2)
    participant STORE as redb + JSONL (L2)

    UI->>RPC: chat.send(idempotencyKey, payload)
    RPC->>STORE: WAL 先刷盘 (batch_seq/BatchCommit) -> redb 单事务原子提交 (投影+水位+幂等)
    RPC->>CHAT: 驱动 Turn 状态机 (上下文裁剪 + Skills 注入)
    CHAT->>PROV: SSE 流请求 (rustls TLS 1.3 + CredentialRef)
    PROV-->>CHAT: 增量文本 / 推理块 / (可选) ToolCall 请求
    CHAT-->>STORE: 追加 delta / checkpoint 事件
    STORE-->>UI: 推送 EventCursor 增量流
    opt 触发 ToolCall
        CHAT->>MCP: 调用外部工具 (超时 / 取消透传)
        MCP-->>CHAT: 工具结果 (截断限流)
        CHAT-->>STORE: 当前 Turn Completed，开启下一 Turn
        CHAT->>PROV: 续写下一 Turn (4xx 零重试)
    end
    CHAT-->>STORE: Streaming -> Completed / Running -> Completed (纯文本直达终态)
```

### 4.2 编排与决策挂起（Item / Needs you）

1. `Run` 在执行途中可产出 `Item`（任务卡）并推进状态机：`Draft -> Queued -> Running -> Blocked -> AwaitingDecision -> Done | Failed | Cancelled`。
2. 需用户拍板时发出 `DecisionRequested`（支持单选、多选、推荐项标注、自定义文本），`Run` 挂起等待；UI 或 `debug-api` 提交 `decision.answer` 后经幂等核验原子转为 `Answered`，唤醒后续执行。

### 4.3 异步子代理（Workers）与级联取消

1. 父 `Run` 通过 `worker.spawn` 在有界并发槽位内启动子 `Worker`（独立 `ChatId` 上下文与独立取消令牌）。
2. 父子仅通过有界邮箱消息（`worker.send`）与状态事件异步唤醒，严禁共享可变内存锁。
3. 取消父 `Run` 或调用 `worker.cancel(cascade=true)` 时，按拓扑树向所有活跃后代广播 `CancellationToken`，等待优雅收尾（`StopAcceptingNewWork -> DrainInflight -> FlushCheckpoints -> Stopped`）。

### 4.4 自动化与后台保活（Automations & KeepAlive）

1. `huayu-agent-automations` 仅计算期望态（`Desired`：下次触发时间戳、一次性 `--once` 截止点、事件匹配条件）并落盘 `redb`。
2. Android `platform-keepalive` 接收触发调度后通过 `AlarmManager` 定时唤醒、引用计数 `WakeLock` 保护关键执行窗口，并在长任务期间挂起 `specialUse` Foreground Service（附 Vivo OriginOS 自启动与电池白名单引导）。
3. 严禁引入 `androidx.work.WorkManager`。

### 4.5 无头测试与性能归因流（debug-api）

1. 宿主机 `huayu_agent_bench.py` 获取跨进程设备独占锁后，经 `adb content`（或端口转发封装）调用 `com.huayu.agent.debug-api`。
2. ContentProvider 校验门禁（Debug 直通；Release 需五击 + 设备凭据限时令牌），把请求直接路由至 `core-rpc`。
3. 同步采集 120Hz `FrameMetrics` 6 阶段耗时与免 Root 四维 `SystemMetrics`（PSS / Graphics / Traffic / Thermal），脱敏归档至独立 `%LOCALAPPDATA%\HuayuAgent\test-runs\<run_id>\`。

---

## 5. 系统不变量（Invariants）

1. **零 SQLite 与零 WorkManager**：全仓源码、锁文件、Gradle 依赖与运行时快照零 SQLite、零 Room、零 WorkManager；`redb` + JSONL 为唯一持久层。
2. **EventSeq 严格单调、Pre-WAL 幂等预占 & 严格前驱追平不变量**：写请求追加 JSONL 前必须先原子预占 `(plane, key_hash)` 为 `InFlight`（同键异参报 `409`、同键同参等待原租约，杜绝双写两个 `RunId`）。JSONL WAL 经 `batch_seq` / `BatchCommit` / `idempotency_key` / `request_digest` 先 `sync_data()`，再在单个 `redb::WriteTransaction` 内断言 `incoming.batch_seq == current_watermark + 1` 并原子更新投影、水位与 `idempotency` 升格。若提交失败则立即冻结该作用域（`503 SCOPE_RECOVERING`），直至启动/进程内按序重放 `N` 再 `N+1` 清除缺口（恢复采纳首个有效 `BatchCommit` 并拒重复冲突）。
3. **`OpenExisting` 防静默毁库**：常规启动打开 `redb` 仅使用 `OpenExisting`；版本不兼容或文件损坏时返回结构化 `ProblemDetails` 触发显式恢复流程，严禁静默删库重建。
4. **确定性 4xx 零重试**：模型或 MCP 返回 `400 / 401 / 403 / 404 / 422` 等确定性客户端错误时立即终止重试并上报可理解动作指引；仅对网络抖动、`429`（遵循 `Retry-After`）与 `5xx` 执行有限指数退避。
5. **零跨 `.await` 持同步锁 & 零全局大锁**：禁止在 `async` 挂起点持有 `std::sync::Mutex` / `RwLock` 或 `redb` 事务句柄；读写分离按域分片或经 actor/channel 串行化。
6. **密钥引用单向隔离**：任何层级的日志、事件、备份清单与 `ProblemDetails` 严禁包含明文 API Key / Token；仅存 `CredentialRef`，由宿主侧 Keystore 适配器在发起 TLS 请求瞬时解析注入。
7. **唯一控制协议面**：Android UI、未来 PC/CLI 与 `debug-api` 对核心状态的一切读写必须经过 `core-rpc`，严禁 UI 私自缓存未确认权威态或测试脚本绕过 `core-rpc` 模拟点击造数据。

---

## 6. 多赛道所有权边界（S0，T1–T8）

| 赛道 | 责任域 | 独占路径 |
| :--- | :--- | :--- |
| **S0** | 契约脊柱与治理底座 | `crates/types/`、`crates/events/`、`crates/ports/`、`scripts/ci/`、`AGENTS.md`、`ARCHITECTURE.md`、`REVIEW.md`、`docs/` |
| **T1** | 持久化与事件存储 | `crates/storage/` |
| **T2** | 模型传输与流式对话 | `crates/providers/`、`crates/chat/` |
| **T3** | 编排原语与决策卡 | `crates/orchestration/`、`android/feature-items/` |
| **T4** | 异步子代理与调度 | `crates/workers/`、`android/feature-workers/` |
| **T5** | 自动化与后台保活 | `crates/automations/`、`android/platform-keepalive/`、`android/feature-automations/` |
| **T6** | 产物与 Skills 剧本 | `crates/artifacts/`、`crates/skills/`、`android/feature-artifacts/` |
| **T7** | MCP / 外部薄桥 | `crates/mcp/`、`android/platform-shizuku/`、`android/platform-termux/` |
| **T8** | 协议门面、FFI、壳与测试 Harness | `crates/rpc/`、`crates/ffi/`、`android/app/`、`android/design-dawn/`、`android/core-bridge/`、`android/feature-chat/`、`android/debug-api/`、`scripts/` |
