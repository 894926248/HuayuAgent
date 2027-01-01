#![forbid(unsafe_code)]
//! Blocking storage ports. Call from a blocking executor, never the UI thread.
//! `root` is the application's private `huayu-agent` directory.
mod engine;
#[cfg(test)]
mod tests;
mod wal;
use engine::{Cursor, Engine};
use huayu_agent_events::{
    BatchCursor, BatchPosition, CommitMarker, EventEnvelope, EventPayload, EventSeq, MutationStamp,
    SyncWatermark,
};
use huayu_agent_ports::{
    Claim, EventBatch, EventStorePort, IdempotencyStorePort, ProjectionStorePort, Reservation,
    ResultRef, WriteLease,
};
use huayu_agent_types::{
    ArtifactId, AuthzPlane, AutomationId, BatchSeq, DecisionId, ErrorCode, IdempotencyKey, ItemId,
    LeaseEpoch, RequestDigest, RunId, ScopeId, WorkerId, WriterEpoch,
};
use serde::{Deserialize, Serialize};
use std::{
    collections::HashMap,
    fs,
    num::NonZeroUsize,
    path::{Path, PathBuf},
    sync::{Arc, Condvar, Mutex},
};

const CORRUPT: ErrorCode = ErrorCode::StorageCorrupted;
type Result<T, E = Fault> = std::result::Result<T, E>;
#[derive(Debug, thiserror::Error)]
enum Fault {
    #[error(transparent)]
    Code(#[from] ErrorCode),
    #[error("storage I/O failed")]
    Io(#[from] std::io::Error),
    #[error("invalid record")]
    Json(#[from] serde_json::Error),
    #[error("damaged WAL tail")]
    Tail,
    #[error("duplicate commit")]
    Duplicate,
    #[error("database operation failed")]
    Database(#[source] Box<redb::Error>),
}
macro_rules! database_errors {($($ty:ty),*)=>{$(impl From<$ty> for Fault{fn from(e:$ty)->Self{Self::Database(Box::new(e.into()))}})*}}
database_errors!(
    redb::StorageError,
    redb::DatabaseError,
    redb::TransactionError,
    redb::TableError,
    redb::CommitError
);
impl From<Fault> for ErrorCode {
    fn from(e: Fault) -> Self {
        match e {
            Fault::Code(c) => c,
            Fault::Io(_) | Fault::Json(_) | Fault::Tail | Fault::Duplicate | Fault::Database(_) => {
                CORRUPT
            }
        }
    }
}
#[derive(Clone, Copy, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct Permissions {
    pub external_storage: bool,
    pub privileged_execution: bool,
}
#[derive(Clone, Copy, Debug, Default, Eq, PartialEq)]
pub enum ScopeHealth {
    #[default]
    Ready,
    Frozen,
    Recovering,
}
#[derive(Default)]
struct State {
    health: ScopeHealth,
    busy: bool,
    generation: u64,
}
#[derive(Default)]
struct Gate {
    state: Mutex<State>,
    changed: Condvar,
}
struct Permit<'a>(&'a Gate);
impl Drop for Permit<'_> {
    fn drop(&mut self) {
        let mut s = self
            .0
            .state
            .lock()
            .unwrap_or_else(|_| panic!("scope poisoned"));
        s.busy = false;
        self.0.changed.notify_all();
    }
}
impl Gate {
    // A permit owns the serial writer, not a mutex guard. No lock spans I/O.
    fn enter(&self, recover: bool) -> Result<Permit<'_>> {
        let mut s = self.state.lock().map_err(|_| CORRUPT)?;
        if recover {
            if s.health == ScopeHealth::Recovering {
                return Err(ErrorCode::ScopeRecovering.into());
            }
            s.health = ScopeHealth::Recovering;
            self.changed.notify_all();
        }
        loop {
            if !recover && s.health != ScopeHealth::Ready {
                return Err(ErrorCode::ScopeRecovering.into());
            }
            if !s.busy {
                s.busy = true;
                return Ok(Permit(self));
            }
            s = self.changed.wait(s).map_err(|_| CORRUPT)?;
        }
    }
    fn finish<T>(&self, result: Result<T>, recover: bool) -> Result<T> {
        let mut s = self.state.lock().map_err(|_| CORRUPT)?;
        if recover || s.health != ScopeHealth::Recovering {
            s.health = if result.is_ok() {
                ScopeHealth::Ready
            } else {
                ScopeHealth::Frozen
            };
        }
        s.generation += 1;
        self.changed.notify_all();
        result
    }
    fn generation(&self) -> Result<u64> {
        let s = self.state.lock().map_err(|_| CORRUPT)?;
        if s.health != ScopeHealth::Ready {
            return Err(ErrorCode::ScopeRecovering.into());
        }
        Ok(s.generation)
    }
}
/// Experimental V1. One instance per private state directory.
pub struct Storage {
    engine: Engine,
    events: PathBuf,
    gates: Mutex<HashMap<ScopeId, Arc<Gate>>>,
    #[cfg(test)]
    fail_commit: std::sync::atomic::AtomicBool,
}
impl std::fmt::Debug for Storage {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Storage").finish_non_exhaustive()
    }
}
impl Storage {
    /// Explicit bootstrap only. Never opens or replaces an existing store.
    pub fn initialize(root: &Path, incarnation: u64) -> Result<Self, ErrorCode> {
        Ok(Self::start(root, Some(incarnation))?)
    }
    pub fn open_existing(root: &Path) -> Result<Self, ErrorCode> {
        Ok(Self::start(root, None)?)
    }
    fn start(root: &Path, init: Option<u64>) -> Result<Self> {
        let state = root.join("state");
        let events = root.join("events");
        let path = state.join("huayu_agent_state.redb");
        if init.is_some() {
            fs::create_dir_all(root)?;
            fs::create_dir(&state)?;
            fs::create_dir(&events)?;
        }
        if state.symlink_metadata()?.is_symlink()
            || events.symlink_metadata()?.is_symlink()
            || (init.is_none() && path.symlink_metadata()?.is_symlink())
        {
            return Err(CORRUPT.into());
        }
        let engine = Engine::open(&path, init)?;
        let store = Self {
            engine,
            events,
            gates: Mutex::default(),
            #[cfg(test)]
            fail_commit: Default::default(),
        };
        let scopes = store.engine.scopes()?;
        for entry in fs::read_dir(&store.events)? {
            let entry = entry?;
            let id = ScopeId::try_from(entry.file_name().into_string().map_err(|_| CORRUPT)?)
                .map_err(|_| CORRUPT)?;
            if !entry.file_type()?.is_dir() || !scopes.contains(&id) {
                return Err(CORRUPT.into());
            }
        }
        for id in scopes {
            store.recover(&id)?;
        }
        Ok(store)
    }
    fn gate(&self, id: &ScopeId) -> Result<Arc<Gate>, ErrorCode> {
        Ok(self
            .gates
            .lock()
            .map_err(|_| CORRUPT)?
            .entry(id.clone())
            .or_default()
            .clone())
    }
    pub fn health(&self, id: &ScopeId) -> Result<ScopeHealth, ErrorCode> {
        Ok(self.gate(id)?.state.lock().map_err(|_| CORRUPT)?.health)
    }
    pub fn writer_epoch(&self, id: &ScopeId) -> Result<WriterEpoch, ErrorCode> {
        let g = self.gate(id)?;
        let _permit = g.enter(false)?;
        Ok(self.engine.cursor(id)?.epoch)
    }
    pub fn set_global_permissions(&self, value: Permissions) -> Result<(), ErrorCode> {
        Ok(self.engine.set(None, Some(value))?)
    }
    pub fn set_project_permissions(
        &self,
        id: ScopeId,
        value: Option<Permissions>,
    ) -> Result<(), ErrorCode> {
        Ok(self.engine.set(Some(id), value)?)
    }
    pub fn permissions(&self, id: Option<&ScopeId>) -> Result<Permissions, ErrorCode> {
        Ok(self.engine.permissions(id)?)
    }
    fn replay(&self, id: &ScopeId) -> Result<SyncWatermark> {
        let c = self.engine.fence(self.engine.cursor(id)?)?;
        let mut mark = c.mark.clone();
        wal::scan(
            &self.events.join(id.as_str()),
            &c,
            wal::Mode::Recover,
            |frames, loc| {
                if loc.offset > c.mark.jsonl_offset {
                    mark = self.engine.commit(frames, loc, false)?.mark;
                }
                Ok(())
            },
        )?;
        self.engine.release(id.clone())?;
        Ok(mark)
    }
}
impl IdempotencyStorePort for Storage {
    fn reserve(&self, r: Reservation) -> Result<Claim, ErrorCode> {
        let g = self.gate(&r.scope_id)?;
        let _permit = g.enter(false)?;
        let epoch = self.engine.cursor(&r.scope_id)?.epoch;
        Ok(self.engine.reserve(r, LeaseEpoch(epoch.0))?)
    }
    fn wait(&self, r: &Reservation, epoch: LeaseEpoch) -> Result<ResultRef, ErrorCode> {
        let g = self.gate(&r.scope_id)?;
        loop {
            let generation = g.generation()?;
            match self.engine.lookup(r)? {
                Claim::Committed { result_ref, .. } => return Ok(result_ref),
                Claim::InFlight { lease_epoch, .. } if lease_epoch == epoch => (),
                Claim::InFlight { .. } => return Err(ErrorCode::StaleLeaseEpoch),
                Claim::Acquired(_) => unreachable!("lookup cannot allocate"),
            }
            let s = g.state.lock().map_err(|_| CORRUPT)?;
            drop(
                g.changed
                    .wait_while(s, |s| {
                        s.health == ScopeHealth::Ready && s.generation == generation
                    })
                    .map_err(|_| CORRUPT)?,
            );
        }
    }
}
impl EventStorePort for Storage {
    fn append(&self, b: EventBatch) -> Result<SyncWatermark, ErrorCode> {
        let g = self.gate(&b.scope_id)?;
        let _permit = g.enter(false)?;
        let c = self.engine.cursor(&b.scope_id)?;
        if b.writer_epoch != c.epoch {
            return Err(ErrorCode::StaleLeaseEpoch);
        }
        if let Some(l) = &b.lease {
            if l.lease_epoch.0 != c.epoch.0 || l.reservation.scope_id != b.scope_id {
                return Err(ErrorCode::StaleLeaseEpoch);
            }
            self.engine.check(l)?;
        }
        for payload in std::iter::once(&b.first).chain(&b.remaining) {
            let EventPayload::RunCreated { run_id } = payload else {
                continue;
            };
            if !matches!(&b.lease,Some(l) if matches!(&l.reservation.reserved_ref,ResultRef::Run(id) if id==run_id))
            {
                return Err(ErrorCode::InvalidArgument);
            }
        }
        let dir = self.events.join(b.scope_id.as_str());
        let result = wal::append(&dir, &c, b).and_then(|(frames, loc)| {
            #[cfg(test)]
            let fail = self
                .fail_commit
                .swap(false, std::sync::atomic::Ordering::SeqCst);
            #[cfg(not(test))]
            let fail = false;
            self.engine.commit(frames, loc, fail).map(|c| c.mark)
        });
        Ok(g.finish(result, false)?)
    }
    fn recover(&self, id: &ScopeId) -> Result<SyncWatermark, ErrorCode> {
        let g = self.gate(id)?;
        let _permit = g.enter(true)?;
        Ok(g.finish(self.replay(id), true)?)
    }
    fn read_after(
        &self,
        from: &BatchCursor,
        limit: NonZeroUsize,
    ) -> Result<Vec<EventEnvelope>, ErrorCode> {
        let g = self.gate(&from.scope_id)?;
        let c = {
            let _permit = g.enter(false)?;
            self.engine.cursor(&from.scope_id)?
        };
        if from.stream_incarnation != c.mark.stream_incarnation
            || from.batch_seq > c.mark.commit_batch_seq
        {
            return Err(ErrorCode::CursorOutOfRange);
        }
        let mut out = Vec::new();
        let mut found = from.batch_seq == BatchSeq(0) && from.batch_pos == BatchPosition::BatchEnd;
        wal::scan(
            &self.events.join(from.scope_id.as_str()),
            &c,
            wal::Mode::Read,
            |frames, _| {
                for f in frames {
                    if found && out.len() < limit.get() {
                        out.push(f.event)
                    } else if &f.event.cursor == from {
                        found = true;
                    }
                }
                Ok(())
            },
        )?;
        if !found {
            return Err(ErrorCode::CursorOutOfRange);
        }
        Ok(out)
    }
}
impl ProjectionStorePort for Storage {
    type Projection = Vec<EventEnvelope>;
    fn snapshot(&self, id: &ScopeId) -> Result<Self::Projection, ErrorCode> {
        self.gate(id)?.generation()?;
        Ok(self.engine.snapshot(id)?)
    }
    fn watermark(&self, id: &ScopeId) -> Result<SyncWatermark, ErrorCode> {
        let g = self.gate(id)?;
        let _permit = g.enter(false)?;
        Ok(self.engine.cursor(id)?.mark)
    }
    fn commit_batch(
        &self,
        frames: &[EventEnvelope],
        offset: u64,
    ) -> Result<SyncWatermark, ErrorCode> {
        // The port cannot be used to manufacture a projection without a synced WAL.
        let end = frames.last().ok_or(ErrorCode::InvalidArgument)?;
        let id = &end.cursor.scope_id;
        let g = self.gate(id)?;
        let _permit = g.enter(false)?;
        let c = self.engine.cursor(id)?;
        c.mark.advance(end, offset)?;
        let dir = self.events.join(id.as_str());
        let mut verified = None;
        wal::scan(&dir, &c, wal::Mode::Verify, |batch, loc| {
            if loc.offset > c.mark.jsonl_offset {
                if loc.offset != offset || !batch.iter().map(|f| &f.event).eq(frames) {
                    return Err(CORRUPT.into());
                }
                if end
                    .mutation
                    .as_ref()
                    .is_some_and(|m| m.lease_epoch.0 != c.epoch.0)
                {
                    return Err(ErrorCode::StaleLeaseEpoch.into());
                }
                verified = Some((batch, loc));
            }
            Ok(())
        })?;
        let (batch, loc) = verified.ok_or(CORRUPT)?;
        Ok(g.finish(self.engine.commit(batch, loc, false), false)?.mark)
    }
}
