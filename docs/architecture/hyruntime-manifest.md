# HyRuntime 镜像清单与构建规范（`docs/architecture/hyruntime-manifest.md`）

`HyRuntime` 是面向 Android `AVF / pKVM` (`crosvm`) 的独立可下载 **Alpine Linux `aarch64` 客体根文件系统镜像**，**严禁打入 APK**（零 GPL/AGPL 代码随包分发）。本文档定义 `manifest.json` 精确契约、镜像源布局、构建与本地 HTTP Range 验证命令、SHA-256 校验链路及发布清单。

---

## 1. `manifest.json` 精确 Schema

字段名与校验规则严格对齐 [`HyRuntimeInstaller.kt`](../../android/platform-termux/src/main/kotlin/com/huayu/agent/platform/exec/HyRuntimeInstaller.kt) 中的 `HyRuntimeManifest`（扁平 JSON 对象，不含多余字段）：

| 字段名 | 类型 | 校验约束（与 Kotlin 端 1:1 一致） | 示例 |
| :--- | :--- | :--- | :--- |
| `version` | `string` | `^[A-Za-z0-9][A-Za-z0-9._+-]{0,63}$` | `"0.1.0"` |
| `arch` | `string` | `^[A-Za-z0-9][A-Za-z0-9._-]{0,31}$`，默认 `"arm64-v8a"` | `"arm64-v8a"` |
| `compressedSizeBytes` | `integer` | `> 0`（输出 `.tar.gz` 文件字节数） | `3842104` |
| `extractedSizeBytes` | `integer` | `> 0`（归档内全部常规文件未压缩字节总和） | `9415820` |
| `sha256Hex` | `string` | `^[0-9a-f]{64}$`（输出 `.tar.gz` 的小写 SHA-256） | `"e3b0c442..."` |
| `relativePath` | `string` | 非空相对路径，禁前导 `/` 或 `\`、禁 `\`/`\u0000`/`:`、禁 `.`/`..` 段，每段匹配 `^[A-Za-z0-9][A-Za-z0-9._-]*$` | `"hyruntime-0.1.0-arm64-v8a.tar.gz"` |

### 示例输出（`dist/manifest.json`）

```json
{
  "version": "0.1.0",
  "arch": "arm64-v8a",
  "compressedSizeBytes": 3842104,
  "extractedSizeBytes": 9415820,
  "sha256Hex": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
  "relativePath": "hyruntime-0.1.0-arm64-v8a.tar.gz"
}
```

### `dist/` 产物布局与 `relativePath` 约定

```text
dist/
├── hyruntime-<version>-arm64-v8a.tar.gz
├── hyruntime-<version>-arm64-v8a.tar.gz.sha256
└── manifest.json
```

- **默认扁平布局**：`relativePath` 为 `hyruntime-<version>-arm64-v8a.tar.gz`，直接适配本地 `serve_local_mirror.py --dir dist` 与带版本标签的 GitHub Releases `baseUrl`（例如 `https://github.com/huayu-agent/hyruntime/releases/download/v0.1.0`）。
- **可选前缀布局**：构建时传入 `--relative-path-prefix v0.1.0`，可将 `relativePath` 生成为 `v0.1.0/hyruntime-0.1.0-arm64-v8a.tar.gz`，直接拼接 `HyRuntimeMirrorResolver.DEFAULT_OFFICIAL_BASE_URL`（`https://github.com/huayu-agent/hyruntime/releases/download`）。

---

## 2. 官方源与国内镜像布局

### 2.1 上游 Alpine Linux `minirootfs` 构建源

构建脚本拉取路径模板：`<mirror>/v<major>.<minor>/releases/aarch64/alpine-minirootfs-<alpine-version>-aarch64.tar.gz` 及其同名 `.sha256` 校验文件。

| 类型 | 镜像 `baseUrl` | 说明 |
| :--- | :--- | :--- |
| 官方源（默认） | `https://dl-cdn.alpinelinux.org/alpine` | Alpine 官方 CDN（强制 HTTPS） |
| 国内镜像 | `https://mirrors.tuna.tsinghua.edu.cn/alpine` | 清华大学 TUNA 开源镜像站（强制 HTTPS） |

### 2.2 下游 `HyRuntime` 客户端分发源（`HyRuntimeMirrorResolver`）

| 分类 | `baseUrl` | 安全策略 |
| :--- | :--- | :--- |
| `Official` | `https://github.com/huayu-agent/hyruntime/releases/download` | 强制 HTTPS，禁凭据与 `..` 段 |
| `ChinaMirror` | `https://ghproxy.net/https://github.com/huayu-agent/hyruntime/releases/download` | 强制 HTTPS，手动校验每一跳重定向防降级 |
| `Custom`（远端） | 用户自定义 `https://...` CDN 或对象存储 | 强制 HTTPS |
| `Custom`（本机回环） | `http://127.0.0.1:8787` / `http://localhost:8787` / `http://[::1]:8787` | 仅限回环地址允许明文 HTTP，供 `adb reverse` 真机联调 |

---

## 3. 可复现构建与本地 HTTP Range 联调（`pwsh 7`）

全部脚本为纯 Python 3.11+ 标准库实现，采用**流式 `tar -> tar` 重打包**（不解包至宿主机磁盘），天然兼容 Windows `pwsh 7` / macOS / Linux，并固定 `gzip mtime=0` 与注入条目 `source_date_epoch` 保证字节级可复现。

```powershell
# 1) 离线自检（合成 minirootfs、SHA-256 往返校验、可复现性断言、零网络依赖）
python -B scripts/hyruntime/build_hyruntime.py --self-test

# 2) 官方源真实构建
python -B scripts/hyruntime/build_hyruntime.py --build --version 0.1.0 --alpine-version 3.21.3 --out-dir dist

# 3) 国内 TUNA 镜像构建（可选缓存目录）
python -B scripts/hyruntime/build_hyruntime.py --build --mirror https://mirrors.tuna.tsinghua.edu.cn/alpine --cache-dir .cache/alpine --out-dir dist

# 4) 校验已有产物
python -B scripts/hyruntime/build_hyruntime.py --verify-manifest dist/manifest.json

# 5) 启动本地 HTTP Range 镜像服务（支持 206 Partial Content / 416 / Accept-Ranges: bytes）
python -B scripts/hyruntime/serve_local_mirror.py --self-test
python -B scripts/hyruntime/serve_local_mirror.py --dir dist --host 127.0.0.1 --port 8787

# 6) 真机 USB 回环联调（另一终端）
adb reverse tcp:8787 tcp:8787
```

> **局域网提示**：若真机不走 `adb reverse` 而直接通过 Wi-Fi 局域网访问宿主机 IP，请在 `serve_local_mirror.py` 前置 HTTPS 反向代理（如受信任证书的 Caddy/Nginx），因为 `HyRuntimeMirrorResolver` 仅对回环主机放行明文 `http://`。

---

## 4. 客体首启引导脚本（`usr/local/bin/hyagent-guest-init`）

构建阶段在镜像内注入可执行脚本 `usr/local/bin/hyagent-guest-init`（模式 `0755`、POSIX `/bin/sh`）并预建以下目录：

- `/opt/hyagent`（运行时根目录）
- `/opt/hyagent/bin`（用户侧扩展 CLI 目录）
- `/opt/hyagent/homes`（多账号隔离 `HOME` 根目录，每个 `<account>` 目录权限 `0700`）
- `/opt/hyagent/state`（初始化状态戳与并发锁目录）

首次启动执行行为：

1. 校验并创建 `/opt/hyagent/homes/<account>`（防路径穿越）。
2. 可选通过 `--apk-mirror <https-url>` 或 `HYAGENT_APK_MIRROR` 切换客体 APK 镜像源（强制 HTTPS）。
3. 通过 `apk add --no-cache` 安装：`bash`、`git`、`curl`、`ca-certificates`、`python3`、`nodejs`、`npm`、`openssh-client`，随后执行 `update-ca-certificates`。
4. 写入 `/opt/hyagent/state/guest-init.done` 避免重复安装（传 `--force` 或 `HYAGENT_FORCE_INIT=1` 可强制重跑）。

---

## 5. SHA-256 端到端校验流程

```mermaid
flowchart LR
    A["官方/国内 HTTPS Alpine 镜像<br/>minirootfs + .sha256"] -->|"1. 下载并比对 .sha256"| B["build_hyruntime.py<br/>流式注入 hyagent-guest-init"]
    B -->|"2. gzip mtime=0 重打包"| C["dist/hyruntime-*.tar.gz<br/>+ .sha256 + manifest.json"]
    C -->|"3. 发布至 GitHub Releases / CDN"| D["HyRuntimeInstaller (Android)<br/>断点续传 Range 206"]
    D -->|"4. 流式 SHA-256 常量时间比对"| E{"校验通过?"}
    E -- "是" --> F["原子 rename + 落盘 hyruntime-metadata.json"]
    E -- "否" --> G["立即删除暂存文件与 .part<br/>回退下一个镜像源"]
```

- 任一环节校验失败均 **Fail Closed**：构建端立即删除未过校验的上游包；客户端立即删除暂存文件与 `.part` 断点文件并尝试下一镜像源。
- 镜像源切换与重定向全程禁止 HTTPS → 明文 HTTP 降级。

---

## 6. 发布上传清单（GitHub Releases / CDN）

1. **构建前检查**：确认 `python -B scripts/hyruntime/build_hyruntime.py --self-test` 与 `python -B scripts/ci/gate.py` 均通过（4/4）。
2. **执行构建**：使用 `--build` 生成目标版本 `dist/hyruntime-<version>-arm64-v8a.tar.gz`、`dist/hyruntime-<version>-arm64-v8a.tar.gz.sha256`、`dist/manifest.json`。
3. **独立复核**：运行 `--verify-manifest dist/manifest.json`，并在干净环境复现一次比对 `sha256Hex` 一致。
4. **上传 Release 资产**：创建标签 `v<version>`，上传上述 3 个文件（若同步 CDN/国内镜像，保持 `relativePath` 目录层级完全一致）。
5. **端到端验证**：确认公网 URL 与国内镜像均返回 `Accept-Ranges: bytes` 且支持 `Range: bytes=0-1023` 返回 `206 Partial Content`。
6. **客户端清单更新**：仅在验证通过后更新应用侧引用的 `HyRuntimeManifest` 版本号、`compressedSizeBytes`、`extractedSizeBytes` 与 `sha256Hex`。
7. **合规确认**：确认 APK 内未打入任何 rootfs 二进制或 GPL/AGPL 源码；`HyRuntime` 仅作为独立下载镜像分发。
