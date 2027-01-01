use crate::Protocol;
use huayu_agent_ports::ProviderDelta;
use huayu_agent_types::{ErrorCode, ErrorCode::ProviderUnavailable as Invalid, ToolCallId};
use serde_json::Value;
use std::collections::BTreeMap;

type Sink<'a> = dyn FnMut(ProviderDelta) -> Result<(), ErrorCode> + 'a;
#[derive(Default)]
struct Call {
    id: Option<ToolCallId>,
    name: Option<String>,
    args: String,
    input: Option<Value>,
}
impl Call {
    fn identity(&mut self, v: &Value, function: &Value) -> Result<(), ErrorCode> {
        if let Some(id) = v.get("id") {
            self.id = Some(string(id)?.parse().map_err(|_| Invalid)?);
        }
        if let Some(name) = function.get("name") {
            self.name = Some(string(name)?.to_owned());
        }
        Ok(())
    }
    fn finish(self) -> Result<ProviderDelta, ErrorCode> {
        let arguments = if self.args.is_empty() {
            self.input.ok_or(Invalid)?
        } else {
            serde_json::from_str(&self.args).map_err(|_| Invalid)?
        };
        if !arguments.is_object() {
            return Err(Invalid);
        }
        Ok(ProviderDelta::ToolCall {
            id: self.id.ok_or(Invalid)?,
            name: self.name.filter(|n| !n.is_empty()).ok_or(Invalid)?,
            arguments,
        })
    }
}
fn string(v: &Value) -> Result<&str, ErrorCode> {
    v.as_str().ok_or(Invalid)
}
fn index(v: &Value) -> Result<u64, ErrorCode> {
    v["index"].as_u64().ok_or(Invalid)
}
fn text(v: &Value, reasoning: bool, emit: &mut Sink<'_>) -> Result<(), ErrorCode> {
    let s = string(v)?.to_owned();
    emit(if reasoning {
        ProviderDelta::Reasoning(s)
    } else {
        ProviderDelta::Text(s)
    })
}
#[derive(Default)]
pub(crate) struct Decoder {
    line: Vec<u8>,
    data: Vec<u8>,
    cr: bool,
    calls: BTreeMap<u64, Call>,
    pub(crate) cached_tokens: Option<u64>,
}
impl Decoder {
    /// SSE line endings are CR, LF or CRLF; a UTF-8 scalar may span chunks.
    pub(crate) fn feed(
        &mut self,
        protocol: Protocol,
        bytes: &[u8],
        emit: &mut Sink<'_>,
    ) -> Result<bool, ErrorCode> {
        for &byte in bytes {
            let skip = self.cr && byte == b'\n';
            self.cr = byte == b'\r';
            if skip {
                continue;
            }
            if !matches!(byte, b'\r' | b'\n') {
                self.line.push(byte);
                continue;
            }
            if self.line.is_empty() {
                if !self.data.is_empty() {
                    self.data.pop();
                    let data = std::mem::take(&mut self.data);
                    if self.event(protocol, &data, emit)? {
                        for call in std::mem::take(&mut self.calls).into_values() {
                            emit(call.finish()?)?;
                        }
                        return Ok(true);
                    }
                }
            } else if let Some(field) = self.line.strip_prefix(b"data:") {
                self.data
                    .extend_from_slice(field.strip_prefix(b" ").unwrap_or(field));
                self.data.push(b'\n');
            }
            self.line.clear();
        }
        Ok(false)
    }
    fn event(
        &mut self,
        protocol: Protocol,
        data: &[u8],
        emit: &mut Sink<'_>,
    ) -> Result<bool, ErrorCode> {
        if matches!(protocol, Protocol::OpenAi | Protocol::OpenRouter) && data == b"[DONE]" {
            return Ok(true);
        }
        let v: Value = serde_json::from_slice(data).map_err(|_| Invalid)?;
        if v.get("error").is_some() {
            return Err(Invalid);
        }
        let usage = match protocol {
            Protocol::OpenAi | Protocol::OpenRouter => {
                v.pointer("/usage/prompt_tokens_details/cached_tokens")
            }
            Protocol::Anthropic => v
                .pointer("/message/usage/cache_read_input_tokens")
                .or_else(|| v.pointer("/usage/cache_read_input_tokens")),
            Protocol::Gemini => v.pointer("/usageMetadata/cachedContentTokenCount"),
        };
        if let Some(count) = usage {
            self.cached_tokens = Some(count.as_u64().ok_or(Invalid)?);
        }
        match protocol {
            Protocol::OpenAi | Protocol::OpenRouter => {
                for choice in v["choices"].as_array().ok_or(Invalid)? {
                    let d = &choice["delta"];
                    if !d.is_object() {
                        return Err(Invalid);
                    }
                    for key in ["reasoning_content", "reasoning", "content"] {
                        if !d[key].is_null() {
                            text(&d[key], key != "content", emit)?;
                        }
                    }
                    if let Some(calls) = d.get("tool_calls") {
                        for piece in calls.as_array().ok_or(Invalid)? {
                            let call = self.calls.entry(index(piece)?).or_default();
                            let f = &piece["function"];
                            call.identity(piece, f)?;
                            if let Some(args) = f.get("arguments") {
                                call.args.push_str(string(args)?);
                            }
                        }
                    }
                }
            }
            Protocol::Anthropic => match string(&v["type"])? {
                "message_stop" => return Ok(true),
                "content_block_start" => {
                    let block = &v["content_block"];
                    match string(&block["type"])? {
                        "tool_use" => {
                            let mut call = Call::default();
                            call.identity(block, block)?;
                            call.input = block.get("input").cloned();
                            if self.calls.insert(index(&v)?, call).is_some() {
                                return Err(Invalid);
                            }
                        }
                        "thinking" | "text" => {
                            let key = string(&block["type"])?;
                            if !string(&block[key])?.is_empty() {
                                text(&block[key], key == "thinking", emit)?;
                            }
                        }
                        _ => return Err(Invalid),
                    }
                }
                "content_block_delta" => {
                    let d = &v["delta"];
                    match string(&d["type"])? {
                        "text_delta" => text(&d["text"], false, emit)?,
                        "thinking_delta" => text(&d["thinking"], true, emit)?,
                        "input_json_delta" => self
                            .calls
                            .get_mut(&index(&v)?)
                            .ok_or(Invalid)?
                            .args
                            .push_str(string(&d["partial_json"])?),
                        "signature_delta" => (),
                        _ => return Err(Invalid),
                    }
                }
                "message_start" | "content_block_stop" | "message_delta" | "ping" => (),
                _ => return Err(Invalid),
            },
            Protocol::Gemini => {
                let candidate = &v["candidates"][0];
                if let Some(parts) = candidate.pointer("/content/parts") {
                    for part in parts.as_array().ok_or(Invalid)? {
                        if let Some(f) = part.get("functionCall") {
                            let seq = self.calls.len() as u64;
                            let mut call = Call::default();
                            call.identity(f, f)?;
                            if call.id.is_none() {
                                call.id =
                                    Some(format!("gemini-{seq}").parse().map_err(|_| Invalid)?);
                            }
                            call.input = f.get("args").cloned();
                            self.calls.insert(seq, call);
                        } else {
                            text(&part["text"], part["thought"] == true, emit)?;
                        }
                    }
                }
                if let Some(reason) = candidate.get("finishReason") {
                    return if reason == "STOP" {
                        Ok(true)
                    } else {
                        Err(Invalid)
                    };
                }
                if !candidate.is_object() {
                    return Err(Invalid);
                }
            }
        }
        Ok(false)
    }
}
