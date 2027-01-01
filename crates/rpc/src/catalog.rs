//! models.dev is metadata, not evidence that an endpoint serves a model.
use crate::{ErrorCode::*, Result};
use reqwest::{Url, blocking::Client, redirect};
use serde::{Deserialize, Serialize};
use std::{
    collections::BTreeMap,
    io::Read,
    num::{NonZeroU64, NonZeroUsize},
    time::Duration,
};

pub const SOURCE: &str = "https://models.dev/api.json";

/// Blocking I/O boundary. Configure from the host's observed network and memory budget.
pub trait CatalogSource: Send + Sync {
    fn fetch(&self) -> Result<Snapshot>;
}
#[derive(Debug)]
pub struct Snapshot {
    pub bytes: Vec<u8>,
    pub expires_at_ms: i64,
}
#[derive(Debug)]
pub struct ModelsDev {
    pub timeout: Duration,
    pub byte_budget: NonZeroUsize,
    pub max_age: Duration,
}
impl CatalogSource for ModelsDev {
    fn fetch(&self) -> Result<Snapshot> {
        let client = Client::builder()
            .https_only(true)
            .redirect(redirect::Policy::none())
            .timeout(self.timeout)
            .build()
            .map_err(|_| InternalError)?;
        let response = client.get(SOURCE).send().map_err(|_| ProviderUnavailable)?;
        let status = response.status();
        if !status.is_success() {
            return Err(if status == reqwest::StatusCode::TOO_MANY_REQUESTS {
                RateLimited
            } else if status.is_client_error() {
                ProviderDeterministic4xx
            } else {
                ProviderUnavailable
            });
        }
        let now = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map_err(|_| InternalError)?;
        let expires_at_ms = now
            .checked_add(self.max_age)
            .ok_or(InternalError)?
            .as_millis()
            .try_into()
            .map_err(|_| InternalError)?;
        let mut bytes = Vec::new();
        response
            .take((self.byte_budget.get() as u64).saturating_add(1))
            .read_to_end(&mut bytes)
            .map_err(|_| ProviderUnavailable)?;
        if bytes.len() > self.byte_budget.get() {
            return Err(ProviderUnavailable);
        }
        Ok(Snapshot {
            bytes,
            expires_at_ms,
        })
    }
}

pub(crate) fn endpoint(raw: &str) -> Result<Url> {
    let url = Url::parse(raw).map_err(|_| InvalidArgument)?;
    if url.scheme() != "https"
        || !url.username().is_empty()
        || url.password().is_some()
        || url.query().is_some()
        || url.fragment().is_some()
    {
        return Err(InvalidArgument);
    }
    Ok(url)
}
#[derive(Deserialize)]
struct Provider {
    api: Option<String>,
    models: BTreeMap<String, Model>,
}
#[derive(Deserialize)]
struct Model {
    name: String,
    limit: Option<Limit>,
    cost: Option<Cost>,
    reasoning: Option<bool>,
    tool_call: Option<bool>,
    attachment: Option<bool>,
}
#[derive(Deserialize)]
struct Limit {
    // models.dev uses zero for an unreported or inapplicable limit, e.g. embeddings.
    context: Option<u64>,
    output: Option<u64>,
}
#[derive(Deserialize)]
struct Cost {
    input: Option<f64>,
    output: Option<f64>,
}

#[derive(Clone, Default, Deserialize, Serialize, PartialEq)]
#[serde(deny_unknown_fields, rename_all = "camelCase")]
pub(crate) struct Fields {
    context: Option<NonZeroU64>,
    max_output: Option<NonZeroU64>,
    input_price: Option<f64>,
    output_price: Option<f64>,
    reasoning: Option<bool>,
    tool_call: Option<bool>,
    attachment: Option<bool>,
}
impl Fields {
    fn merge(&mut self, other: Self) {
        macro_rules! patch { ($($k:ident),*) => {$(self.$k=other.$k.or(self.$k);)*}; }
        patch!(
            context,
            max_output,
            input_price,
            output_price,
            reasoning,
            tool_call,
            attachment
        );
    }
    fn valid(&self) -> bool {
        [self.input_price, self.output_price]
            .into_iter()
            .flatten()
            .all(|v| v >= 0.0)
    }
}
#[derive(Deserialize, Serialize)]
struct Entry {
    provider: String,
    model: String,
    name: String,
    managed: Fields,
    explicit: Fields,
    listed: bool,
}
impl Entry {
    fn effective(&self) -> Fields {
        let mut f = self.managed.clone();
        f.merge(self.explicit.clone());
        f
    }
}
#[derive(Default, Deserialize, Serialize)]
pub(crate) struct Catalog {
    pub revision: u64,
    expires_at_ms: i64,
    endpoints: BTreeMap<String, String>,
    models: BTreeMap<String, Entry>,
}
impl Catalog {
    pub(crate) fn check(&self, revision: u64) -> Result<()> {
        if revision != self.revision {
            Err(InvalidStateTransition)
        } else {
            Ok(())
        }
    }
    pub(crate) fn fresh(&self, now: i64) -> Result<()> {
        if now >= self.expires_at_ms {
            Err(InvalidStateTransition)
        } else {
            Ok(())
        }
    }
    pub(crate) fn endpoint(&self, provider: &str) -> Result<&str> {
        self.endpoints
            .get(provider)
            .map(String::as_str)
            .ok_or(NotFound)
    }
    pub(crate) fn candidates(&self, role: &str) -> impl Iterator<Item = &String> {
        let mut models: Vec<_> = self
            .models
            .iter()
            .filter(|(_, m)| m.listed)
            .map(|(id, m)| (id, m.effective()))
            .collect();
        models.sort_by_key(|(_, f)| {
            std::cmp::Reverse((
                match role {
                    "planner" | "reviewer" => f.reasoning,
                    "developer" | "executor" => f.tool_call,
                    _ => f.attachment,
                },
                f.context,
                f.max_output,
            ))
        });
        models.into_iter().map(|(id, _)| id)
    }
    pub(crate) fn sync(&mut self, snapshot: Snapshot, now: i64) -> Result<()> {
        if snapshot.expires_at_ms <= now {
            return Err(InvalidStateTransition);
        }
        let source: BTreeMap<String, Provider> =
            serde_json::from_slice(&snapshot.bytes).map_err(|_| ProviderUnavailable)?;
        let mut models = BTreeMap::new();
        let mut endpoints = BTreeMap::new();
        for (provider, p) in source {
            if provider.is_empty() || provider.contains('/') {
                return Err(ProviderUnavailable);
            }
            if let Some(api) = p.api {
                endpoints.insert(provider.clone(), api);
            }
            for (model, m) in p.models {
                if model.is_empty() {
                    return Err(ProviderUnavailable);
                }
                let key = format!("{provider}/{model}");
                let fields = Fields {
                    context: m
                        .limit
                        .as_ref()
                        .and_then(|l| l.context)
                        .and_then(NonZeroU64::new),
                    max_output: m.limit.and_then(|l| l.output).and_then(NonZeroU64::new),
                    input_price: m.cost.as_ref().and_then(|c| c.input),
                    output_price: m.cost.and_then(|c| c.output),
                    reasoning: m.reasoning,
                    tool_call: m.tool_call,
                    attachment: m.attachment,
                };
                if !fields.valid() {
                    return Err(ProviderUnavailable);
                }
                let mut entry = self.models.remove(&key).unwrap_or_else(|| Entry {
                    provider: provider.clone(),
                    model,
                    name: String::new(),
                    managed: Fields::default(),
                    explicit: Fields::default(),
                    listed: true,
                });
                entry.listed = true;
                entry.name = m.name;
                entry.managed.merge(fields);
                models.insert(key, entry);
            }
        }
        if models.is_empty() {
            return Err(ProviderUnavailable);
        }
        // A temporary delisting must not erase a user's overrides on the next sync.
        for (id, mut old) in std::mem::take(&mut self.models) {
            if old.explicit != Fields::default() {
                old.listed = false;
                models.insert(id, old);
            }
        }
        self.models = models;
        self.endpoints = endpoints;
        self.expires_at_ms = snapshot.expires_at_ms;
        self.revision = self.revision.checked_add(1).ok_or(InternalError)?;
        Ok(())
    }
    pub(crate) fn edit(&mut self, id: &str, fields: Option<Fields>) -> Result<()> {
        let m = self.models.get_mut(id).ok_or(NotFound)?;
        match fields {
            Some(f) if f.valid() => m.explicit.merge(f),
            Some(_) => return Err(InvalidArgument),
            None => m.explicit = Fields::default(),
        }
        self.revision = self.revision.checked_add(1).ok_or(InternalError)?;
        Ok(())
    }
    pub(crate) fn list(&self) -> serde_json::Value {
        let models=self.models.iter().map(|(id,m)|serde_json::json!({"id":id,"name":m.name,"provider":m.provider,"model":m.model,"fields":m.effective(),"explicit":m.explicit,"listed":m.listed,"endpointSupport":"unverified"})).collect::<Vec<_>>();
        serde_json::json!({"revision":self.revision,"expiresAtMs":self.expires_at_ms,"models":models,"source":SOURCE})
    }
}
