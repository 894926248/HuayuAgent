"""Reproducible HyRuntime arm64-v8a image builder and manifest generator (Python 3.11+, stdlib only).

Downloads an official Alpine Linux aarch64 minirootfs tarball and its `.sha256` checksum
from an HTTPS mirror, verifies SHA-256 before reading, injects `hyagent-guest-init` and
`/opt/hyagent` directories via streaming tar-to-tar repack (no host extraction, safe and
reproducible on Windows pwsh 7 / macOS / Linux), and emits:
  - <out-dir>/hyruntime-<version>-arm64-v8a.tar.gz
  - <out-dir>/hyruntime-<version>-arm64-v8a.tar.gz.sha256
  - <out-dir>/manifest.json (exact HyRuntimeManifest schema)
"""
from __future__ import annotations

import argparse
import gzip
import hashlib
import io
import json
import os
from pathlib import Path, PurePosixPath
import re
import sys
import tarfile
import tempfile
import urllib.error
import urllib.parse
import urllib.request

sys.dont_write_bytecode = True

DEFAULT_VERSION = "0.1.0"
DEFAULT_ALPINE_VERSION = "3.21.3"
DEFAULT_ARCH = "arm64-v8a"
DEFAULT_OFFICIAL_MIRROR = "https://dl-cdn.alpinelinux.org/alpine"
CHINA_TUNA_MIRROR = "https://mirrors.tuna.tsinghua.edu.cn/alpine"
DEFAULT_OUT_DIR = Path("dist")
DEFAULT_SOURCE_DATE_EPOCH = 0
DEFAULT_TIMEOUT_SEC = 60
MAX_REDIRECTS = 5
STREAM_CHUNK_BYTES = 64 * 1024

# Exact validation rules matching HyRuntimeManifest in HyRuntimeInstaller.kt.
VERSION_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._+-]{0,63}$")
ARCH_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,31}$")
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
PATH_SEGMENT_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]*$")
ALPINE_VERSION_RE = re.compile(r"^(\d+\.\d+)\.\d+(?:_[a-z]+\d+)?$")
SHA256_LINE_RE = re.compile(r"^([0-9a-fA-F]{64})\s+\*?([^\r\n]+?)\s*$")

ARCH_TO_ALPINE: dict[str, str] = {
    "arm64-v8a": "aarch64",
}

LOOPBACK_HOSTS = frozenset({"localhost", "127.0.0.1", "::1", "[::1]"})

GUEST_INIT_PATH = "usr/local/bin/hyagent-guest-init"
GUEST_INIT_DIRS: tuple[str, ...] = (
    "opt/hyagent",
    "opt/hyagent/bin",
    "opt/hyagent/homes",
    "opt/hyagent/state",
)

# First-boot bootstrap script executed inside the Alpine aarch64 guest rootfs.
# Uses POSIX /bin/sh (busybox ash) because bash is installed by this script on first boot.
GUEST_INIT_SCRIPT = """#!/bin/sh
set -eu

HYAGENT_ROOT="/opt/hyagent"
HYAGENT_BIN_DIR="${HYAGENT_ROOT}/bin"
HYAGENT_HOMES_DIR="${HYAGENT_ROOT}/homes"
HYAGENT_STATE_DIR="${HYAGENT_ROOT}/state"
STAMP_FILE="${HYAGENT_STATE_DIR}/guest-init.done"
LOCK_DIR="${HYAGENT_STATE_DIR}/.guest-init.lock"

REQUIRED_PACKAGES="bash git curl ca-certificates python3 nodejs npm openssh-client"

FORCE_INIT="${HYAGENT_FORCE_INIT:-0}"
APK_MIRROR="${HYAGENT_APK_MIRROR:-}"
ACCOUNT_ID="${HYAGENT_ACCOUNT_ID:-default}"

while [ $# -gt 0 ]; do
    case "$1" in
        --force)
            FORCE_INIT=1
            shift
            ;;
        --account)
            [ $# -ge 2 ] || { echo "hyagent-guest-init: --account requires a value" >&2; exit 2; }
            ACCOUNT_ID="$2"
            shift 2
            ;;
        --apk-mirror)
            [ $# -ge 2 ] || { echo "hyagent-guest-init: --apk-mirror requires a URL" >&2; exit 2; }
            APK_MIRROR="$2"
            shift 2
            ;;
        --help|-h)
            echo "Usage: hyagent-guest-init [--force] [--account <id>] [--apk-mirror <https-url>]"
            exit 0
            ;;
        *)
            echo "hyagent-guest-init: unknown option: $1" >&2
            exit 2
            ;;
    esac
done

case "${ACCOUNT_ID}" in
    ""|"."|".."|*/*|*[!A-Za-z0-9._-]*)
        echo "hyagent-guest-init: invalid account id '${ACCOUNT_ID}'" >&2
        exit 2
        ;;
esac

mkdir -p "${HYAGENT_ROOT}" "${HYAGENT_BIN_DIR}" "${HYAGENT_HOMES_DIR}" "${HYAGENT_STATE_DIR}"
chmod 0755 "${HYAGENT_ROOT}" "${HYAGENT_BIN_DIR}" "${HYAGENT_HOMES_DIR}" "${HYAGENT_STATE_DIR}"

ACCOUNT_HOME="${HYAGENT_HOMES_DIR}/${ACCOUNT_ID}"
mkdir -p "${ACCOUNT_HOME}" "${ACCOUNT_HOME}/.config" "${ACCOUNT_HOME}/.local/share" "${ACCOUNT_HOME}/.cache"
chmod 0700 "${ACCOUNT_HOME}"

cleanup_lock() {
    rmdir "${LOCK_DIR}" 2>/dev/null || true
}

if ! mkdir "${LOCK_DIR}" 2>/dev/null; then
    echo "hyagent-guest-init: another initialization is already running" >&2
    exit 75
fi
trap cleanup_lock EXIT INT TERM

if [ -n "${APK_MIRROR}" ]; then
    case "${APK_MIRROR}" in
        https://*)
            clean_mirror="${APK_MIRROR%/}"
            alpine_branch="$(cut -d. -f1,2 /etc/alpine-release 2>/dev/null || true)"
            if [ -z "${alpine_branch}" ]; then
                echo "hyagent-guest-init: unable to determine /etc/alpine-release branch" >&2
                exit 1
            fi
            {
                printf '%s/v%s/main\\n' "${clean_mirror}" "${alpine_branch}"
                printf '%s/v%s/community\\n' "${clean_mirror}" "${alpine_branch}"
            } > /etc/apk/repositories
            ;;
        *)
            echo "hyagent-guest-init: --apk-mirror must use https://" >&2
            exit 2
            ;;
    esac
fi

if [ "${FORCE_INIT}" = "1" ] || [ ! -f "${STAMP_FILE}" ]; then
    echo "hyagent-guest-init: installing guest toolchain packages..."
    # shellcheck disable=SC2086
    apk add --no-cache ${REQUIRED_PACKAGES}
    if command -v update-ca-certificates >/dev/null 2>&1; then
        update-ca-certificates
    fi
    {
        printf 'initialized=1\\n'
        printf 'packages=%s\\n' "${REQUIRED_PACKAGES}"
    } > "${STAMP_FILE}.tmp"
    mv -f "${STAMP_FILE}.tmp" "${STAMP_FILE}"
fi

echo "hyagent-guest-init: ready root=${HYAGENT_ROOT} account_home=${ACCOUNT_HOME}"
"""


def validate_https_or_loopback_url(raw_url: str) -> str:
    """Enforce HTTPS for remote hosts; allow plain HTTP strictly for loopback hosts."""
    trimmed = raw_url.strip()
    if not trimmed:
        raise ValueError("URL must not be blank")
    if any(ord(ch) <= 0x20 or ord(ch) == 0x7F for ch in trimmed):
        raise ValueError("URL must not contain whitespace or control characters")
    parsed = urllib.parse.urlsplit(trimmed)
    scheme = parsed.scheme.lower()
    host = (parsed.hostname or "").lower()
    if not scheme or not host:
        raise ValueError(f"Malformed URL: {trimmed}")
    if parsed.username is not None or parsed.password is not None:
        raise ValueError("URL must not embed credentials")
    if scheme == "https":
        pass
    elif scheme == "http":
        if host not in LOOPBACK_HOSTS:
            raise ValueError(f"Plain HTTP URLs are only allowed for loopback hosts (got '{host}')")
    else:
        raise ValueError(f"Unsupported URL scheme '{scheme}'")
    if "\\" in parsed.path:
        raise ValueError("URL path must not contain backslashes")
    if any(seg == ".." for seg in parsed.path.split("/")):
        raise ValueError("URL path must not contain '..'")
    return trimmed


def validate_relative_path(relative_path: str) -> str:
    """Validate relativePath using the exact constraints from HyRuntimeManifest."""
    if not relative_path or not relative_path.strip():
        raise ValueError("relativePath must not be blank")
    if relative_path.startswith("/") or relative_path.startswith("\\"):
        raise ValueError("relativePath must be relative")
    if "\\" in relative_path or "\x00" in relative_path or ":" in relative_path:
        raise ValueError("relativePath contains forbidden characters")
    segments = relative_path.split("/")
    for seg in segments:
        if seg in ("", ".", "..") or not PATH_SEGMENT_RE.match(seg):
            raise ValueError(f"relativePath contains invalid segment: {seg!r}")
    return relative_path


def validate_manifest(manifest: dict[str, object]) -> dict[str, object]:
    """Validate a manifest dict against the exact HyRuntimeManifest schema."""
    expected_keys = {
        "version",
        "arch",
        "compressedSizeBytes",
        "extractedSizeBytes",
        "sha256Hex",
        "relativePath",
    }
    actual_keys = set(manifest.keys())
    if actual_keys != expected_keys:
        missing = sorted(expected_keys - actual_keys)
        extra = sorted(actual_keys - expected_keys)
        raise ValueError(f"Manifest keys mismatch (missing={missing}, extra={extra})")

    version = manifest["version"]
    arch = manifest["arch"]
    compressed_size = manifest["compressedSizeBytes"]
    extracted_size = manifest["extractedSizeBytes"]
    sha256_hex = manifest["sha256Hex"]
    relative_path = manifest["relativePath"]

    if not isinstance(version, str) or not VERSION_RE.match(version):
        raise ValueError(f"Invalid manifest version: {version!r}")
    if not isinstance(arch, str) or not ARCH_RE.match(arch):
        raise ValueError(f"Invalid manifest arch: {arch!r}")
    if type(compressed_size) is not int or compressed_size <= 0:
        raise ValueError(f"compressedSizeBytes must be a positive integer (got {compressed_size!r})")
    if type(extracted_size) is not int or extracted_size <= 0:
        raise ValueError(f"extractedSizeBytes must be a positive integer (got {extracted_size!r})")
    if not isinstance(sha256_hex, str) or not SHA256_RE.match(sha256_hex):
        raise ValueError("sha256Hex must be exactly 64 lowercase hex characters")
    if not isinstance(relative_path, str):
        raise ValueError("relativePath must be a string")
    validate_relative_path(relative_path)

    return {
        "version": version,
        "arch": arch,
        "compressedSizeBytes": compressed_size,
        "extractedSizeBytes": extracted_size,
        "sha256Hex": sha256_hex,
        "relativePath": relative_path,
    }


def compute_sha256_hex(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as fh:
        while True:
            chunk = fh.read(STREAM_CHUNK_BYTES)
            if not chunk:
                break
            digest.update(chunk)
    return digest.hexdigest()


def parse_sha256_sidecar(text: str, expected_filename: str | None = None) -> str:
    """Parse a standard sha256sum sidecar file and return lowercase 64-char hex."""
    for raw_line in text.splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        match = SHA256_LINE_RE.match(line)
        if not match:
            raise ValueError(f"Invalid SHA-256 sidecar line: {line!r}")
        digest_hex = match.group(1).lower()
        filename = match.group(2).strip()
        if expected_filename is not None:
            if PurePosixPath(filename.replace("\\", "/")).name != expected_filename:
                raise ValueError(
                    f"SHA-256 sidecar filename mismatch: expected {expected_filename!r}, got {filename!r}"
                )
        return digest_hex
    raise ValueError("SHA-256 sidecar file did not contain a valid digest")


def verify_file_sha256(path: Path, expected_sha256_hex: str) -> str:
    expected = expected_sha256_hex.strip().lower()
    if not SHA256_RE.match(expected):
        raise ValueError("Expected SHA-256 must be 64 hex characters")
    actual = compute_sha256_hex(path)
    if actual != expected:
        raise ValueError(f"SHA-256 mismatch for {path.name}: expected {expected}, got {actual}")
    return actual


def _atomic_write_bytes(target: Path, data: bytes) -> None:
    target.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(prefix=f".{target.name}.", suffix=".tmp", dir=target.parent)
    tmp_path = Path(tmp_name)
    try:
        with os.fdopen(fd, "wb") as fh:
            fh.write(data)
            fh.flush()
            os.fsync(fh.fileno())
        os.replace(tmp_path, target)
    except Exception:
        tmp_path.unlink(missing_ok=True)
        raise


def _atomic_write_json(target: Path, payload: dict[str, object]) -> None:
    encoded = (json.dumps(payload, ensure_ascii=True, indent=2) + "\n").encode("utf-8")
    _atomic_write_bytes(target, encoded)


class _StrictRedirectHandler(urllib.request.HTTPRedirectHandler):
    """Prevents HTTPS -> plain HTTP downgrade and caps redirects."""

    def __init__(self, max_redirects: int = MAX_REDIRECTS) -> None:
        super().__init__()
        self._max_redirects = max_redirects
        self._count = 0

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        self._count += 1
        if self._count > self._max_redirects:
            raise urllib.error.HTTPError(
                newurl, code, f"Exceeded maximum redirects ({self._max_redirects})", headers, fp
            )
        resolved = urllib.parse.urljoin(req.full_url, newurl)
        validate_https_or_loopback_url(resolved)
        return super().redirect_request(req, fp, code, msg, headers, resolved)


def download_url_to_file(url: str, dest: Path, timeout_sec: int = DEFAULT_TIMEOUT_SEC) -> None:
    """Stream download from a validated HTTPS (or loopback HTTP) URL atomically to dest."""
    safe_url = validate_https_or_loopback_url(url)
    dest.parent.mkdir(parents=True, exist_ok=True)
    opener = urllib.request.build_opener(_StrictRedirectHandler())
    request = urllib.request.Request(
        safe_url,
        headers={
            "User-Agent": "HuayuAgent-HyRuntimeBuilder/1",
            "Accept-Encoding": "identity",
        },
        method="GET",
    )
    fd, tmp_name = tempfile.mkstemp(prefix=f".{dest.name}.", suffix=".part", dir=dest.parent)
    tmp_path = Path(tmp_name)
    try:
        with opener.open(request, timeout=timeout_sec) as resp, os.fdopen(fd, "wb") as out:
            if resp.status != 200:
                raise RuntimeError(f"Unexpected HTTP {resp.status} downloading {safe_url}")
            while True:
                chunk = resp.read(STREAM_CHUNK_BYTES)
                if not chunk:
                    break
                out.write(chunk)
            out.flush()
            os.fsync(out.fileno())
        os.replace(tmp_path, dest)
    except Exception:
        tmp_path.unlink(missing_ok=True)
        raise


def build_alpine_urls(mirror_base_url: str, alpine_version: str, arch: str) -> tuple[str, str, str]:
    """Return (tarball_filename, tarball_url, sha256_url) for Alpine minirootfs."""
    match = ALPINE_VERSION_RE.match(alpine_version)
    if not match:
        raise ValueError(f"Invalid Alpine version format: {alpine_version!r} (expected e.g. '3.21.3')")
    alpine_arch = ARCH_TO_ALPINE.get(arch)
    if not alpine_arch:
        raise ValueError(f"Unsupported arch {arch!r}; supported: {sorted(ARCH_TO_ALPINE)}")
    branch = f"v{match.group(1)}"
    clean_base = validate_https_or_loopback_url(mirror_base_url).rstrip("/")
    filename = f"alpine-minirootfs-{alpine_version}-{alpine_arch}.tar.gz"
    tarball_url = f"{clean_base}/{branch}/releases/{alpine_arch}/{filename}"
    sha256_url = f"{tarball_url}.sha256"
    validate_https_or_loopback_url(tarball_url)
    validate_https_or_loopback_url(sha256_url)
    return filename, tarball_url, sha256_url


def normalize_tar_path(name: str) -> str:
    """Normalize a tar member path and reject absolute paths or '..' traversal."""
    if "\x00" in name or "\\" in name:
        raise ValueError(f"Unsafe tar member path: {name!r}")
    if name.startswith("/"):
        raise ValueError(f"Absolute tar member path rejected: {name!r}")
    cleaned = name
    while cleaned.startswith("./"):
        cleaned = cleaned[2:]
    cleaned = cleaned.rstrip("/")
    if cleaned in ("", "."):
        return ""
    parts = cleaned.split("/")
    for part in parts:
        if part in ("", ".", ".."):
            raise ValueError(f"Invalid tar member path segment in {name!r}")
    return "/".join(parts)


def _clone_tarinfo(member: tarfile.TarInfo, normalized_name: str) -> tarfile.TarInfo:
    cloned = tarfile.TarInfo(name=normalized_name)
    cloned.type = member.type
    cloned.mode = member.mode
    cloned.uid = member.uid
    cloned.gid = member.gid
    cloned.uname = member.uname
    cloned.gname = member.gname
    cloned.mtime = member.mtime
    cloned.size = member.size if member.isreg() else 0
    cloned.linkname = normalize_tar_path(member.linkname) if member.islnk() else member.linkname
    cloned.devmajor = member.devmajor
    cloned.devminor = member.devminor
    cloned.pax_headers = dict(member.pax_headers) if member.pax_headers else {}
    return cloned


def _make_dir_tarinfo(name: str, mode: int, mtime: int) -> tarfile.TarInfo:
    info = tarfile.TarInfo(name=name)
    info.type = tarfile.DIRTYPE
    info.mode = mode
    info.uid = 0
    info.gid = 0
    info.uname = "root"
    info.gname = "root"
    info.mtime = mtime
    return info


def _make_file_tarinfo(name: str, size: int, mode: int, mtime: int) -> tarfile.TarInfo:
    info = tarfile.TarInfo(name=name)
    info.type = tarfile.REGTYPE
    info.size = size
    info.mode = mode
    info.uid = 0
    info.gid = 0
    info.uname = "root"
    info.gname = "root"
    info.mtime = mtime
    return info


def repack_with_guest_init(
    upstream_tar_gz: Path,
    output_tar_gz: Path,
    source_date_epoch: int = DEFAULT_SOURCE_DATE_EPOCH,
) -> int:
    """Stream-repack upstream Alpine minirootfs tarball with injected hyagent-guest-init.

    Returns extractedSizeBytes (sum of regular file sizes in the emitted archive).
    Does NOT extract files to the host filesystem (safe and cross-platform on Windows).
    """
    output_tar_gz.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(
        prefix=f".{output_tar_gz.name}.",
        suffix=".tmp",
        dir=output_tar_gz.parent,
    )
    tmp_path = Path(tmp_name)
    extracted_size_bytes = 0
    seen_dirs: set[str] = set()
    script_bytes = GUEST_INIT_SCRIPT.replace("\r\n", "\n").encode("utf-8")

    try:
        with (
            os.fdopen(fd, "wb") as raw_out,
            gzip.GzipFile(filename="", mode="wb", fileobj=raw_out, mtime=0, compresslevel=9) as gz_out,
            tarfile.open(fileobj=gz_out, mode="w", format=tarfile.PAX_FORMAT) as tar_out,
            tarfile.open(name=upstream_tar_gz, mode="r:gz") as tar_in,
        ):
            for member in tar_in.getmembers():
                norm_name = normalize_tar_path(member.name)
                if not norm_name:
                    continue
                if norm_name == GUEST_INIT_PATH:
                    # Replaced by our freshly injected hyagent-guest-init below.
                    continue
                if member.isdir():
                    if norm_name in seen_dirs:
                        continue
                    seen_dirs.add(norm_name)
                cloned = _clone_tarinfo(member, norm_name)
                if member.isreg():
                    src_fh = tar_in.extractfile(member)
                    if src_fh is None:
                        raise RuntimeError(f"Unable to read regular tar member: {member.name}")
                    with src_fh:
                        tar_out.addfile(cloned, src_fh)
                    extracted_size_bytes += cloned.size
                else:
                    tar_out.addfile(cloned)

            # Ensure required parent directories for hyagent-guest-init and /opt/hyagent exist.
            required_dirs = (
                "usr",
                "usr/local",
                "usr/local/bin",
                "opt",
                *GUEST_INIT_DIRS,
            )
            for dir_path in required_dirs:
                if dir_path not in seen_dirs:
                    tar_out.addfile(_make_dir_tarinfo(dir_path, mode=0o755, mtime=source_date_epoch))
                    seen_dirs.add(dir_path)

            init_info = _make_file_tarinfo(
                GUEST_INIT_PATH,
                size=len(script_bytes),
                mode=0o755,
                mtime=source_date_epoch,
            )
            tar_out.addfile(init_info, io.BytesIO(script_bytes))
            extracted_size_bytes += len(script_bytes)

        if extracted_size_bytes <= 0:
            raise RuntimeError("Generated HyRuntime tarball has zero extracted bytes")

        with tmp_path.open("rb+") as check_fh:
            check_fh.flush()
            os.fsync(check_fh.fileno())
        os.replace(tmp_path, output_tar_gz)
    except Exception:
        tmp_path.unlink(missing_ok=True)
        raise

    return extracted_size_bytes


def emit_hyruntime_artifacts(
    upstream_tar_gz: Path,
    out_dir: Path,
    version: str,
    arch: str = DEFAULT_ARCH,
    relative_path_prefix: str = "",
    source_date_epoch: int = DEFAULT_SOURCE_DATE_EPOCH,
) -> tuple[Path, Path, Path, dict[str, object]]:
    """Build output tarball, SHA-256 sidecar, and manifest.json from a verified upstream tarball."""
    if not VERSION_RE.match(version):
        raise ValueError(f"Invalid version: {version!r}")
    if not ARCH_RE.match(arch):
        raise ValueError(f"Invalid arch: {arch!r}")

    archive_name = f"hyruntime-{version}-{arch}.tar.gz"
    prefix = relative_path_prefix.strip().strip("/")
    relative_path = f"{prefix}/{archive_name}" if prefix else archive_name
    validate_relative_path(relative_path)

    out_dir.mkdir(parents=True, exist_ok=True)
    output_tar_gz = out_dir / archive_name
    sidecar_path = out_dir / f"{archive_name}.sha256"
    manifest_path = out_dir / "manifest.json"

    extracted_size_bytes = repack_with_guest_init(
        upstream_tar_gz=upstream_tar_gz,
        output_tar_gz=output_tar_gz,
        source_date_epoch=source_date_epoch,
    )
    compressed_size_bytes = output_tar_gz.stat().st_size
    sha256_hex = compute_sha256_hex(output_tar_gz)

    manifest = validate_manifest({
        "version": version,
        "arch": arch,
        "compressedSizeBytes": compressed_size_bytes,
        "extractedSizeBytes": extracted_size_bytes,
        "sha256Hex": sha256_hex,
        "relativePath": relative_path,
    })

    _atomic_write_bytes(sidecar_path, f"{sha256_hex}  {archive_name}\n".encode("ascii"))
    _atomic_write_json(manifest_path, manifest)

    # Mandatory post-write roundtrip verification.
    verify_artifacts(manifest_path, output_tar_gz)
    return output_tar_gz, sidecar_path, manifest_path, manifest


def verify_artifacts(manifest_path: Path, tarball_path: Path | None = None) -> dict[str, object]:
    """Validate manifest.json schema and verify tarball size + SHA-256."""
    raw = json.loads(manifest_path.read_text(encoding="utf-8"))
    if not isinstance(raw, dict):
        raise ValueError("manifest.json must contain a JSON object")
    manifest = validate_manifest(raw)

    if tarball_path is None:
        rel_name = PurePosixPath(str(manifest["relativePath"])).name
        candidate = manifest_path.parent / rel_name
        tarball_path = candidate

    if not tarball_path.is_file():
        raise FileNotFoundError(f"Tarball not found: {tarball_path}")

    actual_size = tarball_path.stat().st_size
    if actual_size != manifest["compressedSizeBytes"]:
        raise ValueError(
            f"Size mismatch for {tarball_path.name}: "
            f"manifest={manifest['compressedSizeBytes']}, actual={actual_size}"
        )

    verify_file_sha256(tarball_path, str(manifest["sha256Hex"]))
    return manifest


def run_build(args: argparse.Namespace) -> int:
    filename, tarball_url, sha256_url = build_alpine_urls(
        mirror_base_url=args.mirror,
        alpine_version=args.alpine_version,
        arch=args.arch,
    )

    def _build_with_work_dir(work_dir: Path, keep_upstream: bool) -> dict[str, object]:
        upstream_tar = work_dir / filename
        upstream_sha = work_dir / f"{filename}.sha256"

        if not (keep_upstream and upstream_sha.is_file()):
            print(f"Downloading checksum: {sha256_url}")
            download_url_to_file(sha256_url, upstream_sha, timeout_sec=args.timeout)
        expected_sha = parse_sha256_sidecar(
            upstream_sha.read_text(encoding="utf-8"),
            expected_filename=filename,
        )

        need_download = True
        if keep_upstream and upstream_tar.is_file():
            try:
                verify_file_sha256(upstream_tar, expected_sha)
                print(f"Using verified cached upstream archive: {upstream_tar}")
                need_download = False
            except ValueError:
                upstream_tar.unlink(missing_ok=True)

        if need_download:
            print(f"Downloading Alpine minirootfs: {tarball_url}")
            download_url_to_file(tarball_url, upstream_tar, timeout_sec=args.timeout)
            try:
                verify_file_sha256(upstream_tar, expected_sha)
            except Exception:
                upstream_tar.unlink(missing_ok=True)
                raise

        output_tar, sidecar, manifest_path, manifest = emit_hyruntime_artifacts(
            upstream_tar_gz=upstream_tar,
            out_dir=args.out_dir,
            version=args.version,
            arch=args.arch,
            relative_path_prefix=args.relative_path_prefix,
            source_date_epoch=args.source_date_epoch,
        )
        print(f"Built:    {output_tar}")
        print(f"Checksum: {sidecar}")
        print(f"Manifest: {manifest_path}")
        print(json.dumps(manifest, ensure_ascii=True, indent=2))
        return manifest

    if args.cache_dir is not None:
        args.cache_dir.mkdir(parents=True, exist_ok=True)
        _build_with_work_dir(args.cache_dir, keep_upstream=True)
    else:
        with tempfile.TemporaryDirectory(prefix="hyruntime-build-") as tmp:
            _build_with_work_dir(Path(tmp), keep_upstream=False)
    return 0


def _create_synthetic_minirootfs(dest: Path, mtime: int = 0) -> None:
    """Create a tiny synthetic Alpine-like minirootfs tar.gz for offline self-tests."""
    files = {
        "etc/alpine-release": b"3.21.3\n",
        "etc/apk/repositories": b"https://dl-cdn.alpinelinux.org/alpine/v3.21/main\n",
        "bin/busybox": b"SYNTHETIC-BUSYBOX-STUB\n",
    }
    with (
        dest.open("wb") as raw_out,
        gzip.GzipFile(filename="", mode="wb", fileobj=raw_out, mtime=0, compresslevel=9) as gz_out,
        tarfile.open(fileobj=gz_out, mode="w", format=tarfile.PAX_FORMAT) as tar_out,
    ):
        for dir_path in ("bin", "etc", "etc/apk"):
            tar_out.addfile(_make_dir_tarinfo(dir_path, mode=0o755, mtime=mtime))
        for path_str, content in files.items():
            mode = 0o755 if path_str.startswith("bin/") else 0o644
            info = _make_file_tarinfo(path_str, size=len(content), mode=mode, mtime=mtime)
            tar_out.addfile(info, io.BytesIO(content))
        sh_link = tarfile.TarInfo(name="bin/sh")
        sh_link.type = tarfile.SYMTYPE
        sh_link.linkname = "/bin/busybox"
        sh_link.mode = 0o777
        sh_link.mtime = mtime
        tar_out.addfile(sh_link)
        hl_link = tarfile.TarInfo(name="./bin/ash")
        hl_link.type = tarfile.LNKTYPE
        hl_link.linkname = "./bin/busybox"
        hl_link.mode = 0o755
        hl_link.mtime = mtime
        tar_out.addfile(hl_link)


def _assert_raises(exc_type: type[BaseException], fn, label: str) -> None:
    try:
        fn()
    except exc_type:
        return
    raise AssertionError(f"Expected {exc_type.__name__} for {label}")


def run_self_test() -> int:
    """Offline self-test verifying SHA-256 checks, repack, manifest schema, and reproducibility."""
    with tempfile.TemporaryDirectory(prefix="hyruntime-selftest-") as tmp:
        root = Path(tmp)
        synthetic_tar = root / "alpine-minirootfs-3.21.3-aarch64.tar.gz"
        _create_synthetic_minirootfs(synthetic_tar)

        upstream_sha = compute_sha256_hex(synthetic_tar)
        sidecar_text = f"{upstream_sha}  {synthetic_tar.name}\n"
        parsed_sha = parse_sha256_sidecar(sidecar_text, expected_filename=synthetic_tar.name)
        assert parsed_sha == upstream_sha, "Sidecar SHA-256 roundtrip failed"
        verify_file_sha256(synthetic_tar, parsed_sha)

        # Negative test: mismatched SHA-256 and filename mismatch must fail closed.
        _assert_raises(
            ValueError,
            lambda: verify_file_sha256(synthetic_tar, "0" * 64),
            "tampered upstream sha256",
        )
        _assert_raises(
            ValueError,
            lambda: parse_sha256_sidecar(sidecar_text, expected_filename="other.tar.gz"),
            "sidecar filename mismatch",
        )

        # Negative tests: URL policy and tar traversal protection.
        _assert_raises(
            ValueError,
            lambda: validate_https_or_loopback_url("http://mirror.example.com/alpine"),
            "non-loopback http mirror",
        )
        _assert_raises(
            ValueError,
            lambda: validate_https_or_loopback_url("https://user:pass@mirror.example.com/alpine"),
            "credentials in url",
        )
        validate_https_or_loopback_url("http://127.0.0.1:8787/manifest.json")
        validate_https_or_loopback_url(CHINA_TUNA_MIRROR)
        _assert_raises(ValueError, lambda: normalize_tar_path("../escape"), "tar parent traversal")
        _assert_raises(ValueError, lambda: normalize_tar_path("/etc/passwd"), "tar absolute path")

        # Build twice and verify byte-for-byte reproducibility.
        out_a = root / "dist-a"
        out_b = root / "dist-b"
        tar_a, sidecar_a, manifest_a_path, manifest_a = emit_hyruntime_artifacts(
            upstream_tar_gz=synthetic_tar,
            out_dir=out_a,
            version="0.1.0-test",
            arch=DEFAULT_ARCH,
        )
        tar_b, _, manifest_b_path, manifest_b = emit_hyruntime_artifacts(
            upstream_tar_gz=synthetic_tar,
            out_dir=out_b,
            version="0.1.0-test",
            arch=DEFAULT_ARCH,
        )

        assert manifest_a == manifest_b, "Manifest output must be reproducible"
        assert tar_a.read_bytes() == tar_b.read_bytes(), "Tarball output must be byte-identical"
        assert sidecar_a.read_text(encoding="ascii").startswith(str(manifest_a["sha256Hex"]))

        # Verify injected hyagent-guest-init, /opt/hyagent dirs, and preserved symlink.
        with tarfile.open(tar_a, mode="r:gz") as tf:
            names = set(tf.getnames())
            assert GUEST_INIT_PATH in names, f"Missing {GUEST_INIT_PATH}"
            for required_dir in GUEST_INIT_DIRS:
                assert required_dir in names, f"Missing {required_dir}"
            init_member = tf.getmember(GUEST_INIT_PATH)
            assert init_member.mode == 0o755, f"Expected 0755 mode, got {oct(init_member.mode)}"
            sh_member = tf.getmember("bin/sh")
            assert sh_member.issym() and sh_member.linkname == "/bin/busybox"
            ash_member = tf.getmember("bin/ash")
            assert ash_member.islnk() and ash_member.linkname == "bin/busybox"
            init_content = tf.extractfile(init_member).read().decode("utf-8")
            assert "apk add --no-cache" in init_content
            assert 'HYAGENT_ROOT="/opt/hyagent"' in init_content
            assert 'HYAGENT_HOMES_DIR="${HYAGENT_ROOT}/homes"' in init_content

        # Verify roundtrip check and tampered artifact rejection.
        verified = verify_artifacts(manifest_a_path, tar_a)
        assert verified == manifest_a
        verify_artifacts(manifest_b_path)

        bad_tar = out_a / "bad.tar.gz"
        bad_tar.write_bytes(tar_a.read_bytes()[:-1] + bytes([tar_a.read_bytes()[-1] ^ 0xFF]))
        _assert_raises(ValueError, lambda: verify_artifacts(manifest_a_path, bad_tar), "tampered output tarball")

        # Verify negative manifest schema checks.
        _assert_raises(
            ValueError,
            lambda: validate_manifest({**manifest_a, "relativePath": "../escape.tar.gz"}),
            "manifest traversal relativePath",
        )
        _assert_raises(
            ValueError,
            lambda: validate_manifest({**manifest_a, "sha256Hex": "not-a-hash"}),
            "manifest invalid sha256Hex",
        )
        _assert_raises(
            ValueError,
            lambda: validate_manifest({**manifest_a, "extraField": 1}),
            "manifest unexpected field",
        )

    print(json.dumps({
        "selfTest": "PASS",
        "reproducible": True,
        "manifest": manifest_a,
    }, ensure_ascii=True, indent=2))
    return 0


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Build reproducible HyRuntime arm64-v8a image and manifest.json.",
    )
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--self-test", action="store_true", help="Run offline synthetic build & verification test.")
    mode.add_argument("--build", action="store_true", help="Download Alpine minirootfs and build HyRuntime image.")
    mode.add_argument("--verify-manifest", type=Path, help="Verify an existing manifest.json and its tarball.")

    parser.add_argument("--version", default=DEFAULT_VERSION, help=f"HyRuntime version (default: {DEFAULT_VERSION}).")
    parser.add_argument(
        "--alpine-version",
        default=DEFAULT_ALPINE_VERSION,
        help=f"Alpine Linux minirootfs version (default: {DEFAULT_ALPINE_VERSION}).",
    )
    parser.add_argument("--arch", default=DEFAULT_ARCH, help=f"Manifest target arch (default: {DEFAULT_ARCH}).")
    parser.add_argument(
        "--mirror",
        default=DEFAULT_OFFICIAL_MIRROR,
        help=(
            f"Alpine HTTPS mirror base URL (default: {DEFAULT_OFFICIAL_MIRROR}; "
            f"China mirror example: {CHINA_TUNA_MIRROR})."
        ),
    )
    parser.add_argument("--out-dir", type=Path, default=DEFAULT_OUT_DIR, help="Output directory (default: dist).")
    parser.add_argument(
        "--relative-path-prefix",
        default="",
        help="Optional path prefix for manifest relativePath (e.g. 'v0.1.0').",
    )
    parser.add_argument(
        "--source-date-epoch",
        type=int,
        default=DEFAULT_SOURCE_DATE_EPOCH,
        help="Deterministic mtime epoch for injected entries (default: 0).",
    )
    parser.add_argument("--timeout", type=int, default=DEFAULT_TIMEOUT_SEC, help="HTTP timeout in seconds.")
    parser.add_argument(
        "--cache-dir",
        type=Path,
        default=None,
        help="Optional cache directory for verified upstream Alpine downloads.",
    )
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    if args.self_test:
        return run_self_test()
    if args.verify_manifest is not None:
        manifest = verify_artifacts(args.verify_manifest)
        print(json.dumps({"verified": True, "manifest": manifest}, ensure_ascii=True, indent=2))
        return 0
    return run_build(args)


if __name__ == "__main__":
    raise SystemExit(main())
