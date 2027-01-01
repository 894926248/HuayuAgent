# HuayuAgent 首版全功能架构蓝图（`v1-full-blueprint.md`）

- **状态**：Draft（待冷 `Pi 6.3 medium` `plan_review` 门禁冻结）
- **范围**：首版独立 Android App（全功能 8 大块，内部统一走 `core-rpc` 协议预留 PC 端与 `hyagent` CLI）
- **技术基线**：`rustc 1.98.0` / `cargo 1.98.0` + **UniFFI**（`libhuayu_agent_core.so`）+ Android Kotlin / Jetpack Compose / `DawnUI/DawnPalette` + **`redb` + JSONL**（零 SQLite、零 `WorkManager`）
- **锁定 NDK 版本**：**`28.2.13676358`**（API 26，`arm64-v8a`，`0x4000` 16 KB LOAD 段对齐；本机未装 `cargo-ndk`，直调 NDK LLVM 工具链）

---

## 1. Cargo Workspace 目录与 14 个核心 Crates（四层 DAG）

```text
HuayuAgent/
├── Cargo.toml                      # [workspace] 统一锁定 dependencies / lints / edition = "2024"
├── deny.toml                       # 零 GPL/AGPL/SSPL 许可拦截
├── crates/
│   ├── types/                      # L0: huayu-agent-types        (#![forbid(unsafe_code)])
│   ├── events/                     # L0: huayu-agent-events       (#![forbid(unsafe_code)])
│   ├── ports/                      # L0: huayu-agent-ports        (#![forbid(unsafe_code)])
│   ├── chat/                       # L1: huayu-agent-chat
│   ├── orchestration/              # L1: huayu-agent-orchestration
│   ├── workers/                    # L1: huayu-agent-workers
│   ├── automations/                # L1: huayu-agent-automations
│   ├── artifacts/                  # L1: huayu-agent-artifacts
│   ├── skills/                     # L1: huayu-agent-skills
│   ├── storage/                    # L2: huayu-agent-storage      (redb + JSONL)
│   ├── providers/                  # L2: huayu-agent-providers    (OpenAI/Anthropic/Gemini/OpenRouter SSE)
│   ├── mcp/                        # L2: huayu-agent-mcp          (MCP Client JSON-RPC 2.0)
│   ├── rpc/                        # L2: huayu-agent-rpc          (core-rpc 唯一门面)
│   └── ffi/                        # L3: huayu-agent-ffi          (UniFFI cdylib + host bindgen)
├── android/                        # 12 模块原生工程（见第 6 节）
├── scripts/
│   ├── build-rust-android.ps1      # Windows pwsh 7 无 cargo-ndk 构建与绑定生成脚本
│   ├── huayu_agent_ctl.py          # 设备锁 / ADB content 通道 / 令牌封装
│   ├── huayu_agent_bench.py        # 声明式真机验收引擎
│   └── ci/
│       ├── check_no_sqlite.py
│       ├── check_no_gpl.py
│       └── check_dag_boundaries.py
└── docs/
```

### 1.1 Crate 依赖矩阵（严禁反向/跨层泄漏）

| 层 | Crate | 目录 | 直接依赖（仓内） | 主要职责 |
| :--- | :--- | :--- | :--- | :--- |
| L0 | `huayu-agent-types` | `crates/types` | 无 | 强类型 ID、`AuthzPlane`、`ScopeTuple`、`IdempotencyKey`、`AgentErrorCode`、`ProblemDetails`、协议常量 |
| L0 | `huayu-agent-events` | `crates/events` | `types` | `EventEnvelope`、`EventSeq`、`BatchPosition`、`EventCursor`、全部状态机枚举与纯转移函数 |
| L0 | `huayu-agent-ports` | `crates/ports` | `types`, `events` | 存储/传输/密钥/产物/保活/Shizuku/Termux/MCP/遥测 Port Trait（零实现） |
| L1 | `huayu-agent-chat` | `crates/chat` | `types`, `events`, `ports` | 多模型对话编排、上下文裁剪器、推理块与附件模型、Tool Loop、确定性 4xx 零重试策略 |
| L1 | `huayu-agent-orchestration` | `crates/orchestration` | `types`, `events`, `ports` | `Bot` / `Chat` / `Item` / `Needs you` 多题决策卡、幂等决策引擎 `evaluate_idempotency` |
| L1 | `huayu-agent-workers` | `crates/workers` | `types`, `events`, `ports` | 异步子代理调度、并发槽位背压、有界邮箱唤醒、父子级联取消树 |
| L1 | `huayu-agent-automations` | `crates/automations` | `types`, `events`, `ports` | 事件触发 / Cron / `--once` 一次性等待、双动作载体（通知模型 `NotifyModel` / 挂载定时脚本 `RunScript` / 先脚本后按条件唤醒模型 `ScriptThenNotify`）、下次触发推导、退避与去重 |
| L1 | `huayu-agent-artifacts` | `crates/artifacts` | `types`, `events`, `ports` | Markdown / 代码 / Diff / 图片 / 导出索引、`NormalizedRelPath` 防越权、清理策略 |
| L1 | `huayu-agent-skills` | `crates/skills` | `types`, `events`, `ports` | Markdown Skills 剧本解析（Frontmatter + 触发条件）、按需提示词注入（零沙箱） |
| L2 | `huayu-agent-storage` | `crates/storage` | `types`, `events`, `ports` | `redb`（仅 `OpenExisting`）+ JSONL 追加事件流、CRC 尾恢复、脱敏备份恢复 |
| L2 | `huayu-agent-providers` | `crates/providers` | `types`, `events`, `ports` | `rustls`（`ring` provider, TLS 1.3）+ OpenAI/Anthropic/Gemini/OpenRouter SSE 解码 |
| L2 | `huayu-agent-mcp` | `crates/mcp` | `types`, `events`, `ports` | 标准 MCP Client（Streamable HTTP + Termux-stdio 抽象）、能力协商、工具限流熔断 |
| L2 | `huayu-agent-rpc` | `crates/rpc` | L0 + L1 + `storage`, `providers`, `mcp` | 唯一 `core-rpc` 分发门面、`AuthzPlane` 鉴权栅栏、流式订阅与 `ProblemDetails` 映射 |
| L3 | `huayu-agent-ffi` | `crates/ffi` | `rpc`, `types`, `events` | UniFFI `cdylib`（`libhuayu_agent_core.so`）+ host-only `--features bindgen` CLI |

---

## 2. Layer 0 核心强类型与 `core-events` 状态机（Spine 契约）

### 2.1 `huayu-agent-types` 关键类型

```rust
#![forbid(unsafe_code)]

// 协议与命名空间常量
pub const PROTOCOL_ID: &str = "HuayuAgent/1";
pub const HEADER_PREFIX: &str = "X-HuayuAgent-";
pub const ENV_PREFIX: &str = "HUAYUAGENT_";

// 强新类型 ID（内部均为经过边界解析校验的紧凑 ID，禁裸 String 穿透）
pub struct BotId(String);
pub struct ChatId(String);
pub struct RunId(String);
pub struct TurnId(String);
pub struct ItemId(String);
pub struct DecisionId(String);
pub struct WorkerId(String);
pub struct AutomationId(String);
pub struct ArtifactId(String);
pub struct McpServerId(String);
pub struct SkillId(String);
pub struct CredentialRef(String);      // 仅保存 Keystore 引用键，绝不含密钥原文
pub struct IdempotencyKey(String);     // RFC 8941 引号字段校验，长度 <= 128
pub struct RequestDigest([u8; 32]);    // SHA-256 规范化请求摘要
pub struct NormalizedRelPath(String);  // 拒绝对路径 / ".." / NUL / 反斜杠逃逸

// 三面物理隔离
pub enum AuthzPlane {
    Admin, // 唯一允许 allows_admin_mutation()
    Data,  // 唯一允许 allows_telemetry_read()
    Pair,  // 仅允许桥接/MCP 配对与 Debug API 门禁握手
}

pub struct ScopeTuple {
    pub plane: AuthzPlane,
    pub bot_id: Option<BotId>,
    pub chat_id: Option<ChatId>,
    pub device_id: String,
    pub auth_epoch: u64,
}

// RFC 9457 ProblemDetails（双向脱敏 + 禁用 HTTP 426）
pub struct ProblemDetails {
    pub type_uri: String,
    pub title: String,
    pub status: u16,              // 构造时拦截 426 UpgradeRequired
    pub code: AgentErrorCode,
    pub detail: String,           // 强制脱敏
    pub retryable: bool,          // 4xx 确定性错误恒为 false
    pub user_action: Option<String>,
    pub instance: Option<String>,
}
```

### 2.2 `huayu-agent-events` 核心信封与状态机

- **严格全序水位**：
  - `EventSeq(u64)`：单作用域严格单调递增。
  - `BatchPosition`：`InBatch(u64) | BatchEnd`，枚举声明保证 `InBatch(u64::MAX) < BatchEnd`。
  - `EventCursor { scope_id, stream_incarnation, commit_seq, batch_pos }`。
- **核心穷尽状态机（含直通终态，禁缺失合法终止边）**：
  - `RunState`（终态不可逆：`Completed | Failed | Cancelled`）：
    - `Pending -> Running | Cancelled`
    - `Running -> AwaitingDecision | Completed | Failed | Cancelled`（纯文本无工具/无决策请求直接 `Running -> Completed`）
    - `AwaitingDecision -> Running | Failed | Cancelled`
  - `TurnState`（终态不可逆：`Completed | Failed | Cancelled`）：
    - `Prepared -> Streaming | Failed | Cancelled`
    - `Streaming -> WaitingTools | Completed | Failed | Cancelled`（无 Tool Call 纯文本 SSE 直接 `Streaming -> Completed`）
    - `WaitingTools -> Completed | Failed | Cancelled`（工具结果落盘后本 Turn 结束，由后续新 Turn 承载 `Prepared -> Streaming -> Completed`）
  - `ToolCallState`：`Requested -> Dispatching | Cancelled`、`Dispatching -> Succeeded | Failed | TimedOut | Cancelled`（终态不可逆）。
  - `ItemState`（终态不可逆：`Done | Failed | Cancelled`）：
    - `Draft -> Queued | Cancelled`、`Queued -> Running | Cancelled`
    - `Running -> Blocked | AwaitingDecision | Done | Failed | Cancelled`
    - `Blocked -> Queued | Running | Failed | Cancelled`、`AwaitingDecision -> Running | Failed | Cancelled`
  - `DecisionState`：`Open -> Answered | Expired | Cancelled`（支持单选 `SingleChoice`、多选 `MultiChoice`、推荐项标注 `recommended_option_id`、自定义输入 `allow_custom_text`）。
  - `WorkerState`（终态不可逆：`Completed | Failed | Cancelled`）：
    - `Spawning -> Running | Failed | Cancelled`、`Running -> WaitingParent | Stopping | Completed | Failed | Cancelled`
    - `WaitingParent -> Running | Stopping | Cancelled`、`Stopping -> Completed | Failed | Cancelled`
  - `AutomationState`：`Enabled | Paused | CompletedOnce | ErrorLatched`（`--once` 触发成功后自动转 `CompletedOnce`）。
  - `GracefulStopStage`：`StopAcceptingNewWork -> DrainInflight -> FlushCheckpoints -> Stopped`。

- **事件信封与批次提交元数据（JSONL 单行 WAL 真源）**：
```rust
pub enum CommitMarker {
    Intermediate, // 同批中间帧，单独存在视为未提交
    BatchCommit,  // 同批末帧，整批 CRC 完整且出现此标记才可重放/投影
}

pub struct EventEnvelope {
    pub schema_version: u16,                 // 初始为 1（Expand-Contract 只增可选字段）
    pub scope_id: String,
    pub stream_incarnation: u64,
    pub batch_seq: u64,                      // 单作用域严格单调批次号（同批多帧共享）
    pub seq: EventSeq,                       // 单作用域严格单调事件序号
    pub batch_pos: BatchPosition,            // InBatch(0..k) | BatchEnd
    pub commit_marker: CommitMarker,         // 仅末帧 BatchEnd 置 BatchCommit
    pub idempotency_key: Option<IdempotencyKey>, // 变更入口批次携带，支撑崩溃追平关联
    pub request_digest: Option<RequestDigest>,   // SHA-256 请求摘要，防同键异参冲突
    pub ts_ms: i64,
    pub event_type: String,                  // 如 "run.created", "chat.delta", "decision.requested"
    pub payload: EventPayload,               // tagged enum，按业务域强类型序列化
    pub crc32: u32,                          // 校验前序规范化 JSON 字节
}
```

### 2.3 `huayu-agent-ports` 关键 Port Trait
- `EventLogStore`：追加微批、按游标增量读取、尾部 CRC 校验与截断恢复。
- `StateKvStore`：按表读写强类型快照、幂等记录原子裁决、事务提交。
- `ProviderTransport`：发送流式/非流式模型请求、返回增量 `Stream`、取消立即断连。
- `SecretResolver`：将 `CredentialRef` 瞬时解析为仅驻留内存的 `Zeroizing<String>` 凭据。
- `ArtifactBlobStore`：安全路径写入/读取/计算摘要/导出至系统 SAF。
- `SchedulerWakePort`：将 `Automation` 期望态下发给 Android `AlarmManager`。
- `ForegroundHostPort`：引用计数 `acquire_wakelock` / `release_wakelock` 与 `specialUse` FGS 状态更新。
- `ShizukuBridgePort` / `TermuxBridgePort` / `McpTransportPort`：外部薄桥受控调用（带超时、输出限流与取消）。
- `TelemetrySink`：结构化事件上报（强制脱敏，零密钥与私人正文）。

---

## 3. `redb` 表结构、JSONL 日志与并发锁纪律

### 3.1 `redb` 表定义（文件名：`huayu_agent_state.redb`，日常仅 `OpenExisting`）

| 表名 | Key | Value（版本化序列化字节） | 目的与生命周期 |
| :--- | :--- | :--- | :--- |
| `meta_schema` | `&str`（`"version"` / `"incarnation"`） | `u32` / `u64` | Schema 版本与代际校验（`Expand-Contract` 门禁） |
| `bots` | `&str` (`BotId`) | `BotRecordV1` | Bot 定义、默认模型引用、启用 Skills 列表 |
| `chats` | `&str` (`ChatId`) | `ChatSummaryV1` | 会话摘要、最新 `EventSeq`、归档态 |
| `runs` | `&str` (`RunId`) | `RunProjectionV1` | Run 当前态投影、关联 `ChatId`/`TurnId`/错误码 |
| `items` | `&str` (`ItemId`) | `ItemRecordV1` | 任务卡状态机、父子依赖、优先级与更新时间戳 |
| `decisions` | `&str` (`DecisionId`) | `DecisionRecordV1` | `Needs you` 多题定义、推荐项、答复快照与超时 |
| `workers` | `&str` (`WorkerId`) | `WorkerRecordV1` | 子代理上下文绑定、父 Run 拓扑、并发槽位态 |
| `automations` | `&str` (`AutomationId`) | `AutomationRecordV1` | 触发器（事件/Cron/`--once`）、下次触发时间、最近执行态 |
| `artifacts` | `&str` (`ArtifactId`) | `ArtifactIndexV1` | 类型、相对路径、SHA-256、字节大小、来源 Run |
| `mcp_servers` | `&str` (`McpServerId`) | `McpServerConfigV1` | 端点、鉴权 `CredentialRef`、缓存工具目录、熔断态 |
| `skills_index` | `&str` (`SkillId`) | `SkillManifestV1` | 已索引 Markdown Skill 元数据与内容哈希 |
| `idempotency` | `(plane, key_hash)` | `IdempotencyEntryV1` | `InFlight / Committed / Held` 裁决、请求摘要与过期时间 |
| `event_cursors` | `&str` (`scope_id`) | `CursorWaterMarkV1` | 投影已追平的 `EventSeq` 与 JSONL 字节偏移量 |

### 3.2 JSONL 目录布局
```text
<app_files_dir>/huayu-agent/
├── state/huayu_agent_state.redb          # 唯一投影与控制面库（OpenExisting）
├── events/<scope_id>/segment-0001.jsonl  # 追加事件真源（单段 32 MiB 滚动）
├── artifacts/<artifact_id>/<safe_name>   # 产物实体文件（严格相对路径防逃逸）
├── skills/<skill_id>/SKILL.md            # 本地 Markdown 剧本
└── backups/<backup_id>.tar.zst           # 显式脱敏备份（不含密钥明文）
```

### 3.3 并发锁纪律（零全局大锁）
- **存储单写者 Actor**：`huayu-agent-storage` 对 `redb` 写事务经有界 `mpsc` 命令通道（容量 `256`）在 `spawn_blocking` 专用线程串行化提交，读事务走并发 MVCC 快照读池；**禁止任何 async 函数跨 `.await` 持 `redb` 事务**。
- **按作用域分片的事件 Writer**：每个活跃 `ChatId`/`WorkerId` 独占独立 JSONL writer handle，互不阻塞。
- **按 Run 独立的运行器**：每个活跃 `Run` 拥有独立 Tokio task 与 `CancellationToken`，仅通过有界 `broadcast` / `mpsc` 通知上层，**严禁引入全局单一 `Arc<Mutex<AppState>>`**。
- **锁序约束**：若极少数纯内存注册表需同时读写多表（如级联取消树构建），固定按 `ScopeRegistry -> WorkerTree -> WakeLockCounter` 单向加锁，微秒内释放。

### 3.4 跨介质提交与崩溃恢复协议（JSONL WAL ↔ `redb`）

为防止「并发同键重复创建两个 `RunId`」、「`RunCreated + UserMessage` 已刷入 JSONL 但 `redb` 未提交前崩溃」或「`redb` 提交失败后 `N+1` 越过 `N` 推进水位」，强制执行 **Step 0 -> Step 1 -> Step 2** 与启动/进程内追平门禁：

0. **Step 0 — Pre-WAL 原子幂等预占（杜绝并发双写 JSONL）**：
   - 在向 JSONL 追加**任何帧之前**，先于 `redb` `idempotency` 表（联动内存租约通知表，按 `(plane, key_hash)` 互斥）原子执行预占裁决：
     - **未存在**：原子写入 `InFlight { request_digest, lease_epoch, reserved_ref, expires_at_ms }`，仅赢家获得追加 JSONL 的独占权限；
     - **同键 + 异摘要（`request_digest` 不同）**：立即确定性拒绝 **`409 IDEMPOTENCY_CONFLICT`**，零 JSONL 写入；
     - **同键 + 同摘要 + `InFlight`**：禁止再分配新 `RunId` 或再写 JSONL，直接挂起等待原租约提交完成后返回同一结果；
     - **同键 + 同摘要 + `Committed`**：直接幂等回放已存 `result_ref`，零 JSONL 写入。
   - `InFlight` 预占全程持有，直至 Step 2 原子升格为 `Committed`，或由崩溃/进程内恢复完成对账（见第 3 条）。
1. **Step 1 — JSONL WAL 批次先行落盘（带 `lease_epoch` 栅栏校验）**：
   - 每个作用域维护单调递增的 **`writer_epoch`**（与 `event_cursors` 同生命周期持久化/恢复递增）；所有 Step 1 追加必须经由该作用域的**唯一串行写入点**执行。
   - 写入点追加前原子校验：**作用域未处于 `Frozen` / `Recovering`**，且 **`lease.lease_epoch == scope.writer_epoch`** 且 `idempotency` 表仍持有该 `lease_epoch` 的 `InFlight` 预占；任一不满足立即拒绝（`STALE_LEASE_EPOCH` / `503 SCOPE_RECOVERING`），**零字节写入 JSONL**。
   - 校验通过的变更把全部事件（例如 `RunCreated` + `UserMessage` + `TurnPrepared`）归属同一个单调 `batch_seq`；中间帧标记 `commit_marker = Intermediate`，末帧（`BatchEnd`）标记 `commit_marker = BatchCommit`，并携带 `idempotency_key`、`request_digest` 与 `lease_epoch`。
   - 作用域 Writer 追加整批帧后执行一次 `sync_data()`，确认整批 `crc32` 字节完整落盘。
2. **Step 2 — `redb` 单事务原子提交与严格前驱不变量**：
   - 单写者 Actor 在**同一个 `redb::WriteTransaction`** 内执行以下原子校验与更新：
     1. **严格单调前驱断言**：读取当前作用域水位（空作用域初始 `commit_batch_seq = 0`），强制校验 **`incoming.batch_seq == current_watermark.commit_batch_seq + 1`**；若出现跳号（`> +1`）或重复/回退（`<= current`），**立即中止事务且严禁推进水位**；
     2. 业务投影表更新（如 `chats`、`runs`、`items`、`decisions`、`workers`）；
     3. `event_cursors` 水位推进（`scope_id -> { stream_incarnation, commit_batch_seq = incoming.batch_seq, last_seq, jsonl_offset }`）；
     4. `idempotency` 裁决升格（`(plane, key_hash)` 由 `InFlight` 原子转为 `Committed { request_digest, commit_batch_seq, result_ref }`）。
   - **进程存活期间的提交失败冻结**：若 Step 1 已刷盘批次 `N` 而 Step 2 `tx.commit()` 失败且进程未退出，立即将该 `scope_id` 标记为 **`ScopeHealth::Frozen`（Recovering）**，对后续一切新写入（含并发 `N+1`）立即返回可重试 **`503 SCOPE_RECOVERING`**，直至进程内或重启后的顺序追平成功投影批次 `N` 并清除缺口。
   - 仅当 `tx.commit()` 成功后，`core-rpc` 才向调用方返回成功确认、唤醒 Step 0 的同键等待者，并向 `EventStreamListener` 推送该批事件。
3. **启动与进程内追平门禁（Startup / In-Process Replay Gate）**：
   - 进程启动 `OpenExisting` 后、**开放任何业务 RPC 前**（以及 `Frozen` 作用域执行自愈时），必须先**排空或撤销目标作用域的全部旧写者**：在进程内追平路径中，先递增 `scope.writer_epoch`（`E -> E+1`）并等待作用域串行写入点排空所有持有旧 epoch 的在途句柄（旧租约即时失效，绝不允许在追平后重新写入 JSONL）。
   - 排空完成后，执行顺序 WAL 追平扫描：
     - 校验各段尾部 `crc32`，发现半写行或无 `BatchCommit` 结束标记的残批时，将坏尾字节备份至 `.corrupt-tail` 后截断丢弃（视为事务未提交）。
     - 对比 JSONL 中 `batch_seq > redb.event_cursors.commit_batch_seq` 且末帧含 `commit_marker == BatchCommit` 的完整批次，严格按 `batch_seq == current_watermark.commit_batch_seq + 1` 逐批升序幂等重放，每批仍在单一 `WriteTransaction` 内原子补齐投影、水位与 `idempotency` 记录。
     - **`InFlight` 预占对账规则（仅在旧写者已排空/递增 `writer_epoch` 后执行）**：若 JSONL 中存在对应 `(plane, idempotency_key)` 的已提交批次，**采用首个有效 `BatchCommit` 批次**升格为 `Committed`，拒绝并记录告警一切后续重复或摘要冲突的提交帧；若 JSONL 无对应有效 `BatchCommit`（崩溃或冻结发生在 Step 1 刷盘完成前），安全释放孤立 `InFlight` 租约以允许干净重试（已递增的 `writer_epoch` 保证任何暂停后恢复的旧请求必在串行写入点被栅栏拦截）。
   - 追平完成前，`core-rpc` 拒绝一切业务读写请求（仅放行诊断态 `system.state`，状态标记 `Recovering`）；若遇到 Schema 不兼容或不可恢复损坏，显式返回 `STORAGE_SCHEMA_MISMATCH` / `STORAGE_CORRUPTED`，严禁静默删库。
4. **重试确定性与 DST 故障注入契约**：
   - 重试必然命中 `idempotency` 表：`request_digest` 相同则回放原 `RunId`/结果；摘要不同确定性返回 `409 IDEMPOTENCY_CONFLICT`。
   - `huayu-agent-storage` 必须内置以下三项确定性故障注入测试（DST）：
     1. **Gap/Freeze DST**：批次 `N` 完成 WAL `sync_data()` 后注入 `redb` `tx.commit()` 失败 -> 验证作用域进入 `Frozen` -> 并发请求 `N+1` 被拒（`503 SCOPE_RECOVERING`，水位仍停留在 `N-1`）-> 触发追平后按序重放 `N` 再 `N+1`，零缺口零双投影；
     2. **Concurrent Idempotency + Post-WAL Crash DST**：两路并发提交相同 `(plane, idempotency_key, request_digest)` -> 验证仅一路赢得 `InFlight` 预占并向 JSONL 写入单一 `RunId`，另一路等待并返回同一 `RunId`（异参变体返回 `409` 且零 WAL 写入）；另注入「`InFlight` 已落 `redb` + 批次 `N` 已 `BatchCommit` 落 JSONL 后崩溃」-> 验证恢复采纳首个有效 `BatchCommit` 升格 `Committed` 并拒绝重复冲突提交；
     3. **Stale Lease Fencing Interleaving DST**：请求 B 在 Step 0 预占 `InFlight`（`lease_epoch = E`）后尚未进入 Step 1 时暂停 -> 同作用域批次 `N` 提交失败触发 `Frozen` -> 追平排空旧写者并将 `writer_epoch` 递增至 `E+1`，释放孤立租约 B -> 解冻后同键重试赢得 `E+1` 并成功提交新 `RunId` -> 恢复暂停的旧请求 B -> 验证 B 在串行写入点因 `lease_epoch` 过期被栅栏拦截（`STALE_LEASE_EPOCH`），JSONL 与 `redb` 绝无第二个 `RunId`。

---

## 4. `core-rpc` 完整方法表与错误码（RFC 9457）

### 4.1 统一请求/响应信封
```json
// Request
{
  "protocol": "HuayuAgent/1",
  "requestId": "req_01...",
  "plane": "Data",
  "method": "chat.send",
  "idempotencyKey": "\"idem-001\"",
  "cursor": null,
  "params": {}
}

// Response
{
  "protocol": "HuayuAgent/1",
  "requestId": "req_01...",
  "ok": true,
  "result": {},
  "problem": null,
  "nextCursor": null
}
```

### 4.2 完整方法表（UI / CLI / `debug-api` / 未来 PC 端 100% 共用）

| 域 | 方法名 | 平面 | 幂等键 | 成熟度 | 职责 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| 系统 | `system.capabilities` | `Pair` | 否 | `Stable` | 查询协议版本、提供商、外置桥与保活状态 |
| 系统 | `system.state` | `Data` | 否 | `Stable` | 汇总活跃对话、Run、Decision、Worker 与存储健康态 |
| 系统 | `events.pull` | `Data` | 否 | `Stable` | 按 `EventCursor` 增量拉取 `core-events` 流 |
| 模型/凭据 | `provider.list` / `provider.upsert` / `provider.probe` | `Admin` | 写需 | `Beta` | 配置模型端点的 `CredentialRef`（绝不接受明文落盘） |
| 机器人/会话 | `bot.list` / `bot.upsert` / `chat.list` / `chat.create` | `Admin`/`Data` | 写需 | `Beta` | 管理 Bot 人设与独立会话上下文 |
| 对话核 | `chat.send` | `Data` | **必选** | `Beta` | 发起流式对话与 Tool Loop |
| 对话核 | `run.status` / `run.cancel` / `run.retry` | `Data` | `retry`必选 | `Beta` | 查询进度、取消传播与显式重试（4xx 禁止自动重试） |
| 任务编排 | `item.list` / `item.get` / `item.create` / `item.transition` | `Data` | 写需 | `Beta` | `Item` 任务卡增查与状态机流转 |
| 决策卡 | `decision.list` / `decision.answer` / `decision.cancel` | `Data` | **必选** | `Beta` | `Needs you` 多题单选/多选/推荐/自定义答复 |
| 子代理 | `worker.spawn` / `worker.list` / `worker.send` / `worker.cancel` | `Data` | `spawn`必选 | `Beta` | 并发子代理启动、消息唤醒与级联取消 |
| 自动化 | `automation.list` / `automation.upsert` / `automation.toggle` / `automation.trigger_once` / `automation.runs` | `Admin` | 写需 | `Beta` | 事件 / Cron / `--once` 管理与触发记录 |
| 产物 | `artifact.list` / `artifact.get` / `artifact.read_meta` / `artifact.export` / `artifact.delete` | `Data` | 写需 | `Beta` | 产物索引、内容读取、安全导出与清理 |
| Skills | `skill.list` / `skill.import` / `skill.toggle` | `Admin` | 写需 | `Beta` | Markdown Skills 注册与启停 |
| MCP | `mcp.list` / `mcp.upsert` / `mcp.probe` / `mcp.tools` / `mcp.call_test` | `Admin`/`Pair` | 写需 | `Beta` | 标准 MCP Server 接入、探测与工具目录缓存 |
| 外置桥 | `bridge.shizuku.status` / `bridge.shizuku.exec`、`bridge.termux.status` / `bridge.termux.exec` | `Pair`/`Data` | 写需 | `Experimental` | 外部 Shizuku/Termux 受控命令代理 |
| 备份恢复 | `admin.backup` / `admin.restore` | `Admin` | **必选** | `Beta` | 脱敏快照导出与受校验恢复 |

### 4.3 统一错误码表（`AgentErrorCode`）

| 错误码 | HTTP | `retryable` | 语义 |
| :--- | :--- | :--- | :--- |
| `INVALID_ARGUMENT` | 400 | `false` | 边界参数解析失败（确定性零重试） |
| `UNAUTHENTICATED` | 401 | `false` | 凭据缺失或 Debug Token 失效 |
| `PERMISSION_DENIED` | 403 | `false` | 违反 `AuthzPlane` 隔离或路径越权 |
| `NOT_FOUND` | 404 | `false` | 目标资源/游标作用域不存在 |
| `IDEMPOTENCY_CONFLICT` | 409 | `false` | 同 `IdempotencyKey` 对应不同 `RequestDigest` |
| `INVALID_STATE_TRANSITION` | 409 | `false` | 状态机非法跃迁（如终态再转运行） |
| `CURSOR_OUT_OF_RANGE` | 410 | `false` | 游标代际不匹配或超出保留窗口，需重置 |
| `RATE_LIMITED` | 429 | `true` | 提供商/MCP 限流，遵守 `Retry-After` 退避 |
| `PROVIDER_DETERMINISTIC_4XX` | 422 | `false` | 上游确定性 4xx（硬禁止重试） |
| `PROVIDER_UNAVAILABLE` | 502 | `true` | 上游 5xx 或瞬时断连，可有限指数退避 |
| `STORAGE_SCHEMA_MISMATCH` | 500 | `false` | `redb` Schema 高于当前客户端（禁静默删库） |
| `STORAGE_CORRUPTED` | 500 | `false` | CRC/校验异常，需显式走备份恢复 |
| `BRIDGE_UNAVAILABLE` | 503 | `true` | 外部 Shizuku/Termux 未安装或未授权 |
| `SCOPE_RECOVERING` | 503 | `true` | 作用域处于 `Frozen`/追平状态（拒绝新写直至顺序补齐缺口） |
| `INTERNAL_ERROR` | 500 | `false` | 未预期内部故障（脱敏返回，禁裸栈） |

---

## 5. UniFFI 绑定契约面（`huayu-agent-ffi`）

- 对齐 `HuayuOS` Proven 模式：`uniffi.toml` 指定 Kotlin 包名 `uniffi.huayu_agent_core`、`cdylib_name = "huayu_agent_core"`。
- **Host-only feature 隔离**：`bindgen = ["uniffi/cli", "uniffi/cargo-metadata"]` 与 `src/bin/uniffi-bindgen.rs` 仅在宿主机 Release 编译，绝不编入 `libhuayu_agent_core.so`。
- **最小暴露面**（仅 1 个核心对象 + 2 个回调接口，彻底避免频繁变更 Kotlin ABI）：

```rust
#[uniffi::export(callback_interface)]
pub trait EventStreamListener: Send + Sync {
    fn on_events_json(&self, batch_json: String);
    fn on_stream_closed(&self, reason_json: String);
}

#[uniffi::export(callback_interface)]
pub trait HostBridgeCallback: Send + Sync {
    fn resolve_secret(&self, credential_ref: String) -> Option<String>;
    fn schedule_alarm(&self, automation_id: String, trigger_at_ms: i64);
    fn acquire_wakelock(&self, tag: String) -> u64;
    fn release_wakelock(&self, token: u64);
    fn exec_external_bridge(&self, kind: String, payload_json: String) -> String;
}

#[uniffi::export]
impl HuayuAgentEngine {
    #[uniffi::constructor]
    pub fn open(config_json: String, host: Box<dyn HostBridgeCallback>) -> Result<Self, FfiError>;
    pub async fn call_rpc(&self, request_json: String) -> Result<String, FfiError>;
    pub fn subscribe_events(&self, scope_id: String, cursor_json: Option<String>, listener: Box<dyn EventStreamListener>) -> Result<u64, FfiError>;
    pub fn unsubscribe_events(&self, subscription_id: u64);
    pub async fn shutdown(&self);
}
```

---

## 6. Android 原生 12 模块划分（`android/`）

| 模块 | 依赖方向 | 职责与核心纪律 |
| :--- | :--- | :--- |
| `app` | 全部 `feature-*` + `platform-*` + `design-dawn` + `core-bridge` + `debug-api` | `Application` 初始化、单 Activity Compose 导航、`zh-CN`/`en-US` 资源与主题装配、**内置 `HyUpdater` 自更新（官方源 + 可选国内镜像源/自定义源测速切换、强制 SHA-256 与签名指纹校验防投毒、原地保留数据覆盖安装；镜像路由同时复用于 `ModelCatalog` 与 `HyRuntime` 下载）**、**「渠道与账号」中心（官方 Agent CLI `agy/codex/claude/gemini/opencode` 一键引导安装/升级、多账号命名隔离 `HOME` 切换、零抠 Token 实时额度与健康状态看板）** |
| `design-dawn` | 无业务依赖 | 对齐权威控件库 [`DawnUI`](https://dawnui.csuyincs.dpdns.org/) 与 HuayuOS `android-client-v2`：`DawnPalette`、`DawnTypography`、`DawnControls.kt`、`DawnTopBarControls.kt`、`DawnOverlayControls.kt`（统一 Token、弹簧曲线 `cubic-bezier(.34, 1.56, .64, 1)` 与微交互状态机：原地加载/成功/报错按钮、滑块分段器、触感输入框、内联错误条；严禁退回粗糙默认控件或深蓝黑套娃） |
| `core-bridge` | 契约层无业务依赖；运行时层绑定 `uniffi.huayu_agent_core` + `libhuayu_agent_core.so` | 分两子包解耦：`contracts/`（Wave 1 交付 `CoreRpcClient`、`HostBridgePort`、`SecretStore`、`AlarmSchedulerPort`、`WakeLockPort`、`ExternalBridgePort` 契约桩，零 `.so` 依赖）与 `runtime/` + `uniffi/` + `jniLibs/`（Wave 3 交付真实绑定与 Android Keystore AES-GCM 实现） |
| `feature-chat` | `design-dawn`, `core-bridge` | 多模型流式对话、推理块折叠、附件选择、Tool Loop 卡片、取消/重试、**多渠道与每渠道多把命名 Key 池（Keystore `CredentialRef` 零明文、默认端点取自 `models.dev/api.json`、429/额度耗尽自动轮切与协议/渠道自动降级兼容，含 `rd_c*` 默认关闭甜点压缩开关）** |
| `feature-items` | `design-dawn`, `core-bridge` | **`Project` 手机本地开发项目区（对位 WorkBuddy「云电脑」入口位：新建/切换项目、绑定外部工作区目录、挂载项目级规则/Git/编译测试入口）**、`Bot` / **`BotTemplate`（内置顶级 Harness² 多角色编排模板，支持每槽位手动选模型与一键「自动识别填入」，直连权威模型表 `https://models.dev/api.json`：自动填充模型能力/上下文窗口/单次最大输出/定价参考，用户可逐项手动覆盖并支持一键恢复默认；严守只补缺失/托管字段、保留显式值、`revision` 并发校验、过期禁写、`endpointSupport: unverified` 证据边界，禁用 OpenRouter `/api/v1/models` 作为默认源）** / `Chat` 列表、`Item` 任务卡状态机（含**双语 Todo**）、`Needs you` 多题单选/多选/推荐/自定义决策卡 |
| `feature-workers` | `design-dawn`, `core-bridge` | 子代理并发视图、独立上下文抽屉、消息时间线、级联取消确认 |
| `feature-automations` | `design-dawn`, `core-bridge` | 事件 / Cron / `--once` 规则编辑、**动作模式切换（通知模型 / 定时脚本 / 脚本触发模型）**、执行历史、下一次唤醒预览 |
| `feature-artifacts` | `design-dawn`, `core-bridge` | 产物索引列表、Markdown / 代码 / Diff / 图片本地预览与 SAF 导出 |
| `platform-keepalive` | `core-bridge` | `specialUse` Foreground Service、引用计数 `WakeLock`、`AlarmManager` 精准/降级闹钟、Vivo OriginOS 保活引导（**零 `WorkManager`**） |
| `platform-shizuku` | `core-bridge` | **内置 `Hyzuku`（`HyzukuEngine`）免 Root 双模特权模块**：融合无线调试 `uid=2000` TLS 配对客户端 + 官方 `DevicePolicyManager` `Device Owner`（`HyAdminReceiver`，零 `Dhizuku` GPL 源码、零检测外部 Shizuku/Dhizuku App），对外统一实现 `PrivilegePort`，全局持久记住授权 |
| `platform-termux` | `core-bridge` | **统一 `HyExecRouter`（内部全系 `Hy*` 命名）**：`HyShell`（内置 `RustNative` + `nativeLibraryDir` 宽松协议 `.so` 工具池）/ `HySandbox`（`Wasmtime` WASI 能力沙箱，默认零权限 + fuel/内存硬上限）/ `HyVm`（Android 原生 `AVF / pKVM / Gunyah` `crosvm` 真内核 VM + 定制 `HyRuntime` 镜像；**首装不硬塞进 APK，作为首次启动初始化向导推荐步骤**：自动探测 AVF/Gunyah 与空间 → 选官方/国内镜像源一键后台断点续传 + SHA-256 校验，带「先跳过，用时再装」按钮不锁门，跳过后进入 `Projects` 或触发开发任务时原地弹出同一安装卡）/ `HyExtBridge`（可选外接独立 Appine/Termux 兜底，零源码混入、零 AGPL 传染）（**零内置 Ubuntu/proot/QEMU 镜像**） |
| `platform-browser` | `design-dawn`, `core-bridge` | **内置极轻 `HyBrowser`（有头 + 无头双模，零 150MB 外部 Chromium 包）**：复用 Android 系统 `WebView`（共享 Cookie/Session 池）；核心观测与操控直接参照 `orca-chrome-bridge/extension`（`observation.js` 的 `ax-interactive` + `ROLE_ALIAS` + `protected` 密码框脱敏 + `stableRefs` + `maxNodes/maxChars` 硬预算 + `frame-router`/`task-tabs`/`telemetry` 思路），经注入 JS 与 `@JavascriptInterface` 提供 `browser.open`/`tabs`/`snapshot`/`click`/`type`/`press`/`select`/`scroll`/`wait_for`/`eval_js`/`screenshot`/`extract_article`；遇登录/2FA/验证自动切有头 + `Needs you` 交用户接管，绝不硬绕验证 |
| `debug-api` | `core-bridge` | `com.huayu.agent.debug-api` ContentProvider（直通 `core-rpc`、Release 五击+设备凭据门禁、`FrameMetrics` 6 阶段与四维 `SystemMetrics` 采集） |

---

## 7. Windows `pwsh 7` 构建链路（无 `cargo-ndk`，锁定 NDK `28.2.13676358`）

1. **已核实主机工具链**：
   - `rustc 1.98.0` / `cargo 1.98.0`
   - 已安装 Rust 目标：`aarch64-linux-android`、`armv7-linux-androideabi`、`i686-linux-android`、`x86_64-linux-android`
   - 本机 NDK 目录含 `26.1.10909125`、`28.0.12916984`、`28.2.13676358`；**锁定 `28.2.13676358`**（与 `HuayuOS` `android-client-v2/scripts/build-rust-android.ps1` 1:1 一致，API 26，`0x4000` 16 KB LOAD 对齐）。
2. **直调 NDK LLVM 交叉编译环境变量（无需 `cargo-ndk`）**：
   - `$bin = "$env:LOCALAPPDATA\Android\Sdk\ndk\28.2.13676358\toolchains\llvm\prebuilt\windows-x86_64\bin"`
   - `CC_aarch64_linux_android = "$bin\aarch64-linux-android26-clang.cmd"`
   - `AR_aarch64_linux_android = "$bin\llvm-ar.exe"`
   - `CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER = "$bin\aarch64-linux-android26-clang.cmd"`
   - `RUSTFLAGS = "-C link-arg=-Wl,-z,max-page-size=16384"`（确保 Android 15+ 16 KB 页对齐，由 `llvm-readelf -h -l -d` 校验 `AArch64` + `DYN` + `0x4000` + 仅 `libdl/libm/libc` NEEDED）。
3. **快验内循环 vs Release 外循环**：
   - **内循环（秒级反馈）**：
     - 改 Rust 域代码：`cargo check --workspace` + 定向 `cargo test -p <crate> <test_name>`（禁止每改两行就编 `.so`）。
     - 改 Kotlin UI：复用共享 Gradle 队列脚本执行 `:android:feature-*:compileDebugKotlin`。
   - **外循环（发布/真机前）**：
     - 跑 `pwsh -File scripts/build-rust-android.ps1`：① 宿主机编译 `uniffi-bindgen`（`--features bindgen`）→ ② 交叉编译 `aarch64-linux-android` Release `libhuayu_agent_core.so` → ③ `llvm-readelf` 核验 ELF 头/对齐/NEEDED → ④ 生成 Kotlin 绑定拷贝进 `android/core-bridge` → ⑤ 输出 SHA-256 校验。
     - 跑机械门禁：`check_no_sqlite.py` + `check_no_gpl.py` + `check_dag_boundaries.py`。
     - 组装 APK 并执行 `huayu_agent_bench.py` 全场景真机验收（含 120Hz `FrameMetrics`）。

---

## 8. 分期并行施工切片表（Wave 1 -> Wave 2 -> Wave 3）

### Wave 1：契约脊柱、CI 门禁与存储底座（串行起头，小步锁死）

| 切片 | `owned_paths` | 前置 | 验收门禁 | 推荐轨道 |
| :--- | :--- | :--- | :--- | :--- |
| **W1-A 根 Workspace 与 CI 门禁** | `Cargo.toml`, `deny.toml`, `scripts/ci/*` | 无 | `check_no_sqlite.py` / `check_no_gpl.py` / `check_dag_boundaries.py` 自测 exit 0 | `Helium` |
| **W1-B L0 共享契约脊柱** | `crates/types/*`, `crates/events/*`, `crates/ports/*` | W1-A | `#![forbid(unsafe_code)]` 编译通过 + 穷尽状态机单测（含 `Running->Completed`、`Streaming->Completed`、`Failed`、`Cancelled` 直达边）+ `ProblemDetails` 脱敏/禁 426 单测 | `6.3 med` 内核 |
| **W1-C `redb` + JSONL 存储引擎** | `crates/storage/*` | W1-B | `OpenExisting` 拒绝未知版本 + **DST 故障注入必过（① Gap/Freeze：批次 `N` WAL 已刷盘 + `redb` 提交失败 -> 冻结作用域拒收 `N+1` -> 顺序重放 `N` 再 `N+1`；② Concurrent Idempotency + Post-WAL Crash：并发同键仅单 `RunId` 落盘、异参报 `409`、崩溃恢复采纳首个有效 `BatchCommit` 并拒重复冲突）** + 半批无 `BatchCommit` 截断丢弃 + 零 SQLite 扫描 | `6.3 med` 内核 |
| **W1-D Android 骨架、`design-dawn` 与 `core-bridge` 契约桩** | `android/settings.gradle.kts`, `android/build.gradle.kts`, `android/design-dawn/*`, `android/core-bridge/build.gradle.kts`, `android/core-bridge/src/main/kotlin/com/huayu/agent/bridge/contracts/*` | 无 | `compileDebugKotlin` exit 0（零 `.so` 依赖）+ `check_no_sqlite.py` Android 范围通过 + 双语资源基线 | `Helium` 并行 |

### Wave 2：6 大领域核与 L2 适配器（高并发横向展开）

| 切片 | `owned_paths` | 前置 | 验收门禁 | 推荐轨道 |
| :--- | :--- | :--- | :--- | :--- |
| **W2-A 多模型 SSE 与对话核** | `crates/providers/*`, `crates/chat/*` | W1-B | Loopback SSE 集成测试（**必含无 Tool Call 纯文本 SSE `Prepared -> Streaming -> Completed` 与 `Pending -> Running -> Completed` 端到端闭环断言**）+ 上下文裁剪工具配对保护 + **4xx 零重试**断言 | `6.3 med` 内核 |
| **W2-B 编排原语核** | `crates/orchestration/*` | W1-B | `Bot/Chat/Item/Decision` 全状态机转移 + 多题单选/多选/推荐/自定义 + 幂等冲突单测 | `6.3 med` 内核 |
| **W2-C 异步子代理调度核** | `crates/workers/*` | W1-B | 并发槽位背压 + 有界邮箱唤醒 + 级联取消树无残留单测 | `6.3 med` 内核 |
| **W2-D 自动化调度核** | `crates/automations/*` | W1-B | Cron 解析 + `--once` 完成后转 `CompletedOnce` + **双动作校验（`NotifyModel` 唤醒模型 / `RunScript` 零 Token 挂 Termux/Shizuku/MCP 脚本 / `ScriptThenNotify` 条件回灌模型）** + 去重与退避单测 | `Helium` 并行 |
| **W2-E 产物与 Skills 核** | `crates/artifacts/*`, `crates/skills/*` | W1-B | `..`/软链逃逸拦截 + Diff/索引 + Markdown Frontmatter 解析单测 | `Helium` 并行 |
| **W2-F MCP Client 适配器** | `crates/mcp/*` | W1-B | Loopback JSON-RPC 2.0 握手 + 工具目录缓存 + 超时/取消/输出限流单测 | `Helium` 并行 |
| **W2-G Android 外置薄桥与保活** | `android/platform-keepalive/*`, `android/platform-shizuku/*`, `android/platform-termux/*` | W1-D（仅依赖 `core-bridge/contracts` 桩，无 `.so` 环依赖） | `specialUse` FGS + 引用计数 WakeLock 成对释放 + `AlarmManager` 降级 + 零 `WorkManager` + 洁净工作树独立编译通过 | `Helium` 并行 |

### Wave 3：协议门面、FFI、UI 装配与无头验收闭环

| 切片 | `owned_paths` | 前置 | 验收门禁 | 推荐轨道 |
| :--- | :--- | :--- | :--- | :--- |
| **W3-A `core-rpc` 唯一门面** | `crates/rpc/*` | W1-C, W2-A~F | 全部方法表端到端单测 + `AuthzPlane` 越权拦截 + Golden Schema 快照 | `6.3 med` 内核 |
| **W3-B UniFFI + 构建脚本 + `core-bridge` 运行时实现** | `crates/ffi/*`, `scripts/build-rust-android.ps1`, `android/core-bridge/src/main/jniLibs/*`, `android/core-bridge/src/main/java/uniffi/*`, `android/core-bridge/src/main/kotlin/com/huayu/agent/bridge/runtime/*` | W3-A, W1-D | `.so` AArch64 `0x4000` 对齐 + 仅 `libdl/libm/libc` + Kotlin 绑定与 `W1-D` 契约实现编译通过 | `6.3 med` 内核 |
| **W3-C Android 业务特性 UI** | `android/app/*`, `android/feature-chat/*`, `android/feature-items/*`, `android/feature-workers/*`, `android/feature-automations/*`, `android/feature-artifacts/*` | W3-B, W2-G | 零硬编码文案（`zh-CN`/`en-US`）+ **整体布局参考 WorkBuddy，原「云电脑」区域替换为「项目（Projects）」创建与切换入口**，控件 100% 使用 `DawnUI`（`design-dawn`） + 实窗截图视觉验收通过 | `Helium` 并行 |
| **W3-D `debug-api` 与真机 Bench** | `android/debug-api/*`, `scripts/huayu_agent_ctl.py`, `scripts/huayu_agent_bench.py` | W3-B | Release 五击+凭据门禁单测 + 7 个标准场景跑通 + 120Hz `FrameMetrics` 归因落档 | `6.3 med` 内核 |

---

## 9. 反模式避坑清单与边界条件

1. **禁止跨 `.await` 持 `redb` 或 `std::sync::Mutex`**：否则会导致异步运行时死锁与 `Send` 编译失败。
2. **禁止 `uniffi` 绑定层直接暴露 L1 内部结构**：全部收口至 `call_rpc(json)` + `EventStreamListener`，防止每加一个字段就要重排 FFI ABI。
3. **禁止在 `AndroidManifest.xml` 漏写 `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`**：Android 14+ 启动 `specialUse` FGS 会直接抛 `InvalidForegroundServiceTypeException`。
4. **禁止把 `429` 和 `400/401/403/404/422` 混为一谈**：只有 `429`（含 `Retry-After`）与 `5xx`/网络断连允许重试，确定性 4xx 零重试。
5. **禁止以「演示方便」暂存 API Key 到 `redb` 或 `SharedPreferences`**：首版 Day 1 必须通过 `CredentialRef` -> Android Keystore AES-GCM。
6. **禁止在 `build.gradle.kts` 悄悄引入传递性 `androidx.work` / `room` / `media3-database`**：每次加依赖必跑 `check_no_sqlite.py`。
7. **禁止用无头脚本模拟点击代替 `debug-api` 造业务数据**：点击仅用于人工复核或纯视觉/手势压测，状态断言与造样 100% 走 `com.huayu.agent.debug-api`。
