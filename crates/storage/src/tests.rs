#![allow(clippy::unwrap_used)]
use super::*;
use std::{
    sync::atomic::{AtomicU64, Ordering},
    thread,
};
struct Root(PathBuf);
impl Root {
    fn new() -> Self {
        static N: AtomicU64 = AtomicU64::new(0);
        let p = std::env::temp_dir().join(format!(
            "huayu-storage-{}-{}",
            std::process::id(),
            N.fetch_add(1, Ordering::Relaxed)
        ));
        fs::create_dir(&p).unwrap();
        Self(p)
    }
    fn wal(&self) -> PathBuf {
        self.0.join("events/chat/segment-0001.jsonl")
    }
}
impl Drop for Root {
    fn drop(&mut self) {
        fs::remove_dir_all(&self.0).unwrap();
    }
}
fn request(key: &str, id: &str) -> Reservation {
    Reservation {
        scope_id: "chat".parse().unwrap(),
        plane: AuthzPlane::Data,
        key: format!("\"{key}\"").parse().unwrap(),
        digest: RequestDigest([1; 32]),
        reserved_ref: ResultRef::Run(id.parse().unwrap()),
        expires_at_ms: i64::MAX,
    }
}
fn acquire(s: &Storage, key: &str, id: &str) -> WriteLease {
    let Claim::Acquired(l) = s.reserve(request(key, id)).unwrap() else {
        panic!("expected acquisition")
    };
    l
}
fn batch(l: WriteLease) -> EventBatch {
    let ResultRef::Run(id) = l.reservation.reserved_ref.clone() else {
        unreachable!()
    };
    EventBatch {
        scope_id: l.reservation.scope_id.clone(),
        writer_epoch: WriterEpoch(l.lease_epoch.0),
        lease: Some(l),
        first: EventPayload::RunCreated { run_id: id.clone() },
        remaining: vec![EventPayload::UserMessage {
            run_id: id,
            text: "hello".into(),
        }],
    }
}
fn freeze(s: &Storage) {
    s.fail_commit.store(true, Ordering::SeqCst);
    assert_eq!(
        s.append(batch(acquire(s, "n", "runN"))),
        Err(ErrorCode::InternalError)
    );
}
#[test]
fn gap_freeze_dst() {
    let root = Root::new();
    let s = Storage::initialize(&root.0, 7).unwrap();
    let r = request("next", "runNext");
    let id = &r.scope_id;
    let next = acquire(&s, "next", "runNext");
    thread::scope(|t| {
        let (tx, rx) = std::sync::mpsc::sync_channel(0);
        let concurrent = t.spawn(|| {
            let next = next;
            let rx = rx;
            rx.recv().unwrap();
            s.append(batch(next))
        });
        freeze(&s);
        tx.send(()).unwrap();
        assert_eq!(concurrent.join().unwrap(), Err(ErrorCode::ScopeRecovering));
    });
    assert_eq!(s.health(id).unwrap(), ScopeHealth::Frozen);
    assert_eq!(
        s.engine.cursor(id).unwrap().mark.commit_batch_seq,
        BatchSeq(0)
    );
    assert_eq!(s.reserve(r.clone()).unwrap_err().status(), 503);
    assert_eq!(s.recover(id).unwrap().commit_batch_seq, BatchSeq(1));
    assert_eq!(
        s.append(batch(acquire(&s, "next", "runNext")))
            .unwrap()
            .commit_batch_seq,
        BatchSeq(2)
    );
    assert_eq!(s.snapshot(id).unwrap().len(), 2);
    let start = BatchCursor {
        scope_id: id.clone(),
        stream_incarnation: 7,
        batch_seq: BatchSeq(0),
        batch_pos: BatchPosition::BatchEnd,
    };
    let frames = s.read_after(&start, NonZeroUsize::new(4).unwrap()).unwrap();
    assert_eq!(frames.len(), 4);
    assert_eq!(frames[0].commit_marker(), CommitMarker::Intermediate);
    assert_eq!(s.commit_batch(&frames, 1), Err(CORRUPT));
}
#[test]
fn concurrent_idempotency_post_wal_crash_dst() {
    let root = Root::new();
    let s = Storage::initialize(&root.0, 7).unwrap();
    let r = request("a", "A");
    {
        let barrier = std::sync::Barrier::new(2);
        let submit = |id| {
            let req = request("a", id);
            let claim = s.reserve(req.clone()).unwrap();
            barrier.wait();
            match claim {
                Claim::Acquired(l) => {
                    s.append(batch(l)).unwrap();
                    req.reserved_ref
                }
                Claim::InFlight { lease_epoch, .. } => s.wait(&req, lease_epoch).unwrap(),
                Claim::Committed { .. } => panic!("both claims precede append"),
            }
        };
        thread::scope(|inner| {
            let peer = inner.spawn(|| submit("B"));
            assert_eq!(submit("A"), peer.join().unwrap());
        });
    }
    let before = fs::read(root.wal()).unwrap();
    assert_eq!(before.iter().filter(|&&b| b == b'\n').count(), 2);
    let mut bad = r.clone();
    bad.digest = RequestDigest([2; 32]);
    assert_eq!(s.reserve(bad), Err(ErrorCode::IdempotencyConflict));
    assert!(matches!(s.reserve(r.clone()), Ok(Claim::Committed { .. })));
    assert_eq!(before, fs::read(root.wal()).unwrap());
    // A second, well-framed but conflicting BatchCommit must not replace N.
    let mut cursor = s.engine.cursor(&r.scope_id).unwrap();
    let mut lease = acquire(&s, "n", "runN");
    let dir = root.wal().parent().unwrap().to_owned();
    let (frames, loc) = wal::append(&dir, &cursor, batch(lease.clone())).unwrap();
    cursor.mark = cursor
        .mark
        .advance(&frames.last().unwrap().event, loc.offset)
        .unwrap();
    cursor.segment_bytes = loc.bytes;
    lease.reservation = request("n", "conflictingRun");
    lease.reservation.digest = RequestDigest([3; 32]);
    wal::append(&dir, &cursor, batch(lease)).unwrap();
    drop(s);
    let s = Storage::open_existing(&root.0).unwrap();
    assert_eq!(fs::metadata(root.wal()).unwrap().len(), loc.offset);
    assert!(
        fs::read_to_string(root.wal().with_extension("jsonl.corrupt-tail"))
            .unwrap()
            .contains("conflictingRun")
    );
    assert_eq!(
        s.reserve(request("n", "other")).unwrap(),
        Claim::Committed {
            batch_seq: BatchSeq(2),
            result_ref: request("n", "runN").reserved_ref
        }
    );
    assert_eq!(s.snapshot(&r.scope_id).unwrap().len(), 2);
}
#[test]
fn stale_lease_fencing_interleaving_dst() {
    let root = Root::new();
    let s = Storage::initialize(&root.0, 7).unwrap();
    let old = acquire(&s, "b", "oldRun");
    let id = old.reservation.scope_id.clone();
    freeze(&s);
    s.recover(&id).unwrap();
    let new = acquire(&s, "b", "newRun");
    assert_eq!(new.lease_epoch, old.lease_epoch.next().unwrap());
    s.append(batch(new)).unwrap();
    let before = fs::read_to_string(root.wal()).unwrap();
    assert_eq!(s.append(batch(old)), Err(ErrorCode::StaleLeaseEpoch));
    assert_eq!(before, fs::read_to_string(root.wal()).unwrap());
    assert!(!before.contains("oldRun"));
    assert_eq!(
        s.reserve(request("b", "x")).unwrap(),
        Claim::Committed {
            batch_seq: BatchSeq(2),
            result_ref: request("b", "newRun").reserved_ref
        }
    );
    assert_eq!(s.snapshot(&id).unwrap().len(), 2);
}
#[test]
fn permissions_and_tail_repair() {
    use std::io::Write;
    let root = Root::new();
    assert!(Storage::open_existing(&root.0).is_err());
    let s = Storage::initialize(&root.0, 3).unwrap();
    let id = request("a", "A").scope_id;
    let global = Permissions {
        external_storage: true,
        privileged_execution: false,
    };
    let project = Permissions {
        external_storage: false,
        privileged_execution: true,
    };
    s.set_global_permissions(global).unwrap();
    s.set_project_permissions(id.clone(), Some(project))
        .unwrap();
    let mark = s.append(batch(acquire(&s, "a", "A"))).unwrap();
    drop(s);
    fs::OpenOptions::new()
        .append(true)
        .open(root.wal())
        .unwrap()
        .write_all(b"broken")
        .unwrap();
    let s = Storage::open_existing(&root.0).unwrap();
    assert_eq!(s.permissions(Some(&id)).unwrap(), project);
    s.set_project_permissions(id.clone(), None).unwrap();
    assert_eq!(s.permissions(Some(&id)).unwrap(), global);
    assert_eq!(fs::metadata(root.wal()).unwrap().len(), mark.jsonl_offset);
    assert_eq!(
        fs::read(root.wal().with_extension("jsonl.corrupt-tail")).unwrap(),
        b"broken"
    );
}
#[test]
fn acknowledged_corruption_is_not_truncated() {
    let root = Root::new();
    let s = Storage::initialize(&root.0, 3).unwrap();
    s.append(batch(acquire(&s, "a", "A"))).unwrap();
    drop(s);
    let damaged = fs::read_to_string(root.wal())
        .unwrap()
        .replace("hello", "jello");
    fs::write(root.wal(), &damaged).unwrap();
    assert_eq!(Storage::open_existing(&root.0).unwrap_err(), CORRUPT);
    assert_eq!(fs::read_to_string(root.wal()).unwrap(), damaged);
}
#[test]
fn unknown_schema_is_not_rebuilt() {
    let root = Root::new();
    drop(Storage::initialize(&root.0, 3).unwrap());
    let path = root.0.join("state/huayu_agent_state.redb");
    let db = redb::Database::open(&path).unwrap();
    let tx = db.begin_write().unwrap();
    tx.open_table(redb::TableDefinition::<&str, u64>::new("meta_schema"))
        .unwrap()
        .insert("version", 99)
        .unwrap();
    tx.commit().unwrap();
    drop(db);
    assert_eq!(
        Storage::open_existing(&root.0).unwrap_err(),
        ErrorCode::StorageSchemaMismatch
    );
    assert!(Storage::initialize(&root.0, 4).is_err());
}
