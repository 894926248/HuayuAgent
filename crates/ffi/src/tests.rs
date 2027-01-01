use super::*;
use std::sync::mpsc::{Sender, channel};

struct Host;
impl HostBridgeCallback for Host {
    fn credential_exists(&self, _: String) -> bool {
        false
    }
}
struct Listener(Sender<String>);
impl EventStreamListener for Listener {
    fn on_events_json(&self, batch: String) {
        self.0.send(batch).unwrap();
    }
    fn on_stream_closed(&self, reason: String) {
        self.0.send(reason).unwrap();
    }
}

#[test]
fn lifecycle_and_plane_isolation() {
    let dir = tempfile::tempdir().unwrap();
    let root = dir.path().to_str().unwrap().to_owned();
    assert!(HuayuAgentEngine::open(root.clone(), Box::new(Host)).is_err());
    let engine = HuayuAgentEngine::initialize(root.clone(), Box::new(Host)).unwrap();
    for m in CoreRpc::methods() {
        assert_eq!(AuthzPlane::from(plane_for(m.name.into()).unwrap()), m.plane);
    }
    assert_eq!(plane_for("unknown".into()), None);
    let req = json!({"protocol":"HuayuAgent/1","requestId":"t","plane":"Pair","method":"system.capabilities","params":{}}).to_string();
    let reply = |plane| {
        serde_json::from_str::<Value>(&engine.call_rpc(plane, req.clone()).unwrap()).unwrap()
    };
    assert_eq!(reply(Plane::Pair)["ok"], true);
    let capabilities = reply(Plane::Pair)["result"]["methods"]
        .as_array()
        .unwrap()
        .clone();
    assert!(
        capabilities
            .iter()
            .any(|method| method["name"] == "system.state")
    );
    assert!(
        !capabilities
            .iter()
            .any(|method| method["name"] == "chat.send")
    );
    assert!(
        !capabilities
            .iter()
            .any(|method| method["name"] == "updater.set_mirror")
    );
    assert_eq!(reply(Plane::Data)["problem"]["status"], 403);
    assert!(
        !engine
            .call_rpc(Plane::Admin, "malformed-canary".into())
            .unwrap()
            .contains("canary")
    );
    engine.shutdown().unwrap();
    assert!(engine.call_rpc(Plane::Pair, req).is_err());
    assert!(HuayuAgentEngine::initialize(root.clone(), Box::new(Host)).is_err());
    let reopened = HuayuAgentEngine::open(root, Box::new(Host)).unwrap();
    let state = reopened.call_rpc(Plane::Data,json!({"protocol":"HuayuAgent/1","requestId":"s","plane":"Data","method":"system.state","params":{}}).to_string()).unwrap();
    assert_eq!(serde_json::from_str::<Value>(&state).unwrap()["ok"], true);
}

#[test]
fn event_cursor_is_scope_bound() {
    let dir = tempfile::tempdir().unwrap();
    let engine =
        HuayuAgentEngine::initialize(dir.path().to_str().unwrap().into(), Box::new(Host)).unwrap();
    let (tx, rx) = channel();
    let cursor = engine
        .poll_events("one".into(), None, Box::new(Listener(tx.clone())))
        .unwrap();
    assert!(cursor.is_some());
    assert!(rx.try_recv().is_err());
    assert!(
        engine
            .poll_events("other".into(), cursor, Box::new(Listener(tx)))
            .unwrap()
            .is_none()
    );
    assert!(rx.recv().unwrap().contains("INVALID_ARGUMENT"));
}
