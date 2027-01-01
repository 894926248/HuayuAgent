//! The only thread allowed to start write transactions after bootstrap.
use super::*;
use redb::{Database, ReadableDatabase, ReadableTable, TableDefinition, WriteTransaction};
use serde::de::DeserializeOwned;
use std::sync::mpsc::{self, SyncSender};
use std::thread::{self, JoinHandle};

type Def = TableDefinition<'static, &'static str, &'static [u8]>;
const META: TableDefinition<&str, u64> = TableDefinition::new("meta_schema");
const CURSORS: Def = TableDefinition::new("event_cursors");
const KEYS: Def = TableDefinition::new("idempotency");
const GLOBAL: Def = TableDefinition::new("permissions");
const PROJECTS: Def = TableDefinition::new("projects");
const CHATS: Def = TableDefinition::new("chats");
const RUNS: Def = TableDefinition::new("runs");
const ITEMS: Def = TableDefinition::new("items");
const DECISIONS: Def = TableDefinition::new("decisions");
const WORKERS: Def = TableDefinition::new("workers");
const AUTOMATIONS: Def = TableDefinition::new("automations");
const TABLES: &[Def] = &[
    CURSORS,
    KEYS,
    GLOBAL,
    PROJECTS,
    CHATS,
    RUNS,
    ITEMS,
    DECISIONS,
    WORKERS,
    AUTOMATIONS,
    TableDefinition::new("bots"),
    TableDefinition::new("artifacts"),
    TableDefinition::new("mcp_servers"),
    TableDefinition::new("skills_index"),
    TableDefinition::new("turns"),
    TableDefinition::new("tools"),
];
// Experimental V1. Future upgrades must run explicitly, never in open_existing.
const VERSION: u64 = 1;
type Job = Box<dyn FnOnce(&Database) + Send>;
pub(super) struct Engine {
    db: Arc<Database>,
    sender: Option<SyncSender<Job>>,
    thread: Option<JoinHandle<()>>,
    incarnation: u64,
}
impl Drop for Engine {
    fn drop(&mut self) {
        drop(self.sender.take());
        if let Some(handle) = self.thread.take() {
            assert!(handle.join().is_ok(), "storage writer panicked");
        }
    }
}

#[derive(Clone, Serialize, Deserialize)]
pub(super) struct Cursor {
    pub mark: SyncWatermark,
    pub epoch: WriterEpoch,
    pub segment: u64,
    pub segment_bytes: u64,
}

#[derive(Serialize, Deserialize)]
#[serde(remote = "ResultRef")]
enum StoredRef {
    Run(RunId),
    Item(ItemId),
    Decision(DecisionId),
    Worker(WorkerId),
    Automation(AutomationId),
    Artifact(ArtifactId),
}
#[derive(Serialize, Deserialize)]
struct Entry {
    scope: ScopeId,
    digest: RequestDigest,
    epoch: LeaseEpoch,
    #[serde(with = "StoredRef")]
    result: ResultRef,
    state: State,
}
#[derive(Serialize, Deserialize)]
enum State {
    InFlight { expires_at_ms: i64 },
    Committed(BatchSeq),
}
fn key(plane: AuthzPlane, id: &IdempotencyKey) -> Result<String> {
    Ok(serde_json::to_string(&(plane, id))?)
}
fn get<T: DeserializeOwned>(
    table: &impl ReadableTable<&'static str, &'static [u8]>,
    k: &str,
) -> Result<Option<T>> {
    table
        .get(k)?
        .map(|v| Ok(serde_json::from_slice(v.value())?))
        .transpose()
}
fn put(tx: &WriteTransaction, def: Def, k: &str, v: &impl Serialize) -> Result<()> {
    tx.open_table(def)?
        .insert(k, serde_json::to_vec(v)?.as_slice())?;
    Ok(())
}
impl Engine {
    pub(super) fn open(path: &Path, init: Option<u64>) -> Result<Self> {
        let db = if let Some(incarnation) = init {
            std::fs::File::create_new(path)?;
            let db = Database::create(path)?;
            let tx = db.begin_write()?;
            {
                let mut meta = tx.open_table(META)?;
                meta.insert("version", VERSION)?;
                meta.insert("incarnation", incarnation)?;
            }
            for &def in TABLES {
                tx.open_table(def)?;
            }
            tx.commit()?;
            db
        } else {
            Database::open(path)?
        };
        let read = db.begin_read()?;
        let meta = read.open_table(META)?;
        if meta.get("version")?.ok_or(CORRUPT)?.value() != VERSION {
            return Err(ErrorCode::StorageSchemaMismatch.into());
        }
        let incarnation = meta.get("incarnation")?.ok_or(CORRUPT)?.value();
        for &def in TABLES {
            read.open_table(def)?;
        }
        let db = Arc::new(db);
        let writer = db.clone();
        let (sender, rx) = mpsc::sync_channel::<Job>(thread::available_parallelism()?.get());
        let thread = thread::Builder::new()
            .name("huayu-redb".into())
            .spawn(move || {
                for job in rx {
                    job(&writer);
                }
            })?;
        Ok(Self {
            db,
            sender: Some(sender),
            thread: Some(thread),
            incarnation,
        })
    }
    fn write<T: Send + 'static>(
        &self,
        f: impl FnOnce(&WriteTransaction) -> Result<T> + Send + 'static,
    ) -> Result<T> {
        let (send, recv) = mpsc::sync_channel(1);
        self.sender
            .as_ref()
            .ok_or(ErrorCode::InternalError)?
            .send(Box::new(move |db| {
                let result = (|| {
                    let tx = db.begin_write()?;
                    let value = f(&tx)?;
                    tx.commit()?;
                    Ok(value)
                })();
                // A disconnected requester no longer owns a receiver; the commit still stands.
                if send.send(result).is_err() {
                    eprintln!("storage requester disconnected");
                }
            }))
            .map_err(|_| ErrorCode::InternalError)?;
        recv.recv().map_err(|_| ErrorCode::InternalError)?
    }
    pub(super) fn scopes(&self) -> Result<Vec<ScopeId>> {
        let t = self.db.begin_read()?.open_table(CURSORS)?;
        t.iter()?
            .map(|row| {
                let (k, v) = row?;
                let c: Cursor = serde_json::from_slice(v.value())?;
                if k.value() != c.mark.scope_id.as_str()
                    || c.mark.stream_incarnation != self.incarnation
                {
                    return Err(CORRUPT.into());
                }
                Ok(c.mark.scope_id)
            })
            .collect()
    }
    pub(super) fn cursor(&self, id: &ScopeId) -> Result<Cursor> {
        let read = self.db.begin_read()?;
        if let Some(c) = get(&read.open_table(CURSORS)?, id.as_str())? {
            return Ok(c);
        }
        let c = Cursor {
            mark: SyncWatermark {
                scope_id: id.clone(),
                stream_incarnation: self.incarnation,
                commit_batch_seq: BatchSeq(0),
                last_seq: EventSeq(0),
                jsonl_offset: 0,
            },
            epoch: WriterEpoch(1),
            segment: 1,
            segment_bytes: 0,
        };
        self.write(move |tx| {
            put(tx, CURSORS, c.mark.scope_id.as_str(), &c)?;
            Ok(c)
        })
    }
    pub(super) fn fence(&self, mut c: Cursor) -> Result<Cursor> {
        c.epoch = c.epoch.next().map_err(|_| CORRUPT)?;
        self.write(move |tx| {
            put(tx, CURSORS, c.mark.scope_id.as_str(), &c)?;
            Ok(c)
        })
    }
    pub(super) fn release(&self, id: ScopeId) -> Result<()> {
        self.write(move |tx| {
            let mut t = tx.open_table(KEYS)?;
            let mut orphan = Vec::new();
            for row in t.iter()? {
                let (k, v) = row?;
                let e: Entry = serde_json::from_slice(v.value())?;
                if e.scope == id && matches!(e.state, State::InFlight { .. }) {
                    orphan.push(k.value().to_owned());
                }
            }
            for k in orphan {
                t.remove(k.as_str())?;
            }
            Ok(())
        })
    }
    pub(super) fn reserve(&self, r: Reservation, epoch: LeaseEpoch) -> Result<Claim> {
        self.write(move |tx| {
            let k = key(r.plane, &r.key)?;
            if let Some(e) = get::<Entry>(&tx.open_table(KEYS)?, &k)? {
                return e.claim(&r);
            }
            put(
                tx,
                KEYS,
                &k,
                &Entry {
                    scope: r.scope_id.clone(),
                    digest: r.digest,
                    epoch,
                    result: r.reserved_ref.clone(),
                    state: State::InFlight {
                        expires_at_ms: r.expires_at_ms,
                    },
                },
            )?;
            Ok(Claim::Acquired(WriteLease {
                reservation: r,
                lease_epoch: epoch,
            }))
        })
    }
    pub(super) fn lookup(&self, r: &Reservation) -> Result<Claim> {
        let t = self.db.begin_read()?.open_table(KEYS)?;
        get::<Entry>(&t, &key(r.plane, &r.key)?)?
            .ok_or(ErrorCode::StaleLeaseEpoch)?
            .claim(r)
    }
    pub(super) fn check(&self, l: &WriteLease) -> Result<()> {
        let r = &l.reservation;
        let t = self.db.begin_read()?.open_table(KEYS)?;
        let e = get::<Entry>(&t, &key(r.plane, &r.key)?)?.ok_or(ErrorCode::StaleLeaseEpoch)?;
        if e.scope != r.scope_id
            || e.digest != r.digest
            || e.epoch != l.lease_epoch
            || e.result != r.reserved_ref
            || !matches!(e.state,State::InFlight{expires_at_ms} if expires_at_ms==r.expires_at_ms)
        {
            return Err(ErrorCode::StaleLeaseEpoch.into());
        }
        Ok(())
    }
    pub(super) fn commit(
        &self,
        frames: Vec<wal::Frame>,
        location: wal::Location,
        fail: bool,
    ) -> Result<Cursor> {
        self.write(move |tx| {
            let end = frames.last().ok_or(CORRUPT)?;
            let id = &end.event.cursor.scope_id;
            let mut c: Cursor = get(&tx.open_table(CURSORS)?, id.as_str())?.ok_or(CORRUPT)?;
            c.mark = c.mark.advance(&end.event, location.offset)?;
            c.segment = location.segment;
            c.segment_bytes = location.bytes;
            if let (Some(plane), Some(m)) = (end.plane, &end.event.mutation) {
                let k = key(plane, &m.idempotency_key)?;
                let mut e: Entry = get(&tx.open_table(KEYS)?, &k)?.ok_or(CORRUPT)?;
                if matches!(e.state, State::Committed(_)) {
                    return Err(Fault::Duplicate);
                }
                if &e.scope != id
                    || e.digest != m.request_digest
                    || e.epoch != m.lease_epoch
                    || e.epoch.0 > c.epoch.0
                {
                    return Err(CORRUPT.into());
                }
                for frame in &frames {
                    if let EventPayload::RunCreated { run_id } = &frame.event.payload {
                        let ResultRef::Run(reserved) = &e.result else {
                            return Err(CORRUPT.into());
                        };
                        if run_id != reserved {
                            return Err(CORRUPT.into());
                        }
                    }
                }
                e.state = State::Committed(c.mark.commit_batch_seq);
                put(tx, KEYS, &k, &e)?;
            } else if frames
                .iter()
                .any(|f| matches!(f.event.payload, EventPayload::RunCreated { .. }))
            {
                return Err(CORRUPT.into());
            }
            for f in &frames {
                project(tx, &f.event)?;
            }
            put(tx, CHATS, id.as_str(), &c.mark)?;
            put(tx, CURSORS, id.as_str(), &c)?;
            if fail {
                return Err(ErrorCode::InternalError.into());
            }
            Ok(c)
        })
    }
    pub(super) fn snapshot(&self, id: &ScopeId) -> Result<Vec<EventEnvelope>> {
        let read = self.db.begin_read()?;
        let mut rows = Vec::new();
        for table in [
            RUNS,
            ITEMS,
            DECISIONS,
            WORKERS,
            AUTOMATIONS,
            TableDefinition::new("turns"),
            TableDefinition::new("tools"),
        ] {
            for row in read.open_table(table)?.iter()? {
                let (_, v) = row?;
                let e: EventEnvelope = serde_json::from_slice(v.value())?;
                if &e.cursor.scope_id == id {
                    rows.push(e);
                }
            }
        }
        rows.sort_by_key(|e| e.seq);
        Ok(rows)
    }
    pub(super) fn set(&self, project: Option<ScopeId>, value: Option<Permissions>) -> Result<()> {
        self.write(move |tx| match (project, value) {
            (Some(p), Some(v)) => put(tx, PROJECTS, p.as_str(), &v),
            (Some(p), None) => {
                tx.open_table(PROJECTS)?.remove(p.as_str())?;
                Ok(())
            }
            (None, Some(v)) => put(tx, GLOBAL, "default", &v),
            (None, None) => Err(ErrorCode::InvalidArgument.into()),
        })
    }
    pub(super) fn permissions(&self, project: Option<&ScopeId>) -> Result<Permissions> {
        let read = self.db.begin_read()?;
        let override_value = match project {
            Some(p) => get(&read.open_table(PROJECTS)?, p.as_str())?,
            None => None,
        };
        if let Some(v) = override_value {
            return Ok(v);
        }
        get(&read.open_table(GLOBAL)?, "default")?.ok_or(ErrorCode::NotFound.into())
    }
}
impl Entry {
    fn claim(self, r: &Reservation) -> Result<Claim> {
        if self.digest != r.digest || self.scope != r.scope_id {
            return Err(ErrorCode::IdempotencyConflict.into());
        }
        Ok(match self.state {
            State::InFlight { .. } => Claim::InFlight {
                lease_epoch: self.epoch,
                reserved_ref: self.result,
            },
            State::Committed(batch_seq) => Claim::Committed {
                batch_seq,
                result_ref: self.result,
            },
        })
    }
}
fn project(tx: &WriteTransaction, e: &EventEnvelope) -> Result<()> {
    use EventPayload::*;
    let (def, id) = match &e.payload {
        RunCreated { run_id } | RunStateChanged { run_id, .. } => (RUNS, run_id.as_str()),
        ItemChanged { item_id, .. } => (ITEMS, item_id.as_str()),
        DecisionChanged { decision_id, .. } => (DECISIONS, decision_id.as_str()),
        WorkerChanged { worker_id, .. } => (WORKERS, worker_id.as_str()),
        AutomationChanged { automation_id, .. } => (AUTOMATIONS, automation_id.as_str()),
        TurnStateChanged { turn_id, .. } => (TableDefinition::new("turns"), turn_id.as_str()),
        ToolCallChanged { tool_call_id, .. } => {
            (TableDefinition::new("tools"), tool_call_id.as_str())
        }
        UserMessage { .. } | TextDelta { .. } => return Ok(()),
    };
    put(tx, def, id, e)
}
