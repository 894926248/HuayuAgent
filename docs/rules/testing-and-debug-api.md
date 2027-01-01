# 一等公民无头测试接口与真机验收规范（`docs/rules/testing-and-debug-api.md`）

`HuayuAgent` 将自动化可测性作为一等公民架构契约：**所有核心业务测试必须经 `com.huayu.agent.debug-api` ContentProvider 直通 `core-rpc`**，严禁依赖坐标盲点屏幕造数据。本规范定义 ContentProvider 协议、安全门禁与 `huayu_agent_bench.py` / `huayu_agent_ctl.py` 验收引擎纪律。

---

## 1. ContentProvider 契约：`com.huayu.agent.debug-api`

- **Authority**：
  - Debug 构建：`com.huayu.agent.debug.debug-api`（导出，供 `adb shell content call` 直调，但受调用方身份/测试会话校验保护）。
  - Release 构建：`com.huayu.agent.debug-api`（默认关闭，仅在用户主动通过「五击 + 设备凭据」解锁后开启限时测试会话）。
- **调用方式**：统一使用 `ContentProvider.call(method, arg, extras)`（单次请求返回结构化 `Bundle` 含 `ok: Boolean`、`statusCode: Int`、`json: String`、`errorProblemJson: String?`）。
- **直通 `core-rpc`**：除纯宿主性能/状态探针（`frame_metrics`、`system_metrics`、`capabilities`）外，全部业务方法零胶水映射至 `core-rpc`，严禁在 `debug-api` 中复制第二套业务逻辑或绕过鉴权栅栏。

### 1.1 必覆盖方法清单

| 方法名 | 映射目标 | 说明 |
| :--- | :--- | :--- |
| `state` | `core-rpc` + 宿主摘要 | 返回当前应用生命周期、活跃 `ChatId`/`RunId`、未决 `Decision` 数、活跃 `Worker` 数、存储健康态 |
| `capabilities` | 宿主 + 核心能力画像 | 返回协议版本 `HuayuAgent/1`、支持模型提供商、MCP/Shizuku/Termux 可用态、保活权限态、`debugApiMode` |
| `chat.send` | `core-rpc: chat.send` | 发起流式或非流式对话（必带 `idempotencyKey`，支持注入 mock/test provider 配置引用） |
| `run.status` | `core-rpc: run.status` | 查询指定 `RunId` 的状态、当前 `Turn`、错误 `ProblemDetails` 与增量事件游标 |
| `item.*` | `core-rpc: item.*` | `item.list` / `item.get` / `item.create` / `item.transition` 任务卡状态机直测 |
| `decision.answer` | `core-rpc: decision.answer` | 提交 `Needs you` 多题单选/多选/推荐项/自定义文本答复并校验幂等 |
| `worker.*` | `core-rpc: worker.*` | `worker.spawn` / `worker.list` / `worker.send` / `worker.cancel`（含级联取消断言） |
| `automation.*` | `core-rpc: automation.*` | `automation.upsert` / `automation.list` / `automation.trigger_once` / `automation.toggle` / `automation.runs` |
| `artifact.*` | `core-rpc: artifact.*` | `artifact.list` / `artifact.get` / `artifact.read_meta` / `artifact.export_check`（脱敏校验） |
| `mcp.*` | `core-rpc: mcp.*` | `mcp.list` / `mcp.probe` / `mcp.tools` / `mcp.call_test` |
| `backup` / `restore` | `core-rpc: admin.backup` / `admin.restore` | 触发脱敏快照导出与受校验恢复演练（严禁覆盖未备份活跃库） |
| `frame_metrics` | Android `FrameMetrics` 采集器 | 支持 `reset` 与 `snapshot`，输出 FPS、掉帧率及 **6 阶段卡顿归因**（`input`、`animation`、`layoutMeasure`、`draw`、`sync`、`gpuCommand`）与 `dominantBottleneck` |
| `system_metrics` | 免 Root 四维体检采集器 | 输出 `pssMb`（含 Java/Native/Graphics 分项及增量 `delta`）、`trafficMb`（`TrafficStats`）、`thermalStatus`、`activeWakeLocks` |

### 1.2 Release 双重安全门禁
1. **五击触发**：用户在设置页连续点击版本号 5 次（`1.5s` 内间隔），仅唤起验证弹窗，不直接开启接口。
2. **设备凭据核验**：强制通过 Android `BiometricPrompt`（`BIOMETRIC_STRONG | DEVICE_CREDENTIAL`）校验机主身份；无锁屏密码设备拒绝开启。
3. **限时令牌与自动关闭**：解锁后生成一次性随机会话 Token（仅驻留内存，默认 TTL 30 分钟，支持一键立即撤销），应用进程重启即失效；所有请求必须匹配 `X-HuayuAgent-Debug-Token`，日志中严禁打印令牌明文。

---

## 2. 宿主机工具链：`huayu_agent_ctl.py` 与 `huayu_agent_bench.py`

### 2.1 分层定位
- **`scripts/huayu_agent_ctl.py`**：底层通道与安全封装——跨进程设备独占锁、ADB 连接与 `content call` 编码、令牌传递、应用版本/签名核对、优雅急停信号。
- **`scripts/huayu_agent_bench.py`**：声明式验收与压测引擎——内置标准场景、自定义 `spec.json` 执行器、断点续跑、120Hz `FrameMetrics` 6 阶段归因、免 Root 四维体检、脱敏日志落档与 A/B `compare`。

### 2.2 七条测试铁律
1. **跨进程设备独占锁防互杀**：引擎启动自动抢占跨进程设备锁；遇 `DEVICE_LOCKED` 排队或查 `lock-status`，**严禁**强抢他人通道或杀他人测试进程。
2. **先探活后执行**：正式场景开始前先调 `capabilities` 与 `state` 探活（进程级 `<=5s` 超时）；离线或版本不匹配即快速失败，**严禁**盲目重跑掩盖环境故障。
3. **按需定向清缓存/隔离测试域**：仅清理测试专用 `scope` 或临时 `ChatId`，**严禁**未获授权执行 `pm clear` / `adb uninstall` 或删除真实用户对话与凭据。
4. **默认脱敏防隐私泄露**：默认开启 `--redact`，对话正文、产物文件名、用户路径与敏感扩展键在报告和日志中自动哈希或掩码脱敏，**严禁**在汇报或日志中裸印明文密钥或私人内容。
5. **独立测试日志落档**：每次运行自动归档至 `%LOCALAPPDATA%\HuayuAgent\test-runs\<YYYYMMDD-HHMMSS>_<scene>_<owner>_<id>\`（含实时追加 `steps.jsonl`、`summary.json`、`diag-slice.log` 与失败/断点截屏，滚动保留 50 份），**严禁**污染生产运行目录。
6. **可控急停、断点留现场与自动熔断**：支持外部 `stop` 在下一步边界优雅退出、支持 `--stop-at` / `--start-at` 断点续跑、支持 `--keep-on-fail` 与 `breakpoint` 冻结手机现场供人工目视、支持 `--max-duration-sec` / `--max-errors` 自动熔断。
7. **汇报精炼**：直接报告 `status (PASS/FAIL/STOPPED/BREAKPOINT)`、关键指标（延迟、FPS、掉帧率、6 阶段主瓶颈、PSS/流量/温控增量）与 `runDir` 路径，绝不倾倒大段原始日志。

---

## 3. 声明式场景规范（`spec.json`）

### 3.1 完整示例
```json
{
  "name": "chat-item-worker-regression",
  "stopOnFail": true,
  "maxDurationSec": 180,
  "maxErrors": 2,
  "steps": [
    { "op": "probe", "assertReady": true },
    { "op": "reset_frame_metrics" },
    { "op": "call", "method": "chat.send", "args": { "prompt": "smoke test", "mockProvider": true }, "saveAs": "run" },
    { "op": "wait", "method": "run.status", "args": { "runId": "${run.runId}" }, "untilField": "state", "eq": "Completed", "timeoutMs": 15000 },
    { "op": "call", "method": "worker.spawn", "args": { "parentRunId": "${run.runId}", "task": "sub-task" }, "saveAs": "wk" },
    { "op": "call", "method": "worker.cancel", "args": { "workerId": "${wk.workerId}", "cascade": true } },
    { "op": "wait", "method": "worker.list", "untilExpr": "all_terminal", "timeoutMs": 5000 },
    { "op": "frame_metrics", "saveAs": "fm" },
    { "op": "assert", "label": "校验120Hz流畅度", "target": "fm", "field": "estimatedFps", "gte": 100 },
    { "op": "assert", "label": "校验无严重PSS泄漏", "target": "system_metrics", "field": "delta.pssMb", "lte": 40 },
    { "op": "breakpoint", "label": "人工目视收尾状态" }
  ]
}
```

### 3.2 积木与操作清单

| 类别 | `op` 与核心参数 |
| :--- | :--- |
| 探活与断言 | `probe`、`assert`（`target`: `last \| state \| frame_metrics \| system_metrics \| <saveAs>`、`field`: 点分路径如 `stages.sync.p90Ms` / `delta.pssMb`、比较符 `eq / ne / lt / lte / gt / gte / contains / exists`） |
| 协议调用 | `call`（`method` 任意 `debug-api` 方法、`args` JSON 对象、`saveAs` 注入 `${<var>.<field>}`） |
| 控制流 | `wait`（轮询超时与退出条件）、`repeat`（`times` + 子 `steps`）、`sleep`、`breakpoint`（`label` 保存 `nextStepIndex` 留现场） |
| 性能与体检 | `reset_frame_metrics`、`frame_metrics`（含 `stages.{input,animation,layoutMeasure,draw,sync,gpuCommand}` 与 `dominantBottleneck`）、`system_metrics`（PSS/Java/Native/Graphics、TrafficStats MB、温控状态、WakeLock 计数） |
| 恢复演练 | `backup`、`restore_verify`（自动断言恢复后事件序号与 `redb` 投影一致） |

### 3.3 常规内置场景与命令速查（`pwsh 7`）

```powershell
# 常规验收场景
python -B scripts/huayu_agent_bench.py preflight --owner <名>
python -B scripts/huayu_agent_bench.py chat_stream --owner <名> --repeat 3
python -B scripts/huayu_agent_bench.py orchestration --owner <名>
python -B scripts/huayu_agent_bench.py workers_cascade --owner <名>
python -B scripts/huayu_agent_bench.py automations_once --owner <名>
python -B scripts/huayu_agent_bench.py artifacts_export --owner <名>
python -B scripts/huayu_agent_bench.py backup_restore --owner <名>

# 声明式自定义回归 + 断点续跑 / 留现场 / 熔断
python -B scripts/huayu_agent_bench.py run --owner <名> --spec <spec.json> --keep-on-fail --max-duration-sec 180
python -B scripts/huayu_agent_bench.py run --owner <名> --spec <spec.json> --stop-at <step或label>
python -B scripts/huayu_agent_bench.py run --owner <名> --spec <spec.json> --start-at <step>

# 急停 / 独立日志检索 / A/B 性能对比 / 查设备锁
python -B scripts/huayu_agent_bench.py stop
python -B scripts/huayu_agent_bench.py logs --limit 10
python -B scripts/huayu_agent_bench.py compare --base <runIdA> --target <runIdB>
python -B scripts/huayu_agent_ctl.py lock-status
```

### 3.4 专属测试日志结构
`%LOCALAPPDATA%\HuayuAgent\test-runs\<YYYYMMDD-HHMMSS>_<scene>_<owner>_<id>\`：
- `steps.jsonl`：逐行实时追加的每步时间线（脱敏参数、耗时、响应摘要、断言结果）
- `summary.json`：最终汇总（`status`、`assertions`、双端指标、`dominantBottleneck`、续跑指针）
- `diag-slice.log`：仅本次时间窗的 Android 脱敏诊断日志与 `core-events` 切片
- `screenshots/`：仅在失败或 `breakpoint` 触发时自动落盘（供人工目视复盘）
