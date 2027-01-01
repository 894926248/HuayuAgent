#![allow(clippy::unwrap_used)]
use super::*;
use MailKind::*;

fn pool(slots: usize) -> Dispatcher {
    Dispatcher::new(Budget {
        slots: slots.try_into().unwrap(),
        inbox_capacity: 2.try_into().unwrap(),
        max_hops: 3.try_into().unwrap(),
    })
}
fn id(name: &str) -> WorkerId {
    name.parse().unwrap()
}
fn text(s: &str) -> Summary {
    s.to_owned().try_into().unwrap()
}
fn spec(name: &str, parent: Option<&str>, path: &str) -> Spawn {
    Spawn {
        worker: id(name),
        bot: name.parse().unwrap(),
        run: "run".parse().unwrap(),
        parent: parent.map(id),
        project: ProjectId("project".parse().unwrap()),
        item: "item".parse().unwrap(),
        model: ModelRoute("model".parse().unwrap()),
        execution: ExecutionRoute("backend".parse().unwrap()),
        owned_paths: [path.parse().unwrap()].into(),
    }
}
fn start(pool: &mut Dispatcher, name: &str, parent: Option<&str>) {
    pool.spawn(spec(name, parent, name), text("working"))
        .unwrap();
}

#[test]
fn waiting_reserves_slot_and_resume_preserves_private_context() {
    let mut d = pool(1);
    start(&mut d, "a", None);
    let a = id("a");
    d.wait_for_parent(&a, text("waiting")).unwrap();
    assert_eq!(d.status(&a).unwrap().badge, Badge::Waiting);
    assert_eq!(d.spawn(spec("b", None, "b"), text("b")), Err(Error::Busy));
    let action = d
        .send_follow_up(&a, "private\nfollow-up".into(), text("working"))
        .unwrap();
    assert_eq!(action.context.worker, a);
    assert_eq!(action.context.model, spec("a", None, "a").model);
    assert_eq!(action.prompt, "private\nfollow-up");
    assert!(!format!("{action:?}").contains("private"));
    let card = serde_json::to_value(d.status(&a).unwrap()).unwrap();
    assert_eq!(
        card,
        serde_json::json!({"detail_ref":"a","status":"Running","badge":"working","summary":"working"})
    );
    d.complete(&a, text("done")).unwrap();
    assert_eq!(d.active().count(), 0);
    assert_eq!(d.status(&a).unwrap().badge, Badge::Done);
    assert_eq!(
        d.spawn(spec("a", None, "a"), text("a")),
        Err(Error::Duplicate)
    );
    assert!(d.send_follow_up(&a, "x".into(), text("x")).is_err());
    d.spawn(spec("b", None, "a"), text("b")).unwrap();
}

#[test]
fn summary_boundary_is_unicode_aware_and_single_line() {
    assert!(Summary::try_from("花".repeat(150)).is_ok());
    for bad in ["花".repeat(151), "a\nb".into(), " ".into()] {
        assert!(serde_json::from_value::<Summary>(bad.into()).is_err());
    }
}

#[test]
fn inbox_backpressure_and_fair_wakes() {
    let mut d = pool(3);
    for name in ["a", "b", "c"] {
        start(&mut d, name, None);
    }
    let (a, b, c) = (id("a"), id("b"), id("c"));
    d.wait_for_parent(&b, text("waiting")).unwrap();
    d.send(&a, &b, Question, "first".into()).unwrap();
    assert_eq!(d.status(&b).unwrap().badge, Badge::Working);
    d.send(&a, &b, Handoff, "second".into()).unwrap();
    assert_eq!(
        d.send(&a, &b, Question, "overflow".into()),
        Err(Error::InboxFull)
    );
    assert_eq!(d.complete(&b, text("done")), Err(Error::Pending));
    d.send(&b, &c, Handoff, "third".into()).unwrap();
    assert_eq!(d.ready.len(), 2);
    for body in ["first", "third", "second"] {
        assert_eq!(d.next_wake().unwrap().body, body);
    }
    assert!(d.next_wake().is_none());
}

#[test]
fn question_reply_handoff_inherit_depth_and_stop_cycles() {
    let mut d = pool(3);
    for name in ["a", "b", "c"] {
        start(&mut d, name, None);
    }
    let (a, b, c) = (id("a"), id("b"), id("c"));
    assert_eq!(d.send(&a, &a, Handoff, "loop".into()), Err(Error::SelfMail));
    assert_eq!(
        d.send(&a, &b, Reply, "no thread".into()),
        Err(Error::InvalidReply)
    );
    d.send(&a, &b, Question, "why".into()).unwrap();
    let question = d.next_wake().unwrap();
    assert_eq!(question.kind, Question);
    assert_eq!(
        d.continue_mail(&question, &c, Reply, "wrong".into()),
        Err(Error::InvalidReply)
    );
    d.continue_mail(&question, &a, Reply, "because".into())
        .unwrap();
    let reply = d.next_wake().unwrap();
    assert_eq!((reply.from(), reply.to(), reply.kind), (&b, &a, Reply));
    d.continue_mail(&reply, &c, Handoff, "go".into()).unwrap();
    let transfer = d.next_wake().unwrap();
    assert_eq!((transfer.hops(), transfer.kind), (3, Handoff));
    assert_eq!(
        d.continue_mail(&transfer, &a, Question, "again".into()),
        Err(Error::HopLimit)
    );
    assert!(d.next_wake().is_none());
}

#[test]
fn cascade_prunes_wakes_releases_leases_and_fences_run() {
    let mut d = pool(5);
    start(&mut d, "a", None);
    start(&mut d, "b", Some("a"));
    start(&mut d, "c", Some("b"));
    start(&mut d, "sibling", Some("a"));
    let mut other = spec("other", None, "other");
    other.run = "other".parse().unwrap();
    d.spawn(other, text("working")).unwrap();
    let (a, b, c) = (id("a"), id("b"), id("c"));
    assert_eq!(d.complete(&a, text("done")), Err(Error::Pending));
    d.wait_for_parent(&b, text("waiting")).unwrap();
    d.send(&a, &c, Question, "work".into()).unwrap();
    assert_eq!(d.cancel(&b).unwrap(), vec![c.clone(), b.clone()]);
    assert!(d.next_wake().is_none());
    assert_eq!(d.status(&c).unwrap().status, WorkerStatus::Cancelled);
    assert_eq!(
        d.spawn(spec("orphan", Some("c"), "c"), text("x")),
        Err(Error::InvalidState)
    );
    d.spawn(spec("new", Some("a"), "c"), text("new")).unwrap();
    let run = "run".parse().unwrap();
    assert_eq!(d.cancel_run(&run).len(), 3);
    assert!(d.cancel_run(&run).is_empty());
    assert_eq!(d.active().count(), 1);
    assert_eq!(
        d.status(&id("other")).unwrap().status,
        WorkerStatus::Running
    );
    assert_eq!(
        d.spawn(spec("late", None, "late"), text("late")),
        Err(Error::RunCancelled)
    );
}

#[test]
fn failed_parent_reclaims_subtree_and_pending_mail() {
    let mut d = pool(2);
    start(&mut d, "a", None);
    start(&mut d, "b", Some("a"));
    d.send(&id("b"), &id("a"), Question, "why".into()).unwrap();
    assert_eq!(d.fail(&id("a"), text("failed")).unwrap(), vec![id("b")]);
    assert_eq!(d.status(&id("a")).unwrap().badge, Badge::Failed);
    assert!(d.next_wake().is_none());
    assert_eq!(d.active().count(), 0);
}

#[test]
fn project_scoped_subtree_leases_and_parent_isolation() {
    let mut d = pool(4);
    d.spawn(spec("a", None, "src/lib"), text("a")).unwrap();
    for path in ["src", "src/lib", "src/lib/mod.rs"] {
        assert_eq!(
            d.spawn(spec("b", None, path), text("b")),
            Err(Error::LeaseConflict)
        );
    }
    d.spawn(spec("b", None, "src/library"), text("b")).unwrap();
    let mut other = spec("c", Some("a"), "src/lib");
    other.project = ProjectId("other".parse().unwrap());
    assert_eq!(d.spawn(other.clone(), text("c")), Err(Error::ScopeMismatch));
    other.parent = None;
    d.spawn(other, text("c")).unwrap();
    assert_eq!(
        d.send(&id("a"), &id("c"), Question, "x".into()),
        Err(Error::ScopeMismatch)
    );
}
