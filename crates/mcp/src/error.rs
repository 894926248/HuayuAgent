use huayu_agent_types::{ErrorCode, ProblemDetails};
use thiserror::Error;

const MAX_DIAGNOSTIC_CHARS: usize = 200;

/// Redacts likely credentials and truncates untrusted diagnostic text.
pub(crate) fn redact_diagnostic(raw: &str) -> String {
    let lower = raw.to_ascii_lowercase();
    let sensitive = [
        "bearer ",
        "authorization",
        "api_key",
        "apikey",
        "api-key",
        "secret",
        "password",
        "token=",
        "sk-",
        "basic ",
    ];
    if sensitive.iter().any(|needle| lower.contains(needle)) {
        return "[redacted]".to_owned();
    }

    let mut out = String::new();
    for ch in raw.chars().take(MAX_DIAGNOSTIC_CHARS) {
        if !ch.is_control() || ch == ' ' {
            out.push(ch);
        }
    }
    if raw.chars().count() > MAX_DIAGNOSTIC_CHARS {
        out.push_str("...");
    }
    out
}

/// Errors produced by the MCP JSON-RPC 2.0 client adapter.
#[derive(Clone, Debug, Eq, PartialEq, Error)]
pub enum McpError {
    #[error("invalid MCP endpoint: {0}")]
    InvalidEndpoint(String),
    #[error("invalid MCP configuration: {0}")]
    InvalidConfig(&'static str),
    #[error("invalid JSON-RPC 2.0 protocol message: {0}")]
    Protocol(String),
    #[error("JSON-RPC error {code}: {message}")]
    RpcError { code: i64, message: String },
    #[error("HTTP error status {status}")]
    HttpStatus {
        status: u16,
        retry_after_ms: Option<u64>,
    },
    #[error("MCP request timed out")]
    Timeout,
    #[error("MCP request cancelled")]
    Cancelled,
    #[error("MCP output exceeded limit of {limit_bytes} bytes (actual {actual_bytes} bytes)")]
    OutputTooLarge {
        limit_bytes: usize,
        actual_bytes: usize,
    },
    #[error("MCP transport unavailable: {0}")]
    TransportUnavailable(String),
    #[error("MCP server is not registered")]
    ServerNotRegistered,
    #[error("MCP session is not initialized")]
    NotInitialized,
    #[error("MCP circuit breaker open until {retry_at_ms}")]
    CircuitOpen { retry_at_ms: i64 },
    #[error("secret resolution failed: {0}")]
    SecretResolution(ErrorCode),
    #[error("internal MCP adapter error: {0}")]
    Internal(ErrorCode),
}

impl McpError {
    /// Constructs a sanitized protocol error.
    pub(crate) fn protocol(message: impl AsRef<str>) -> Self {
        Self::Protocol(redact_diagnostic(message.as_ref()))
    }

    /// Constructs a sanitized JSON-RPC error, dropping untrusted `data`.
    pub(crate) fn rpc(code: i64, message: impl AsRef<str>) -> Self {
        Self::RpcError {
            code,
            message: redact_diagnostic(message.as_ref()),
        }
    }

    /// Constructs a sanitized endpoint validation error.
    pub(crate) fn invalid_endpoint(message: impl AsRef<str>) -> Self {
        Self::InvalidEndpoint(redact_diagnostic(message.as_ref()))
    }

    /// Constructs a sanitized transport error.
    pub(crate) fn transport(message: impl AsRef<str>) -> Self {
        Self::TransportUnavailable(redact_diagnostic(message.as_ref()))
    }

    /// Returns `true` for deterministic 4xx HTTP responses that must never be retried.
    /// HTTP `429 Too Many Requests` is explicitly excluded because it is rate-limiting.
    pub fn is_deterministic_4xx(&self) -> bool {
        matches!(self, Self::HttpStatus { status, .. } if (400..=499).contains(status) && *status != 429)
    }

    /// Returns whether this failure should count toward tripping the outage circuit breaker.
    pub(crate) fn trips_circuit_breaker(&self) -> bool {
        match self {
            Self::HttpStatus { status, .. } => *status >= 500 || *status == 429,
            Self::Timeout | Self::TransportUnavailable(_) => true,
            Self::RpcError { code, .. } => *code == -32603,
            Self::InvalidEndpoint(_)
            | Self::InvalidConfig(_)
            | Self::Protocol(_)
            | Self::Cancelled
            | Self::OutputTooLarge { .. }
            | Self::ServerNotRegistered
            | Self::NotInitialized
            | Self::CircuitOpen { .. }
            | Self::SecretResolution(_)
            | Self::Internal(_) => false,
        }
    }

    /// Returns any server-supplied `Retry-After` hint in milliseconds.
    pub fn retry_after_ms(&self) -> Option<u64> {
        match self {
            Self::HttpStatus { retry_after_ms, .. } => *retry_after_ms,
            _ => None,
        }
    }

    /// Maps adapter errors to the closed `HuayuAgent/1` error catalog.
    /// HTTP `426` is intentionally mapped to `ProviderDeterministic4xx` (status `422`).
    pub fn error_code(&self) -> ErrorCode {
        match self {
            Self::InvalidEndpoint(_)
            | Self::InvalidConfig(_)
            | Self::Protocol(_)
            | Self::OutputTooLarge { .. } => ErrorCode::InvalidArgument,
            Self::HttpStatus { status, .. } => match *status {
                400 => ErrorCode::InvalidArgument,
                401 => ErrorCode::Unauthenticated,
                403 => ErrorCode::PermissionDenied,
                404 => ErrorCode::NotFound,
                409 => ErrorCode::InvalidStateTransition,
                422 | 426 => ErrorCode::ProviderDeterministic4xx,
                429 => ErrorCode::RateLimited,
                s if (400..=499).contains(&s) => ErrorCode::ProviderDeterministic4xx,
                _ => ErrorCode::ProviderUnavailable,
            },
            Self::RpcError { code, .. } => match *code {
                -32700 | -32600 | -32602 => ErrorCode::InvalidArgument,
                -32601 => ErrorCode::NotFound,
                -32001 => ErrorCode::Unauthenticated,
                -32003 => ErrorCode::PermissionDenied,
                -32029 => ErrorCode::RateLimited,
                _ => ErrorCode::ProviderUnavailable,
            },
            Self::Timeout => ErrorCode::ProviderUnavailable,
            Self::Cancelled | Self::NotInitialized => ErrorCode::InvalidStateTransition,
            Self::ServerNotRegistered => ErrorCode::NotFound,
            Self::CircuitOpen { .. } | Self::TransportUnavailable(_) => {
                ErrorCode::BridgeUnavailable
            }
            Self::SecretResolution(code) | Self::Internal(code) => *code,
        }
    }

    /// Returns whether this error is eligible for bounded retry.
    /// Always `false` for deterministic 4xx errors.
    pub fn is_retryable(&self) -> bool {
        !self.is_deterministic_4xx() && self.error_code().retryable()
    }

    /// Converts this error to a redacted RFC 9457 `ProblemDetails`.
    /// Never exposes raw diagnostic strings, credentials, or HTTP `426`.
    pub fn to_problem(&self) -> ProblemDetails {
        ProblemDetails::new(self.error_code())
    }
}
