use crate::HostBridgeCallback;
use huayu_agent_events::BatchCursor;
use huayu_agent_rpc::{
    Attempt, AttemptError, Card, ClockPort, ErrorCode, EventStorePort, Host, HostCall, Message,
    Mutation, PackageEvidence, Permissions, Reply, Result, Storage,
};
use huayu_agent_types::{ArtifactId, CredentialRef, ScopeId};
use serde_json::{Value, json};
use std::{
    sync::Arc,
    time::{Duration, Instant, SystemTime, UNIX_EPOCH},
};

pub(super) struct Clock(Instant);
impl Default for Clock {
    fn default() -> Self {
        Self(Instant::now())
    }
}
impl ClockPort for Clock {
    fn unix_ms(&self) -> i64 {
        match SystemTime::now().duration_since(UNIX_EPOCH) {
            Ok(d) => d.as_millis() as i64,
            Err(e) => -(e.duration().as_millis() as i64),
        }
    }
    fn monotonic(&self) -> Duration {
        self.0.elapsed()
    }
}

pub(super) struct AndroidHost {
    pub(super) storage: Arc<Storage>,
    pub(super) callback: Box<dyn HostBridgeCallback>,
}

// Adapters not registered yet must not acknowledge writes or invent state.
impl Host for AndroidHost {
    fn method_ready(&self, name: &str) -> bool {
        matches!(
            name,
            "system.state"
                | "events.pull"
                | "accounts.list"
                | "accounts.upsert"
                | "accounts.switch"
                | "accounts.quota"
                | "cli.list"
                | "cli.install_plan"
                | "system.capabilities"
                | "project.list"
                | "project.upsert"
                | "project.delete"
                | "project.set_permission_override"
                | "bot.list"
                | "bot.upsert"
                | "bot.delete"
                | "bot.templates.list"
                | "bot.templates.apply"
                | "bot.templates.autofill"
                | "catalog.list"
                | "catalog.sync"
                | "catalog.override"
                | "channel.list"
                | "channel.upsert"
                | "channel.delete"
                | "skill.list"
        )
    }

    fn invoke(
        &self,
        call: HostCall,
        _: Option<&Mutation>,
        cursor: Option<BatchCursor>,
    ) -> Result<Reply> {
        match call {
            HostCall::State {} => {
                Ok(json!({"storage":"open", "permissions": self.global_permissions()?}).into())
            }
            HostCall::Events { limit } => {
                let cursor = cursor.ok_or(ErrorCode::InvalidArgument)?;
                let events = self.storage.read_after(&cursor, limit)?;
                let next = events.last().map_or(cursor, |event| event.cursor.clone());
                let public = events.iter().map(|event| json!({"cursor":event.cursor,"seq":event.seq,"tsMs":event.ts_ms,"payload":event.payload})).collect();
                Ok(Reply {
                    result: Value::Array(public),
                    next_cursor: Some(next),
                })
            }
            _ => Err(ErrorCode::BridgeUnavailable),
        }
    }
    fn global_permissions(&self) -> Result<Permissions> {
        self.storage.permissions(None)
    }
    fn credential_exists(&self, alias: &CredentialRef) -> Result<bool> {
        Ok(self.callback.credential_exists(alias.as_str().into()))
    }
    fn workers(&self, _: &ScopeId) -> Result<Vec<Card>> {
        Err(ErrorCode::BridgeUnavailable)
    }
    fn send(
        &self,
        _: &Message,
        _: &Attempt,
        _: &Mutation,
    ) -> std::result::Result<Value, AttemptError> {
        Err(AttemptError::Failed(ErrorCode::BridgeUnavailable))
    }
    fn probe_mirror(&self, _: &ScopeId) -> Result<Duration> {
        Err(ErrorCode::BridgeUnavailable)
    }
    fn set_mirror(&self, _: Option<&ScopeId>, _: &Mutation) -> Result<()> {
        Err(ErrorCode::BridgeUnavailable)
    }
    fn package_evidence(&self, _: &ArtifactId) -> Result<PackageEvidence> {
        Err(ErrorCode::BridgeUnavailable)
    }
}
