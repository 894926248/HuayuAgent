use crate::error::McpError;
use serde::{Deserialize, Serialize};
use serde_json::Value;

/// Required JSON-RPC protocol version string.
pub const JSONRPC_VERSION: &str = "2.0";

/// JSON-RPC 2.0 request identifier.
#[derive(Clone, Debug, Eq, PartialEq, Hash, Serialize, Deserialize)]
#[serde(untagged)]
pub enum RequestId {
    Number(u64),
    String(String),
}

/// Outbound JSON-RPC 2.0 request envelope.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct JsonRpcRequest {
    pub jsonrpc: String,
    pub id: RequestId,
    pub method: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub params: Option<Value>,
}

impl JsonRpcRequest {
    /// Creates a new JSON-RPC 2.0 request envelope.
    pub fn new(id: RequestId, method: impl Into<String>, params: Option<Value>) -> Self {
        Self {
            jsonrpc: JSONRPC_VERSION.to_owned(),
            id,
            method: method.into(),
            params,
        }
    }

    /// Encodes this request as UTF-8 JSON bytes.
    pub fn encode(&self) -> Result<Vec<u8>, McpError> {
        serde_json::to_vec(self)
            .map_err(|_| McpError::protocol("failed to encode JSON-RPC request"))
    }
}

/// Outbound JSON-RPC 2.0 notification envelope (no `id`, no response expected).
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct JsonRpcNotification {
    pub jsonrpc: String,
    pub method: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub params: Option<Value>,
}

impl JsonRpcNotification {
    /// Creates a new JSON-RPC 2.0 notification envelope.
    pub fn new(method: impl Into<String>, params: Option<Value>) -> Self {
        Self {
            jsonrpc: JSONRPC_VERSION.to_owned(),
            method: method.into(),
            params,
        }
    }

    /// Encodes this notification as UTF-8 JSON bytes.
    pub fn encode(&self) -> Result<Vec<u8>, McpError> {
        serde_json::to_vec(self)
            .map_err(|_| McpError::protocol("failed to encode JSON-RPC notification"))
    }
}

/// JSON-RPC 2.0 error object.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct JsonRpcErrorObject {
    pub code: i64,
    pub message: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub data: Option<Value>,
}

/// Inbound JSON-RPC 2.0 response envelope.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct JsonRpcResponse {
    pub jsonrpc: String,
    #[serde(default)]
    pub id: Option<RequestId>,
    #[serde(default)]
    pub result: Option<Value>,
    #[serde(default)]
    pub error: Option<JsonRpcErrorObject>,
}

/// Decodes and validates a JSON-RPC 2.0 response body against `expected_id` and `max_bytes`.
pub fn decode_response(
    bytes: &[u8],
    expected_id: &RequestId,
    max_bytes: usize,
) -> Result<Value, McpError> {
    if bytes.len() > max_bytes {
        return Err(McpError::OutputTooLarge {
            limit_bytes: max_bytes,
            actual_bytes: bytes.len(),
        });
    }

    let response: JsonRpcResponse = serde_json::from_slice(bytes)
        .map_err(|_| McpError::protocol("malformed JSON-RPC response"))?;

    if response.jsonrpc != JSONRPC_VERSION {
        return Err(McpError::protocol("unsupported jsonrpc version"));
    }

    match (response.result, response.error) {
        (Some(result), None) => {
            if response.id.as_ref() != Some(expected_id) {
                return Err(McpError::protocol("response id mismatch"));
            }
            Ok(result)
        }
        (None, Some(err)) => {
            if let Some(ref id) = response.id
                && id != expected_id
            {
                return Err(McpError::protocol("error response id mismatch"));
            }
            Err(McpError::rpc(err.code, err.message))
        }
        (Some(_), Some(_)) => Err(McpError::protocol(
            "response contains both result and error",
        )),
        (None, None) => Err(McpError::protocol("response missing both result and error")),
    }
}

/// Extracts the JSON-RPC payload matching `expected_id` from a `text/event-stream` body.
/// Falls back to the first non-empty SSE `data:` frame if none carries a matching `id`.
pub fn extract_sse_jsonrpc_frame(
    body: &[u8],
    expected_id: &RequestId,
    max_bytes: usize,
) -> Result<Vec<u8>, McpError> {
    if body.len() > max_bytes {
        return Err(McpError::OutputTooLarge {
            limit_bytes: max_bytes,
            actual_bytes: body.len(),
        });
    }

    let text =
        std::str::from_utf8(body).map_err(|_| McpError::protocol("SSE body is not valid UTF-8"))?;

    let mut data_lines: Vec<&str> = Vec::new();
    let mut first_frame: Option<Vec<u8>> = None;

    let mut flush_event = |lines: &mut Vec<&str>| -> Option<Vec<u8>> {
        if lines.is_empty() {
            return None;
        }
        let joined = lines.join("\n");
        lines.clear();
        let trimmed = joined.trim();
        if trimmed.is_empty() || trimmed == "[DONE]" {
            return None;
        }
        let bytes = trimmed.as_bytes().to_vec();
        if let Ok(resp) = serde_json::from_slice::<JsonRpcResponse>(&bytes) {
            if resp.id.as_ref() == Some(expected_id) {
                return Some(bytes);
            }
            if first_frame.is_none() && (resp.result.is_some() || resp.error.is_some()) {
                first_frame = Some(bytes);
            }
        } else if first_frame.is_none() {
            first_frame = Some(bytes);
        }
        None
    };

    for raw_line in text.lines() {
        let line = raw_line.strip_suffix('\r').unwrap_or(raw_line);
        if line.is_empty() {
            if let Some(matched) = flush_event(&mut data_lines) {
                return Ok(matched);
            }
            continue;
        }
        if line.starts_with(':') {
            continue;
        }
        if let Some(rest) = line.strip_prefix("data:") {
            let value = rest.strip_prefix(' ').unwrap_or(rest);
            data_lines.push(value);
        }
    }

    if let Some(matched) = flush_event(&mut data_lines) {
        return Ok(matched);
    }

    first_frame.ok_or_else(|| McpError::protocol("SSE stream contained no JSON-RPC response"))
}
