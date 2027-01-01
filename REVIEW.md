# HuayuAgent 冷终审铁闸清单（`REVIEW.md`）

供独立冷审查官逐条核验（中等 `>3` 文件：`Pi 6.3 med`；高危 `unsafe`/FFI/锁/持久化/鉴权/测试门禁按当前封顶从严审）。命中任一 **BLOCK** 项输出 `VERDICT: BLOCK`，附 `file:line`、复现路径与最小修复。

## 一、P0 一票否决红线

1. **零 SQLite / 零 WorkManager**：Rust 禁 `rusqlite`/`libsqlite3-sys`/`sqlite*`/`sqlx-sqlite`；Android 禁 `androidx.room`/`RoomDatabase`/`androidx.work`/`WorkManager`/`media3-database`/`FrameworkSQLiteOpenHelperFactory` 与 `.sqlite`/`.db`/`-wal`/`-shm`；`check_no_sqlite.py` 必过。
2. **合规与隔离**：禁引用禁用仓 `rikka` 任何代码/包名/路径；禁 GPL/AGPL/SSPL 依赖（`deny.toml`、`check_no_gpl.py`）；禁在日志/`redb`/JSONL/备份/`ProblemDetails` 泄露明文凭据；`Hyzuku` 禁检测外部 Shizuku/Dhizuku App、禁拷贝 Dhizuku GPL 源码。
3. **薄宿主边界**：`HyExecRouter` 仅允许 `HyShell` / `HySandbox`（`Wasmtime` WASI 默认零权限 + fuel/内存上限）/ `HyVm`（系统 `AVF/pKVM` `crosvm`）/ `HyExtBridge`（外部独立 App 零源码耦合）；禁内置 Ubuntu/proot/QEMU 镜像、完整浏览器、角色卡/酒馆。
4. **安全、门禁与数据**：`com.huayu.agent.debug-api` 在 Release 下必验「五击 + 设备凭据」双门禁；禁未授权 `adb/pm uninstall` 或 `pm clear`；路径接口必防 `..`/软链逃逸；日常 `redb` 仅 `OpenExisting`（禁静默删库重建）。
5. **DAG 与 `unsafe`**：L0（`types`/`events`/`ports`）必 `#![forbid(unsafe_code)]` 且零 DB/HTTP/OS/异步依赖；`unsafe` 仅限 `huayu-agent-ffi` 内 UniFFI 生成码；禁反向/循环依赖，禁绕过 `core-rpc`。

## 二、P1 核心并发、可靠性、测试接口与 UI

1. **并发与资源**：禁跨 `.await` 持同步锁或 `redb` 事务；禁全局 `Arc<Mutex<AppState>>`；取消父 `Run`/`Worker`/SSE/MCP 时级联传播并成对释放 `WakeLock`；WAL 严守单调 `batch_seq` + `writer_epoch` 租约栅栏与 Step 0 Pre-WAL 幂等预占。
2. **重试与错误**：确定性 4xx（`400/401/403/404/422`）**零重试**；错误统一映射 RFC 9457 `ProblemDetails`（双向脱敏、无裸堆栈、禁 HTTP `426`）。
3. **保活与定时任务**：FGS 必声明 `foregroundServiceType="specialUse"` + `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`；支持 `AlarmManager` 降级与 Vivo 保活引导；定时任务覆盖 `NotifyModel`/`RunScript`/`ScriptThenNotify`；禁主线程做 `redb`/IO/同步 FFI。
4. **无头测试与全局权限**：新核心能力必同步暴露 `core-rpc` 与 `debug-api`；`huayu_agent_bench.py` 启用设备独占锁、脱敏独立日志、急停与断点。文件/特权遵循 `全局默认 -> 项目可选覆写` 持久存储（授一次免反复弹窗）。
5. **`DawnUI`、WorkBuddy 布局与防假完工**：整体布局对齐 **WorkBuddy**（原云电脑位做 `Projects` 本地开发工作区）；控件强制使用 [`DawnUI`](https://dawnui.csuyincs.dpdns.org/)（`DawnControls.kt`/`DawnTopBarControls.kt`/`DawnOverlayControls.kt`，弹簧 `cubic-bezier(.34,1.56,.64,1)`、原地态按钮/滑块/输入框/错误条，禁深蓝黑套娃与裸异常栈）；`zh-CN/en-US` 双语零硬编码；禁 `utils/common/helper/manager/misc`；新增接口/导出须端到端真接线。
6. **构建与门禁**：锁定 NDK `28.2.13676358`（API 26，`0x4000` 对齐，仅 `libdl/libm/libc`）；`rustfmt`、`clippy`、定向 `cargo test` 及 `scripts/ci/gate.py` 退出码必为 `0`。
