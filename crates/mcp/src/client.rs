use crate::cache::{CacheStats, CircuitBreaker, ToolCatalogCache};
use crate::config::{McpServerConfig, OutputOverflowPolicy};
use crate::error::McpError;
use crate::jsonrpc::{
    JsonRpcNotification, JsonRpcRequest, RequestId, decode_response, extract_sse_jsonrpc_frame,
};
use crate::protocol::{
    CancelledNotificationParams, ClientCapabilities, InitializeParams, InitializeResult,
    MCP_PROTOCOL_VERSION, METHOD_CANCELLED, METHOD_INITIALIZE, METHOD_INITIALIZED,
    METHOD_TOOLS_CALL, METHOD_TOOLS_LIST, ToolCallOutcome, ToolCallParams, ToolCallResult,
    ToolDescriptor, ToolsListParams, ToolsListResult, json_byte_len, truncate_value_to_bytes,
};
use crate::transport::{CancelToken, HeaderSecret, McpTransport, TransportRequest};
use huayu_agent_ports::{ClockPort, McpClientPort, SecretStorePort, ToolRequest};
use huayu_agent_types::{CredentialRef, ErrorCode, McpServerId, ToolCallId};
use serde_json::Value;
use std::collections::{HashMap, HashSet};
use std::fmt;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, RwLock};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

struct SystemClock {
    start: Instant,
}

impl SystemClock {
    fn new() -> Self {
        Self {
            start: Instant::now(),
        }
    }
}

impl ClockPort for SystemClock {
    fn unix_ms(&self) -> i64 {
        let dur = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or(Duration::ZERO);
        i64::try_from(dur.as_millis()).unwrap_or(i64::MAX)
    }

    fn monotonic(&self) -> Duration {
        self.start.elapsed()
    }
}

#[derive(Debug)]
struct ServerRuntime {
    config: McpServerConfig,
    session_id: Option<String>,
    protocol_version: Option<String>,
    breaker: CircuitBreaker,
}

#[derive(Clone)]
struct ServerSnapshot {
    config: McpServerConfig,
    session_id: Option<String>,
    initialized: bool,
}

/// Standard MCP Client L2 adapter implementing `McpClientPort`.
///
/// Features:
/// - JSON-RPC 2.0 `initialize`, `tools/list`, and `tools/call` over swappable `McpTransport`.
/// - TTL-bounded tool catalog cache with pagination cycle protection.
/// - Per-call cooperative cancellation and hard timeout enforcement.
/// - Hard byte limiting and UTF-8 safe output truncation.
/// - Deterministic 4xx zero-retry policy and RFC 9457 `ProblemDetails` mapping.
pub struct McpClient {
    transport: Arc<dyn McpTransport>,
    secrets: Option<Arc<dyn SecretStorePort>>,
    clock: Arc<dyn ClockPort>,
    servers: RwLock<HashMap<McpServerId, ServerRuntime>>,
    cache: Mutex<ToolCatalogCache>,
    inflight: Mutex<HashMap<ToolCallId, CancelToken>>,
    next_id: AtomicU64,
}

impl fmt::Debug for McpClient {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        let server_count = self.servers.read().map(|m| m.len()).unwrap_or(0);
        let inflight_count = self.inflight.lock().map(|m| m.len()).unwrap_or(0);
        f.debug_struct("McpClient")
            .field("server_count", &server_count)
            .field("inflight_count", &inflight_count)
            .field("has_secret_store", &self.secrets.is_some())
            .finish()
    }
}

struct InflightGuard<'a> {
    inflight: &'a Mutex<HashMap<ToolCallId, CancelToken>>,
    id: ToolCallId,
}

impl Drop for InflightGuard<'_> {
    fn drop(&mut self) {
        let mut map = match self.inflight.lock() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };
        map.remove(&self.id);
    }
}

impl McpClient {
    /// Creates a new MCP client backed by the given transport.
    pub fn new(transport: Arc<dyn McpTransport>) -> Self {
        Self {
            transport,
            secrets: None,
            clock: Arc::new(SystemClock::new()),
            servers: RwLock::new(HashMap::new()),
            cache: Mutex::new(ToolCatalogCache::default()),
            inflight: Mutex::new(HashMap::new()),
            next_id: AtomicU64::new(1),
        }
    }

    /// Attaches a `SecretStorePort` used strictly at call time to inject bearer credentials.
    pub fn with_secret_store(mut self, secrets: Arc<dyn SecretStorePort>) -> Self {
        self.secrets = Some(secrets);
        self
    }

    /// Attaches a custom `ClockPort` for deterministic TTL and circuit-breaker testing.
    pub fn with_clock(mut self, clock: Arc<dyn ClockPort>) -> Self {
        self.clock = clock;
        self
    }

    /// Registers or replaces an MCP server configuration and clears its cached tool catalog.
    pub fn register_server(&self, config: McpServerConfig) -> Result<(), McpError> {
        config.validate()?;
        let server_id = config.server_id.clone();
        let breaker = CircuitBreaker::new(config.failure_threshold, config.circuit_open_duration);
        {
            let mut servers = match self.servers.write() {
                Ok(g) => g,
                Err(poisoned) => poisoned.into_inner(),
            };
            servers.insert(
                server_id.clone(),
                ServerRuntime {
                    config,
                    session_id: None,
                    protocol_version: None,
                    breaker,
                },
            );
        }
        self.invalidate_tool_cache(&server_id);
        Ok(())
    }

    /// Removes a registered MCP server and invalidates its cached tool catalog.
    pub fn unregister_server(&self, server: &McpServerId) {
        {
            let mut servers = match self.servers.write() {
                Ok(g) => g,
                Err(poisoned) => poisoned.into_inner(),
            };
            servers.remove(server);
        }
        self.invalidate_tool_cache(server);
    }

    /// Explicitly invalidates the cached tool catalog for `server`.
    pub fn invalidate_tool_cache(&self, server: &McpServerId) {
        let mut cache = match self.cache.lock() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };
        cache.invalidate(server);
    }

    /// Returns aggregate cache hit/miss/invalidation statistics.
    pub fn cache_stats(&self) -> CacheStats {
        let cache = match self.cache.lock() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };
        cache.stats()
    }

    /// Performs the MCP `initialize` handshake and sends `notifications/initialized`.
    pub fn initialize(&self, server: &McpServerId) -> Result<InitializeResult, McpError> {
        let cancel = CancelToken::new();
        self.initialize_inner(server, &cancel, None)
    }

    fn initialize_inner(
        &self,
        server: &McpServerId,
        cancel: &CancelToken,
        override_deadline: Option<Instant>,
    ) -> Result<InitializeResult, McpError> {
        let snapshot = self.snapshot_and_check_breaker(server)?;
        let deadline =
            override_deadline.unwrap_or_else(|| Instant::now() + snapshot.config.request_timeout);

        let params = InitializeParams {
            protocol_version: MCP_PROTOCOL_VERSION.to_owned(),
            capabilities: ClientCapabilities::default(),
            client_info: snapshot.config.client_info.clone(),
        };
        let params_value = serde_json::to_value(params)
            .map_err(|_| McpError::protocol("failed to encode initialize params"))?;

        let (result_value, session_id) = self.execute_rpc(
            &snapshot.config,
            snapshot.session_id.as_deref(),
            METHOD_INITIALIZE,
            Some(params_value),
            snapshot.config.max_response_bytes.get(),
            cancel,
            deadline,
        )?;

        let init: InitializeResult = serde_json::from_value(result_value)
            .map_err(|_| McpError::protocol("invalid initialize result payload"))?;
        if init.protocol_version.trim().is_empty() {
            return Err(McpError::protocol("server returned empty protocolVersion"));
        }

        let effective_session = session_id.or(snapshot.session_id);
        {
            let mut servers = match self.servers.write() {
                Ok(g) => g,
                Err(poisoned) => poisoned.into_inner(),
            };
            if let Some(rt) = servers.get_mut(server) {
                rt.session_id = effective_session.clone();
                rt.protocol_version = Some(init.protocol_version.clone());
                rt.breaker.record_success();
            }
        }

        // Best-effort `notifications/initialized`; server typically replies 202/204.
        let notif = JsonRpcNotification::new(METHOD_INITIALIZED, None);
        let _ = self.send_notification(
            &snapshot.config,
            effective_session.as_deref(),
            &notif,
            cancel,
            deadline,
        );

        Ok(init)
    }

    /// Returns the server's tool catalog, serving from TTL cache when fresh.
    pub fn list_tools(&self, server: &McpServerId) -> Result<Vec<ToolDescriptor>, McpError> {
        // Ensure server exists before consulting cache.
        let snapshot = self.snapshot_server(server)?;
        let now_ms = self.clock.unix_ms();
        {
            let mut cache = match self.cache.lock() {
                Ok(g) => g,
                Err(poisoned) => poisoned.into_inner(),
            };
            if let Some(cached) = cache.get(server, now_ms) {
                return Ok(cached);
            }
        }
        self.fetch_and_cache_tools(server, snapshot)
    }

    /// Bypasses and refreshes the cached tool catalog for `server`.
    pub fn list_tools_refresh(
        &self,
        server: &McpServerId,
    ) -> Result<Vec<ToolDescriptor>, McpError> {
        let snapshot = self.snapshot_server(server)?;
        self.invalidate_tool_cache(server);
        self.fetch_and_cache_tools(server, snapshot)
    }

    fn fetch_and_cache_tools(
        &self,
        server: &McpServerId,
        mut snapshot: ServerSnapshot,
    ) -> Result<Vec<ToolDescriptor>, McpError> {
        let cancel = CancelToken::new();
        let deadline = Instant::now() + snapshot.config.request_timeout;

        if !snapshot.initialized {
            self.initialize_inner(server, &cancel, Some(deadline))?;
            snapshot = self.snapshot_server(server)?;
        }

        let mut all_tools = Vec::new();
        let mut cursor: Option<String> = None;
        let mut seen_cursors: HashSet<String> = HashSet::new();

        for _ in 0..snapshot.config.max_list_pages {
            let params = ToolsListParams {
                cursor: cursor.clone(),
            };
            let params_value = serde_json::to_value(params)
                .map_err(|_| McpError::protocol("failed to encode tools/list params"))?;

            let (result_value, _) = self.execute_rpc(
                &snapshot.config,
                snapshot.session_id.as_deref(),
                METHOD_TOOLS_LIST,
                Some(params_value),
                snapshot.config.max_response_bytes.get(),
                &cancel,
                deadline,
            )?;

            let page: ToolsListResult = serde_json::from_value(result_value)
                .map_err(|_| McpError::protocol("invalid tools/list result payload"))?;
            all_tools.extend(page.tools);

            match page.next_cursor {
                Some(next) if !next.is_empty() => {
                    if !seen_cursors.insert(next.clone()) {
                        return Err(McpError::protocol("tools/list pagination cursor cycle"));
                    }
                    cursor = Some(next);
                }
                _ => {
                    let now_ms = self.clock.unix_ms();
                    let mut cache = match self.cache.lock() {
                        Ok(g) => g,
                        Err(poisoned) => poisoned.into_inner(),
                    };
                    cache.insert(
                        server.clone(),
                        all_tools.clone(),
                        now_ms,
                        snapshot.config.tool_cache_ttl,
                    );
                    return Ok(all_tools);
                }
            }
        }

        Err(McpError::protocol("tools/list exceeded max_list_pages"))
    }

    /// Invokes `tools/call` with timeout, cooperative cancellation, retry policy,
    /// and hard output byte limiting.
    pub fn call_tool(
        &self,
        server: &McpServerId,
        request: ToolRequest,
    ) -> Result<ToolCallOutcome, McpError> {
        let cancel = CancelToken::new();
        {
            let mut inflight = match self.inflight.lock() {
                Ok(g) => g,
                Err(poisoned) => poisoned.into_inner(),
            };
            inflight.insert(request.id.clone(), cancel.clone());
        }
        let _guard = InflightGuard {
            inflight: &self.inflight,
            id: request.id.clone(),
        };

        let mut snapshot = self.snapshot_and_check_breaker(server)?;
        let effective_timeout = request.timeout.min(snapshot.config.request_timeout);
        if effective_timeout.is_zero() {
            return Err(McpError::Timeout);
        }
        let deadline = Instant::now() + effective_timeout;

        if !snapshot.initialized {
            self.initialize_inner(server, &cancel, Some(deadline))?;
            snapshot = self.snapshot_server(server)?;
        }

        let params = ToolCallParams {
            name: request.name,
            arguments: request.arguments,
        };
        let params_value = serde_json::to_value(params)
            .map_err(|_| McpError::protocol("failed to encode tools/call params"))?;

        let (result_value, _) = self.execute_rpc(
            &snapshot.config,
            snapshot.session_id.as_deref(),
            METHOD_TOOLS_CALL,
            Some(params_value),
            snapshot.config.max_response_bytes.get(),
            &cancel,
            deadline,
        )?;

        let is_error = serde_json::from_value::<ToolCallResult>(result_value.clone())
            .map(|parsed| parsed.is_error)
            .unwrap_or(false);

        let original_bytes = json_byte_len(&result_value)?;
        let limit = request.max_output_bytes.get();
        let (limited_value, truncated) = if original_bytes > limit {
            match snapshot.config.output_policy {
                OutputOverflowPolicy::Reject => {
                    return Err(McpError::OutputTooLarge {
                        limit_bytes: limit,
                        actual_bytes: original_bytes,
                    });
                }
                OutputOverflowPolicy::Truncate => truncate_value_to_bytes(result_value, limit)?,
            }
        } else {
            (result_value, false)
        };

        Ok(ToolCallOutcome {
            result: limited_value,
            is_error,
            truncated,
            original_bytes,
        })
    }

    /// Cancels an in-flight tool call immediately if one matches `id`.
    pub fn cancel_call(&self, id: &ToolCallId) -> bool {
        let token = {
            let inflight = match self.inflight.lock() {
                Ok(g) => g,
                Err(poisoned) => poisoned.into_inner(),
            };
            inflight.get(id).cloned()
        };
        if let Some(tok) = token {
            tok.cancel();
            true
        } else {
            false
        }
    }

    fn snapshot_server(&self, server: &McpServerId) -> Result<ServerSnapshot, McpError> {
        let servers = match self.servers.read() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };
        let rt = servers.get(server).ok_or(McpError::ServerNotRegistered)?;
        Ok(ServerSnapshot {
            config: rt.config.clone(),
            session_id: rt.session_id.clone(),
            initialized: rt.protocol_version.is_some(),
        })
    }

    fn snapshot_and_check_breaker(&self, server: &McpServerId) -> Result<ServerSnapshot, McpError> {
        let now_ms = self.clock.unix_ms();
        let mut servers = match self.servers.write() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };
        let rt = servers
            .get_mut(server)
            .ok_or(McpError::ServerNotRegistered)?;
        rt.breaker.check(now_ms)?;
        Ok(ServerSnapshot {
            config: rt.config.clone(),
            session_id: rt.session_id.clone(),
            initialized: rt.protocol_version.is_some(),
        })
    }

    fn record_breaker_result(&self, server: &McpServerId, result: Result<(), &McpError>) {
        let now_ms = self.clock.unix_ms();
        let mut servers = match self.servers.write() {
            Ok(g) => g,
            Err(poisoned) => poisoned.into_inner(),
        };
        if let Some(rt) = servers.get_mut(server) {
            match result {
                Ok(()) => rt.breaker.record_success(),
                Err(err) => rt
                    .breaker
                    .record_failure(now_ms, err.trips_circuit_breaker()),
            }
        }
    }

    fn resolve_auth_header(
        &self,
        credential: Option<&CredentialRef>,
    ) -> Result<Option<HeaderSecret>, McpError> {
        let Some(cred_ref) = credential else {
            return Ok(None);
        };
        let Some(store) = &self.secrets else {
            return Err(McpError::SecretResolution(ErrorCode::Unauthenticated));
        };
        let mut resolved: Option<HeaderSecret> = None;
        store
            .with_secret(cred_ref, &mut |bytes| {
                if bytes.is_empty() {
                    return Err(ErrorCode::Unauthenticated);
                }
                resolved = Some(HeaderSecret::bearer(bytes));
                Ok(())
            })
            .map_err(McpError::SecretResolution)?;
        Ok(resolved)
    }

    fn next_request_id(&self) -> RequestId {
        RequestId::Number(self.next_id.fetch_add(1, Ordering::Relaxed))
    }

    #[allow(clippy::too_many_arguments)]
    fn execute_rpc(
        &self,
        config: &McpServerConfig,
        session_id: Option<&str>,
        method: &str,
        params: Option<Value>,
        max_bytes: usize,
        cancel: &CancelToken,
        deadline: Instant,
    ) -> Result<(Value, Option<String>), McpError> {
        let req_id = self.next_request_id();
        let envelope = JsonRpcRequest::new(req_id.clone(), method, params);
        let body = envelope.encode()?;

        let mut attempt = 0u32;
        loop {
            if cancel.is_cancelled() {
                return Err(McpError::Cancelled);
            }
            let remaining = deadline.saturating_duration_since(Instant::now());
            if remaining.is_zero() {
                let err = McpError::Timeout;
                self.record_breaker_result(&config.server_id, Err(&err));
                return Err(err);
            }

            let auth_header = self.resolve_auth_header(config.credential.as_ref())?;
            let transport_req = TransportRequest {
                endpoint: config.endpoint.clone(),
                body: body.clone(),
                session_id: session_id.map(str::to_owned),
                auth_header,
                timeout: remaining,
                max_bytes,
                accept_sse: true,
                cancel: cancel.clone(),
                is_notification: false,
            };

            let outcome = self.transport.send(transport_req);
            match outcome {
                Ok(resp) => {
                    if !(200..=299).contains(&resp.status) {
                        let err = McpError::HttpStatus {
                            status: resp.status,
                            retry_after_ms: resp.retry_after_ms,
                        };
                        self.record_breaker_result(&config.server_id, Err(&err));
                        if config.retry_policy.should_retry(&err, attempt) {
                            let delay = config.retry_policy.delay_for(&err, attempt);
                            let left = deadline.saturating_duration_since(Instant::now());
                            if left > delay {
                                if !cancel.wait_timeout(delay) {
                                    self.send_cancelled_notification(
                                        config,
                                        session_id,
                                        &req_id,
                                        "client cancelled",
                                    );
                                    return Err(McpError::Cancelled);
                                }
                                attempt = attempt.saturating_add(1);
                                continue;
                            }
                        }
                        return Err(err);
                    }

                    let is_sse = resp
                        .content_type
                        .as_deref()
                        .is_some_and(|ct| ct.to_ascii_lowercase().contains("text/event-stream"));
                    let payload_bytes = if is_sse {
                        extract_sse_jsonrpc_frame(&resp.body, &req_id, max_bytes)?
                    } else {
                        resp.body
                    };

                    match decode_response(&payload_bytes, &req_id, max_bytes) {
                        Ok(value) => {
                            self.record_breaker_result(&config.server_id, Ok(()));
                            return Ok((value, resp.session_id));
                        }
                        Err(err) => {
                            self.record_breaker_result(&config.server_id, Err(&err));
                            if config.retry_policy.should_retry(&err, attempt) {
                                let delay = config.retry_policy.delay_for(&err, attempt);
                                let left = deadline.saturating_duration_since(Instant::now());
                                if left > delay && cancel.wait_timeout(delay) {
                                    attempt = attempt.saturating_add(1);
                                    continue;
                                }
                                if cancel.is_cancelled() {
                                    return Err(McpError::Cancelled);
                                }
                            }
                            return Err(err);
                        }
                    }
                }
                Err(McpError::Cancelled) => {
                    self.send_cancelled_notification(
                        config,
                        session_id,
                        &req_id,
                        "client cancelled",
                    );
                    return Err(McpError::Cancelled);
                }
                Err(err) => {
                    self.record_breaker_result(&config.server_id, Err(&err));
                    if config.retry_policy.should_retry(&err, attempt) {
                        let delay = config.retry_policy.delay_for(&err, attempt);
                        let left = deadline.saturating_duration_since(Instant::now());
                        if left > delay {
                            if !cancel.wait_timeout(delay) {
                                self.send_cancelled_notification(
                                    config,
                                    session_id,
                                    &req_id,
                                    "client cancelled",
                                );
                                return Err(McpError::Cancelled);
                            }
                            attempt = attempt.saturating_add(1);
                            continue;
                        }
                    }
                    return Err(err);
                }
            }
        }
    }

    fn send_notification(
        &self,
        config: &McpServerConfig,
        session_id: Option<&str>,
        notification: &JsonRpcNotification,
        cancel: &CancelToken,
        deadline: Instant,
    ) -> Result<(), McpError> {
        let remaining = deadline.saturating_duration_since(Instant::now());
        if remaining.is_zero() {
            return Err(McpError::Timeout);
        }
        let body = notification.encode()?;
        let auth_header = self.resolve_auth_header(config.credential.as_ref())?;
        let req = TransportRequest {
            endpoint: config.endpoint.clone(),
            body,
            session_id: session_id.map(str::to_owned),
            auth_header,
            timeout: remaining,
            max_bytes: config.max_response_bytes.get().min(64 * 1024),
            accept_sse: false,
            cancel: cancel.clone(),
            is_notification: true,
        };
        let resp = self.transport.send(req)?;
        if (200..=299).contains(&resp.status) {
            Ok(())
        } else {
            Err(McpError::HttpStatus {
                status: resp.status,
                retry_after_ms: resp.retry_after_ms,
            })
        }
    }

    fn send_cancelled_notification(
        &self,
        config: &McpServerConfig,
        session_id: Option<&str>,
        request_id: &RequestId,
        reason: &str,
    ) {
        let Ok(params) = serde_json::to_value(CancelledNotificationParams {
            request_id: request_id.clone(),
            reason: Some(reason.to_owned()),
        }) else {
            return;
        };
        let notif = JsonRpcNotification::new(METHOD_CANCELLED, Some(params));
        let fresh_cancel = CancelToken::new();
        let deadline = Instant::now() + Duration::from_millis(250);
        let _ = self.send_notification(config, session_id, &notif, &fresh_cancel, deadline);
    }
}

impl McpClientPort for McpClient {
    fn call(&self, server: &McpServerId, request: ToolRequest) -> Result<Value, ErrorCode> {
        self.call_tool(server, request)
            .map(|outcome| outcome.result)
            .map_err(|err| err.error_code())
    }

    fn cancel(&self, id: &ToolCallId) -> Result<(), ErrorCode> {
        let _ = self.cancel_call(id);
        Ok(())
    }
}
