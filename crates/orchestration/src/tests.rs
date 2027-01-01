use super::*;
use huayu_agent_types::{AuthzPlane, BatchSeq, LeaseEpoch, RequestDigest};
use std::num::NonZeroUsize;
use std::sync::Mutex;

fn id<T: std::str::FromStr>(s: &str) -> T
where
    T::Err: std::fmt::Debug,
{
    match s.parse() {
        Ok(value) => value,
        Err(e) => panic!("invalid fixture: {e:?}"),
    }
}
fn project(name: &str) -> Project {
    Project::new(
        ProjectId(id(name)),
        id("phone/code"),
        vec![id("rules/main.md")],
        Overrides {
            files: None,
            privileged: None,
        },
    )
}
fn bot() -> Bot {
    Bot::new(id("bot"), id("route"), vec![id("skill")])
}
fn item() -> Result<Item, Error> {
    let project = project("p");
    let chat = project.create_chat(&bot(), id("chat"))?;
    project.create_item(&chat, id("task"))
}
fn question(name: &str, choice: Choice) -> Question {
    Question {
        id: id(name),
        prompt: name.into(),
        choice,
        options: vec!["a".into(), "b".into()],
        recommended_option_id: Some(NonZeroUsize::MIN),
        allow_custom_text: false,
    }
}
fn ask(name: &str) -> Command {
    let mut custom = question("text", Choice::SingleChoice);
    custom.allow_custom_text = true;
    Command::Ask {
        id: id(name),
        questions: vec![
            question("one", Choice::SingleChoice),
            question("skip", Choice::SingleChoice),
            question("many", Choice::MultiChoice),
            custom,
        ],
    }
}
fn answer(name: &str, answers: Vec<Response>) -> Command {
    Command::Answer {
        id: id(name),
        answers,
    }
}
fn response(question_id: &str, answer: Answer) -> Response {
    Response {
        question_id: id(question_id),
        answer,
    }
}
fn options(values: &[usize]) -> Answer {
    Answer::Options(values.iter().map(|v| id(&v.to_string())).collect())
}
fn awaiting() -> Result<Item, Error> {
    let mut task = item()?;
    task.transition(0, Command::Queue)?;
    task.transition(1, Command::Start)?;
    task.transition(2, ask("card"))?;
    Ok(task)
}

#[test]
fn ordered_todos_switch_locale_and_share_item_version() -> Result<(), Box<dyn std::error::Error>> {
    let mut task = item()?;
    let snapshot = serde_json::json!([
        {"text":{"zh":"构建", "en":"Build"}, "status":"done"},
        {"text":{"zh":"测试"}, "status":"in_progress"},
        {"text":{"zh":"  ","en":"Deploy"}, "status":"pending"},
        {"text":{"en":"Publish"}, "status":"skipped"},
        {"text":{"en":"Check"}, "status":"failed"}
    ]);
    task.replace_todos(0, serde_json::from_value(snapshot)?)?;
    assert!(matches!(
        task.replace_todos(0, vec![]),
        Err(Error::VersionConflict { .. })
    ));
    let todos = task.todos();
    assert_eq!(todos[0].text.localized(Locale::ZhCn), "构建");
    assert_eq!(todos[0].text.localized(Locale::EnUs), "Build");
    assert_eq!(todos[1].text.localized(Locale::EnUs), "测试");
    assert_eq!(todos[2].text.localized(Locale::ZhCn), "Deploy");
    assert_eq!(serde_json::to_value(todos[1].status)?, "in_progress");
    assert!(serde_json::from_str::<BilingualText>(r#"{"zh":" "}"#).is_err());
    task.transition(1, Command::Cancel)?;
    assert_eq!(task.replace_todos(2, vec![]), Err(Error::TerminalItem));
    Ok(())
}

#[test]
fn permissions_and_ownership() -> Result<(), Error> {
    let mut a = project("a");
    let b = project("b");
    let global = Permissions {
        files: true,
        privileged: false,
    };
    assert_eq!(a.permissions(global), global);
    a.overrides.files = Some(false);
    assert_eq!(
        a.permissions(global),
        Permissions {
            files: false,
            privileged: false
        }
    );
    a.overrides.privileged = Some(true);
    assert_eq!(
        a.permissions(global),
        Permissions {
            files: false,
            privileged: true
        }
    );
    assert_eq!(b.permissions(global), global);
    let chat = a.create_chat(&bot(), id("chat"))?;
    assert!(matches!(
        b.create_item(&chat, id("item")),
        Err(Error::WrongProject)
    ));
    for resource in [
        Resource::Worker(id("w")),
        Resource::Automation(id("a")),
        Resource::Artifact(id("f")),
        Resource::Item(id("i")),
        Resource::Chat(id("c")),
    ] {
        let key = a.key(resource);
        a.require_owner(&key)?;
        assert_eq!(b.require_owner(&key), Err(Error::WrongProject));
    }
    Ok(())
}

#[test]
fn archived_parents_block_creation() -> Result<(), Error> {
    use Availability::*;
    let p = project("p");
    let mut bot = bot();
    bot.transition(0, Archived)?;
    assert!(matches!(p.create_chat(&bot, id("c")), Err(Error::Archived)));
    assert!(matches!(
        bot.transition(0, Active),
        Err(Error::VersionConflict { .. })
    ));
    bot.transition(1, Active)?;
    let mut chat = p.create_chat(&bot, id("c"))?;
    chat.transition(0, Archived)?;
    assert!(matches!(
        p.create_item(&chat, id("i")),
        Err(Error::Archived)
    ));
    assert_eq!(chat.transition(1, Archived), Err(Error::Unchanged));
    chat.transition(1, Active)?;
    assert_eq!(chat.lifecycle().version(), 2);
    Ok(())
}

#[test]
fn all_item_edges_and_decision_edges() -> Result<(), Error> {
    use ItemStatus::*;
    for &from in ItemStatus::ALL {
        for &to in ItemStatus::ALL {
            let mut task = awaiting()?;
            task.status = from;
            if from != AwaitingDecision {
                task.decision = None;
            }
            let allowed = match from {
                Draft => matches!(to, Queued | Cancelled),
                Queued => matches!(to, Running | Cancelled),
                Running => matches!(to, Blocked | AwaitingDecision | Done | Failed | Cancelled),
                Blocked => matches!(to, Queued | Running | Failed | Cancelled),
                AwaitingDecision => matches!(to, Running | Failed | Cancelled),
                Done | Failed | Cancelled => false,
            };
            let command = match to {
                Draft => {
                    assert!(!from.successors().contains(&Draft));
                    continue;
                }
                Queued => Command::Queue,
                Running if from == AwaitingDecision => answer("card", vec![]),
                Running => Command::Start,
                Blocked => Command::Wait,
                AwaitingDecision => ask("other"),
                Done => Command::Complete,
                Failed => Command::Fail,
                Cancelled => Command::Cancel,
            };
            assert_eq!(
                task.transition(3, command).is_ok(),
                allowed,
                "{from:?} -> {to:?}"
            );
            assert_eq!(task.status(), if allowed { to } else { from });
            assert_eq!(task.version(), 3 + u64::from(allowed));
        }
    }
    for &from in DecisionStatus::ALL {
        for &to in DecisionStatus::ALL {
            assert_eq!(
                from.transition(to).is_ok(),
                from == DecisionStatus::Open && to != DecisionStatus::Open
            );
        }
    }
    Ok(())
}

#[test]
fn partial_answers_are_ordered_and_bound_to_card_and_version() -> Result<(), Error> {
    let mut task = awaiting()?;
    assert_eq!(task.state(), ItemState::NeedsYou);
    assert_eq!(
        task.transition(3, Command::Start),
        Err(Error::StaleDecision)
    );
    assert!(matches!(
        task.transition(2, Command::Cancel),
        Err(Error::VersionConflict { .. })
    ));
    let answers = vec![
        response("many", options(&[2, 1])),
        response("text", Answer::Custom("xyz".into())),
        response("one", options(&[2])),
    ];
    task.transition(3, answer("card", answers))?;
    let card = task.decision().ok_or(Error::StaleDecision)?;
    assert_eq!(card.status(), DecisionStatus::Answered);
    assert_eq!(
        card.answers(),
        [
            response("one", options(&[2])),
            response("skip", Answer::Skipped),
            response("many", options(&[2, 1])),
            response("text", Answer::Custom("xyz".into()))
        ]
    );
    task.transition(4, ask("new"))?;
    assert_eq!(
        task.transition(5, answer("card", vec![])),
        Err(Error::StaleDecision)
    );
    task.transition(5, answer("new", vec![]))?;
    assert!(
        task.decision()
            .ok_or(Error::StaleDecision)?
            .answers()
            .iter()
            .all(|r| r.answer == Answer::Skipped)
    );
    Ok(())
}

#[test]
fn invalid_form_is_atomic() -> Result<(), Error> {
    let mut task = awaiting()?;
    assert!(serde_json::from_str::<Answer>(r#"{"Options":[0]}"#).is_err());
    for answers in [
        vec![response("one", options(&[1, 2]))],
        vec![response("many", options(&[1, 1]))],
        vec![response("one", options(&[3]))],
        vec![response("many", options(&[]))],
        vec![response("unknown", Answer::Skipped)],
        vec![response("one", Answer::Custom("no".into()))],
        vec![response("text", Answer::Custom(" ".into()))],
        vec![
            response("one", Answer::Skipped),
            response("one", options(&[1])),
        ],
    ] {
        assert_eq!(
            task.transition(3, answer("card", answers)),
            Err(Error::InvalidAnswer)
        );
        assert_eq!(task.version(), 3);
        assert_eq!(
            task.decision().ok_or(Error::StaleDecision)?.status(),
            DecisionStatus::Open
        );
    }
    let mut q = question("q", Choice::SingleChoice);
    q.recommended_option_id = NonZeroUsize::new(3);
    assert!(matches!(
        Decision::open(id("bad"), vec![q]),
        Err(Error::InvalidQuestion)
    ));
    task.transition(3, Command::Expire { id: id("card") })?;
    assert_eq!(
        task.decision().ok_or(Error::StaleDecision)?.status(),
        DecisionStatus::Expired
    );
    assert!(task.transition(4, answer("card", vec![])).is_err());
    Ok(())
}

struct Store(Mutex<Option<Reservation>>, bool);
impl IdempotencyStorePort for Store {
    fn reserve(&self, request: Reservation) -> Result<Claim, ErrorCode> {
        let mut entry = self.0.lock().map_err(|_| ErrorCode::InternalError)?;
        if let Some(old) = entry.as_ref() {
            assert_eq!((&request.key, request.plane), (&old.key, old.plane));
            if old.digest != request.digest {
                return Err(ErrorCode::IdempotencyConflict);
            }
            return Ok(if self.1 {
                Claim::Committed {
                    batch_seq: BatchSeq(1),
                    result_ref: old.reserved_ref.clone(),
                }
            } else {
                Claim::InFlight {
                    lease_epoch: LeaseEpoch(1),
                    reserved_ref: old.reserved_ref.clone(),
                }
            });
        }
        *entry = Some(request.clone());
        Ok(Claim::Acquired(WriteLease {
            reservation: request,
            lease_epoch: LeaseEpoch(1),
        }))
    }
    fn wait(&self, _: &Reservation, epoch: LeaseEpoch) -> Result<ResultRef, ErrorCode> {
        assert_eq!(epoch, LeaseEpoch(1));
        assert!(!self.1);
        Ok(ResultRef::Item(id("first")))
    }
}
#[test]
fn idempotent_replay_and_conflict() {
    for committed in [false, true] {
        let store = Store(Mutex::new(None), committed);
        let mut request = Reservation {
            scope_id: id("s"),
            plane: AuthzPlane::Data,
            key: id("\"key\""),
            digest: RequestDigest([0; 32]),
            reserved_ref: ResultRef::Item(id("first")),
            expires_at_ms: 100,
        };
        assert!(matches!(
            evaluate_idempotency(&store, request.clone()),
            Ok(Mutation::Write(_))
        ));
        request.reserved_ref = ResultRef::Item(id("second"));
        assert_eq!(
            evaluate_idempotency(&store, request.clone()),
            Ok(Mutation::Replay(ResultRef::Item(id("first"))))
        );
        request.digest = RequestDigest([1; 32]);
        assert_eq!(
            evaluate_idempotency(&store, request),
            Err(ErrorCode::IdempotencyConflict)
        );
    }
}
