//! Route configuration is committed with its idempotency receipt. Cooldowns are
//! runtime observations shared by every route using the same Keystore alias.
use crate::{
    ErrorCode::*,
    Result,
    catalog::{Catalog, endpoint},
};
use huayu_agent_types::{BotId, CredentialRef, ScopeId};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::collections::{BTreeMap, BTreeSet};

#[derive(Clone, Serialize, Deserialize)]
#[serde(deny_unknown_fields, rename_all = "camelCase")]
pub(crate) struct Slot {
    model: String,
    locked: bool,
}
#[derive(Clone, Serialize, Deserialize)]
#[serde(deny_unknown_fields, rename_all = "camelCase")]
pub(crate) struct Bot {
    pub id: BotId,
    name: String,
    slots: BTreeMap<String, Slot>,
    #[serde(default)]
    pub auto_sweetspot_compaction: bool,
}
impl Bot {
    pub(crate) fn models(&self) -> BTreeMap<String, String> {
        self.slots
            .iter()
            .map(|(role, slot)| (role.clone(), slot.model.clone()))
            .collect()
    }
}
#[derive(Serialize)]
pub(crate) struct BotTemplate {
    pub id: &'static str,
    name: &'static str,
    roles: &'static [&'static str],
}
pub(crate) const TEMPLATES: &[BotTemplate] = &[
    BotTemplate {
        id: "flagship",
        name: "Harness² 旗舰编排",
        roles: &["planner", "executor", "reviewer"],
    },
    BotTemplate {
        id: "mobile",
        name: "手机自研开发",
        roles: &["developer", "reviewer"],
    },
    BotTemplate {
        id: "assistant",
        name: "全能日常助手",
        roles: &["assistant"],
    },
];
#[derive(Clone, Serialize, Deserialize)]
#[serde(deny_unknown_fields, rename_all = "camelCase")]
pub(crate) struct Key {
    pub name: ScopeId,
    pub credential_ref: CredentialRef,
}
#[derive(Clone, Copy, Serialize, Deserialize, Debug, PartialEq, Eq, PartialOrd, Ord)]
pub enum Protocol {
    OpenAi,
    OpenRouter,
    Anthropic,
    Gemini,
}
impl From<Protocol> for huayu_agent_providers::Protocol {
    fn from(p: Protocol) -> Self {
        match p {
            Protocol::OpenAi => Self::OpenAi,
            Protocol::OpenRouter => Self::OpenRouter,
            Protocol::Anthropic => Self::Anthropic,
            Protocol::Gemini => Self::Gemini,
        }
    }
}
#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields, rename_all = "camelCase")]
pub(crate) struct Channel {
    pub id: ScopeId,
    provider: String,
    endpoint: Option<String>,
    protocols: Vec<Protocol>,
    pub keys: Vec<Key>,
    fallback: Option<ScopeId>,
}
#[derive(Debug)]
pub struct Attempt {
    pub channel: ScopeId,
    pub key_name: ScopeId,
    pub endpoint: String,
    pub protocol: Protocol,
    pub credential: CredentialRef,
}
#[derive(Debug)]
pub enum AttemptError {
    RateLimited {
        retry_at_ms: i64,
    },
    BalanceExhausted {
        retry_at_ms: i64,
    },
    /// Negotiation failed before submission, never a deterministic provider 4xx.
    UnsupportedProtocol,
    Failed(crate::ErrorCode),
}
#[derive(Default, Serialize, Deserialize)]
pub(crate) struct Routes {
    pub bots: BTreeMap<BotId, Bot>,
    pub channels: BTreeMap<ScopeId, Channel>,
}
impl Routes {
    pub(crate) fn upsert_bot(&mut self, bot: Bot) -> Result<()> {
        if bot.name.trim().is_empty() || bot.slots.values().any(|s| s.model.trim().is_empty()) {
            return Err(InvalidArgument);
        }
        self.bots.insert(bot.id.clone(), bot);
        Ok(())
    }
    pub(crate) fn preview(&self, id: &BotId, template: &str, catalog: &Catalog) -> Result<Bot> {
        let mut bot = self.bots.get(id).ok_or(NotFound)?.clone();
        let t = TEMPLATES
            .iter()
            .find(|t| t.id == template)
            .ok_or(NotFound)?;
        for &role in t.roles {
            if bot.slots.get(role).is_some_and(|s| s.locked) {
                continue;
            }
            let model = catalog
                .candidates(role)
                .find(|m| {
                    self.channels
                        .values()
                        .any(|c| m.split_once('/').is_some_and(|(p, _)| p == c.provider))
                })
                .ok_or(NotFound)?;
            bot.slots.insert(
                role.to_owned(),
                Slot {
                    model: model.clone(),
                    locked: false,
                },
            );
        }
        Ok(bot)
    }
    pub(crate) fn upsert_channel(
        &mut self,
        mut channel: Channel,
        now: i64,
        catalog: &Catalog,
    ) -> Result<()> {
        let mut names = BTreeSet::new();
        let mut refs = BTreeSet::new();
        if channel.keys.is_empty()
            || channel.protocols.is_empty()
            || channel.protocols.iter().collect::<BTreeSet<_>>().len() != channel.protocols.len()
            || channel
                .keys
                .iter()
                .any(|k| !names.insert(&k.name) || !refs.insert(&k.credential_ref))
        {
            return Err(InvalidArgument);
        }
        let raw = match &channel.endpoint {
            Some(raw) => raw,
            None => {
                catalog.fresh(now)?;
                catalog.endpoint(&channel.provider)?
            }
        };
        // Pin the resolved endpoint. A later metadata sync cannot redirect credentials.
        channel.endpoint = Some(endpoint(raw)?.into());
        let mut next = channel.fallback.as_ref();
        while let Some(id) = next {
            if id == &channel.id {
                return Err(InvalidArgument);
            }
            next = self.channels.get(id).ok_or(NotFound)?.fallback.as_ref();
        }
        self.channels.insert(channel.id.clone(), channel);
        Ok(())
    }
    pub(crate) fn remove_channel(&mut self, id: &ScopeId) -> Result<()> {
        if self
            .channels
            .values()
            .any(|c| c.fallback.as_ref() == Some(id))
        {
            return Err(InvalidStateTransition);
        }
        self.channels.remove(id).ok_or(NotFound)?;
        Ok(())
    }
    pub(crate) fn channels(&self) -> Value {
        Value::Array(self.channels.values().map(|c|json!({"id":c.id,"provider":c.provider,"endpoint":c.endpoint,"protocols":c.protocols,"keys":c.keys.iter().map(|k|&k.name).collect::<Vec<_>>(),"fallback":c.fallback})).collect())
    }
    pub(crate) fn attempts(&self, id: &ScopeId) -> Result<Vec<Attempt>> {
        let mut out = Vec::new();
        let mut next = Some(id);
        let mut seen = BTreeSet::new();
        while let Some(id) = next {
            if !seen.insert(id) {
                return Err(StorageCorrupted);
            }
            let c = self.channels.get(id).ok_or(NotFound)?;
            for &protocol in &c.protocols {
                for key in &c.keys {
                    out.push(Attempt {
                        channel: id.clone(),
                        key_name: key.name.clone(),
                        endpoint: c.endpoint.clone().ok_or(StorageCorrupted)?,
                        protocol,
                        credential: key.credential_ref.clone(),
                    });
                }
            }
            next = c.fallback.as_ref();
        }
        Ok(out)
    }
}
