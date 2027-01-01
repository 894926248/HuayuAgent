#![allow(clippy::unwrap_used)]
use super::*;
use serde_json::json;
use std::sync::atomic::AtomicUsize;
struct Script(AtomicUsize);
impl ProviderPort for Script {
    fn generate(
        &self,
        r: ProviderRequest,
        emit: &mut dyn FnMut(ProviderDelta) -> Result<(), ErrorCode>,
    ) -> Result<(), ErrorCode> {
        match self.0.fetch_add(1, Ordering::Relaxed) {
            0 => {
                emit(ProviderDelta::Reasoning("think".into()))?;
                emit(ProviderDelta::ToolCall {
                    id: "c".parse().unwrap(),
                    name: "read".into(),
                    arguments: json!({}),
                })
            }
            1 => {
                assert_eq!(r.messages[2]["tool_call_id"], "c");
                emit(ProviderDelta::Text("answer".into()))
            }
            _ => {
                emit(ProviderDelta::Reasoning("partial".into()))?;
                Err(ErrorCode::ProviderUnavailable)
            }
        }
    }
    fn cancel(&self, _: &TurnId) -> Result<(), ErrorCode> {
        unreachable!()
    }
}
impl ExternalBridgePort for Script {
    fn invoke(&self, _: ToolRequest) -> Result<Value, ErrorCode> {
        Ok(json!("result"))
    }
    fn cancel(&self, _: &ToolCallId) -> Result<(), ErrorCode> {
        unreachable!()
    }
}
#[test]
fn tool_pair_atomic_and_reasoning_closed_on_error() {
    let s = Script(AtomicUsize::new(0));
    let mut chat = Chat {
        id: "chat".parse().unwrap(),
        history: History::default(),
    };
    let policy = Policy {
        model: "model".into(),
        credential: "ref".parse().unwrap(),
        context_bytes: 4096.try_into().unwrap(),
        tool_timeout: Duration::from_secs(1),
        tool_output_bytes: 100.try_into().unwrap(),
        compaction: Compaction::default(),
    };
    let mut driver = Driver {
        policy: &policy,
        provider: &s,
        tools: &s,
        cancelled: &AtomicBool::new(false),
        observe: &mut |_| {},
    };
    let mut run = Run::new("run".parse().unwrap());
    run.execute(
        &mut chat,
        "input".into(),
        &["a".parse().unwrap(), "b".parse().unwrap()],
        &mut driver,
    )
    .unwrap();
    assert_eq!(run.state(), RunState::Completed);
    assert_eq!(run.turns()[0].calls[0].state(), ToolCallState::Succeeded);
    let n = chat.history.bytes();
    assert_eq!(chat.history.suffix(n).len(), 4);
    assert!(chat.history.suffix(n - 1).is_empty());
    let mut failed = Run::new("other".parse().unwrap());
    assert_eq!(
        failed.execute(
            &mut chat,
            "next".into(),
            &["c".parse().unwrap()],
            &mut driver
        ),
        Err(ErrorCode::ProviderUnavailable)
    );
    assert_eq!(failed.state(), RunState::Failed);
    assert!(!failed.turns()[0].thinking());
    assert_eq!(chat.history.bytes(), n);
}
#[test]
fn text_only_stream_and_cancel_close_reasoning() {
    struct Text;
    impl ProviderPort for Text {
        fn generate(
            &self,
            _: ProviderRequest,
            emit: &mut dyn FnMut(ProviderDelta) -> Result<(), ErrorCode>,
        ) -> Result<(), ErrorCode> {
            emit(ProviderDelta::Reasoning("plan".into()))?;
            emit(ProviderDelta::Text("hello".into()))
        }
        fn cancel(&self, _: &TurnId) -> Result<(), ErrorCode> {
            unreachable!()
        }
    }
    let policy = Policy {
        model: "model".into(),
        credential: "ref".parse().unwrap(),
        context_bytes: 4096.try_into().unwrap(),
        tool_timeout: Duration::from_secs(1),
        tool_output_bytes: 100.try_into().unwrap(),
        compaction: Compaction::default(),
    };
    for cancel in [false, true] {
        let mut chat = Chat {
            id: "chat".parse().unwrap(),
            history: History::default(),
        };
        let mut run = Run::new("run".parse().unwrap());
        assert_eq!(run.state(), RunState::Pending);
        let flag = AtomicBool::new(false);
        let mut states = Vec::new();
        run.execute(
            &mut chat,
            "input".into(),
            &["t".parse().unwrap()],
            &mut Driver {
                policy: &policy,
                provider: &Text,
                tools: &Script(AtomicUsize::new(0)),
                cancelled: &flag,
                observe: &mut |turn| {
                    states.push(turn.state());
                    if turn.thinking() && cancel {
                        flag.store(true, Ordering::Release);
                    }
                },
            },
        )
        .unwrap();
        states.dedup();
        assert!(!run.turns()[0].thinking());
        if cancel {
            assert_eq!(run.state(), RunState::Cancelled);
            assert!(chat.history.suffix(usize::MAX).is_empty());
        } else {
            assert_eq!(
                states,
                [
                    TurnState::Prepared,
                    TurnState::Streaming,
                    TurnState::Completed
                ]
            );
            assert_eq!(run.state(), RunState::Completed);
            assert_eq!(run.turns()[0].text, "hello");
        }
    }
}
#[test]
fn sweetspot_opt_in() {
    let mut c = Compaction::default();
    assert_eq!(c.budget(200, 100), Ok(200));
    c.observation = Some(RateDistortion::new(100, 1.0, 0.5, 50.0).unwrap());
    assert_eq!(c.budget(200, 100), Ok(200));
    c.auto_sweetspot_compaction = true;
    assert_eq!(c.budget(200, 100), Ok(50));
    assert_eq!(c.budget(20, 100), Ok(20));
    assert!(RateDistortion::new(1, 1.0, f64::NAN, 1.0).is_err());
}
#[test]
fn lru_respects_byte_budget() {
    let mut cache = Snapshots::new(4.try_into().unwrap());
    let [a, b, c] = ["a", "b", "c"].map(|s| s.parse::<ChatId>().unwrap());
    for key in [&a, &b] {
        assert!(cache.insert(key.clone(), Box::new([1])));
    }
    assert!(cache.get(&a).is_some());
    assert!(cache.insert(c.clone(), Box::new([2])));
    assert!(cache.get(&b).is_none());
    assert!(cache.get(&c).is_some());
    assert!(!cache.insert(a.clone(), Box::new([0; 5])));
    assert!(cache.get(&a).is_none());
}
