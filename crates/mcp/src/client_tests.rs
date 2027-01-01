use crate::{
    HttpTransport, JSONRPC_VERSION, JsonRpcNotification, JsonRpcRequest, McpClient, McpEndpoint,
    McpError, McpServerConfig, OutputOverflowPolicy, RequestId, RetryPolicy, SESSION_ID_HEADER,
    decode_response, extract_sse_jsonrpc_frame, truncate_value_to_bytes,
};
use huayu_agent_ports::{ClockPort, McpClientPort, SecretStorePort, ToolRequest};
use huayu_agent_types::{CredentialRef, ErrorCode, McpServerId, ToolCallId};
use serde_json::{Value, json};
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::num::NonZeroUsize;
use std::sync::atomic::{AtomicBool, AtomicI64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

struct ManualClock {
    now_ms: AtomicI64,
}

impl ManualClock {
    fn new(start_ms: i64) -> Self {
        Self {
            now_ms: AtomicI64::new(start_ms),
        }
    }

    fn advance_ms(&self, delta: i64) {
        self.now_ms.fetch_add(delta, Ordering::SeqCst);
    }
}

impl ClockPort for ManualClock {
    fn unix_ms(&self) -> i64 {
        self.now_ms.load(Ordering::SeqCst)
    }

    fn monotonic(&self) -> Duration {
        Duration::from_millis(u64::try_from(self.now_ms.load(Ordering::SeqCst).max(0)).unwrap_or(0))
    }
}

struct TestSecretStore {
    expected_ref: CredentialRef,
    secret: Vec<u8>,
}

impl SecretStorePort for TestSecretStore {
    fn with_secret(
        &self,
        credential: &CredentialRef,
        inject: &mut dyn FnMut(&[u8]) -> Result<(), ErrorCode>,
    ) -> Result<(), ErrorCode> {
        if credential == &self.expected_ref {
            inject(&self.secret)
        } else {
            Err(ErrorCode::NotFound)
        }
    }
}

struct CapturedRequest {
    path: String,
    headers: Vec<(String, String)>,
    body: Value,
}

impl CapturedRequest {
    fn header(&self, name: &str) -> Option<&str> {
        self.headers
            .iter()
            .find(|(k, _)| k.eq_ignore_ascii_case(name))
            .map(|(_, v)| v.as_str())
    }
}

struct MockReply {
    status: u16,
    reason: &'static str,
    headers: Vec<(String, String)>,
    body: Vec<u8>,
    delay: Duration,
    raw_content_length_override: Option<usize>,
    chunked: bool,
}

impl MockReply {
    fn json(status: u16, reason: &'static str, value: Value) -> Self {
        let body = serde_json::to_vec(&value).unwrap_or_default();
        Self {
            status,
            reason,
            headers: vec![("Content-Type".to_owned(), "application/json".to_owned())],
            body,
            delay: Duration::ZERO,
            raw_content_length_override: None,
            chunked: false,
        }
    }

    fn accepted() -> Self {
        Self {
            status: 202,
            reason: "Accepted",
            headers: Vec::new(),
            body: Vec::new(),
            delay: Duration::ZERO,
            raw_content_length_override: None,
            chunked: false,
        }
    }
}

struct LoopbackServer {
    endpoint: McpEndpoint,
    stop: Arc<AtomicBool>,
    requests: Arc<Mutex<Vec<CapturedRequest>>>,
    handle: Option<thread::JoinHandle<()>>,
}

impl LoopbackServer {
    fn start<F>(handler: F) -> Result<Self, std::io::Error>
    where
        F: Fn(usize, &CapturedRequest) -> MockReply + Send + Sync + 'static,
    {
        let listener = TcpListener::bind("127.0.0.1:0")?;
        listener.set_nonblocking(true)?;
        let port = listener.local_addr()?.port();
        let endpoint = McpEndpoint::parse_url(&format!("http://127.0.0.1:{port}/mcp"))
            .map_err(|e| std::io::Error::other(e.to_string()))?;
        let stop = Arc::new(AtomicBool::new(false));
        let stop_bg = Arc::clone(&stop);
        let requests = Arc::new(Mutex::new(Vec::new()));
        let reqs_bg = Arc::clone(&requests);
        let counter = Arc::new(AtomicUsize::new(0));
        let handler = Arc::new(handler);

        let handle = thread::spawn(move || {
            while !stop_bg.load(Ordering::SeqCst) {
                match listener.accept() {
                    Ok((stream, _)) => {
                        let reqs_conn = Arc::clone(&reqs_bg);
                        let handler_conn = Arc::clone(&handler);
                        let counter_conn = Arc::clone(&counter);
                        let stop_conn = Arc::clone(&stop_bg);
                        let _ = thread::spawn(move || {
                            handle_connection(
                                stream,
                                &reqs_conn,
                                &counter_conn,
                                &*handler_conn,
                                &stop_conn,
                            );
                        });
                    }
                    Err(err) if err.kind() == std::io::ErrorKind::WouldBlock => {
                        thread::sleep(Duration::from_millis(5));
                    }
                    Err(_) => break,
                }
            }
        });

        Ok(Self {
            endpoint,
            stop,
            requests,
            handle: Some(handle),
        })
    }

    fn captured(&self) -> Vec<CapturedRequest> {
        let guard = match self.requests.lock() {
            Ok(g) => g,
            Err(p) => p.into_inner(),
        };
        guard
            .iter()
            .map(|r| CapturedRequest {
                path: r.path.clone(),
                headers: r.headers.clone(),
                body: r.body.clone(),
            })
            .collect()
    }
}

impl Drop for LoopbackServer {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::SeqCst);
        if let Some(handle) = self.handle.take() {
            let _ = handle.join();
        }
    }
}

fn handle_connection(
    stream: TcpStream,
    requests: &Mutex<Vec<CapturedRequest>>,
    counter: &AtomicUsize,
    handler: &(dyn Fn(usize, &CapturedRequest) -> MockReply + Send + Sync),
    stop: &AtomicBool,
) {
    let _ = stream.set_read_timeout(Some(Duration::from_secs(2)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(2)));
    let Ok(mut writer) = stream.try_clone() else {
        return;
    };
    let mut reader = BufReader::new(stream);
    let mut line = String::new();
    if reader.read_line(&mut line).ok().unwrap_or(0) == 0 {
        return;
    }
    let path = line.split_whitespace().nth(1).unwrap_or("/").to_owned();

    let mut headers = Vec::new();
    let mut content_length = 0usize;
    loop {
        line.clear();
        if reader.read_line(&mut line).ok().unwrap_or(0) == 0 {
            break;
        }
        let trimmed = line.trim_end_matches(['\r', '\n']);
        if trimmed.is_empty() {
            break;
        }
        if let Some((k, v)) = trimmed.split_once(':') {
            let key = k.trim().to_owned();
            let val = v.trim().to_owned();
            if key.eq_ignore_ascii_case("content-length") {
                content_length = val.parse::<usize>().unwrap_or(0);
            }
            headers.push((key, val));
        }
    }

    let mut body_bytes = vec![0u8; content_length];
    if content_length > 0 && reader.read_exact(&mut body_bytes).is_err() {
        return;
    }
    let body = serde_json::from_slice(&body_bytes).unwrap_or(Value::Null);
    let captured = CapturedRequest {
        path,
        headers,
        body,
    };
    let seq = counter.fetch_add(1, Ordering::SeqCst);
    let reply = handler(seq, &captured);
    if let Ok(mut guard) = requests.lock() {
        guard.push(captured);
    }

    if !reply.delay.is_zero() {
        let end = Instant::now() + reply.delay;
        while Instant::now() < end && !stop.load(Ordering::SeqCst) {
            thread::sleep(Duration::from_millis(10));
        }
    }

    let mut head = format!("HTTP/1.1 {} {}\r\n", reply.status, reply.reason);
    for (k, v) in &reply.headers {
        head.push_str(&format!("{k}: {v}\r\n"));
    }
    if reply.chunked {
        head.push_str("Transfer-Encoding: chunked\r\n");
    } else {
        let advertised_len = reply
            .raw_content_length_override
            .unwrap_or(reply.body.len());
        head.push_str(&format!("Content-Length: {advertised_len}\r\n"));
    }
    head.push_str("Connection: close\r\n\r\n");
    let _ = writer.write_all(head.as_bytes());

    if reply.chunked {
        let mid = reply.body.len() / 2;
        for chunk in [&reply.body[..mid], &reply.body[mid..]] {
            if chunk.is_empty() {
                continue;
            }
            let _ = write!(writer, "{:x}\r\n", chunk.len());
            let _ = writer.write_all(chunk);
            let _ = writer.write_all(b"\r\n");
        }
        let _ = writer.write_all(b"0\r\n\r\n");
    } else if reply.raw_content_length_override.is_none() {
        let _ = writer.write_all(&reply.body);
    }
    let _ = writer.flush();
}

fn server_id(raw: &str) -> Result<McpServerId, huayu_agent_types::ParseError> {
    raw.parse()
}

fn tool_call_id(raw: &str) -> Result<ToolCallId, huayu_agent_types::ParseError> {
    raw.parse()
}

fn nz(n: usize) -> Result<NonZeroUsize, McpError> {
    NonZeroUsize::new(n).ok_or(McpError::InvalidConfig("zero size"))
}

fn make_init_response(id: &Value) -> Value {
    json!({
        "jsonrpc": "2.0",
        "id": id,
        "result": {
            "protocolVersion": "2025-03-26",
            "capabilities": { "tools": { "listChanged": true } },
            "serverInfo": { "name": "mock-mcp", "version": "1.2.3" }
        }
    })
}

#[test]
fn loopback_handshake_and_session_id() -> Result<(), Box<dyn std::error::Error>> {
    let server = LoopbackServer::start(|_seq, req| {
        let method = req.body.get("method").and_then(Value::as_str).unwrap_or("");
        match method {
            "initialize" => {
                let mut reply = MockReply::json(200, "OK", make_init_response(&req.body["id"]));
                reply
                    .headers
                    .push((SESSION_ID_HEADER.to_owned(), "sess-42".to_owned()));
                reply
            }
            "notifications/initialized" => MockReply::accepted(),
            _ => MockReply::json(404, "Not Found", json!({ "error": "unexpected method" })),
        }
    })?;

    let cred: CredentialRef = "cred-mcp-alpha".parse()?;
    let secrets = Arc::new(TestSecretStore {
        expected_ref: cred.clone(),
        secret: b"super-secret-token-987".to_vec(),
    });
    let client = McpClient::new(Arc::new(HttpTransport::new())).with_secret_store(secrets);

    let sid = server_id("mcp-local")?;
    let mut cfg = McpServerConfig::new(sid.clone(), server.endpoint.clone())?;
    cfg.credential = Some(cred);
    client.register_server(cfg)?;

    let init = client.initialize(&sid)?;
    assert_eq!(init.protocol_version, "2025-03-26");
    assert_eq!(init.server_info.name, "mock-mcp");
    assert!(init.capabilities.tools.is_some_and(|t| t.list_changed));

    let captured = server.captured();
    assert_eq!(captured.len(), 2);
    assert_eq!(captured[0].body["jsonrpc"], JSONRPC_VERSION);
    assert_eq!(captured[0].body["method"], "initialize");
    assert_eq!(
        captured[0].header("X-HuayuAgent-Protocol"),
        Some("HuayuAgent/1")
    );
    assert_eq!(
        captured[0].header("Authorization"),
        Some("Bearer super-secret-token-987")
    );
    assert_eq!(captured[1].body["method"], "notifications/initialized");
    assert_eq!(captured[1].header(SESSION_ID_HEADER), Some("sess-42"));
    assert!(!format!("{client:?}").contains("super-secret-token-987"));
    Ok(())
}

#[test]
fn tools_list_pagination_cache_hit_ttl_and_refresh() -> Result<(), Box<dyn std::error::Error>> {
    let list_calls = Arc::new(AtomicUsize::new(0));
    let list_calls_bg = Arc::clone(&list_calls);

    let server = LoopbackServer::start(move |_seq, req| {
        let method = req.body.get("method").and_then(Value::as_str).unwrap_or("");
        match method {
            "initialize" => MockReply::json(200, "OK", make_init_response(&req.body["id"])),
            "notifications/initialized" => MockReply::accepted(),
            "tools/list" => {
                list_calls_bg.fetch_add(1, Ordering::SeqCst);
                let cursor = req
                    .body
                    .get("params")
                    .and_then(|p| p.get("cursor"))
                    .and_then(Value::as_str);
                if cursor.is_none() {
                    MockReply::json(
                        200,
                        "OK",
                        json!({
                            "jsonrpc": "2.0",
                            "id": req.body["id"],
                            "result": {
                                "tools": [
                                    { "name": "read_file", "description": "Read", "inputSchema": { "type": "object" } }
                                ],
                                "nextCursor": "page-2"
                            }
                        }),
                    )
                } else {
                    MockReply::json(
                        200,
                        "OK",
                        json!({
                            "jsonrpc": "2.0",
                            "id": req.body["id"],
                            "result": {
                                "tools": [
                                    { "name": "write_file", "description": "Write", "inputSchema": { "type": "object" } }
                                ]
                            }
                        }),
                    )
                }
            }
            _ => MockReply::accepted(),
        }
    })?;

    let clock = Arc::new(ManualClock::new(1_000));
    let client = McpClient::new(Arc::new(HttpTransport::new())).with_clock(clock.clone());
    let sid = server_id("mcp-cache")?;
    let mut cfg = McpServerConfig::new(sid.clone(), server.endpoint.clone())?;
    cfg.tool_cache_ttl = Duration::from_secs(60);
    client.register_server(cfg)?;

    let first = client.list_tools(&sid)?;
    assert_eq!(first.len(), 2);
    assert_eq!(first[0].name, "read_file");
    assert_eq!(first[1].name, "write_file");
    assert_eq!(list_calls.load(Ordering::SeqCst), 2);

    // Second call hits cache with zero extra network calls.
    let second = client.list_tools(&sid)?;
    assert_eq!(second, first);
    assert_eq!(list_calls.load(Ordering::SeqCst), 2);
    assert_eq!(client.cache_stats().hits, 1);
    assert_eq!(client.cache_stats().misses, 1);

    // Advance past TTL -> cache miss triggers refetch.
    clock.advance_ms(61_000);
    let third = client.list_tools(&sid)?;
    assert_eq!(third.len(), 2);
    assert_eq!(list_calls.load(Ordering::SeqCst), 4);
    assert_eq!(client.cache_stats().misses, 2);

    // Explicit refresh invalidates and refetches.
    let fourth = client.list_tools_refresh(&sid)?;
    assert_eq!(fourth.len(), 2);
    assert_eq!(list_calls.load(Ordering::SeqCst), 6);
    assert_eq!(client.cache_stats().invalidations, 1);
    Ok(())
}

#[test]
fn tools_list_rejects_pagination_cursor_cycle() -> Result<(), Box<dyn std::error::Error>> {
    let server = LoopbackServer::start(|_seq, req| {
        let method = req.body.get("method").and_then(Value::as_str).unwrap_or("");
        match method {
            "initialize" => MockReply::json(200, "OK", make_init_response(&req.body["id"])),
            "notifications/initialized" => MockReply::accepted(),
            "tools/list" => MockReply::json(
                200,
                "OK",
                json!({
                    "jsonrpc": "2.0",
                    "id": req.body["id"],
                    "result": {
                        "tools": [],
                        "nextCursor": "loop"
                    }
                }),
            ),
            _ => MockReply::accepted(),
        }
    })?;

    let client = McpClient::new(Arc::new(HttpTransport::new()));
    let sid = server_id("mcp-cycle")?;
    client.register_server(McpServerConfig::new(sid.clone(), server.endpoint.clone())?)?;
    let err = client.list_tools(&sid).err();
    assert!(matches!(err, Some(McpError::Protocol(_))));
    Ok(())
}

#[test]
fn tools_call_sse_and_chunked_response() -> Result<(), Box<dyn std::error::Error>> {
    let server = LoopbackServer::start(|_seq, req| {
        let method = req.body.get("method").and_then(Value::as_str).unwrap_or("");
        match method {
            "initialize" => MockReply::json(200, "OK", make_init_response(&req.body["id"])),
            "notifications/initialized" => MockReply::accepted(),
            "tools/call" => {
                let payload = json!({
                    "jsonrpc": "2.0",
                    "id": req.body["id"],
                    "result": {
                        "content": [{ "type": "text", "text": "sse-ok" }],
                        "isError": false
                    }
                });
                let sse = format!(
                    ": keepalive\nevent: message\ndata: {}\n\n",
                    serde_json::to_string(&payload).unwrap_or_default()
                );
                MockReply {
                    status: 200,
                    reason: "OK",
                    headers: vec![("Content-Type".to_owned(), "text/event-stream".to_owned())],
                    body: sse.into_bytes(),
                    delay: Duration::ZERO,
                    raw_content_length_override: None,
                    chunked: true,
                }
            }
            _ => MockReply::accepted(),
        }
    })?;

    let client = McpClient::new(Arc::new(HttpTransport::new()));
    let sid = server_id("mcp-sse")?;
    client.register_server(McpServerConfig::new(sid.clone(), server.endpoint.clone())?)?;
    let outcome = client.call_tool(
        &sid,
        ToolRequest {
            id: tool_call_id("call-sse")?,
            name: "ping".to_owned(),
            arguments: json!({}),
            timeout: Duration::from_secs(2),
            max_output_bytes: nz(4096)?,
        },
    )?;
    assert!(!outcome.truncated);
    assert!(!outcome.is_error);
    assert_eq!(outcome.result["content"][0]["text"], "sse-ok");
    Ok(())
}

#[test]
fn tools_call_timeout_and_cancel_propagation() -> Result<(), Box<dyn std::error::Error>> {
    let saw_cancel = Arc::new(AtomicBool::new(false));
    let saw_cancel_bg = Arc::clone(&saw_cancel);

    let server = LoopbackServer::start(move |_seq, req| {
        let method = req.body.get("method").and_then(Value::as_str).unwrap_or("");
        match method {
            "initialize" => MockReply::json(200, "OK", make_init_response(&req.body["id"])),
            "notifications/initialized" => MockReply::accepted(),
            "notifications/cancelled" => {
                saw_cancel_bg.store(true, Ordering::SeqCst);
                MockReply::accepted()
            }
            "tools/call" => {
                let mut reply = MockReply::json(
                    200,
                    "OK",
                    json!({
                        "jsonrpc": "2.0",
                        "id": req.body["id"],
                        "result": { "content": [{ "type": "text", "text": "slow" }] }
                    }),
                );
                reply.delay = Duration::from_secs(2);
                reply
            }
            _ => MockReply::accepted(),
        }
    })?;

    let client = Arc::new(McpClient::new(Arc::new(HttpTransport::new())));
    let sid = server_id("mcp-slow")?;
    let mut cfg = McpServerConfig::new(sid.clone(), server.endpoint.clone())?;
    cfg.retry_policy = RetryPolicy::no_retry();
    client.register_server(cfg)?;
    let _ = client.initialize(&sid)?;

    // 1. Timeout enforcement.
    let started = Instant::now();
    let timeout_err = client
        .call_tool(
            &sid,
            ToolRequest {
                id: tool_call_id("call-timeout")?,
                name: "slow_op".to_owned(),
                arguments: json!({}),
                timeout: Duration::from_millis(120),
                max_output_bytes: nz(1024)?,
            },
        )
        .err();
    assert_eq!(timeout_err, Some(McpError::Timeout));
    assert!(started.elapsed() < Duration::from_millis(1200));

    // 2. Concurrent cancellation propagation.
    let cancel_id = tool_call_id("call-cancel")?;
    let client_bg = Arc::clone(&client);
    let sid_bg = sid.clone();
    let cancel_id_bg = cancel_id.clone();
    let cancel_start = Instant::now();
    let worker = thread::spawn(move || {
        client_bg.call_tool(
            &sid_bg,
            ToolRequest {
                id: cancel_id_bg,
                name: "slow_op".to_owned(),
                arguments: json!({}),
                timeout: Duration::from_secs(5),
                max_output_bytes: nz(1024)?,
            },
        )
    });

    thread::sleep(Duration::from_millis(80));
    assert!(client.cancel_call(&cancel_id));
    let cancel_res = worker.join().map_err(|_| "worker panicked")?;
    assert_eq!(cancel_res.err(), Some(McpError::Cancelled));
    assert!(cancel_start.elapsed() < Duration::from_millis(1200));
    assert!(saw_cancel.load(Ordering::SeqCst));
    Ok(())
}

#[test]
fn tools_call_output_truncation_and_hard_byte_cap() -> Result<(), Box<dyn std::error::Error>> {
    let huge_text = "花雨智能体🚀".repeat(80);
    let huge_clone = huge_text.clone();
    let server = LoopbackServer::start(move |_seq, req| {
        let method = req.body.get("method").and_then(Value::as_str).unwrap_or("");
        match method {
            "initialize" => MockReply::json(200, "OK", make_init_response(&req.body["id"])),
            "notifications/initialized" => MockReply::accepted(),
            "tools/call" => {
                let name = req.body["params"]["name"].as_str().unwrap_or("");
                if name == "oversized_http" {
                    let mut reply = MockReply::json(200, "OK", json!({}));
                    reply.raw_content_length_override = Some(1024 * 1024 * 2);
                    return reply;
                }
                MockReply::json(
                    200,
                    "OK",
                    json!({
                        "jsonrpc": "2.0",
                        "id": req.body["id"],
                        "result": {
                            "content": [{ "type": "text", "text": huge_clone }]
                        }
                    }),
                )
            }
            _ => MockReply::accepted(),
        }
    })?;

    let client = McpClient::new(Arc::new(HttpTransport::new()));
    let sid = server_id("mcp-limit")?;
    let mut cfg = McpServerConfig::new(sid.clone(), server.endpoint.clone())?;
    cfg.max_response_bytes = nz(64 * 1024)?;
    cfg.output_policy = OutputOverflowPolicy::Truncate;
    client.register_server(cfg.clone())?;

    // Truncate mode preserves valid UTF-8 and enforces <= max_output_bytes.
    let outcome = client.call_tool(
        &sid,
        ToolRequest {
            id: tool_call_id("call-trunc")?,
            name: "echo_big".to_owned(),
            arguments: json!({}),
            timeout: Duration::from_secs(2),
            max_output_bytes: nz(180)?,
        },
    )?;
    assert!(outcome.truncated);
    assert!(outcome.original_bytes > 180);
    let encoded_len = serde_json::to_vec(&outcome.result)?.len();
    assert!(encoded_len <= 180, "encoded_len={encoded_len} > 180");

    // Reject mode returns OutputTooLarge.
    let sid_reject = server_id("mcp-reject")?;
    let mut cfg_reject = McpServerConfig::new(sid_reject.clone(), server.endpoint.clone())?;
    cfg_reject.max_response_bytes = nz(64 * 1024)?;
    cfg_reject.output_policy = OutputOverflowPolicy::Reject;
    client.register_server(cfg_reject)?;
    let reject_err = client
        .call_tool(
            &sid_reject,
            ToolRequest {
                id: tool_call_id("call-reject")?,
                name: "echo_big".to_owned(),
                arguments: json!({}),
                timeout: Duration::from_secs(2),
                max_output_bytes: nz(180)?,
            },
        )
        .err();
    assert!(matches!(reject_err, Some(McpError::OutputTooLarge { .. })));

    // Transport-level hard byte limit refuses huge Content-Length without buffering.
    let http_cap_err = client
        .call_tool(
            &sid,
            ToolRequest {
                id: tool_call_id("call-http-cap")?,
                name: "oversized_http".to_owned(),
                arguments: json!({}),
                timeout: Duration::from_secs(2),
                max_output_bytes: nz(1024)?,
            },
        )
        .err();
    assert!(matches!(
        http_cap_err,
        Some(McpError::OutputTooLarge { .. })
    ));

    // Direct helper check for tiny budget.
    let (tiny, truncated) = truncate_value_to_bytes(json!("abcdefghij"), 4)?;
    assert!(truncated);
    assert!(serde_json::to_vec(&tiny)?.len() <= 4);
    Ok(())
}

#[test]
fn deterministic_4xx_zero_retry_and_transient_retry() -> Result<(), Box<dyn std::error::Error>> {
    for status in [400u16, 401, 403, 404, 409, 422, 426] {
        let hits = Arc::new(AtomicUsize::new(0));
        let hits_bg = Arc::clone(&hits);
        let server = LoopbackServer::start(move |_seq, req| {
            let method = req.body.get("method").and_then(Value::as_str).unwrap_or("");
            if method == "initialize" {
                return MockReply::json(200, "OK", make_init_response(&req.body["id"]));
            }
            if method == "notifications/initialized" {
                return MockReply::accepted();
            }
            hits_bg.fetch_add(1, Ordering::SeqCst);
            MockReply::json(status, "Client Error", json!({ "error": "nope" }))
        })?;

        let client = McpClient::new(Arc::new(HttpTransport::new()));
        let sid = server_id("mcp-4xx")?;
        let mut cfg = McpServerConfig::new(sid.clone(), server.endpoint.clone())?;
        cfg.retry_policy = RetryPolicy {
            max_retries: 3,
            base_backoff: Duration::from_millis(5),
            max_backoff: Duration::from_millis(20),
        };
        client.register_server(cfg)?;

        let err = client
            .call_tool(
                &sid,
                ToolRequest {
                    id: tool_call_id("call-4xx")?,
                    name: "boom".to_owned(),
                    arguments: json!({}),
                    timeout: Duration::from_secs(2),
                    max_output_bytes: nz(1024)?,
                },
            )
            .err()
            .ok_or("expected 4xx error")?;

        assert_eq!(
            hits.load(Ordering::SeqCst),
            1,
            "status {status} must not retry"
        );
        assert!(err.is_deterministic_4xx());
        assert!(!err.is_retryable());
        let problem = err.to_problem();
        assert!(!problem.retryable());
        assert_ne!(problem.status(), 426);
    }

    // 429 with Retry-After: 0 and 502 both retry and succeed on attempt 2.
    for transient in [429u16, 502] {
        let hits = Arc::new(AtomicUsize::new(0));
        let hits_bg = Arc::clone(&hits);
        let server = LoopbackServer::start(move |_seq, req| {
            let method = req.body.get("method").and_then(Value::as_str).unwrap_or("");
            if method == "initialize" {
                return MockReply::json(200, "OK", make_init_response(&req.body["id"]));
            }
            if method == "notifications/initialized" {
                return MockReply::accepted();
            }
            let n = hits_bg.fetch_add(1, Ordering::SeqCst);
            if n == 0 {
                let mut reply = MockReply::json(transient, "Transient", json!({}));
                if transient == 429 {
                    reply
                        .headers
                        .push(("Retry-After".to_owned(), "0".to_owned()));
                }
                reply
            } else {
                MockReply::json(
                    200,
                    "OK",
                    json!({
                        "jsonrpc": "2.0",
                        "id": req.body["id"],
                        "result": { "content": [{ "type": "text", "text": "recovered" }] }
                    }),
                )
            }
        })?;

        let client = McpClient::new(Arc::new(HttpTransport::new()));
        let sid = server_id("mcp-retry")?;
        let mut cfg = McpServerConfig::new(sid.clone(), server.endpoint.clone())?;
        cfg.retry_policy = RetryPolicy {
            max_retries: 2,
            base_backoff: Duration::from_millis(5),
            max_backoff: Duration::from_millis(20),
        };
        client.register_server(cfg)?;

        let outcome = client.call_tool(
            &sid,
            ToolRequest {
                id: tool_call_id("call-retry")?,
                name: "flaky".to_owned(),
                arguments: json!({}),
                timeout: Duration::from_secs(2),
                max_output_bytes: nz(1024)?,
            },
        )?;
        assert_eq!(hits.load(Ordering::SeqCst), 2);
        assert_eq!(outcome.result["content"][0]["text"], "recovered");
    }

    Ok(())
}

#[test]
fn error_mapping_problem_details_and_redaction() -> Result<(), Box<dyn std::error::Error>> {
    let cases = [
        (-32700, ErrorCode::InvalidArgument, 400, false),
        (-32600, ErrorCode::InvalidArgument, 400, false),
        (-32602, ErrorCode::InvalidArgument, 400, false),
        (-32601, ErrorCode::NotFound, 404, false),
        (-32001, ErrorCode::Unauthenticated, 401, false),
        (-32003, ErrorCode::PermissionDenied, 403, false),
        (-32029, ErrorCode::RateLimited, 429, true),
        (-32603, ErrorCode::ProviderUnavailable, 502, true),
    ];

    for (rpc_code, expected_code, expected_status, expected_retry) in cases {
        let raw = serde_json::to_vec(&json!({
            "jsonrpc": "2.0",
            "id": 7,
            "error": {
                "code": rpc_code,
                "message": "Authorization: Bearer super-secret-key-xyz",
                "data": { "token": "never-expose" }
            }
        }))?;
        let err = decode_response(&raw, &RequestId::Number(7), 4096)
            .err()
            .ok_or("expected rpc error")?;
        assert!(!format!("{err:?}").contains("super-secret-key-xyz"));
        assert!(!format!("{err}").contains("never-expose"));
        assert_eq!(err.error_code(), expected_code);
        let problem = err.to_problem();
        assert_eq!(problem.code(), expected_code);
        assert_eq!(problem.status(), expected_status);
        assert_eq!(problem.retryable(), expected_retry);
        assert!(!format!("{problem:?}").contains("super-secret-key-xyz"));
    }

    let req_bytes =
        JsonRpcRequest::new(RequestId::String("r-1".to_owned()), "tools/list", None).encode()?;
    assert!(!req_bytes.is_empty());
    let notif_bytes = JsonRpcNotification::new("notifications/initialized", None).encode()?;
    assert!(!notif_bytes.is_empty());

    let sse = b"data: {\"jsonrpc\":\"2.0\",\"id\":9,\"result\":{\"ok\":true}}\n\n";
    let frame = extract_sse_jsonrpc_frame(sse, &RequestId::Number(9), 1024)?;
    let decoded = decode_response(&frame, &RequestId::Number(9), 1024)?;
    assert_eq!(decoded["ok"], true);
    Ok(())
}

#[test]
fn circuit_breaker_ignores_4xx_and_recovers_after_open() -> Result<(), Box<dyn std::error::Error>> {
    let mode = Arc::new(AtomicUsize::new(400));
    let mode_bg = Arc::clone(&mode);

    let server = LoopbackServer::start(move |_seq, req| {
        let method = req.body.get("method").and_then(Value::as_str).unwrap_or("");
        if method == "initialize" {
            return MockReply::json(200, "OK", make_init_response(&req.body["id"]));
        }
        if method == "notifications/initialized" {
            return MockReply::accepted();
        }
        match mode_bg.load(Ordering::SeqCst) {
            400 => MockReply::json(400, "Bad Request", json!({})),
            503 => MockReply::json(503, "Unavailable", json!({})),
            _ => MockReply::json(
                200,
                "OK",
                json!({
                    "jsonrpc": "2.0",
                    "id": req.body["id"],
                    "result": { "content": [{ "type": "text", "text": "healthy" }] }
                }),
            ),
        }
    })?;

    let clock = Arc::new(ManualClock::new(10_000));
    let client = McpClient::new(Arc::new(HttpTransport::new())).with_clock(clock.clone());
    let sid = server_id("mcp-breaker")?;
    let mut cfg = McpServerConfig::new(sid.clone(), server.endpoint.clone())?;
    cfg.retry_policy = RetryPolicy::no_retry();
    cfg.failure_threshold = 2;
    cfg.circuit_open_duration = Duration::from_secs(30);
    client.register_server(cfg)?;

    // Deterministic 400s never trip the circuit breaker.
    for i in 0..3 {
        let err = client
            .call_tool(
                &sid,
                ToolRequest {
                    id: tool_call_id(&format!("c400-{i}"))?,
                    name: "op".to_owned(),
                    arguments: json!({}),
                    timeout: Duration::from_secs(2),
                    max_output_bytes: nz(1024)?,
                },
            )
            .err();
        assert!(matches!(
            err,
            Some(McpError::HttpStatus { status: 400, .. })
        ));
    }

    // Two 503s trip the breaker.
    mode.store(503, Ordering::SeqCst);
    for i in 0..2 {
        let err = client
            .call_tool(
                &sid,
                ToolRequest {
                    id: tool_call_id(&format!("c503-{i}"))?,
                    name: "op".to_owned(),
                    arguments: json!({}),
                    timeout: Duration::from_secs(2),
                    max_output_bytes: nz(1024)?,
                },
            )
            .err();
        assert!(matches!(
            err,
            Some(McpError::HttpStatus { status: 503, .. })
        ));
    }

    let open_err = client
        .call_tool(
            &sid,
            ToolRequest {
                id: tool_call_id("c-open")?,
                name: "op".to_owned(),
                arguments: json!({}),
                timeout: Duration::from_secs(2),
                max_output_bytes: nz(1024)?,
            },
        )
        .err()
        .ok_or("expected CircuitOpen")?;
    assert!(matches!(open_err, McpError::CircuitOpen { .. }));
    assert_eq!(open_err.to_problem().code(), ErrorCode::BridgeUnavailable);

    // Advance past open window -> half-open probe succeeds and closes breaker.
    mode.store(200, Ordering::SeqCst);
    clock.advance_ms(30_000);
    let ok = client.call_tool(
        &sid,
        ToolRequest {
            id: tool_call_id("c-recover")?,
            name: "op".to_owned(),
            arguments: json!({}),
            timeout: Duration::from_secs(2),
            max_output_bytes: nz(1024)?,
        },
    )?;
    assert_eq!(ok.result["content"][0]["text"], "healthy");
    Ok(())
}

#[test]
fn endpoint_validation_and_port_trait_object() -> Result<(), Box<dyn std::error::Error>> {
    assert!(McpEndpoint::parse_url("http://user:pass@127.0.0.1:8080/mcp").is_err());
    assert!(McpEndpoint::parse_url("ftp://127.0.0.1:8080/mcp").is_err());
    assert!(McpEndpoint::parse_url("http://127.0.0.1:0/mcp").is_err());
    assert!(McpEndpoint::parse_url("http://127.0.0.1:8080/mcp#frag").is_err());
    assert!(McpEndpoint::parse_url("http://127.0.0.1:8080/mcp\r\nEvil: 1").is_err());
    assert!(McpEndpoint::parse_url("http://[::1]:8080/mcp").is_ok());
    assert!(McpEndpoint::parse_url("https://example.com/mcp").is_ok());
    assert!(McpEndpoint::stdio("node", vec!["server.js".to_owned()]).is_ok());

    let server = LoopbackServer::start(|_seq, req| {
        let method = req.body.get("method").and_then(Value::as_str).unwrap_or("");
        match method {
            "initialize" => MockReply::json(200, "OK", make_init_response(&req.body["id"])),
            "notifications/initialized" => MockReply::accepted(),
            "tools/call" => MockReply::json(
                200,
                "OK",
                json!({
                    "jsonrpc": "2.0",
                    "id": req.body["id"],
                    "result": { "content": [{ "type": "text", "text": "port-ok" }] }
                }),
            ),
            _ => MockReply::accepted(),
        }
    })?;

    let concrete = Arc::new(McpClient::new(Arc::new(HttpTransport::new())));
    let sid = server_id("mcp-port")?;
    concrete.register_server(McpServerConfig::new(sid.clone(), server.endpoint.clone())?)?;
    let port: Arc<dyn McpClientPort> = concrete;
    let out = port.call(
        &sid,
        ToolRequest {
            id: tool_call_id("port-call")?,
            name: "echo".to_owned(),
            arguments: json!({ "msg": "hi" }),
            timeout: Duration::from_secs(2),
            max_output_bytes: nz(1024)?,
        },
    )?;
    assert_eq!(out["content"][0]["text"], "port-ok");
    port.cancel(&tool_call_id("port-call")?)?;
    Ok(())
}
