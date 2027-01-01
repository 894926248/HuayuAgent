#![forbid(unsafe_code)]
//! One configured route per adapter. `generate` runs on the caller's blocking
//! worker, never on a Tokio executor thread. No implicit replay of a POST.
mod prompt;
mod sse;
use huayu_agent_ports::{ProviderDelta, ProviderPort, ProviderRequest, SecretStorePort};
use huayu_agent_types::{
    ErrorCode,
    ErrorCode::{InvalidArgument, ProviderUnavailable},
    TurnId,
};
pub use prompt::Prompt;
use reqwest::{Client, Url, header::HeaderValue};
use std::{
    collections::HashMap,
    num::{NonZeroU32, NonZeroUsize},
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::{
    sync::oneshot,
    time::{Instant, timeout},
};

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Protocol {
    OpenAi,
    OpenRouter,
    Anthropic,
    Gemini,
}
#[derive(Clone, Debug)]
pub struct Route {
    pub protocol: Protocol,
    /// Full endpoint. Gemini requires a `{model}` path placeholder.
    pub endpoint: String,
    pub prompt: Prompt,
    pub max_tokens: NonZeroU32,
    pub idle: Duration,
    pub total: Duration,
    pub max_response_bytes: NonZeroUsize,
}
#[derive(Clone, Copy, Default, Debug, Eq, PartialEq)]
pub struct CacheStats {
    pub completed: u64,
    pub reported: u64,
    pub hits: u64,
    pub cached_tokens: u64,
}

#[allow(missing_debug_implementations)]
pub struct Provider {
    route: Route,
    secrets: Arc<dyn SecretStorePort>,
    active: Mutex<HashMap<TurnId, Option<oneshot::Sender<()>>>>,
    stats: Mutex<CacheStats>,
}
impl Provider {
    pub fn new(route: Route, secrets: Arc<dyn SecretStorePort>) -> Result<Self, ErrorCode> {
        if route.idle.is_zero() || route.total.is_zero() {
            return Err(InvalidArgument);
        }
        if route.protocol == Protocol::Gemini && !route.endpoint.contains("{model}") {
            return Err(InvalidArgument);
        }
        Ok(Self {
            route,
            secrets,
            active: Mutex::default(),
            stats: Mutex::default(),
        })
    }
    pub fn cache_stats(&self) -> CacheStats {
        *self.stats.lock().unwrap_or_else(|e| panic!("{e}"))
    }
    fn url(&self, model: &str) -> Result<Url, ErrorCode> {
        let mut url = Url::parse(&self.route.endpoint).map_err(|_| InvalidArgument)?;
        if !url.username().is_empty() || url.password().is_some() || url.fragment().is_some() {
            return Err(InvalidArgument);
        }
        let local = url
            .host_str()
            .and_then(|h| h.parse::<std::net::IpAddr>().ok())
            .is_some_and(|ip| ip.is_loopback());
        if !(url.scheme() == "https" || url.scheme() == "http" && local) {
            return Err(InvalidArgument);
        }
        if self.route.protocol == Protocol::Gemini {
            if model.contains(['/', '?', '#', '\\', '%']) || matches!(model, "." | "..") {
                return Err(InvalidArgument);
            }
            if !url.path().contains("%7Bmodel%7D") {
                return Err(InvalidArgument);
            }
            let path = url.path().replace("%7Bmodel%7D", model);
            url.set_path(&path);
            url.query_pairs_mut().append_pair("alt", "sse");
        }
        Ok(url)
    }
    async fn send(
        &self,
        request: &ProviderRequest,
        emit: &mut dyn FnMut(ProviderDelta) -> Result<(), ErrorCode>,
    ) -> Result<Option<u64>, ErrorCode> {
        let route = &self.route;
        let client = Client::builder()
            .redirect(reqwest::redirect::Policy::none())
            .retry(reqwest::retry::never())
            .min_tls_version(reqwest::tls::Version::TLS_1_3)
            .build()
            .map_err(|_| ErrorCode::InternalError)?;
        let mut post = client
            .post(self.url(&request.model)?)
            .header("accept", "text/event-stream")
            .header("content-type", "application/json")
            .body(route.encode(request)?)
            .build()
            .map_err(|_| InvalidArgument)?;
        let (name, prefix) = match route.protocol {
            Protocol::Anthropic => {
                post.headers_mut()
                    .insert("anthropic-version", HeaderValue::from_static("2023-06-01"));
                ("x-api-key", b"".as_slice())
            }
            Protocol::Gemini => ("x-goog-api-key", b"".as_slice()),
            Protocol::OpenAi | Protocol::OpenRouter => ("authorization", b"Bearer ".as_slice()),
        };
        self.secrets
            .with_secret(&request.credential, &mut |bytes| {
                if bytes.is_empty() {
                    return Err(ErrorCode::Unauthenticated);
                }
                let mut value = HeaderValue::from_maybe_shared([prefix, bytes].concat())
                    .map_err(|_| ErrorCode::Unauthenticated)?;
                value.set_sensitive(true);
                post.headers_mut().insert(name, value);
                Ok(())
            })?;
        let mut response = timeout(route.idle, client.execute(post))
            .await
            .map_err(|_| ProviderUnavailable)?
            .map_err(|_| ProviderUnavailable)?;
        let status = response.status();
        if status == reqwest::StatusCode::TOO_MANY_REQUESTS {
            return Err(ErrorCode::RateLimited);
        }
        if status.is_client_error() {
            return Err(ErrorCode::ProviderDeterministic4xx);
        }
        if !status.is_success() {
            return Err(ProviderUnavailable);
        }
        let mut decoder = sse::Decoder::default();
        let mut remaining = route.max_response_bytes.get();
        loop {
            let chunk = timeout(route.idle, response.chunk())
                .await
                .map_err(|_| ProviderUnavailable)?
                .map_err(|_| ProviderUnavailable)?
                .ok_or(ProviderUnavailable)?;
            remaining = remaining
                .checked_sub(chunk.len())
                .ok_or(ProviderUnavailable)?;
            if decoder.feed(route.protocol, &chunk, emit)? {
                return Ok(decoder.cached_tokens);
            }
            tokio::task::yield_now().await;
        }
    }
}
impl ProviderPort for Provider {
    fn generate(
        &self,
        request: ProviderRequest,
        emit: &mut dyn FnMut(ProviderDelta) -> Result<(), ErrorCode>,
    ) -> Result<(), ErrorCode> {
        let deadline = Instant::now()
            .checked_add(self.route.total)
            .ok_or(InvalidArgument)?;
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .map_err(|_| ErrorCode::InternalError)?;
        let (tx, rx) = oneshot::channel();
        {
            let mut active = self.active.lock().map_err(|_| ErrorCode::InternalError)?;
            let std::collections::hash_map::Entry::Vacant(slot) =
                active.entry(request.turn_id.clone())
            else {
                return Err(ErrorCode::InvalidStateTransition);
            };
            slot.insert(Some(tx));
        }
        let result = rt.block_on(async {
            tokio::select! {biased;
                _=rx=>Err(ErrorCode::InvalidStateTransition),
                _=tokio::time::sleep_until(deadline)=>Err(ProviderUnavailable),
                result=self.send(&request,emit)=>result,
            }
        });
        // DNS resolution may still occupy a blocking worker. Do not wait for
        // its OS timeout after dropping the HTTP future on cancel/deadline.
        rt.shutdown_background();
        self.active
            .lock()
            .map_err(|_| ErrorCode::InternalError)?
            .remove(&request.turn_id);
        let cached = result?;
        let mut stats = self.stats.lock().map_err(|_| ErrorCode::InternalError)?;
        stats.completed += 1;
        if let Some(n) = cached {
            stats.reported += 1;
            stats.hits += u64::from(n > 0);
            stats.cached_tokens += n;
        }
        Ok(())
    }
    fn cancel(&self, id: &TurnId) -> Result<(), ErrorCode> {
        let tx = self
            .active
            .lock()
            .map_err(|_| ErrorCode::InternalError)?
            .get_mut(id)
            .and_then(Option::take);
        if let Some(sender) = tx {
            let _already_completed = sender.send(());
        }
        Ok(())
    }
}
#[cfg(test)]
mod tests;
