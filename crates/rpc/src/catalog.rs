//! models.dev is metadata, not evidence that an endpoint serves a model.
use crate::{ErrorCode::*, Result, Sha256Digest, mirror_order, sha256_bytes};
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
    fn fetch(&self, previous: Option<&Validator>) -> Result<Snapshot>;
}
#[derive(Serialize, Deserialize, Eq, PartialEq)]
pub struct Validator {
    origin: Sha256Digest,
    etag: String,
}
pub struct Snapshot {
    /// None only for a conditional 304 from the same URL.
    pub bytes: Option<Vec<u8>>,
    pub validator: Option<Validator>,
    pub expires_at_ms: i64,
}
#[derive(Debug)]
pub struct ModelsDev {
    pub timeout: Duration,
    pub byte_budget: NonZeroUsize,
    pub max_age: Duration,
}
impl std::fmt::Debug for Validator {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Validator").finish_non_exhaustive()
    }
}
impl std::fmt::Debug for Snapshot {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Snapshot")
            .field("expires_at_ms", &self.expires_at_ms)
            .finish_non_exhaustive()
    }
}
#[derive(Debug)]
pub struct CatalogPlan {
    http: ModelsDev,
    urls: Vec<Url>,
}
impl ModelsDev {
    /// Trusted host-provided models.dev mirror roots, in priority order.
    pub fn with_mirrors(self, roots: &[&str]) -> Result<CatalogPlan> {
        let mut urls = Vec::new();
        for mut url in mirror_order(roots)? {
            url.path_segments_mut()
                .map_err(|_| InvalidArgument)?
                .pop_if_empty()
                .push("api.json");
            if url.as_str() == SOURCE || urls.contains(&url) {
                return Err(InvalidArgument);
            }
            urls.push(url);
        }
        urls.push(Url::parse(SOURCE).map_err(|_| InternalError)?);
        Ok(CatalogPlan { http: self, urls })
    }
    fn request(&self, url: &Url, previous: Option<&Validator>) -> Result<Snapshot> {
        let client = Client::builder()
            .redirect(redirect::Policy::none())
            .timeout(self.timeout)
            .build()
            .map_err(|_| InternalError)?;
        let origin = sha256_bytes(url.as_str().as_bytes());
        let mut request = client.get(url.clone());
        let conditional = previous.filter(|v| v.origin == origin);
        if let Some(v) = conditional {
            request = request.header(reqwest::header::IF_NONE_MATCH, &v.etag);
        }
        let response = request.send().map_err(|_| ProviderUnavailable)?;
        let status = response.status();
        let unchanged = status == reqwest::StatusCode::NOT_MODIFIED;
        if status != reqwest::StatusCode::OK && !unchanged {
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
        let tag = response
            .headers()
            .get(reqwest::header::ETAG)
            .map(|h| {
                let tag = h.to_str().map_err(|_| ProviderUnavailable)?;
                let opaque = tag.strip_prefix("W/").unwrap_or(tag);
                if opaque.len() < 2
                    || !opaque.starts_with('"')
                    || !opaque.ends_with('"')
                    || opaque[1..opaque.len() - 1].contains(['"', ' '])
                {
                    return Err(ProviderUnavailable);
                }
                Ok(tag.to_owned())
            })
            .transpose()?;
        if unchanged {
            let v = conditional.ok_or(ProviderUnavailable)?;
            if tag.as_ref().is_some_and(|t| t != &v.etag) {
                return Err(ProviderUnavailable);
            }
            return Ok(Snapshot {
                bytes: None,
                validator: Some(Validator {
                    origin,
                    etag: v.etag.clone(),
                }),
                expires_at_ms,
            });
        }
        let mut bytes = Vec::new();
        response
            .take((self.byte_budget.get() as u64).saturating_add(1))
            .read_to_end(&mut bytes)
            .map_err(|_| ProviderUnavailable)?;
        if bytes.len() > self.byte_budget.get() {
            return Err(ProviderUnavailable);
        }
        Ok(Snapshot {
            bytes: Some(bytes),
            validator: tag.map(|etag| Validator { origin, etag }),
            expires_at_ms,
        })
    }
}
impl CatalogSource for ModelsDev {
    fn fetch(&self, previous: Option<&Validator>) -> Result<Snapshot> {
        self.request(&Url::parse(SOURCE).map_err(|_| InternalError)?, previous)
    }
}
impl CatalogSource for CatalogPlan {
    fn fetch(&self, previous: Option<&Validator>) -> Result<Snapshot> {
        for url in &self.urls {
            match self.http.request(url, previous) {
                Err(e) if e.retryable() && url.as_str() != SOURCE => continue,
                result => return result,
            }
        }
        Err(InternalError)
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
    pub digest: Option<Sha256Digest>,
    pub validator: Option<Validator>,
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
    pub(crate) fn sync(
        &mut self,
        snapshot: Snapshot,
        now: i64,
        expected: Option<Sha256Digest>,
    ) -> Result<()> {
        if snapshot.expires_at_ms <= now {
            return Err(InvalidStateTransition);
        }
        let revision = self.revision.checked_add(1).ok_or(InternalError)?;
        let same_tag = self.validator.is_some() && self.validator == snapshot.validator;
        let digest = match &snapshot.bytes {
            Some(bytes) => sha256_bytes(bytes),
            None if same_tag => self.digest.ok_or(StorageCorrupted)?,
            None => return Err(ProviderUnavailable),
        };
        if expected.is_some_and(|pin| pin != digest)
            || (same_tag
                && self
                    .validator
                    .as_ref()
                    .is_some_and(|v| !v.etag.starts_with("W/"))
                && self.digest != Some(digest))
        {
            return Err(InvalidStateTransition);
        }
        if let Some(bytes) = snapshot.bytes {
            self.replace(&bytes)?;
        }
        self.validator = snapshot.validator;
        self.digest = Some(digest);
        self.expires_at_ms = snapshot.expires_at_ms;
        self.revision = revision;
        Ok(())
    }
    fn replace(&mut self, bytes: &[u8]) -> Result<()> {
        let source: BTreeMap<String, Provider> =
            serde_json::from_slice(bytes).map_err(|_| ProviderUnavailable)?;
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
                let explicit = self
                    .models
                    .get(&key)
                    .map(|m| m.explicit.clone())
                    .unwrap_or_default();
                models.insert(
                    key,
                    Entry {
                        provider: provider.clone(),
                        model,
                        name: m.name,
                        managed: fields,
                        explicit,
                        listed: true,
                    },
                );
            }
        }
        if models.is_empty() {
            return Err(ProviderUnavailable);
        }
        // A temporary delisting must not erase a user's overrides on the next sync.
        for (id, mut old) in std::mem::take(&mut self.models) {
            if !models.contains_key(&id) && old.explicit != Fields::default() {
                old.listed = false;
                models.insert(id, old);
            }
        }
        self.models = models;
        self.endpoints = endpoints;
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
    pub(crate) fn list(&self, now: i64) -> serde_json::Value {
        let models=self.models.iter().map(|(id,m)|serde_json::json!({"id":id,"name":m.name,"provider":m.provider,"model":m.model,"fields":m.effective(),"explicit":m.explicit,"listed":m.listed,"endpointSupport":"unverified"})).collect::<Vec<_>>();
        serde_json::json!({"revision":self.revision,"digest":self.digest,"stale":now >= self.expires_at_ms,"expiresAtMs":self.expires_at_ms,"models":models,"source":SOURCE})
    }
}
