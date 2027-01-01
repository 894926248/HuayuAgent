use crate::{Protocol, Route};
use huayu_agent_ports::ProviderRequest;
use huayu_agent_types::ErrorCode::{self, InvalidArgument};
use serde_json::{Value, json};
use std::collections::BTreeMap;

/// Fixed route prefix. BTreeMap canonicalizes the tool set independently
/// of discovery order; nested schema keys are sorted again at serialization.
#[derive(Clone, Debug)]
pub struct Prompt {
    pub h0: String,
    pub tools: BTreeMap<String, Value>,
}
impl Prompt {
    fn tools(&self, protocol: Protocol) -> Value {
        let tools: Vec<_> = self
            .tools
            .iter()
            .map(|(name, schema)| match protocol {
                Protocol::OpenAi | Protocol::OpenRouter => {
                    json!({"type":"function","function":{"name":name,"parameters":schema}})
                }
                Protocol::Anthropic => json!({"name":name,"input_schema":schema}),
                Protocol::Gemini => json!({"name":name,"parameters":schema}),
            })
            .collect();
        if protocol == Protocol::Gemini {
            json!([{"functionDeclarations":tools}])
        } else {
            Value::Array(tools)
        }
    }
}
fn field<'a>(v: &'a Value, name: &str) -> Result<&'a str, ErrorCode> {
    v[name].as_str().ok_or(InvalidArgument)
}

/// Translate the port's OpenAI-shaped finalized transcript. Adjacent results
/// share one user message for block-oriented APIs.
fn blocks(messages: &[Value], gemini: bool) -> Result<Vec<Value>, ErrorCode> {
    let mut out = Vec::new();
    let mut names = BTreeMap::new();
    let mut iter = messages.iter().peekable();
    while let Some(m) = iter.next() {
        let role = field(m, "role")?;
        let mut parts = Vec::new();
        if role == "tool" {
            let mut current = m;
            loop {
                let id = field(current, "tool_call_id")?;
                let name = names.remove(id).ok_or(InvalidArgument)?;
                let content = field(current, "content")?;
                parts.push(if gemini {
                    json!({"functionResponse":{"name":name,"response":{"output":content}}})
                } else {
                    json!({"type":"tool_result","tool_use_id":id,"content":content})
                });
                match iter.next_if(|v| v["role"] == "tool") {
                    Some(next) => current = next,
                    None => break,
                }
            }
        } else {
            if !matches!(role, "assistant" | "user") {
                return Err(InvalidArgument);
            }
            let text = field(m, "content")?;
            if !text.is_empty() {
                parts.push(if gemini {
                    json!({"text":text})
                } else {
                    json!({"type":"text","text":text})
                });
            }
            if let Some(calls) = m.get("tool_calls") {
                for call in calls.as_array().ok_or(InvalidArgument)? {
                    let id = field(call, "id")?;
                    let name = field(&call["function"], "name")?;
                    let input: Value = serde_json::from_str(field(&call["function"], "arguments")?)
                        .map_err(|_| InvalidArgument)?;
                    if names.insert(id, name).is_some() {
                        return Err(InvalidArgument);
                    }
                    parts.push(if gemini {
                        json!({"functionCall":{"name":name,"args":input}})
                    } else {
                        json!({"type":"tool_use","id":id,"name":name,"input":input})
                    });
                }
            }
        }
        let role = if role == "assistant" {
            if gemini { "model" } else { "assistant" }
        } else {
            "user"
        };
        out.push(if gemini {
            json!({"role":role,"parts":parts})
        } else {
            json!({"role":role,"content":parts})
        });
    }
    if !names.is_empty() {
        return Err(InvalidArgument);
    }
    Ok(out)
}
// Keep variable messages last even if the workspace enables preserve_order.
#[derive(serde::Serialize)]
struct WireBody {
    #[serde(flatten)]
    fixed: Value,
    #[serde(skip_serializing_if = "Option::is_none")]
    messages: Option<Value>,
    #[serde(skip_serializing_if = "Option::is_none")]
    contents: Option<Value>,
}
impl Route {
    pub fn encode(&self, req: &ProviderRequest) -> Result<Vec<u8>, ErrorCode> {
        if !req.stream || req.model.is_empty() {
            return Err(InvalidArgument);
        }
        let h0 = &self.prompt.h0;
        let mut body = match self.protocol {
            Protocol::OpenAi | Protocol::OpenRouter => {
                let mut messages = vec![json!({"role":"system","content":h0})];
                messages.extend_from_slice(&req.messages);
                json!({"model":req.model,"messages":messages,"stream":true,"stream_options":{"include_usage":true},"max_tokens":self.max_tokens})
            }
            Protocol::Anthropic => {
                json!({"model":req.model,"system":h0,"messages":blocks(&req.messages,false)?,"stream":true,"max_tokens":self.max_tokens})
            }
            Protocol::Gemini => {
                json!({"systemInstruction":{"parts":[{"text":h0}]},"contents":blocks(&req.messages,true)?,"generationConfig":{"maxOutputTokens":self.max_tokens}})
            }
        };
        if !self.prompt.tools.is_empty() {
            body["tools"] = self.prompt.tools(self.protocol);
        }
        body.sort_all_objects();
        let fields = body
            .as_object_mut()
            .unwrap_or_else(|| unreachable!("request object"));
        let messages = fields.remove("messages");
        let contents = fields.remove("contents");
        serde_json::to_vec(&WireBody {
            fixed: body,
            messages,
            contents,
        })
        .map_err(|_| ErrorCode::InternalError)
    }
}
