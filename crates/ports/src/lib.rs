#![forbid(unsafe_code)]
//! Runtime-independent boundaries. Adapters own scheduling, I/O and cancellation.
use huayu_agent_events::{BatchCursor, EventEnvelope, EventPayload, SyncWatermark};
use huayu_agent_types::{
    ArtifactId, AuthzPlane, AutomationId, BatchSeq, CredentialRef, DecisionId, ErrorCode,
    IdempotencyKey, ItemId, LeaseEpoch, McpServerId, RequestDigest, RunId, ScopeId, ToolCallId,
    TurnId, WorkerId, WriterEpoch,
};
use serde_json::Value;
use std::{num::NonZeroUsize, time::Duration};

#[derive(Clone, Debug, Eq, PartialEq)]
pub enum ResultRef {
    Run(RunId),
    Item(ItemId),
    Decision(DecisionId),
    Worker(WorkerId),
    Automation(AutomationId),
    Artifact(ArtifactId),
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub struct Reservation {
    pub scope_id: ScopeId,
    pub plane: AuthzPlane,
    pub key: IdempotencyKey,
    pub digest: RequestDigest,
    pub reserved_ref: ResultRef,
    pub expires_at_ms: i64,
}
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct WriteLease {
    pub reservation: Reservation,
    pub lease_epoch: LeaseEpoch,
}
#[derive(Clone, Debug, Eq, PartialEq)]
pub enum Claim {
    Acquired(WriteLease),
    InFlight {
        lease_epoch: LeaseEpoch,
        reserved_ref: ResultRef,
    },
    Committed {
        batch_seq: BatchSeq,
        result_ref: ResultRef,
    },
}

pub trait IdempotencyStorePort: Send + Sync {
    /// Atomic by (plane, key). A different digest returns IdempotencyConflict.
    fn reserve(&self, request: Reservation) -> Result<Claim, ErrorCode>;
    /// Wait for the original writer, never append on behalf of an InFlight claim.
    fn wait(&self, request: &Reservation, epoch: LeaseEpoch) -> Result<ResultRef, ErrorCode>;
}

pub struct EventBatch {
    pub scope_id: ScopeId,
    pub writer_epoch: WriterEpoch,
    pub lease: Option<WriteLease>,
    pub first: EventPayload,
    pub remaining: Vec<EventPayload>,
}

pub trait EventStorePort: Send + Sync {
    /// The serial writer fences leases, assigns sequences, syncs the WAL, then
    /// commits projections. Never acknowledge or broadcast a WAL-only write.
    fn append(&self, batch: EventBatch) -> Result<SyncWatermark, ErrorCode>;
    fn read_after(
        &self,
        cursor: &BatchCursor,
        limit: NonZeroUsize,
    ) -> Result<Vec<EventEnvelope>, ErrorCode>;
    /// Fence and drain old writers, preserve corrupt tails and replay in order.
    fn recover(&self, scope: &ScopeId) -> Result<SyncWatermark, ErrorCode>;
}

pub trait ProjectionStorePort: Send + Sync {
    type Projection;
    fn snapshot(&self, scope: &ScopeId) -> Result<Self::Projection, ErrorCode>;
    fn watermark(&self, scope: &ScopeId) -> Result<SyncWatermark, ErrorCode>;
    /// Internal writer transaction: assert predecessor and atomically apply
    /// projections, watermark and InFlight -> Committed (including replay).
    fn commit_batch(
        &self,
        frames: &[EventEnvelope],
        jsonl_offset: u64,
    ) -> Result<SyncWatermark, ErrorCode>;
}

pub struct ProviderRequest {
    pub run_id: RunId,
    pub turn_id: TurnId,
    pub model: String,
    pub credential: CredentialRef,
    pub messages: Vec<Value>,
    pub stream: bool,
}

pub enum ProviderDelta {
    Text(String),
    Reasoning(String),
    ToolCall {
        id: ToolCallId,
        name: String,
        arguments: Value,
    },
}

pub trait ProviderPort: Send + Sync {
    /// Emit synchronously for backpressure; an emitter error ends the request.
    fn generate(
        &self,
        request: ProviderRequest,
        emit: &mut dyn FnMut(ProviderDelta) -> Result<(), ErrorCode>,
    ) -> Result<(), ErrorCode>;
    /// May be called concurrently and must interrupt blocked transport reads.
    fn cancel(&self, turn: &TurnId) -> Result<(), ErrorCode>;
}

pub struct ToolRequest {
    pub id: ToolCallId,
    pub name: String,
    pub arguments: Value,
    pub timeout: Duration,
    pub max_output_bytes: NonZeroUsize,
}

pub trait McpClientPort: Send + Sync {
    fn call(&self, server: &McpServerId, request: ToolRequest) -> Result<Value, ErrorCode>;
    fn cancel(&self, id: &ToolCallId) -> Result<(), ErrorCode>;
}

pub trait ExternalBridgePort: Send + Sync {
    /// Each adapter represents a separately paired bridge.
    fn invoke(&self, request: ToolRequest) -> Result<Value, ErrorCode>;
    fn cancel(&self, id: &ToolCallId) -> Result<(), ErrorCode>;
}

pub trait KeepAlivePort: Send + Sync {
    fn acquire(&self, run: &RunId) -> Result<(), ErrorCode>;
    fn release(&self, run: &RunId) -> Result<(), ErrorCode>;
    fn schedule(&self, automation: &AutomationId, wake_at_ms: Option<i64>)
    -> Result<(), ErrorCode>;
}

pub trait SecretStorePort: Send + Sync {
    /// Host resolves into zeroizing storage for this call only. The callback
    /// injects into transport; no secret is returned or included in errors.
    fn with_secret(
        &self,
        credential: &CredentialRef,
        inject: &mut dyn FnMut(&[u8]) -> Result<(), ErrorCode>,
    ) -> Result<(), ErrorCode>;
}

pub trait ClockPort: Send + Sync {
    fn unix_ms(&self) -> i64;
    fn monotonic(&self) -> Duration;
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn all_ports_support_shared_trait_objects() {
        fn shared<T: Send + Sync + ?Sized>() {}
        shared::<dyn EventStorePort>();
        shared::<dyn ProjectionStorePort<Projection = ()>>();
        shared::<dyn IdempotencyStorePort>();
        shared::<dyn ProviderPort>();
        shared::<dyn McpClientPort>();
        shared::<dyn KeepAlivePort>();
        shared::<dyn ExternalBridgePort>();
        shared::<dyn SecretStorePort>();
        shared::<dyn ClockPort>();
    }
}
