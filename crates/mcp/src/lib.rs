#![forbid(unsafe_code)]
#![warn(missing_debug_implementations, unreachable_pub)]
//! L2 standard MCP Client adapter (`huayu-agent-mcp`).
//!
//! Provides:
//! - JSON-RPC 2.0 request/notification/response codec (including Streamable HTTP SSE framing).
//! - MCP `initialize`, `tools/list`, and `tools/call` models and lifecycle orchestration.
//! - TTL-bounded tool catalog caching with pagination cycle protection.
//! - Cooperative cancellation, hard timeouts, and UTF-8 safe output byte limiting.
//! - Deterministic 4xx zero-retry policy and RFC 9457 `ProblemDetails` mapping.

mod cache;
mod client;
mod config;
mod error;
mod jsonrpc;
mod protocol;
mod transport;

pub use cache::CacheStats;
pub use client::McpClient;
pub use config::{
    DEFAULT_CIRCUIT_OPEN_DURATION, DEFAULT_FAILURE_THRESHOLD, DEFAULT_MAX_LIST_PAGES,
    DEFAULT_MAX_RESPONSE_BYTES, DEFAULT_REQUEST_TIMEOUT, DEFAULT_TOOL_CACHE_TTL, McpEndpoint,
    McpServerConfig, OutputOverflowPolicy, RetryPolicy,
};
pub use error::McpError;
pub use jsonrpc::{
    JSONRPC_VERSION, JsonRpcErrorObject, JsonRpcNotification, JsonRpcRequest, JsonRpcResponse,
    RequestId, decode_response, extract_sse_jsonrpc_frame,
};
pub use protocol::{
    CancelledNotificationParams, ClientCapabilities, ClientInfo, InitializeParams,
    InitializeResult, MCP_PROTOCOL_VERSION, METHOD_CANCELLED, METHOD_INITIALIZE,
    METHOD_INITIALIZED, METHOD_TOOLS_CALL, METHOD_TOOLS_LIST, SESSION_ID_HEADER,
    ServerCapabilities, ServerInfo, ToolCallOutcome, ToolCallParams, ToolCallResult,
    ToolDescriptor, ToolsCapability, ToolsListParams, ToolsListResult, truncate_value_to_bytes,
};
pub use transport::{
    CancelToken, HeaderSecret, HttpTransport, McpTransport, TransportRequest, TransportResponse,
};

#[cfg(test)]
mod client_tests;
