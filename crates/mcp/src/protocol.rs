use crate::error::McpError;
use crate::jsonrpc::RequestId;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

/// Default MCP protocol revision spoken during Streamable HTTP `initialize`.
pub const MCP_PROTOCOL_VERSION: &str = "2025-03-26";
/// Standard MCP method names.
pub const METHOD_INITIALIZE: &str = "initialize";
pub const METHOD_INITIALIZED: &str = "notifications/initialized";
pub const METHOD_TOOLS_LIST: &str = "tools/list";
pub const METHOD_TOOLS_CALL: &str = "tools/call";
pub const METHOD_CANCELLED: &str = "notifications/cancelled";
/// Streamable HTTP session correlation header.
pub const SESSION_ID_HEADER: &str = "Mcp-Session-Id";

/// Client identity announced during MCP `initialize`.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct ClientInfo {
    pub name: String,
    pub version: String,
}

impl Default for ClientInfo {
    fn default() -> Self {
        Self {
            name: "huayu-agent".to_owned(),
            version: env!("CARGO_PKG_VERSION").to_owned(),
        }
    }
}

/// Server identity returned by MCP `initialize`.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct ServerInfo {
    pub name: String,
    pub version: String,
}

/// Client capability declaration.
#[derive(Clone, Debug, Default, Eq, PartialEq, Serialize, Deserialize)]
pub struct ClientCapabilities {}

/// Server `tools` capability metadata.
#[derive(Clone, Debug, Default, Eq, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ToolsCapability {
    #[serde(default)]
    pub list_changed: bool,
}

/// Server capability declaration returned by MCP `initialize`.
#[derive(Clone, Debug, Default, Eq, PartialEq, Serialize, Deserialize)]
pub struct ServerCapabilities {
    #[serde(default)]
    pub tools: Option<ToolsCapability>,
}

/// Parameters for MCP `initialize`.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct InitializeParams {
    pub protocol_version: String,
    pub capabilities: ClientCapabilities,
    pub client_info: ClientInfo,
}

/// Response payload of MCP `initialize`.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct InitializeResult {
    pub protocol_version: String,
    #[serde(default)]
    pub capabilities: ServerCapabilities,
    pub server_info: ServerInfo,
    #[serde(default)]
    pub instructions: Option<String>,
}

/// Tool definition returned by MCP `tools/list`.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ToolDescriptor {
    pub name: String,
    #[serde(default)]
    pub description: Option<String>,
    #[serde(default = "empty_object")]
    pub input_schema: Value,
}

fn empty_object() -> Value {
    Value::Object(serde_json::Map::new())
}

/// Parameters for MCP `tools/list`.
#[derive(Clone, Debug, Default, Eq, PartialEq, Serialize, Deserialize)]
pub struct ToolsListParams {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub cursor: Option<String>,
}

/// Response payload of MCP `tools/list`.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ToolsListResult {
    pub tools: Vec<ToolDescriptor>,
    #[serde(default)]
    pub next_cursor: Option<String>,
}

/// Parameters for MCP `tools/call`.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct ToolCallParams {
    pub name: String,
    pub arguments: Value,
}

/// Parsed response payload of MCP `tools/call`.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ToolCallResult {
    #[serde(default)]
    pub content: Vec<Value>,
    #[serde(default)]
    pub structured_content: Option<Value>,
    #[serde(default)]
    pub is_error: bool,
}

/// Outcome returned by `McpClient::call_tool` after output limiting.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct ToolCallOutcome {
    pub result: Value,
    pub is_error: bool,
    pub truncated: bool,
    pub original_bytes: usize,
}

/// Parameters for MCP `notifications/cancelled`.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CancelledNotificationParams {
    pub request_id: RequestId,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub reason: Option<String>,
}

/// Returns the serialized UTF-8 JSON byte length of `value`.
pub(crate) fn json_byte_len(value: &Value) -> Result<usize, McpError> {
    serde_json::to_vec(value)
        .map(|bytes| bytes.len())
        .map_err(|_| McpError::protocol("failed to serialize JSON value"))
}

/// Truncates a string to at most `max_bytes` UTF-8 bytes on a valid char boundary.
fn truncate_utf8(input: &str, max_bytes: usize) -> &str {
    if input.len() <= max_bytes {
        return input;
    }
    let mut end = max_bytes;
    while end > 0 && !input.is_char_boundary(end) {
        end -= 1;
    }
    &input[..end]
}

/// Enforces a hard serialized JSON byte budget on a tool output value.
/// Returns `(value, truncated)`. Guarantees serialized byte length `<= max_bytes`.
pub fn truncate_value_to_bytes(value: Value, max_bytes: usize) -> Result<(Value, bool), McpError> {
    let original_bytes = json_byte_len(&value)?;
    if original_bytes <= max_bytes {
        return Ok((value, false));
    }

    let raw_preview = match &value {
        Value::String(text) => text.clone(),
        other => serde_json::to_string(other)
            .map_err(|_| McpError::protocol("failed to serialize tool output for truncation"))?,
    };

    // Binary search the longest UTF-8 preview that still fits inside the JSON envelope.
    let mut low = 0usize;
    let mut high = raw_preview.len().min(max_bytes);
    let mut best: Option<Value> = None;
    while low <= high {
        let mid = low + (high - low) / 2;
        let slice = truncate_utf8(&raw_preview, mid);
        let candidate = json!({
            "truncated": true,
            "original_bytes": original_bytes,
            "content": slice,
        });
        if json_byte_len(&candidate)? <= max_bytes {
            best = Some(candidate);
            low = mid.saturating_add(1);
        } else if mid == 0 {
            break;
        } else {
            high = mid - 1;
        }
    }

    if let Some(candidate) = best {
        return Ok((candidate, true));
    }

    for sentinel in [
        json!({ "truncated": true }),
        json!("[truncated]"),
        json!(null),
        json!(0),
    ] {
        if json_byte_len(&sentinel)? <= max_bytes {
            return Ok((sentinel, true));
        }
    }

    Err(McpError::OutputTooLarge {
        limit_bytes: max_bytes,
        actual_bytes: original_bytes,
    })
}
