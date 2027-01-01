#![forbid(unsafe_code)]
//! Blocking core-rpc boundary. Call from a blocking executor, with a plane
//! obtained from the authenticated transport, never from the request body.
mod accounts;
mod catalog;
use accounts::INSTALLERS;
pub use accounts::{AccountOutcome, QuotaSummary};
mod config;
mod methods;
mod routes;
#[cfg(test)]
mod tests;

use ErrorCode::*;
pub use catalog::{CatalogPlan, CatalogSource, ModelsDev, SOURCE, Snapshot, Validator};
pub use config::ConfigStore;
use huayu_agent_artifacts::{Sha256Digest, sha256_bytes};
use huayu_agent_events::BatchCursor;
pub use huayu_agent_ports::{ClockPort, EventStorePort, ProjectionStorePort};
pub use huayu_agent_storage::{Permissions, Storage};
use huayu_agent_types::{
    ArtifactId, BotId, ChatId, CredentialRef, IdempotencyKey, NormalizedRelPath, PROTOCOL_ID,
    ProblemDetails, ScopeId,
};
pub use huayu_agent_types::{AuthzPlane, ErrorCode};
pub use huayu_agent_workers::Card;
use methods::{Call, HOST_METHODS, METHODS};
pub use methods::{HostCall, Method};
pub use routes::{Attempt, AttemptError, Protocol};
use routes::{Routes, TEMPLATES};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::{
    collections::BTreeMap,
    sync::{Arc, Mutex},
    time::Duration,
};

pub type Result<T> = std::result::Result<T, ErrorCode>;

#[derive(Debug)]
pub struct Mutation {
    pub key: IdempotencyKey,
    pub digest: Sha256Digest,
    pub plane: AuthzPlane,
}
#[derive(Debug)]
pub struct Reply {
    pub result: Value,
    pub next_cursor: Option<BatchCursor>,
}
impl From<Value> for Reply {
    fn from(result: Value) -> Self {
        Self {
            result,
            next_cursor: None,
        }
    }
}
#[derive(Debug)]
pub struct PackageEvidence {
    /// Expected values must come from an authenticated manifest and the installed signer.
    pub expected_sha256: Sha256Digest,
    pub pinned_signer: Sha256Digest,
    /// Measured over the same immutable package after OS signature verification.
    pub actual_sha256: Sha256Digest,
    pub verified_signer: Sha256Digest,
}

impl PackageEvidence {
    /// Use the package digest from an authenticated manifest and the installed
    /// certificate pin. The platform must verify the APK signature before passing DER.
    pub fn measure(
        expected_sha256: Sha256Digest,
        pinned_signer: Sha256Digest,
        apk: &[u8],
        signer_der: &[u8],
    ) -> Result<Self> {
        if apk.is_empty() || signer_der.is_empty() {
            return Err(InvalidArgument);
        }
        let evidence = Self {
            expected_sha256,
            pinned_signer,
            actual_sha256: sha256_bytes(apk),
            verified_signer: sha256_bytes(signer_der),
        };
        evidence.verify()?;
        Ok(evidence)
    }
    fn verify(&self) -> Result<()> {
        if self.expected_sha256.constant_time_eq(&self.actual_sha256)
            & self.pinned_signer.constant_time_eq(&self.verified_signer)
        {
            Ok(())
        } else {
            Err(PermissionDenied)
        }
    }
}

/// Validate the whole signed source list before any I/O. HTTP is only for local bridges.
pub fn mirror_order(raw: &[&str]) -> Result<Vec<reqwest::Url>> {
    let mut seen = std::collections::BTreeSet::new();
    raw.iter()
        .map(|s| {
            let url = reqwest::Url::parse(s).map_err(|_| InvalidArgument)?;
            let local = url.host_str() == Some("localhost")
                || url.host_str().is_some_and(|host| {
                    host.trim_matches(['[', ']'])
                        .parse::<std::net::IpAddr>()
                        .is_ok_and(|ip| ip.is_loopback())
                });
            if !(url.scheme() == "https" || url.scheme() == "http" && local)
                || !url.username().is_empty()
                || url.password().is_some()
                || url.query().is_some()
                || url.fragment().is_some()
                || !seen.insert(url.clone())
            {
                return Err(InvalidArgument);
            }
            Ok(url)
        })
        .collect()
}

pub struct Message {
    pub chat_id: ChatId,
    pub bot_id: BotId,
    pub text: String,
    pub models: BTreeMap<String, String>,
    pub auto_sweetspot_compaction: bool,
}
impl Message {
    pub fn compaction(
        &self,
        observation: Option<huayu_agent_chat::RateDistortion>,
    ) -> huayu_agent_chat::Compaction {
        huayu_agent_chat::Compaction {
            auto_sweetspot_compaction: self.auto_sweetspot_compaction,
            observation,
        }
    }
}
impl std::fmt::Debug for Message {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("Message([redacted])")
    }
}

/// Ports for the private storage writer and OS adapters. The writer must reserve
/// mutations before side effects and replay by plane/key/digest. Return public
/// projections only; SyncSiteCookies synchronizes within the in-memory browser
/// session, never via a returned cookie jar or a persistent payload.
pub trait Host: Send + Sync {
    fn invoke(
        &self,
        call: HostCall,
        mutation: Option<&Mutation>,
        cursor: Option<BatchCursor>,
    ) -> Result<Reply>;
    fn global_permissions(&self) -> Result<Permissions>;
    fn credential_exists(&self, alias: &CredentialRef) -> Result<bool>;
    fn workers(&self, project: &ScopeId) -> Result<Vec<Card>>;
    /// Never retry a request after submission on a negotiation error.
    fn send(
        &self,
        message: &Message,
        attempt: &Attempt,
        mutation: &Mutation,
    ) -> std::result::Result<Value, AttemptError>;
    /// Whether the host has a registered adapter for a method. Local methods are
    /// always ready; host-backed methods must opt in when their port is wired.
    fn method_ready(&self, _name: &str) -> bool {
        true
    }
    /// Resolve only configured signed sources, not arbitrary caller-provided URLs.
    fn mirror_url(&self, _id: &ScopeId) -> Result<String> {
        Err(BridgeUnavailable)
    }
    fn probe_mirror(&self, id: &ScopeId) -> Result<Duration>;
    fn set_mirror(&self, id: Option<&ScopeId>, mutation: &Mutation) -> Result<()>;
    fn package_evidence(&self, id: &ArtifactId) -> Result<PackageEvidence>;
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields, rename_all = "camelCase")]
struct Request {
    protocol: String,
    request_id: ScopeId,
    plane: AuthzPlane,
    method: String,
    idempotency_key: Option<IdempotencyKey>,
    cursor: Option<BatchCursor>,
    params: serde_json::Map<String, Value>,
}
#[derive(Serialize, Deserialize)]
struct Project {
    name: String,
    workspace: NormalizedRelPath,
    rule_routes: Vec<NormalizedRelPath>,
    permissions: Option<Permissions>,
}
#[derive(Default, Serialize, Deserialize)]
struct Settings {
    projects: BTreeMap<ScopeId, Project>,
    routes: Routes,
}
const DOMAIN: &str = "settings";

pub struct CoreRpc {
    store: ConfigStore,
    host: Arc<dyn Host>,
    source: Arc<dyn CatalogSource>,
    clock: Arc<dyn huayu_agent_ports::ClockPort>,
    cooling: Mutex<BTreeMap<CredentialRef, i64>>,
}
impl std::fmt::Debug for CoreRpc {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("CoreRpc").finish_non_exhaustive()
    }
}
impl CoreRpc {
    pub fn new(
        store: ConfigStore,
        host: Arc<dyn Host>,
        source: Arc<dyn CatalogSource>,
        clock: Arc<dyn huayu_agent_ports::ClockPort>,
    ) -> Self {
        Self {
            store,
            host,
            source,
            clock,
            cooling: Mutex::default(),
        }
    }
    pub fn methods() -> impl Iterator<Item = &'static Method> {
        METHODS.iter().chain(HOST_METHODS)
    }
    /// Called by the trusted CLI executor only. CAS conflicts must be propagated to its writer.
    pub fn record_account_outcome(
        &self,
        alias: &ScopeId,
        outcome: AccountOutcome,
    ) -> Result<Option<ScopeId>> {
        let (version, mut profiles) = self.store.load::<accounts::Accounts>("accounts")?;
        let switched = profiles.observe(alias, outcome, self.clock.unix_ms())?;
        self.store
            .save("accounts", version, None, &profiles, None, Value::Null)?;
        Ok(switched)
    }
    pub fn call_json(&self, trusted_plane: AuthzPlane, input: &str) -> String {
        let mut request_id = None;
        let problem = |code| json!(ProblemDetails::new(code));
        let response = serde_json::from_str::<Request>(input)
            .map_err(|_| problem(InvalidArgument))
            .and_then(|request| {
                request_id = Some(request.request_id.clone());
                if request.plane != trusted_plane { return Err(problem(PermissionDenied)); }
                if request.protocol != PROTOCOL_ID { return Err(problem(InvalidArgument)); }
                // A method lookup failure is distinct from a missing domain resource.
                let method = Self::methods().find(|m| m.name == request.method).ok_or_else(||
                    json!({"type":"urn:huayu-agent:problem:UNKNOWN_METHOD","title":"UNKNOWN_METHOD","code":"UNKNOWN_METHOD","status":404,"retryable":false,"detail":"Unknown RPC method"})
                )?;
                self.dispatch(method, request).map_err(problem)
            });
        let (result, problem, cursor) = match response {
            Ok(reply) => (reply.result, None, reply.next_cursor),
            Err(details) => (Value::Null, Some(details), None),
        };
        json!({"protocol":PROTOCOL_ID,"requestId":request_id,"ok":problem.is_none(),"result":result,"problem":problem,"nextCursor":cursor}).to_string()
    }
    fn dispatch(&self, method: &Method, r: Request) -> Result<Reply> {
        if method.plane != r.plane {
            return Err(PermissionDenied);
        }
        let mutation = if method.mutation {
            let key = r.idempotency_key.ok_or(InvalidArgument)?;
            let digest = sha256_bytes(
                &serde_json::to_vec(&(&r.method, &r.params)).map_err(|_| InternalError)?,
            );
            Some(Mutation {
                plane: method.plane,
                key,
                digest,
            })
        } else {
            None
        };
        let tagged = json!({(r.method):r.params});
        if METHODS.iter().any(|m| m.name == method.name) {
            if r.cursor.is_some() {
                return Err(InvalidArgument);
            }
            let call = serde_json::from_value(tagged).map_err(|_| InvalidArgument)?;
            self.local(call, mutation.as_ref()).map(Reply::from)
        } else {
            let call = serde_json::from_value(tagged).map_err(|_| InvalidArgument)?;
            if r.cursor.is_some() && !matches!(call, HostCall::Events { .. }) {
                return Err(InvalidArgument);
            }
            self.forward(call, mutation.as_ref(), r.cursor)
        }
    }
    fn forward(
        &self,
        call: HostCall,
        mutation: Option<&Mutation>,
        cursor: Option<BatchCursor>,
    ) -> Result<Reply> {
        match &call {
            HostCall::ProviderUpsert {
                endpoint,
                credential_ref,
                ..
            } => {
                catalog::endpoint(endpoint)?;
                self.require_alias(credential_ref)?;
            }
            HostCall::ServerUpsert {
                endpoint,
                credential_ref,
                ..
            } => {
                huayu_agent_mcp::McpEndpoint::parse_url(endpoint).map_err(|e| e.error_code())?;
                if let Some(alias) = credential_ref {
                    self.require_alias(alias)?;
                }
            }
            HostCall::AutomationUpsert { spec } => spec.validate().map_err(|e| e.error_code())?,
            HostCall::Import { document } => {
                huayu_agent_skills::parse_skill_document(document).map_err(|e| e.error_code())?;
            }
            HostCall::Export { path, .. } => {
                huayu_agent_artifacts::validate_safe_rel_path(path.as_str())
                    .map_err(|e| e.error_code())?;
            }
            HostCall::Open { url } => {
                let u = reqwest::Url::parse(url).map_err(|_| InvalidArgument)?;
                if !matches!(u.scheme(), "https" | "http")
                    || !u.username().is_empty()
                    || u.password().is_some()
                {
                    return Err(InvalidArgument);
                }
            }
            _ => {}
        }
        let cookies = matches!(call, HostCall::SyncSiteCookies { .. });
        let reply = self.host.invoke(call, mutation, cursor)?;
        if cookies {
            return Ok(json!({"memoryOnly":true}).into());
        }
        Ok(reply)
    }
    fn require_alias(&self, alias: &CredentialRef) -> Result<()> {
        if self.host.credential_exists(alias)? {
            Ok(())
        } else {
            Err(Unauthenticated)
        }
    }
    fn local(&self, call: Call, mutation: Option<&Mutation>) -> Result<Value> {
        use Call::*;
        let call = match call {
            Capabilities {} => {
                let methods = Self::methods()
                    .filter(|method| self.host.method_ready(method.name))
                    .collect::<Vec<_>>();
                return Ok(json!({"protocol":PROTOCOL_ID,"methods":methods}));
            }
            CliList {} => return Ok(json!(INSTALLERS)),
            InstallPlan { id } => {
                return Ok(json!(
                    INSTALLERS
                        .iter()
                        .find(|i| i.id == id.as_str())
                        .ok_or(NotFound)?
                ));
            }
            Templates {} => return Ok(json!(TEMPLATES)),
            Workers { project_id } => {
                let cards = self.host.workers(&project_id)?;
                let result = cards
                    .into_iter()
                    .map(|card| {
                        json!({
                            "transcript_ref":card.detail_ref,"summary":card.summary,
                            "badge":card.badge,"status":card.status
                        })
                    })
                    .collect();
                return Ok(Value::Array(result));
            }
            Verify { package_id } => {
                let e = self.host.package_evidence(&package_id)?;
                e.verify()?;
                return Ok(
                    json!({"verified":true,"sha256":e.actual_sha256,"signer":e.verified_signer}),
                );
            }
            Mirror { candidates } => {
                let urls = candidates
                    .iter()
                    .map(|id| self.host.mirror_url(id))
                    .collect::<Result<Vec<_>>>()?;
                mirror_order(&urls.iter().map(String::as_str).collect::<Vec<_>>())?;
                let mut available = Vec::new();
                for id in &candidates {
                    match self.host.probe_mirror(id) {
                        Ok(latency) => available.push((latency, id)),
                        Err(e) if e.retryable() => continue,
                        Err(e) => return Err(e),
                    }
                }
                if !candidates.is_empty() && available.is_empty() {
                    return Err(ProviderUnavailable);
                }
                available.sort_by_key(|(latency, _)| *latency);
                let order: Vec<_> = available.into_iter().map(|(_, id)| id).collect();
                let selected = order.first().copied();
                self.host
                    .set_mirror(selected, mutation.ok_or(InternalError)?)?;
                return Ok(json!({"mirror":selected,"order":order}));
            }
            Send {
                chat_id,
                bot_id,
                channel_id,
                message,
            } => {
                let (_, settings) = self.store.load::<Settings>(DOMAIN)?;
                let bot = settings.routes.bots.get(&bot_id).ok_or(NotFound)?;
                let message = Message {
                    chat_id,
                    bot_id,
                    text: message,
                    models: bot.models(),
                    auto_sweetspot_compaction: bot.auto_sweetspot_compaction,
                };
                return self.send(
                    message,
                    settings.routes.attempts(&channel_id)?,
                    mutation.ok_or(InternalError)?,
                );
            }
            other => other,
        };
        if let Some(m) = mutation
            && let Some(result) = self.store.receipt(&m.key, m.digest)?
        {
            return Ok(result);
        }
        if matches!(
            call,
            Accounts {} | Quota { .. } | AccountSwitch { .. } | AccountUpsert { .. }
        ) {
            let (version, mut profiles) = self.store.load::<accounts::Accounts>("accounts")?;
            let alias = match call {
                Accounts {} => return Ok(json!(profiles)),
                Quota { alias } => {
                    return Ok(json!({"alias":alias,"outcome":profiles.quota(&alias)?}));
                }
                AccountUpsert {
                    alias,
                    cli,
                    home_ref,
                    auto_switch_account,
                } => {
                    profiles.upsert(alias.clone(), cli, home_ref, auto_switch_account)?;
                    alias
                }
                AccountSwitch { alias } => {
                    profiles.switch(&alias, self.clock.unix_ms())?;
                    alias
                }
                _ => unreachable!("account dispatch"),
            };
            return self.store.save(
                "accounts",
                version,
                None,
                &profiles,
                Some(mutation.ok_or(InternalError)?),
                json!({"alias":alias}),
            );
        }
        // Keep the full models.dev document off the hot chat path. Consumers that pin
        // a catalog selection include its snapshot version in the settings CAS.
        const CATALOG: &str = "catalog";
        if matches!(call, Catalog {} | Sync { .. } | Override { .. }) {
            let (version, mut catalog) = self.store.load::<catalog::Catalog>(CATALOG)?;
            if let Sync { digest, .. } | Override { digest, .. } = &call
                && digest.is_some()
                && *digest != catalog.digest
            {
                return Err(InvalidStateTransition);
            }
            match call {
                Catalog {} => return Ok(catalog.list(self.clock.unix_ms())),
                Sync {
                    revision,
                    expected_digest,
                    ..
                } => {
                    catalog.check(revision)?;
                    let snapshot = self.source.fetch(catalog.validator.as_ref())?;
                    catalog.sync(snapshot, self.clock.unix_ms(), expected_digest)?;
                }
                Override {
                    revision,
                    id,
                    fields,
                    ..
                } => {
                    catalog.check(revision)?;
                    catalog.fresh(self.clock.unix_ms())?;
                    catalog.edit(&id, fields)?;
                }
                _ => unreachable!("catalog dispatch"),
            }
            return self.store.save(
                CATALOG,
                version,
                None,
                &catalog,
                Some(mutation.ok_or(InternalError)?),
                json!({"revision":catalog.revision,"digest":catalog.digest}),
            );
        }
        let mut dependency = None;
        let (version, mut settings) = self.store.load::<Settings>(DOMAIN)?;
        let routes = &mut settings.routes;
        let projects = &mut settings.projects;
        let now = self.clock.unix_ms();
        let result = match call {
            Projects {} => {
                let global = self.host.global_permissions()?;
                return Ok(Value::Array(projects.iter().map(|(id,p)|json!({"id":id,"name":p.name,"workspace":p.workspace,"ruleRoutes":p.rule_routes,"override":p.permissions,"effective":p.permissions.unwrap_or(global)})).collect()));
            }
            ProjectUpsert {
                id,
                name,
                workspace,
                rule_routes,
            } => {
                if name.trim().is_empty() {
                    return Err(InvalidArgument);
                }
                let permissions = projects.get(&id).and_then(|p| p.permissions);
                projects.insert(
                    id.clone(),
                    Project {
                        name,
                        workspace,
                        rule_routes,
                        permissions,
                    },
                );
                json!({"id":id})
            }
            ProjectDelete { id } => {
                projects.remove(&id).ok_or(NotFound)?;
                json!({"id":id})
            }
            ProjectOverride { id, permissions } => {
                projects.get_mut(&id).ok_or(NotFound)?.permissions = permissions;
                json!({"id":id})
            }
            Bots {} => return Ok(json!(routes.bots.values().collect::<Vec<_>>())),
            BotUpsert { bot } => {
                let id = bot.id.clone();
                routes.upsert_bot(bot)?;
                json!({"id":id})
            }
            BotDelete { id } => {
                routes.bots.remove(&id).ok_or(NotFound)?;
                json!({"id":id})
            }
            Apply {
                ref id,
                ref template,
                revision,
            }
            | Autofill {
                ref id,
                ref template,
                revision,
            } => {
                let (v, catalog) = self.store.load::<catalog::Catalog>(CATALOG)?;
                dependency = Some((CATALOG, v));
                catalog.check(revision)?;
                catalog.fresh(now)?;
                let bot = routes.preview(id, template, &catalog)?;
                let result = json!({"bot":bot,"revision":revision});
                if matches!(call, Autofill { .. }) {
                    return Ok(result);
                }
                routes.upsert_bot(bot)?;
                result
            }
            Catalog {} | Sync { .. } | Override { .. } => {
                unreachable!("catalog dispatched separately")
            }
            Channels {} => return Ok(routes.channels()),
            ChannelUpsert { channel } => {
                for key in &channel.keys {
                    self.require_alias(&key.credential_ref)?;
                }
                let id = channel.id.clone();
                let (v, catalog) = self.store.load::<catalog::Catalog>(CATALOG)?;
                dependency = Some((CATALOG, v));
                routes.upsert_channel(channel, now, &catalog)?;
                json!({"id":id})
            }
            ChannelDelete { id } => {
                routes.remove_channel(&id)?;
                json!({"id":id})
            }
            Accounts {}
            | Quota { .. }
            | AccountSwitch { .. }
            | AccountUpsert { .. }
            | CliList {}
            | InstallPlan { .. }
            | Capabilities {}
            | Templates {}
            | Workers { .. }
            | Verify { .. }
            | Mirror { .. }
            | Send { .. } => unreachable!("non-config routes handled before projection read"),
        };
        let m = mutation.ok_or(InternalError)?;
        self.store
            .save(DOMAIN, version, dependency, &settings, Some(m), result)
    }
    fn send(&self, message: Message, attempts: Vec<Attempt>, mutation: &Mutation) -> Result<Value> {
        let mut failure = RateLimited;
        let mut unsupported = None;
        for attempt in attempts {
            if unsupported.as_ref().is_some_and(|(channel, protocol)| {
                channel == &attempt.channel && *protocol == attempt.protocol
            }) {
                continue;
            }
            let now = self.clock.unix_ms();
            if self
                .cooling
                .lock()
                .map_err(|_| InternalError)?
                .get(&attempt.credential)
                .is_some_and(|until| *until > now)
            {
                continue;
            }
            match self.host.send(&message, &attempt, mutation) {
                Ok(reply) => return Ok(reply),
                Err(AttemptError::Failed(e)) => return Err(e),
                Err(AttemptError::UnsupportedProtocol) => {
                    unsupported = Some((attempt.channel, attempt.protocol));
                    failure = ProviderUnavailable;
                }
                Err(
                    AttemptError::RateLimited { retry_at_ms }
                    | AttemptError::BalanceExhausted { retry_at_ms },
                ) => {
                    if retry_at_ms <= now {
                        return Err(ProviderUnavailable);
                    }
                    let mut cooling = self.cooling.lock().map_err(|_| InternalError)?;
                    cooling.retain(|_, until| *until > now);
                    cooling
                        .entry(attempt.credential)
                        .and_modify(|old| *old = (*old).max(retry_at_ms))
                        .or_insert(retry_at_ms);
                    failure = RateLimited;
                }
            }
        }
        Err(failure)
    }
}
