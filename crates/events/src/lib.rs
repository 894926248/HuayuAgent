#![forbid(unsafe_code)]
//! Exhaustive domain transitions and the Experimental v1 WAL contract.
use huayu_agent_types::{
    AutomationId, BatchSeq, DecisionId, ErrorCode, IdempotencyKey, ItemId, LeaseEpoch,
    RequestDigest, RunId, ScopeId, ToolCallId, TurnId, WorkerId,
};
use serde::{Deserialize, Serialize};
use thiserror::Error;

#[derive(Clone, Copy, Debug, Eq, PartialEq, Error)]
#[error("invalid transition from {from:?} to {to:?}")]
pub struct TransitionError<S> {
    pub from: S,
    pub to: S,
}

/// The event is the requested target state. Effects are applied only after persistence.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Effect<S> {
    StateChanged { from: S, to: S },
}

macro_rules! machine {
    ($state:ident { $($from:ident => [$($to:ident),*]),+ $(,)? }) => {
        #[derive(Clone, Copy, Debug, Eq, PartialEq, Hash, Serialize, Deserialize)]
        pub enum $state { $($from),+ }
        impl $state {
            pub const ALL: &'static [Self] = &[$(Self::$from),+];
            pub fn successors(self) -> &'static [Self] {
                match self { $(Self::$from => &[$(Self::$to),*]),+ }
            }
            pub fn transition(self, to: Self) -> Result<(Self, Vec<Effect<Self>>), TransitionError<Self>> {
                if !self.successors().contains(&to) {
                    return Err(TransitionError { from: self, to });
                }
                Ok((to, vec![Effect::StateChanged { from: self, to }]))
            }
        }
    };
}

machine!(RunState {
    Pending => [Running, Cancelled],
    Running => [AwaitingDecision, Completed, Failed, Cancelled],
    AwaitingDecision => [Running, Failed, Cancelled],
    Completed => [], Failed => [], Cancelled => [],
});
machine!(TurnState {
    Prepared => [Streaming, Failed, Cancelled],
    Streaming => [WaitingTools, Completed, Failed, Cancelled],
    WaitingTools => [Completed, Failed, Cancelled],
    Completed => [], Failed => [], Cancelled => [],
});
machine!(ToolCallState {
    Requested => [Dispatching, Cancelled],
    Dispatching => [Succeeded, Failed, TimedOut, Cancelled],
    Succeeded => [], Failed => [], TimedOut => [], Cancelled => [],
});
machine!(ItemStatus {
    Draft => [Queued, Cancelled], Queued => [Running, Cancelled],
    Running => [Blocked, AwaitingDecision, Done, Failed, Cancelled],
    Blocked => [Queued, Running, Failed, Cancelled],
    AwaitingDecision => [Running, Failed, Cancelled],
    Done => [], Failed => [], Cancelled => [],
});
machine!(DecisionStatus {
    Open => [Answered, Expired, Cancelled], Answered => [], Expired => [], Cancelled => [],
});
machine!(WorkerStatus {
    Spawning => [Running, Failed, Cancelled],
    Running => [WaitingParent, Stopping, Completed, Failed, Cancelled],
    WaitingParent => [Running, Stopping, Cancelled],
    Stopping => [Completed, Failed, Cancelled],
    Completed => [], Failed => [], Cancelled => [],
});
machine!(AutomationStatus {
    Enabled => [Paused, CompletedOnce, ErrorLatched], Paused => [Enabled],
    CompletedOnce => [], ErrorLatched => [Paused, Enabled],
});
machine!(GracefulStopStage {
    StopAcceptingNewWork => [DrainInflight], DrainInflight => [FlushCheckpoints],
    FlushCheckpoints => [Stopped], Stopped => [],
});

#[derive(Clone, Copy, Debug, Eq, PartialEq, Ord, PartialOrd, Serialize, Deserialize)]
pub struct EventSeq(pub u64);

#[derive(Clone, Copy, Debug, Eq, PartialEq, Ord, PartialOrd, Serialize, Deserialize)]
pub enum CommitMarker {
    Intermediate,
    BatchCommit,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq, Ord, PartialOrd, Serialize, Deserialize)]
pub enum BatchPosition {
    InBatch(u64),
    BatchEnd,
}
impl BatchPosition {
    pub fn marker(self) -> CommitMarker {
        match self {
            Self::InBatch(_) => CommitMarker::Intermediate,
            Self::BatchEnd => CommitMarker::BatchCommit,
        }
    }
}

#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct BatchCursor {
    pub scope_id: ScopeId,
    pub stream_incarnation: u64,
    pub batch_seq: BatchSeq,
    pub batch_pos: BatchPosition,
}
// Ordering makes sense only within the same stream generation.
impl PartialOrd for BatchCursor {
    fn partial_cmp(&self, other: &Self) -> Option<std::cmp::Ordering> {
        (self.scope_id == other.scope_id && self.stream_incarnation == other.stream_incarnation)
            .then(|| (self.batch_seq, self.batch_pos).cmp(&(other.batch_seq, other.batch_pos)))
    }
}

#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct SyncWatermark {
    pub scope_id: ScopeId,
    pub stream_incarnation: u64,
    pub commit_batch_seq: BatchSeq,
    pub last_seq: EventSeq,
    pub jsonl_offset: u64,
}
impl SyncWatermark {
    /// Called in the projection transaction after the writer has verified batch CRCs.
    pub fn advance(&self, end: &EventEnvelope, jsonl_offset: u64) -> Result<Self, ErrorCode> {
        let cursor = &end.cursor;
        if self.scope_id != cursor.scope_id || self.stream_incarnation != cursor.stream_incarnation
        {
            return Err(ErrorCode::CursorOutOfRange);
        }
        if cursor.batch_pos != BatchPosition::BatchEnd
            || !cursor.batch_seq.immediately_follows(self.commit_batch_seq)
            || end.seq <= self.last_seq
            || jsonl_offset <= self.jsonl_offset
        {
            return Err(ErrorCode::StorageCorrupted);
        }
        Ok(Self {
            commit_batch_seq: cursor.batch_seq,
            last_seq: end.seq,
            jsonl_offset,
            ..self.clone()
        })
    }
}

#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct MutationStamp {
    pub idempotency_key: IdempotencyKey,
    pub request_digest: RequestDigest,
    pub lease_epoch: LeaseEpoch,
}

#[derive(Clone, Eq, PartialEq, Serialize, Deserialize)]
#[serde(tag = "event_type", content = "payload")]
pub enum EventPayload {
    #[serde(rename = "run.created")]
    RunCreated { run_id: RunId },
    #[serde(rename = "run.state")]
    RunStateChanged { run_id: RunId, state: RunState },
    #[serde(rename = "chat.message")]
    UserMessage { run_id: RunId, text: String },
    #[serde(rename = "chat.delta")]
    TextDelta { turn_id: TurnId, text: String },
    #[serde(rename = "turn.state")]
    TurnStateChanged { turn_id: TurnId, state: TurnState },
    #[serde(rename = "tool.state")]
    ToolCallChanged {
        tool_call_id: ToolCallId,
        state: ToolCallState,
    },
    #[serde(rename = "item.state")]
    ItemChanged { item_id: ItemId, status: ItemStatus },
    #[serde(rename = "decision.state")]
    DecisionChanged {
        decision_id: DecisionId,
        status: DecisionStatus,
    },
    #[serde(rename = "worker.state")]
    WorkerChanged {
        worker_id: WorkerId,
        status: WorkerStatus,
    },
    #[serde(rename = "automation.state")]
    AutomationChanged {
        automation_id: AutomationId,
        status: AutomationStatus,
    },
}

/// Marker and schema are derived on output. Input must agree before entering the domain.
#[derive(Clone, Eq, PartialEq, Serialize, Deserialize)]
#[serde(try_from = "WireFrame", into = "WireFrame")]
pub struct EventEnvelope {
    pub cursor: BatchCursor,
    pub seq: EventSeq,
    pub mutation: Option<MutationStamp>,
    pub ts_ms: i64,
    pub payload: EventPayload,
    pub crc32: u32,
}
impl EventEnvelope {
    pub const SCHEMA_VERSION: u16 = 1;
    pub fn commit_marker(&self) -> CommitMarker {
        self.cursor.batch_pos.marker()
    }
}

#[derive(Serialize, Deserialize)]
struct WireFrame {
    schema_version: u16,
    #[serde(flatten)]
    cursor: BatchCursor,
    seq: EventSeq,
    commit_marker: CommitMarker,
    idempotency_key: Option<IdempotencyKey>,
    request_digest: Option<RequestDigest>,
    lease_epoch: Option<LeaseEpoch>,
    ts_ms: i64,
    #[serde(flatten)]
    payload: EventPayload,
    crc32: u32,
}
impl From<EventEnvelope> for WireFrame {
    fn from(frame: EventEnvelope) -> Self {
        Self {
            schema_version: EventEnvelope::SCHEMA_VERSION,
            commit_marker: frame.commit_marker(),
            cursor: frame.cursor,
            seq: frame.seq,
            request_digest: frame.mutation.as_ref().map(|m| m.request_digest),
            lease_epoch: frame.mutation.as_ref().map(|m| m.lease_epoch),
            idempotency_key: frame.mutation.map(|m| m.idempotency_key),
            ts_ms: frame.ts_ms,
            payload: frame.payload,
            crc32: frame.crc32,
        }
    }
}
impl TryFrom<WireFrame> for EventEnvelope {
    type Error = ErrorCode;
    fn try_from(raw: WireFrame) -> Result<Self, ErrorCode> {
        if raw.schema_version != Self::SCHEMA_VERSION {
            return Err(ErrorCode::StorageSchemaMismatch);
        }
        if raw.commit_marker != raw.cursor.batch_pos.marker() {
            return Err(ErrorCode::StorageCorrupted);
        }
        let mutation = match (raw.idempotency_key, raw.request_digest, raw.lease_epoch) {
            (Some(idempotency_key), Some(request_digest), Some(lease_epoch)) => {
                Some(MutationStamp {
                    idempotency_key,
                    request_digest,
                    lease_epoch,
                })
            }
            (None, None, None) => None,
            _ => return Err(ErrorCode::StorageCorrupted),
        };
        Ok(Self {
            cursor: raw.cursor,
            seq: raw.seq,
            mutation,
            ts_ms: raw.ts_ms,
            payload: raw.payload,
            crc32: raw.crc32,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::{from_value, json, to_value};

    // Independent adjacency matrices: rows and columns follow the state declaration.
    macro_rules! matrix {
        ($test:ident, $state:ident, $($row:literal),+) => {
            #[test]
            fn $test() {
                let rows = [$($row),+];
                assert_eq!(rows.len(),$state::ALL.len());
                for (&from,row) in $state::ALL.iter().zip(rows) {
                    assert_eq!(row.len(),rows.len());
                    for (&to, allowed) in $state::ALL.iter().zip(row.bytes()) {
                        let expected = if allowed == b'1' {
                            Ok((to,vec![Effect::StateChanged { from,to }]))
                        } else { Err(TransitionError { from,to }) };
                        assert_eq!(from.transition(to),expected,"{from:?} -> {to:?}");
                    }
                }
            }
        };
    }
    matrix!(
        runs, RunState, "010001", "001111", "010011", "000000", "000000", "000000"
    );
    matrix!(
        turns, TurnState, "010011", "001111", "000111", "000000", "000000", "000000"
    );
    matrix!(
        tools,
        ToolCallState,
        "010001",
        "001111",
        "000000",
        "000000",
        "000000",
        "000000"
    );
    matrix!(
        items, ItemStatus, "01000001", "00100001", "00011111", "01100011", "00100011", "00000000",
        "00000000", "00000000"
    );
    matrix!(decisions, DecisionStatus, "0111", "0000", "0000", "0000");
    matrix!(
        workers,
        WorkerStatus,
        "0100011",
        "0011111",
        "0101001",
        "0000111",
        "0000000",
        "0000000",
        "0000000"
    );
    matrix!(
        automations,
        AutomationStatus,
        "0111",
        "1000",
        "0000",
        "1100"
    );
    matrix!(stopping, GracefulStopStage, "0100", "0010", "0001", "0000");

    fn frame() -> EventEnvelope {
        EventEnvelope {
            cursor: BatchCursor {
                scope_id: "scope".parse().unwrap(),
                stream_incarnation: 1,
                batch_seq: BatchSeq(1),
                batch_pos: BatchPosition::BatchEnd,
            },
            seq: EventSeq(2),
            ts_ms: 1,
            crc32: 0,
            mutation: Some(MutationStamp {
                idempotency_key: "\"k\"".parse().unwrap(),
                request_digest: RequestDigest([0; 32]),
                lease_epoch: LeaseEpoch(3),
            }),
            payload: EventPayload::RunCreated {
                run_id: "r".parse().unwrap(),
            },
        }
    }
    #[test]
    fn frame_wire_invariants() {
        let raw = to_value(frame()).unwrap();
        assert_eq!(raw["event_type"], "run.created");
        assert_eq!(raw["commit_marker"], "BatchCommit");
        assert!(from_value::<EventEnvelope>(raw.clone()).unwrap() == frame());
        for (key, value) in [
            ("commit_marker", json!("Intermediate")),
            ("schema_version", json!(2)),
            ("lease_epoch", json!(null)),
            ("scope_id", json!("")),
        ] {
            let mut bad = raw.clone();
            bad[key] = value;
            assert!(from_value::<EventEnvelope>(bad).is_err());
        }
    }
    #[test]
    fn batch_order_is_stream_local_and_never_wraps() {
        assert!(CommitMarker::Intermediate < CommitMarker::BatchCommit);
        let end = frame().cursor;
        let mut c = end.clone();
        c.batch_pos = BatchPosition::InBatch(u64::MAX);
        assert!(c < end);
        c.batch_seq = BatchSeq(2);
        assert!(c > end);
        c.stream_incarnation += 1;
        assert_eq!(c.partial_cmp(&end), None);
        assert!(BatchSeq(u64::MAX).next().is_err());
        assert!(!BatchSeq(0).immediately_follows(BatchSeq(u64::MAX)));
    }
    #[test]
    fn watermark_requires_next_commit() {
        let mut event = frame();
        let w = SyncWatermark {
            scope_id: event.cursor.scope_id.clone(),
            stream_incarnation: 1,
            commit_batch_seq: BatchSeq(0),
            last_seq: EventSeq(0),
            jsonl_offset: 0,
        };
        let committed = w.advance(&event, 100).unwrap();
        assert_eq!(committed.commit_batch_seq, BatchSeq(1));
        assert!(committed.advance(&event, 200).is_err());
        for seq in [0, 2, u64::MAX] {
            event.cursor.batch_seq = BatchSeq(seq);
            assert!(w.advance(&event, 100).is_err());
        }
        event.cursor.batch_seq = BatchSeq(1);
        event.cursor.batch_pos = BatchPosition::InBatch(0);
        assert!(w.advance(&event, 100).is_err());
    }
}
