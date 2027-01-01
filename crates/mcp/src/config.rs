use crate::error::McpError;
use crate::protocol::ClientInfo;
use huayu_agent_types::{CredentialRef, McpServerId};
use std::num::NonZeroUsize;
use std::time::Duration;

/// Default per-request timeout.
pub const DEFAULT_REQUEST_TIMEOUT: Duration = Duration::from_secs(30);
/// Default hard transport response cap (1 MiB).
pub const DEFAULT_MAX_RESPONSE_BYTES: usize = 1024 * 1024;
/// Default cached tool catalog lifetime.
pub const DEFAULT_TOOL_CACHE_TTL: Duration = Duration::from_secs(300);
/// Default pagination bound for `tools/list`.
pub const DEFAULT_MAX_LIST_PAGES: usize = 16;
/// Default consecutive outage failures before opening the circuit breaker.
pub const DEFAULT_FAILURE_THRESHOLD: u32 = 3;
/// Default circuit breaker open window.
pub const DEFAULT_CIRCUIT_OPEN_DURATION: Duration = Duration::from_secs(30);

/// Validated MCP server endpoint parsed at the boundary.
#[derive(Clone, Debug, Eq, PartialEq)]
pub enum McpEndpoint {
    Http {
        host: String,
        port: u16,
        path: String,
        authority: String,
    },
    Https {
        host: String,
        port: u16,
        path: String,
        authority: String,
    },
    Stdio {
        command: String,
        args: Vec<String>,
    },
}

impl McpEndpoint {
    /// Parses an `http://` or `https://` endpoint URL.
    /// Rejects embedded userinfo (`user:pass@`), control characters, fragments, and invalid ports.
    pub fn parse_url(raw: &str) -> Result<Self, McpError> {
        if raw.is_empty() || raw.chars().any(char::is_control) {
            return Err(McpError::invalid_endpoint("empty or control characters"));
        }
        let (is_https, rest) = if let Some(r) = raw.strip_prefix("http://") {
            (false, r)
        } else if let Some(r) = raw.strip_prefix("https://") {
            (true, r)
        } else {
            return Err(McpError::invalid_endpoint("scheme must be http or https"));
        };
        if rest.contains('#') {
            return Err(McpError::invalid_endpoint("fragments are not permitted"));
        }

        let (authority, path) = match rest.find('/') {
            Some(idx) => (&rest[..idx], &rest[idx..]),
            None => (rest, "/"),
        };
        if authority.is_empty() {
            return Err(McpError::invalid_endpoint("missing host"));
        }
        if authority.contains('@') {
            return Err(McpError::invalid_endpoint(
                "embedded credentials are forbidden; use CredentialRef",
            ));
        }

        let default_port = if is_https { 443 } else { 80 };
        let (host, port) = parse_host_port(authority, default_port)?;
        if host.is_empty() || host.contains([' ', '\t', '?']) {
            return Err(McpError::invalid_endpoint("invalid host"));
        }
        let normalized_authority = if port == default_port {
            host.clone()
        } else {
            format!("{host}:{port}")
        };

        let normalized_path = if path.is_empty() { "/" } else { path }.to_owned();
        if is_https {
            Ok(Self::Https {
                host,
                port,
                path: normalized_path,
                authority: normalized_authority,
            })
        } else {
            Ok(Self::Http {
                host,
                port,
                path: normalized_path,
                authority: normalized_authority,
            })
        }
    }

    /// Creates a validated stdio bridge endpoint description.
    pub fn stdio(command: impl Into<String>, args: Vec<String>) -> Result<Self, McpError> {
        let command = command.into();
        if command.trim().is_empty() || command.chars().any(char::is_control) {
            return Err(McpError::invalid_endpoint("invalid stdio command"));
        }
        Ok(Self::Stdio { command, args })
    }
}

fn parse_host_port(authority: &str, default_port: u16) -> Result<(String, u16), McpError> {
    if let Some(rest) = authority.strip_prefix('[') {
        let end = rest
            .find(']')
            .ok_or_else(|| McpError::invalid_endpoint("unterminated IPv6 host"))?;
        let host = format!("[{}]", &rest[..end]);
        let tail = &rest[end + 1..];
        let port = if tail.is_empty() {
            default_port
        } else if let Some(p) = tail.strip_prefix(':') {
            p.parse::<u16>()
                .map_err(|_| McpError::invalid_endpoint("invalid port"))?
        } else {
            return Err(McpError::invalid_endpoint("invalid IPv6 authority"));
        };
        if port == 0 {
            return Err(McpError::invalid_endpoint("port must be non-zero"));
        }
        return Ok((host, port));
    }

    match authority.rsplit_once(':') {
        Some((host, port_str)) if !host.contains(':') => {
            let port = port_str
                .parse::<u16>()
                .map_err(|_| McpError::invalid_endpoint("invalid port"))?;
            if port == 0 {
                return Err(McpError::invalid_endpoint("port must be non-zero"));
            }
            Ok((host.to_owned(), port))
        }
        _ => Ok((authority.to_owned(), default_port)),
    }
}

/// Action taken when a `tools/call` output exceeds `ToolRequest::max_output_bytes`.
#[derive(Clone, Copy, Debug, Default, Eq, PartialEq)]
pub enum OutputOverflowPolicy {
    #[default]
    Truncate,
    Reject,
}

/// Bounded exponential retry policy honoring zero-retry on deterministic 4xx.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct RetryPolicy {
    pub max_retries: u32,
    pub base_backoff: Duration,
    pub max_backoff: Duration,
}

impl Default for RetryPolicy {
    fn default() -> Self {
        Self {
            max_retries: 2,
            base_backoff: Duration::from_millis(50),
            max_backoff: Duration::from_secs(2),
        }
    }
}

impl RetryPolicy {
    /// Returns a policy that never retries any failure.
    pub fn no_retry() -> Self {
        Self {
            max_retries: 0,
            base_backoff: Duration::ZERO,
            max_backoff: Duration::ZERO,
        }
    }

    /// Returns `true` iff `attempt` (0-indexed) may be retried after `error`.
    /// Deterministic 4xx responses strictly return `false`.
    pub fn should_retry(&self, error: &McpError, attempt: u32) -> bool {
        if attempt >= self.max_retries {
            return false;
        }
        if error.is_deterministic_4xx() {
            return false;
        }
        error.is_retryable()
    }

    /// Computes the backoff wait before retrying after `attempt` (0-indexed).
    /// Honors `Retry-After` on rate-limited responses up to `max_backoff`.
    pub fn delay_for(&self, error: &McpError, attempt: u32) -> Duration {
        if let Some(ms) = error.retry_after_ms() {
            return Duration::from_millis(ms).min(self.max_backoff);
        }
        let shift = attempt.min(16);
        let factor = 1u32.checked_shl(shift).unwrap_or(u32::MAX);
        self.base_backoff
            .saturating_mul(factor)
            .min(self.max_backoff)
    }
}

/// Configuration for a registered MCP server.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct McpServerConfig {
    pub server_id: McpServerId,
    pub endpoint: McpEndpoint,
    pub credential: Option<CredentialRef>,
    pub request_timeout: Duration,
    pub max_response_bytes: NonZeroUsize,
    pub tool_cache_ttl: Duration,
    pub max_list_pages: usize,
    pub output_policy: OutputOverflowPolicy,
    pub retry_policy: RetryPolicy,
    pub failure_threshold: u32,
    pub circuit_open_duration: Duration,
    pub client_info: ClientInfo,
}

impl McpServerConfig {
    /// Creates a server configuration with safe production defaults.
    pub fn new(server_id: McpServerId, endpoint: McpEndpoint) -> Result<Self, McpError> {
        let max_response_bytes = NonZeroUsize::new(DEFAULT_MAX_RESPONSE_BYTES)
            .ok_or(McpError::InvalidConfig("max_response_bytes must be > 0"))?;
        Ok(Self {
            server_id,
            endpoint,
            credential: None,
            request_timeout: DEFAULT_REQUEST_TIMEOUT,
            max_response_bytes,
            tool_cache_ttl: DEFAULT_TOOL_CACHE_TTL,
            max_list_pages: DEFAULT_MAX_LIST_PAGES,
            output_policy: OutputOverflowPolicy::Truncate,
            retry_policy: RetryPolicy::default(),
            failure_threshold: DEFAULT_FAILURE_THRESHOLD,
            circuit_open_duration: DEFAULT_CIRCUIT_OPEN_DURATION,
            client_info: ClientInfo::default(),
        })
    }

    /// Validates invariants before registration.
    pub fn validate(&self) -> Result<(), McpError> {
        if self.request_timeout.is_zero() {
            return Err(McpError::InvalidConfig("request_timeout must be non-zero"));
        }
        if self.max_list_pages == 0 {
            return Err(McpError::InvalidConfig("max_list_pages must be non-zero"));
        }
        if self.failure_threshold == 0 {
            return Err(McpError::InvalidConfig(
                "failure_threshold must be non-zero",
            ));
        }
        Ok(())
    }
}
