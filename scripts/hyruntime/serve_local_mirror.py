"""Lightweight HTTP Range mirror server for HyRuntime local/LAN testing (Python 3.11+, stdlib only).

Serves `manifest.json`, `hyruntime-*.tar.gz`, and `.sha256` sidecars with full support for:
  - `Accept-Ranges: bytes`
  - `Range: bytes=start-end`, `bytes=start-`, `bytes=-suffix` -> `206 Partial Content`
  - `Content-Range` and exact `Content-Length`
  - `416 Range Not Satisfiable` for out-of-range requests
  - `HEAD` requests and strict directory confinement (no traversal or dotfiles)

Note: `HyRuntimeMirrorResolver` allows plain `http://` strictly for loopback hosts
(`127.0.0.1`, `localhost`, `::1`). For Android device testing over USB, run:
  adb reverse tcp:8787 tcp:8787
and configure custom mirror URL `http://127.0.0.1:8787`.
"""
from __future__ import annotations

import argparse
from functools import partial
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import re
import sys
import tempfile
import threading
import urllib.error
import urllib.parse
import urllib.request

sys.dont_write_bytecode = True

DEFAULT_DIR = Path("dist")
DEFAULT_HOST = "127.0.0.1"
DEFAULT_PORT = 8787
STREAM_CHUNK_BYTES = 64 * 1024

RANGE_HEADER_RE = re.compile(r"^bytes=(\d*)-(\d*)$", re.IGNORECASE)


def parse_byte_range(header: str, file_size: int) -> tuple[int, int] | None:
    """Parse a single RFC 9110 byte range header.

    Returns inclusive `(start, end)` if satisfiable, or `None` if invalid/unsatisfiable.
    """
    match = RANGE_HEADER_RE.match(header.strip())
    if not match:
        return None
    start_str, end_str = match.group(1), match.group(2)
    if not start_str and not end_str:
        return None
    if file_size <= 0:
        return None

    if not start_str:
        # Suffix range: bytes=-N
        suffix = int(end_str)
        if suffix <= 0:
            return None
        start = max(0, file_size - suffix)
        return start, file_size - 1

    start = int(start_str)
    if start >= file_size:
        return None
    if not end_str:
        # Open-ended range: bytes=start-
        return start, file_size - 1

    end = int(end_str)
    if end < start:
        return None
    return start, min(end, file_size - 1)


def guess_content_type(path: Path) -> str:
    name = path.name.lower()
    if name.endswith(".json"):
        return "application/json; charset=utf-8"
    if name.endswith(".tar.gz") or name.endswith(".tgz") or name.endswith(".gz"):
        return "application/gzip"
    if name.endswith(".sha256") or name.endswith(".txt"):
        return "text/plain; charset=utf-8"
    return "application/octet-stream"


def resolve_safe_file(root_dir: Path, raw_path: str) -> Path | None:
    """Resolve a URL path strictly inside root_dir, rejecting traversal and hidden files."""
    parsed = urllib.parse.urlsplit(raw_path)
    decoded = urllib.parse.unquote(parsed.path)
    if "\x00" in decoded or "\\" in decoded:
        return None
    rel = decoded.lstrip("/")
    if not rel:
        return None
    segments = rel.split("/")
    for seg in segments:
        if seg in ("", ".", "..") or seg.startswith("."):
            return None
    resolved_root = root_dir.resolve()
    candidate = (resolved_root / Path(*segments)).resolve()
    try:
        candidate.relative_to(resolved_root)
    except ValueError:
        return None
    if not candidate.is_file():
        return None
    return candidate


class RangeMirrorHandler(BaseHTTPRequestHandler):
    """HTTP request handler supporting byte-range downloads."""

    protocol_version = "HTTP/1.1"

    def __init__(self, *args, root_dir: Path, quiet: bool = False, **kwargs) -> None:
        self._root_dir = root_dir
        self._quiet = quiet
        super().__init__(*args, **kwargs)

    def log_message(self, format: str, *args) -> None:  # noqa: A002
        if not self._quiet:
            super().log_message(format, *args)

    def do_HEAD(self) -> None:  # noqa: N802
        self._serve(send_body=False)

    def do_GET(self) -> None:  # noqa: N802
        self._serve(send_body=True)

    def _send_error_empty(self, status: HTTPStatus, content_range: str | None = None) -> None:
        self.send_response(status)
        if content_range is not None:
            self.send_header("Content-Range", content_range)
        self.send_header("Content-Length", "0")
        self.send_header("Connection", "close")
        self.end_headers()

    def _serve(self, send_body: bool) -> None:
        target = resolve_safe_file(self._root_dir, self.path)
        if target is None:
            self._send_error_empty(HTTPStatus.NOT_FOUND)
            return

        try:
            file_size = target.stat().st_size
        except OSError:
            self._send_error_empty(HTTPStatus.NOT_FOUND)
            return

        content_type = guess_content_type(target)
        range_header = self.headers.get("Range")

        if range_header is not None:
            parsed_range = parse_byte_range(range_header, file_size)
            if parsed_range is None:
                self._send_error_empty(
                    HTTPStatus.REQUESTED_RANGE_NOT_SATISFIABLE,
                    content_range=f"bytes */{file_size}",
                )
                return
            start, end = parsed_range
            length = end - start + 1
            self.send_response(HTTPStatus.PARTIAL_CONTENT)
            self.send_header("Content-Type", content_type)
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Content-Range", f"bytes {start}-{end}/{file_size}")
            self.send_header("Content-Length", str(length))
            self.send_header("Cache-Control", "no-store")
            self.send_header("Connection", "close")
            self.end_headers()
            if send_body:
                self._stream_slice(target, start, length)
            return

        self.send_response(HTTPStatus.OK)
        self.send_header("Content-Type", content_type)
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(file_size))
        self.send_header("Cache-Control", "no-store")
        self.send_header("Connection", "close")
        self.end_headers()
        if send_body:
            self._stream_slice(target, 0, file_size)

    def _stream_slice(self, target: Path, start: int, length: int) -> None:
        remaining = length
        try:
            with target.open("rb") as fh:
                fh.seek(start)
                while remaining > 0:
                    chunk = fh.read(min(STREAM_CHUNK_BYTES, remaining))
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                    remaining -= len(chunk)
        except (BrokenPipeError, ConnectionResetError):
            return


def create_server(root_dir: Path, host: str, port: int, quiet: bool = False) -> ThreadingHTTPServer:
    handler_factory = partial(RangeMirrorHandler, root_dir=root_dir.resolve(), quiet=quiet)
    return ThreadingHTTPServer((host, port), handler_factory)


def run_self_test() -> int:
    """Verify 200, 206 partial range, suffix range, 416, HEAD, and traversal rejection."""
    with tempfile.TemporaryDirectory(prefix="hyruntime-mirror-test-") as tmp:
        root = Path(tmp)
        payload = bytes(range(256))
        (root / "hyruntime-0.1.0-arm64-v8a.tar.gz").write_bytes(payload)
        (root / "manifest.json").write_text('{"version":"0.1.0"}\n', encoding="utf-8")

        server = create_server(root, "127.0.0.1", 0, quiet=True)
        port = server.server_address[1]
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        base = f"http://127.0.0.1:{port}"
        try:
            # 1. Full GET
            with urllib.request.urlopen(f"{base}/hyruntime-0.1.0-arm64-v8a.tar.gz", timeout=5) as resp:
                assert resp.status == 200
                assert resp.headers.get("Accept-Ranges") == "bytes"
                assert int(resp.headers.get("Content-Length", "-1")) == len(payload)
                assert resp.read() == payload

            # 2. Bounded Range: bytes=10-19
            req = urllib.request.Request(
                f"{base}/hyruntime-0.1.0-arm64-v8a.tar.gz",
                headers={"Range": "bytes=10-19"},
            )
            with urllib.request.urlopen(req, timeout=5) as resp:
                assert resp.status == 206
                assert resp.headers.get("Content-Range") == f"bytes 10-19/{len(payload)}"
                assert int(resp.headers.get("Content-Length", "-1")) == 10
                assert resp.read() == payload[10:20]

            # 3. Open-ended Range (matching HyRuntimeInstaller resume): bytes=200-
            req = urllib.request.Request(
                f"{base}/hyruntime-0.1.0-arm64-v8a.tar.gz",
                headers={"Range": "bytes=200-"},
            )
            with urllib.request.urlopen(req, timeout=5) as resp:
                assert resp.status == 206
                assert resp.headers.get("Content-Range") == f"bytes 200-255/{len(payload)}"
                assert int(resp.headers.get("Content-Length", "-1")) == 56
                assert resp.read() == payload[200:]

            # 4. Suffix Range: bytes=-8
            req = urllib.request.Request(
                f"{base}/hyruntime-0.1.0-arm64-v8a.tar.gz",
                headers={"Range": "bytes=-8"},
            )
            with urllib.request.urlopen(req, timeout=5) as resp:
                assert resp.status == 206
                assert resp.headers.get("Content-Range") == f"bytes 248-255/{len(payload)}"
                assert resp.read() == payload[-8:]

            # 5. Unsatisfiable Range -> 416
            req = urllib.request.Request(
                f"{base}/hyruntime-0.1.0-arm64-v8a.tar.gz",
                headers={"Range": "bytes=999-"},
            )
            try:
                urllib.request.urlopen(req, timeout=5)
                raise AssertionError("Expected HTTP 416 for out-of-range request")
            except urllib.error.HTTPError as err:
                assert err.code == 416
                assert err.headers.get("Content-Range") == f"bytes */{len(payload)}"

            # 6. HEAD manifest.json
            req = urllib.request.Request(f"{base}/manifest.json", method="HEAD")
            with urllib.request.urlopen(req, timeout=5) as resp:
                assert resp.status == 200
                assert resp.headers.get("Accept-Ranges") == "bytes"
                assert resp.headers.get("Content-Type", "").startswith("application/json")
                assert resp.read() == b""

            # 7. Path traversal rejected
            assert resolve_safe_file(root, "/../secret") is None
            assert resolve_safe_file(root, "/.hidden") is None
            try:
                urllib.request.urlopen(f"{base}/%2e%2e/secret", timeout=5)
                raise AssertionError("Expected HTTP 404 for encoded traversal")
            except urllib.error.HTTPError as err:
                assert err.code == 404
        finally:
            server.shutdown()
            server.server_close()
            thread.join(timeout=2)

    print(json.dumps({"selfTest": "PASS", "range206": True, "range416": True}, ensure_ascii=True))
    return 0


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Serve HyRuntime artifacts with HTTP Range (206 Partial Content) support.",
    )
    parser.add_argument("--dir", type=Path, default=DEFAULT_DIR, help="Directory to serve (default: dist).")
    parser.add_argument("--host", default=DEFAULT_HOST, help=f"Bind address (default: {DEFAULT_HOST}).")
    parser.add_argument("--port", type=int, default=DEFAULT_PORT, help=f"TCP port (default: {DEFAULT_PORT}).")
    parser.add_argument("--quiet", action="store_true", help="Suppress per-request access logs.")
    parser.add_argument("--self-test", action="store_true", help="Run offline HTTP Range self-test.")
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    if args.self_test:
        return run_self_test()

    root_dir = args.dir.resolve()
    if not root_dir.is_dir():
        print(f"Error: directory does not exist: {root_dir}", file=sys.stderr)
        return 1

    server = create_server(root_dir, args.host, args.port, quiet=args.quiet)
    actual_host, actual_port = server.server_address[:2]
    print(f"Serving {root_dir} at http://{actual_host}:{actual_port}/ (Accept-Ranges: bytes)")
    print(f"Android USB loopback tip: adb reverse tcp:{actual_port} tcp:{actual_port}")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\nStopping local mirror server.")
    finally:
        server.shutdown()
        server.server_close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
