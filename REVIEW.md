# HuayuAgent 冷终审铁闸清单（`REVIEW.md`）

本清单供独立冷上下文审查官（中等改动 `>3` 业务文件：`Pi 6.3 medium`；高危改动：`unsafe`/FFI/并发锁/持久化/鉴权/测试门禁：`Pi 6.3 high+`）逐条核验。命中任一 **BLOCK** 项即判定 `VERDICT: BLOCK`，必须附精确 `file:line`、复现路径与最小修复建议。

---

## 一、P0 一票否决红线（命中任一直接 `BLOCK`）

1. **零 SQLite 与零 WorkManager 违规**：
   - 任何 `Cargo.toml` / `Cargo.lock` 引入 `rusqlite`、`libsqlite3-sys`、`sqlite`、`sqlite3-sys`、`sqlite3-src`、`sqlx-sqlite`；
   - 任何 Gradle / Kotlin / Java / `AndroidManifest.xml` 引入 `androidx.room`、`RoomDatabase`、`androidx.work`、`WorkManager`、`media3-database`、`FrameworkSQLiteOpenHelperFactory` 或运行时目录生成 `.sqlite` / `.sqlite3` / `.db` / `-wal` / `-shm`；
   - `scripts/ci/check_no_sqlite.py` 退出码非 `0`。
2. **合规与 `rikka` 隔离违规**：
   - 出现任何对外部禁用仓 `rikka` 的代码、包名、资源、历史或路径引用；
   - `deny.toml` 或依赖树引入 GPL / AGPL / SSPL 等传染性许可证依赖；
   - 构建脚本或代码在日志、`redb`、JSONL、备份清单或 `ProblemDetails` 中泄露明文 API Key / Bearer Token / 私钥。
3. **薄宿主边界失守**：
   - 擅自引入 Ubuntu / proot / Linux 容器、QuickJS / WASM 脚本沙箱、内置完整浏览器或角色卡/酒馆模型。
4. **安全、门禁与真机数据红线**：
   - `com.huayu.agent.debug-api` 在 Release 构建下未校验「五击 + 设备凭据」双门禁即放行；
   - 任何测试/部署脚本包含未经用户当轮明确授权的 `adb uninstall`、`pm uninstall`、`pm clear` 或失败自动卸载重装逻辑；
   - 产物导出/读取接口未拦截 `..`、符号链接逃逸或编码路径变体越权；
   - 常规启动对 `redb` 使用静默删库重建而非 `OpenExisting` 显式报错。
5. **DAG 与 `unsafe` 越界**：
   - Layer 0（`huayu-agent-types`、`events`、`ports`）缺失 `#![forbid(unsafe_code)]` 或引入 DB/HTTP/OS 框架依赖；
   - 业务代码私写 `unsafe`（`unsafe` 仅限 UniFFI 生成代码隔离于 `huayu-agent-ffi`）；
   - 存在逆向依赖、循环依赖或绕过 `core-rpc` 门面直调内部状态。

---

## 二、P1 核心并发、可靠性、测试接口与 UI 质量核验

1. **并发锁与资源安全**：
   - 是否存在跨 `.await` 持有同步 `std::sync::Mutex` / `RwLock` 或 `redb` 读/写事务句柄；
   - 是否引入全局单一 `Arc<Mutex<AppState>>` 上帝锁导致对话流、事件推送与管理操作互相阻塞；
   - 取消父 `Run` / `Worker` / SSE 流 / MCP 调用时，是否及时传播取消令牌并释放网络句柄与 `WakeLock`（引用计数必须成对 `acquire`/`release`，异常分支不泄漏）；
   - JSONL 追加日志是否存在半写损坏无恢复、或 `EventSeq` 回退/重复。
2. **重试纪律与错误建模**：
   - 模型/MCP 返回 `400 / 401 / 403 / 404 / 422` 等确定性 4xx 错误时是否严格**零重试**；
   - 外部错误是否全部映射 RFC 9457 `ProblemDetails`（双向脱敏、无裸堆栈、禁用 HTTP `426 UpgradeRequired`）。
3. **后台保活与 Android 契约**：
   - Foreground Service 是否正确声明 `foregroundServiceType="specialUse"` 及对应 `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`；
   - 是否正确处理 `AlarmManager` 精确/非精确闹钟降级权限与 Vivo OriginOS 保活引导；
   - 是否存在主线程执行 `redb` / 文件 IO / 同步 FFI 调用导致 120Hz 掉帧或 ANR。
4. **一等公民无头测试接口与防瞎测**：
   - 新增核心功能是否同步在 `core-rpc` 与 `com.huayu.agent.debug-api` 暴露可测契约（严禁为测业务数据而编写 UI 盲点脚本）；
   - `huayu_agent_bench.py` 是否启用跨进程设备独占锁、默认脱敏日志、独立落档（滚动保留）、可控急停与断点留现场。
5. **`DawnUI` 质感、双语与防假完工**：
   - `android/design-dawn` 及各 `feature-*` 页面是否严格使用权威控件库 [`DawnUI`](https://dawnui.csuyincs.dpdns.org/) 同源还原的 `DawnControls.kt` / `DawnTopBarControls.kt` / `DawnOverlayControls.kt`（弹簧曲线 `cubic-bezier(.34, 1.56, .64, 1)`、原地加载/成功/报错按钮、滑块分段器、触感输入框、内联错误提示条），严禁退回粗糙默认控件、深蓝黑框套娃、1px 刺眼灰边与大段灰色解释副标题；须验证小屏、横屏、字体放大、长文案、深浅主题、返回手势与触控区域；
   - 所有中文标签、表头、表单名与按钮是否设置合理 `min-width` / 不折行与弹性约束，绝无竖排挤碎或截断；
   - 所有用户可见文案是否落入 `zh-CN` / `en-US` 双语资源（零硬编码裸中文/英文）；
   - 新增函数、配置字段、`core-rpc` 方法、UniFFI 接口与 Gradle 模块是否完成端到端真实接线（严禁死代码、空桩与假单测）；
   - 是否严禁新增或膨胀 `utils`、`common`、`helper`、`manager`、`misc` 类万能垃圾桶模块，单文件是否克制清晰。
6. **构建与验收入口**：
   - Android NDK 版本是否锁定 `28.2.13676358`（API 26），`libhuayu_agent_core.so` ELF `LOAD` 段是否满足 `0x4000`（16 KB）对齐且仅依赖 `libdl/libm/libc`；
   - 改动范围的 `rustfmt --check`、`clippy`、定向 `cargo test`、`check_no_sqlite.py`、`check_no_gpl.py` 与 `check_dag_boundaries.py` 退出码是否真实为 `0`。
