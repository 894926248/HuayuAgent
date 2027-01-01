use crate::config::McpEndpoint;
use crate::error::McpError;
use crate::protocol::SESSION_ID_HEADER;
use huayu_agent_types::{HEADER_PREFIX, PROTOCOL_ID};
use std::fmt;
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{Shutdown, TcpStream, ToSocketAddrs};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};

const MAX_HEADER_BYTES: usize = 64 * 1024;
const MAX_READ_SLICE: usize = 8 * 1024;
const POLL_SLICE: Duration = Duration::from_millis(100);

/// Zeroizing wrapper for transient HTTP `Authorization` header bytes.
pub struct HeaderSecret(Vec<u8>);

impl HeaderSecret {
    /// Builds a `Bearer <token>` header value without retaining unredacted `Debug` output.
    pub fn bearer(token_bytes: &[u8]) -> Self {
        let mut buf = Vec::with_capacity(7 + token_bytes.len());
        buf.extend_from_slice(b"Bearer ");
        buf.extend_from_slice(token_bytes);
        Self(buf)
    }

    /// Exposes the header bytes for immediate socket serialization only.
    pub fn as_bytes(&self) -> &[u8] {
        &self.0
    }
}

impl Drop for HeaderSecret {
    fn drop(&mut self) {
        self.0.fill(0);
        std::hint::black_box(&self.0);
    }
}

impl fmt::Debug for HeaderSecret {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("HeaderSecret([redacted])")
    }
}

struct CancelEntry {
    id: u64,
    hook: Box<dyn FnOnce() + Send>,
}

struct CancelState {
    cancelled: AtomicBool,
    next_id: AtomicU64,
    hooks: Mutex<Vec<CancelEntry>>,
    wake: Condvar,
    wait_lock: Mutex<()>,
}

/// Thread-safe cooperative cancellation token with immediate abort hooks.
#[derive(Clone)]
pub struct CancelToken {
    state: Arc<CancelState>,
}

impl fmt::Debug for CancelToken {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("CancelToken")
            .field("cancelled", &self.is_cancelled())
            .finish()
    }
}

impl Default for CancelToken {
    fn default() -> Self {
        Self::new()
    }
}

impl CancelToken {
    /// Creates a new uncancelled token.
    pub fn new() -> Self {
        Self {
            state: Arc::new(CancelState {
                cancelled: AtomicBool::new(false),
                next_id: AtomicU64::new(1),
                hooks: Mutex::new(Vec::new()),
                wake: Condvar::new(),
                wait_lock: Mutex::new(()),
            }),
        }
    }

    /// Signals cancellation and invokes all registered abort hooks immediately.
    pub fn cancel(&self) {
        if self.state.cancelled.swap(true, Ordering::SeqCst) {
            return;
        }
        let hooks = match self.state.hooks.lock() {
            Ok(mut guard) => std::mem::take(&mut *guard),
            Err(poisoned) => std::mem::take(&mut *poisoned.into_inner()),
        };
        for entry in hooks {
            (entry.hook)();
        }
        self.state.wake.notify_all();
    }

    /// Returns `true` if cancellation has been requested.
    pub fn is_cancelled(&self) -> bool {
        self.state.cancelled.load(Ordering::SeqCst)
    }

    /// Sleeps up to `duration`, waking immediately if cancelled.
    /// Returns `false` if cancelled before `duration` elapsed.
    pub fn wait_timeout(&self, duration: Duration) -> bool {
        if self.is_cancelled() {
            return false;
        }
        let deadline = Instant::now() + duration;
        let mut guard = match self.state.wait_lock.lock() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };
        loop {
            if self.is_cancelled() {
                return false;
            }
            let remaining = deadline.saturating_duration_since(Instant::now());
            if remaining.is_zero() {
                return true;
            }
            guard = match self.state.wake.wait_timeout(guard, remaining) {
                Ok((g, _)) => g,
                Err(poisoned) => poisoned.into_inner().0,
            };
        }
    }

    fn register_hook(&self, hook: Box<dyn FnOnce() + Send>) -> CancelHookGuard {
        let id = self.state.next_id.fetch_add(1, Ordering::Relaxed);
        if self.is_cancelled() {
            hook();
            return CancelHookGuard {
                state: Arc::clone(&self.state),
                id,
                active: false,
            };
        }
        let deferred = {
            let mut guard = match self.state.hooks.lock() {
                Ok(g) => g,
                Err(poisoned) => poisoned.into_inner(),
            };
            if self.is_cancelled() {
                Some(hook)
            } else {
                guard.push(CancelEntry { id, hook });
                None
            }
        };
        if let Some(fire) = deferred {
            fire();
            CancelHookGuard {
                state: Arc::clone(&self.state),
                id,
                active: false,
            }
        } else {
            CancelHookGuard {
                state: Arc::clone(&self.state),
                id,
                active: true,
            }
        }
    }
}

struct CancelHookGuard {
    state: Arc<CancelState>,
    id: u64,
    active: bool,
}

impl Drop for CancelHookGuard {
    fn drop(&mut self) {
        if !self.active {
            return;
        }
        let mut guard = match self.state.hooks.lock() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };
        if let Some(pos) = guard.iter().position(|e| e.id == self.id) {
            guard.swap_remove(pos);
        }
    }
}

/// Outbound transport request issued by `McpClient`.
pub struct TransportRequest {
    pub endpoint: McpEndpoint,
    pub body: Vec<u8>,
    pub session_id: Option<String>,
    pub auth_header: Option<HeaderSecret>,
    pub timeout: Duration,
    pub max_bytes: usize,
    pub accept_sse: bool,
    pub cancel: CancelToken,
    pub is_notification: bool,
}

impl fmt::Debug for TransportRequest {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("TransportRequest")
            .field("endpoint", &self.endpoint)
            .field("body_len", &self.body.len())
            .field("session_id", &self.session_id)
            .field("auth_header", &self.auth_header)
            .field("timeout", &self.timeout)
            .field("max_bytes", &self.max_bytes)
            .field("accept_sse", &self.accept_sse)
            .field("is_notification", &self.is_notification)
            .finish()
    }
}

/// Inbound transport response returned to `McpClient`.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct TransportResponse {
    pub status: u16,
    pub content_type: Option<String>,
    pub session_id: Option<String>,
    pub retry_after_ms: Option<u64>,
    pub body: Vec<u8>,
}

/// Swappable transport boundary (Streamable HTTP, rustls HTTPS, Termux-stdio bridge).
pub trait McpTransport: Send + Sync {
    fn send(&self, request: TransportRequest) -> Result<TransportResponse, McpError>;
}

/// Pure-`std` Streamable HTTP/1.1 transport for loopback and plain `http://` MCP endpoints.
#[derive(Clone, Debug, Default)]
pub struct HttpTransport;

impl HttpTransport {
    /// Creates a new plain HTTP/1.1 MCP transport.
    pub fn new() -> Self {
        Self
    }
}

impl McpTransport for HttpTransport {
    fn send(&self, request: TransportRequest) -> Result<TransportResponse, McpError> {
        let (host, port, path, authority) = match &request.endpoint {
            McpEndpoint::Http {
                host,
                port,
                path,
                authority,
            } => (host, *port, path, authority),
            McpEndpoint::Https { .. } => {
                return Err(McpError::transport(
                    "HTTPS requires a TLS-capable McpTransport adapter",
                ));
            }
            McpEndpoint::Stdio { .. } => {
                return Err(McpError::transport(
                    "stdio requires an external bridge McpTransport adapter",
                ));
            }
        };

        if request.cancel.is_cancelled() {
            return Err(McpError::Cancelled);
        }

        let deadline = Instant::now() + request.timeout;
        let connect_host = host
            .strip_prefix('[')
            .and_then(|s| s.strip_suffix(']'))
            .unwrap_or(host);
        let addr = (connect_host, port)
            .to_socket_addrs()
            .map_err(|_| McpError::transport("failed to resolve MCP endpoint address"))?
            .next()
            .ok_or_else(|| McpError::transport("MCP endpoint resolved to no addresses"))?;

        let connect_timeout = remaining_time(deadline)?;
        let stream = TcpStream::connect_timeout(&addr, connect_timeout).map_err(|err| {
            if request.cancel.is_cancelled() {
                McpError::Cancelled
            } else if is_timeout_error(&err) {
                McpError::Timeout
            } else {
                McpError::transport("failed to connect to MCP endpoint")
            }
        })?;
        let _ = stream.set_nodelay(true);

        let abort_stream = stream.try_clone().ok();
        let _cancel_guard = abort_stream.map(|s| {
            request.cancel.register_hook(Box::new(move || {
                let _ = s.shutdown(Shutdown::Both);
            }))
        });

        if request.cancel.is_cancelled() {
            let _ = stream.shutdown(Shutdown::Both);
            return Err(McpError::Cancelled);
        }

        let mut writer = stream
            .try_clone()
            .map_err(|_| McpError::transport("failed to clone socket writer"))?;
        write_http_request(&mut writer, authority, path, &request, deadline)?;
        writer
            .flush()
            .map_err(|err| map_io_error(err, &request.cancel, deadline))?;

        let mut reader = BufReader::with_capacity(MAX_READ_SLICE, stream);
        read_http_response(&mut reader, &request, deadline)
    }
}

fn remaining_time(deadline: Instant) -> Result<Duration, McpError> {
    let rem = deadline.saturating_duration_since(Instant::now());
    if rem.is_zero() {
        Err(McpError::Timeout)
    } else {
        Ok(rem)
    }
}

fn is_timeout_error(err: &std::io::Error) -> bool {
    matches!(
        err.kind(),
        std::io::ErrorKind::TimedOut | std::io::ErrorKind::WouldBlock
    )
}

fn map_io_error(err: std::io::Error, cancel: &CancelToken, deadline: Instant) -> McpError {
    if cancel.is_cancelled() {
        McpError::Cancelled
    } else if Instant::now() >= deadline || is_timeout_error(&err) {
        McpError::Timeout
    } else {
        McpError::transport("MCP HTTP socket I/O failed")
    }
}

fn set_rw_timeout(stream: &TcpStream, deadline: Instant) -> Result<(), McpError> {
    let slice = remaining_time(deadline)?.min(POLL_SLICE);
    let _ = stream.set_read_timeout(Some(slice));
    let _ = stream.set_write_timeout(Some(slice));
    Ok(())
}

fn write_http_request(
    stream: &mut TcpStream,
    authority: &str,
    path: &str,
    req: &TransportRequest,
    deadline: Instant,
) -> Result<(), McpError> {
    let accept = if req.accept_sse {
        "application/json, text/event-stream"
    } else {
        "application/json"
    };
    let mut head = Vec::with_capacity(256 + req.body.len());
    let _ = write!(
        head,
        "POST {path} HTTP/1.1\r\n\
         Host: {authority}\r\n\
         Content-Type: application/json\r\n\
         Accept: {accept}\r\n\
         {HEADER_PREFIX}Protocol: {PROTOCOL_ID}\r\n\
         Content-Length: {}\r\n\
         Connection: close\r\n",
        req.body.len()
    );
    if let Some(session_id) = &req.session_id
        && !session_id.chars().any(char::is_control)
    {
        let _ = write!(head, "{SESSION_ID_HEADER}: {session_id}\r\n");
    }
    if let Some(auth) = &req.auth_header {
        head.extend_from_slice(b"Authorization: ");
        head.extend_from_slice(auth.as_bytes());
        head.extend_from_slice(b"\r\n");
    }
    head.extend_from_slice(b"\r\n");

    write_all_cancellable(stream, &head, &req.cancel, deadline)?;
    // Zeroize temporary header buffer in case it contained Authorization bytes.
    head.fill(0);
    std::hint::black_box(&head);

    write_all_cancellable(stream, &req.body, &req.cancel, deadline)
}

fn write_all_cancellable(
    stream: &mut TcpStream,
    mut buf: &[u8],
    cancel: &CancelToken,
    deadline: Instant,
) -> Result<(), McpError> {
    while !buf.is_empty() {
        if cancel.is_cancelled() {
            return Err(McpError::Cancelled);
        }
        set_rw_timeout(stream, deadline)?;
        match stream.write(buf) {
            Ok(0) => return Err(McpError::transport("MCP socket closed while writing")),
            Ok(n) => buf = &buf[n..],
            Err(err) if is_timeout_error(&err) => {
                if cancel.is_cancelled() {
                    return Err(McpError::Cancelled);
                }
                if Instant::now() >= deadline {
                    return Err(McpError::Timeout);
                }
            }
            Err(err) if err.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(err) => return Err(map_io_error(err, cancel, deadline)),
        }
    }
    Ok(())
}

fn read_line_cancellable(
    reader: &mut BufReader<TcpStream>,
    buf: &mut String,
    cancel: &CancelToken,
    deadline: Instant,
    max_line_bytes: usize,
) -> Result<usize, McpError> {
    buf.clear();
    let mut total = 0usize;
    loop {
        if cancel.is_cancelled() {
            return Err(McpError::Cancelled);
        }
        set_rw_timeout(reader.get_ref(), deadline)?;
        let available = match reader.fill_buf() {
            Ok([]) => return Ok(total),
            Ok(bytes) => bytes,
            Err(err) if is_timeout_error(&err) => {
                if cancel.is_cancelled() {
                    return Err(McpError::Cancelled);
                }
                if Instant::now() >= deadline {
                    return Err(McpError::Timeout);
                }
                continue;
            }
            Err(err) if err.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(err) => return Err(map_io_error(err, cancel, deadline)),
        };

        let (take, done) = match available.iter().position(|b| *b == b'\n') {
            Some(pos) => (pos + 1, true),
            None => (available.len(), false),
        };
        if total.saturating_add(take) > max_line_bytes {
            return Err(McpError::protocol("HTTP header line exceeded budget"));
        }
        let chunk = std::str::from_utf8(&available[..take])
            .map_err(|_| McpError::protocol("non-UTF-8 HTTP header line"))?;
        buf.push_str(chunk);
        reader.consume(take);
        total += take;
        if done {
            return Ok(total);
        }
    }
}

fn read_exact_cancellable(
    reader: &mut BufReader<TcpStream>,
    dst: &mut [u8],
    cancel: &CancelToken,
    deadline: Instant,
) -> Result<(), McpError> {
    let mut offset = 0usize;
    while offset < dst.len() {
        if cancel.is_cancelled() {
            return Err(McpError::Cancelled);
        }
        set_rw_timeout(reader.get_ref(), deadline)?;
        match reader.read(&mut dst[offset..]) {
            Ok(0) => return Err(McpError::protocol("unexpected EOF in HTTP body")),
            Ok(n) => offset += n,
            Err(err) if is_timeout_error(&err) => {
                if cancel.is_cancelled() {
                    return Err(McpError::Cancelled);
                }
                if Instant::now() >= deadline {
                    return Err(McpError::Timeout);
                }
            }
            Err(err) if err.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(err) => return Err(map_io_error(err, cancel, deadline)),
        }
    }
    Ok(())
}

fn read_http_response(
    reader: &mut BufReader<TcpStream>,
    req: &TransportRequest,
    deadline: Instant,
) -> Result<TransportResponse, McpError> {
    let mut line = String::new();
    let n = read_line_cancellable(reader, &mut line, &req.cancel, deadline, 8192)?;
    if n == 0 {
        return Err(McpError::transport("MCP endpoint closed without response"));
    }
    let status = parse_status_line(&line)?;

    let mut header_bytes = n;
    let mut content_type: Option<String> = None;
    let mut session_id: Option<String> = None;
    let mut retry_after_ms: Option<u64> = None;
    let mut content_length: Option<usize> = None;
    let mut is_chunked = false;

    loop {
        let read = read_line_cancellable(reader, &mut line, &req.cancel, deadline, 8192)?;
        if read == 0 {
            return Err(McpError::protocol("unterminated HTTP headers"));
        }
        header_bytes = header_bytes.saturating_add(read);
        if header_bytes > MAX_HEADER_BYTES {
            return Err(McpError::protocol("HTTP headers exceeded budget"));
        }
        let trimmed = line.trim_end_matches(['\r', '\n']);
        if trimmed.is_empty() {
            break;
        }
        if let Some((name, value)) = trimmed.split_once(':') {
            let val = value.trim();
            if name.eq_ignore_ascii_case("content-type") {
                content_type = Some(val.to_owned());
            } else if name.eq_ignore_ascii_case(SESSION_ID_HEADER) {
                session_id = Some(val.to_owned());
            } else if name.eq_ignore_ascii_case("retry-after") {
                retry_after_ms = parse_retry_after_ms(val);
            } else if name.eq_ignore_ascii_case("content-length") {
                let parsed = val
                    .parse::<usize>()
                    .map_err(|_| McpError::protocol("invalid Content-Length header"))?;
                content_length = Some(parsed);
            } else if name.eq_ignore_ascii_case("transfer-encoding")
                && val.to_ascii_lowercase().contains("chunked")
            {
                is_chunked = true;
            }
        }
    }

    let body = if matches!(status, 204 | 304) || (status == 202 && content_length == Some(0)) {
        Vec::new()
    } else if is_chunked {
        read_chunked_body(reader, req.max_bytes, &req.cancel, deadline)?
    } else if let Some(len) = content_length {
        if len > req.max_bytes {
            return Err(McpError::OutputTooLarge {
                limit_bytes: req.max_bytes,
                actual_bytes: len,
            });
        }
        let mut buf = vec![0u8; len];
        read_exact_cancellable(reader, &mut buf, &req.cancel, deadline)?;
        buf
    } else {
        read_until_eof_bounded(reader, req.max_bytes, &req.cancel, deadline)?
    };

    Ok(TransportResponse {
        status,
        content_type,
        session_id,
        retry_after_ms,
        body,
    })
}

fn parse_status_line(line: &str) -> Result<u16, McpError> {
    let mut parts = line.trim_end_matches(['\r', '\n']).split_whitespace();
    let version = parts
        .next()
        .ok_or_else(|| McpError::protocol("missing HTTP version"))?;
    if !version.starts_with("HTTP/1.") {
        return Err(McpError::protocol("unsupported HTTP version"));
    }
    let code = parts
        .next()
        .ok_or_else(|| McpError::protocol("missing HTTP status code"))?
        .parse::<u16>()
        .map_err(|_| McpError::protocol("invalid HTTP status code"))?;
    if !(100..=599).contains(&code) {
        return Err(McpError::protocol("HTTP status out of range"));
    }
    Ok(code)
}

fn parse_retry_after_ms(raw: &str) -> Option<u64> {
    raw.parse::<u64>()
        .ok()
        .map(|secs| secs.saturating_mul(1000))
}

fn read_chunked_body(
    reader: &mut BufReader<TcpStream>,
    max_bytes: usize,
    cancel: &CancelToken,
    deadline: Instant,
) -> Result<Vec<u8>, McpError> {
    let mut out = Vec::new();
    let mut line = String::new();
    loop {
        let n = read_line_cancellable(reader, &mut line, cancel, deadline, 1024)?;
        if n == 0 {
            return Err(McpError::protocol("unexpected EOF reading chunk size"));
        }
        let size_token = line
            .trim_end_matches(['\r', '\n'])
            .split(';')
            .next()
            .unwrap_or("")
            .trim();
        let chunk_len = usize::from_str_radix(size_token, 16)
            .map_err(|_| McpError::protocol("invalid chunk size"))?;
        if chunk_len == 0 {
            // Drain trailing CRLF or headers up to empty line.
            loop {
                let t = read_line_cancellable(reader, &mut line, cancel, deadline, 1024)?;
                if t == 0 || line.trim_end_matches(['\r', '\n']).is_empty() {
                    break;
                }
            }
            return Ok(out);
        }
        let new_len = out.len().saturating_add(chunk_len);
        if new_len > max_bytes {
            return Err(McpError::OutputTooLarge {
                limit_bytes: max_bytes,
                actual_bytes: new_len,
            });
        }
        let start = out.len();
        out.resize(new_len, 0);
        read_exact_cancellable(reader, &mut out[start..], cancel, deadline)?;

        let mut crlf = [0u8; 2];
        read_exact_cancellable(reader, &mut crlf, cancel, deadline)?;
        if crlf != *b"\r\n" {
            return Err(McpError::protocol("missing CRLF after chunk body"));
        }
    }
}

fn read_until_eof_bounded(
    reader: &mut BufReader<TcpStream>,
    max_bytes: usize,
    cancel: &CancelToken,
    deadline: Instant,
) -> Result<Vec<u8>, McpError> {
    let mut out = Vec::new();
    let mut scratch = [0u8; MAX_READ_SLICE];
    loop {
        if cancel.is_cancelled() {
            return Err(McpError::Cancelled);
        }
        set_rw_timeout(reader.get_ref(), deadline)?;
        match reader.read(&mut scratch) {
            Ok(0) => return Ok(out),
            Ok(n) => {
                let new_len = out.len().saturating_add(n);
                if new_len > max_bytes {
                    return Err(McpError::OutputTooLarge {
                        limit_bytes: max_bytes,
                        actual_bytes: new_len,
                    });
                }
                out.extend_from_slice(&scratch[..n]);
            }
            Err(err) if is_timeout_error(&err) => {
                if cancel.is_cancelled() {
                    return Err(McpError::Cancelled);
                }
                if Instant::now() >= deadline {
                    return Err(McpError::Timeout);
                }
            }
            Err(err) if err.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(err) => return Err(map_io_error(err, cancel, deadline)),
        }
    }
}
