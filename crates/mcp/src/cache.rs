use crate::error::McpError;
use crate::protocol::ToolDescriptor;
use huayu_agent_types::McpServerId;
use std::collections::HashMap;
use std::time::Duration;

/// Observability counters for the tool catalog cache.
#[derive(Clone, Copy, Debug, Default, Eq, PartialEq)]
pub struct CacheStats {
    pub hits: u64,
    pub misses: u64,
    pub invalidations: u64,
}

#[derive(Clone, Debug, Eq, PartialEq)]
struct CachedToolCatalog {
    tools: Vec<ToolDescriptor>,
    expires_at_ms: i64,
}

/// TTL-bounded in-memory cache of MCP `tools/list` catalogs keyed by `McpServerId`.
#[derive(Debug, Default)]
pub(crate) struct ToolCatalogCache {
    entries: HashMap<McpServerId, CachedToolCatalog>,
    stats: CacheStats,
}

impl ToolCatalogCache {
    pub(crate) fn get(&mut self, server: &McpServerId, now_ms: i64) -> Option<Vec<ToolDescriptor>> {
        let valid = self
            .entries
            .get(server)
            .is_some_and(|entry| now_ms < entry.expires_at_ms);
        if valid {
            self.stats.hits = self.stats.hits.saturating_add(1);
            return self.entries.get(server).map(|entry| entry.tools.clone());
        }
        if self.entries.contains_key(server) {
            self.entries.remove(server);
        }
        self.stats.misses = self.stats.misses.saturating_add(1);
        None
    }

    pub(crate) fn insert(
        &mut self,
        server: McpServerId,
        tools: Vec<ToolDescriptor>,
        now_ms: i64,
        ttl: Duration,
    ) {
        if ttl.is_zero() {
            self.entries.remove(&server);
            return;
        }
        let ttl_ms = i64::try_from(ttl.as_millis()).unwrap_or(i64::MAX);
        let expires_at_ms = now_ms.saturating_add(ttl_ms);
        self.entries.insert(
            server,
            CachedToolCatalog {
                tools,
                expires_at_ms,
            },
        );
    }

    pub(crate) fn invalidate(&mut self, server: &McpServerId) {
        if self.entries.remove(server).is_some() {
            self.stats.invalidations = self.stats.invalidations.saturating_add(1);
        }
    }

    pub(crate) fn stats(&self) -> CacheStats {
        self.stats
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum CircuitState {
    Closed,
    Open { retry_at_ms: i64 },
    HalfOpen,
}

/// Per-server outage circuit breaker.
/// Deterministic 4xx client errors do not trip the breaker.
#[derive(Clone, Debug, Eq, PartialEq)]
pub(crate) struct CircuitBreaker {
    consecutive_failures: u32,
    threshold: u32,
    open_duration: Duration,
    state: CircuitState,
}

impl CircuitBreaker {
    pub(crate) fn new(threshold: u32, open_duration: Duration) -> Self {
        Self {
            consecutive_failures: 0,
            threshold: threshold.max(1),
            open_duration,
            state: CircuitState::Closed,
        }
    }

    pub(crate) fn check(&mut self, now_ms: i64) -> Result<(), McpError> {
        match self.state {
            CircuitState::Closed | CircuitState::HalfOpen => Ok(()),
            CircuitState::Open { retry_at_ms } => {
                if now_ms >= retry_at_ms {
                    self.state = CircuitState::HalfOpen;
                    Ok(())
                } else {
                    Err(McpError::CircuitOpen { retry_at_ms })
                }
            }
        }
    }

    pub(crate) fn record_success(&mut self) {
        self.consecutive_failures = 0;
        self.state = CircuitState::Closed;
    }

    pub(crate) fn record_failure(&mut self, now_ms: i64, counts_for_breaker: bool) {
        if !counts_for_breaker {
            return;
        }
        self.consecutive_failures = self.consecutive_failures.saturating_add(1);
        if self.state == CircuitState::HalfOpen || self.consecutive_failures >= self.threshold {
            let open_ms = i64::try_from(self.open_duration.as_millis()).unwrap_or(i64::MAX);
            self.state = CircuitState::Open {
                retry_at_ms: now_ms.saturating_add(open_ms),
            };
        }
    }
}
