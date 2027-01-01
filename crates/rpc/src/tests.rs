#![allow(clippy::unwrap_used)]
use super::*;
use huayu_agent_ports::ClockPort;
use std::{
    collections::BTreeSet,
    path::PathBuf,
    sync::atomic::{AtomicI64, AtomicUsize, Ordering::SeqCst},
};
#[derive(Default)]
struct Device {
    now: AtomicI64,
    syncs: AtomicUsize,
    attempts: Mutex<Vec<String>>,
}
impl ClockPort for Device {
    fn unix_ms(&self) -> i64 {
        self.now.load(SeqCst)
    }
    fn monotonic(&self) -> Duration {
        Duration::from_millis(self.unix_ms() as u64)
    }
}
impl CatalogSource for Device {
    fn fetch(&self) -> Result<Snapshot> {
        let n = self.syncs.fetch_add(1, SeqCst);
        let payload = json!({"vendor":{"api":"https://example.org/v1","models":{
            "model":{"name":"Model","reasoning":true,"limit":{"context":1000+n,"output":200+n},"cost":{"input":1.25}},
            "vector":{"name":"Embedding","limit":{"context":0,"output":0}}
        }}});
        Ok(Snapshot {
            expires_at_ms: 100,
            bytes: payload.to_string().into_bytes(),
        })
    }
}
impl Host for Device {
    fn invoke(
        &self,
        call: HostCall,
        m: Option<&Mutation>,
        _: Option<BatchCursor>,
    ) -> Result<Reply> {
        let name = format!("{call:?}");
        let method = CoreRpc::methods().find(|v| v.name == name).unwrap();
        assert_eq!(m.is_some(), method.mutation);
        Ok(json!({"method":name}).into())
    }
    fn global_permissions(&self) -> Result<Permissions> {
        Ok(Permissions {
            external_storage: true,
            privileged_execution: false,
        })
    }
    fn credential_exists(&self, id: &CredentialRef) -> Result<bool> {
        Ok(id.as_str().starts_with("ref_"))
    }
    fn workers(&self, _: &ScopeId) -> Result<Vec<Card>> {
        Ok(vec![])
    }
    fn send(
        &self,
        message: &Message,
        attempt: &Attempt,
        _: &Mutation,
    ) -> std::result::Result<Value, AttemptError> {
        assert!(!message.compaction(None).auto_sweetspot_compaction);
        let alias = attempt.credential.as_str();
        self.attempts.lock().unwrap().push(alias.to_owned());
        if message.text == "reject" {
            return Err(AttemptError::Failed(ProviderDeterministic4xx));
        }
        match alias {
            "ref_one" => Err(AttemptError::RateLimited { retry_at_ms: 50 }),
            "ref_two" => Err(AttemptError::BalanceExhausted { retry_at_ms: 80 }),
            _ => Ok(json!({"sent":true})),
        }
    }
    fn probe_mirror(&self, id: &ScopeId) -> Result<Duration> {
        Ok(Duration::from_millis(if id.as_str() == "fast" {
            5
        } else {
            30
        }))
    }
    fn set_mirror(&self, _: Option<&ScopeId>, _: &Mutation) -> Result<()> {
        Ok(())
    }
    fn package_evidence(&self, id: &ArtifactId) -> Result<PackageEvidence> {
        Ok(PackageEvidence {
            expected_sha256: sha256_bytes(b"apk"),
            actual_sha256: sha256_bytes(if id.as_str() == "hash" {
                b"bad"
            } else {
                b"apk"
            }),
            pinned_signer: sha256_bytes(b"key"),
            verified_signer: sha256_bytes(if id.as_str() == "signer" {
                b"bad"
            } else {
                b"key"
            }),
        })
    }
}
struct Root(PathBuf);
impl Drop for Root {
    fn drop(&mut self) {
        std::fs::remove_dir_all(&self.0).unwrap()
    }
}
struct Fixture {
    rpc: CoreRpc,
    host: Arc<Device>,
    root: Root,
}
fn fixture() -> Fixture {
    static NEXT: AtomicUsize = AtomicUsize::new(0);
    let root = Root(std::env::temp_dir().join(format!(
        "rpc-{}-{}",
        std::process::id(),
        NEXT.fetch_add(1, SeqCst)
    )));
    std::fs::create_dir(&root.0).unwrap();
    let host = Arc::new(Device::default());
    let rpc = CoreRpc::new(
        ConfigStore::initialize(&root.0).unwrap(),
        host.clone(),
        host.clone(),
        host.clone(),
    );
    Fixture { rpc, host, root }
}
fn request(method: &str, plane: AuthzPlane, params: Value, key: &str) -> String {
    json!({"protocol":PROTOCOL_ID,"requestId":"r1","method":method,"plane":plane,"idempotencyKey":format!("\"{key}\""),"cursor":null,"params":params}).to_string()
}
impl Fixture {
    fn raw(&self, method: &str, p: Value, key: &str) -> Value {
        let plane = CoreRpc::methods().find(|m| m.name == method).unwrap().plane;
        serde_json::from_str(&self.rpc.call_json(plane, &request(method, plane, p, key))).unwrap()
    }
    fn ok(&self, method: &str, p: Value) -> Value {
        static KEY: AtomicUsize = AtomicUsize::new(0);
        let v = self.raw(method, p, &format!("k{}", KEY.fetch_add(1, SeqCst)));
        assert_eq!(v["ok"], true, "{method} {v}");
        v["result"].clone()
    }
    fn channel(&self, id: &str, keys: &[&str], fallback: Option<&str>) {
        self.ok("channel.upsert",json!({"channel":{"id":id,"provider":"vendor","protocols":["OpenAi"],"keys":keys.iter().map(|k|json!({"name":k,"credentialRef":format!("ref_{k}")})).collect::<Vec<_>>(),"fallback":fallback}}));
    }
    fn seed(&self) {
        self.ok("catalog.sync", json!({"revision":0}));
        self.channel("backup", &["three"], None);
        self.channel("primary", &["one", "two"], Some("backup"));
        self.ok("bot.upsert",json!({"bot":{"id":"b","name":"Agent","slots":{"planner":{"model":"manual","locked":true}}}}));
    }
}
#[test]
fn planes_and_envelope() {
    let f = fixture();
    let mut seen = BTreeSet::new();
    for method in CoreRpc::methods() {
        assert!(seen.insert(method.name));
        for other in [AuthzPlane::Pair, AuthzPlane::Admin, AuthzPlane::Data]
            .into_iter()
            .filter(|p| *p != method.plane)
        {
            for claimed in [other, method.plane] {
                let v: Value = serde_json::from_str(
                    &f.rpc
                        .call_json(other, &request(method.name, claimed, json!({}), "key")),
                )
                .unwrap();
                assert_eq!(v["problem"]["status"], 403);
                assert_eq!(v["problem"]["retryable"], false);
            }
        }
        if method.mutation {
            let mut req: Value =
                serde_json::from_str(&request(method.name, method.plane, json!({}), "key"))
                    .unwrap();
            req["idempotencyKey"] = Value::Null;
            assert!(
                f.rpc
                    .call_json(method.plane, &req.to_string())
                    .contains("INVALID_ARGUMENT")
            );
        }
    }
    let bad = f.rpc.call_json(AuthzPlane::Data, "token=secret");
    assert!(!bad.contains("secret"));
    assert!(bad.contains("INVALID_ARGUMENT"));
    assert!(!seen.contains("accounts.probe"));
    let capabilities = f.ok("system.capabilities", json!({}));
    assert_eq!(
        capabilities["methods"].as_array().unwrap().len(),
        seen.len()
    );
}
#[test]
fn catalog_merge_expiry_and_replay() {
    let f = fixture();
    let sync = || f.raw("catalog.sync", json!({"revision":0}), "sync");
    assert_eq!(sync()["ok"], true);
    assert_eq!(sync()["result"]["revision"], 1);
    assert_eq!(f.host.syncs.load(SeqCst), 1);
    assert_eq!(
        f.raw("catalog.sync", json!({"revision":1}), "sync")["problem"]["status"],
        409
    );
    let edit =
        json!({"id":"vendor/model","revision":1,"fields":{"context":4096,"reasoning":false}});
    f.ok("catalog.override", edit.clone());
    assert_eq!(
        f.raw("catalog.override", edit, "stale")["problem"]["status"],
        409
    );
    f.ok("catalog.sync", json!({"revision":2}));
    let list = f.ok("catalog.list", json!({}));
    let model = &list["models"][0];
    assert!(list["models"][1]["fields"]["maxOutput"].is_null());
    assert_eq!(list["source"], "https://models.dev/api.json");
    assert_eq!(model["endpointSupport"], "unverified");
    assert_eq!(model["fields"]["context"], 4096);
    assert_eq!(model["fields"]["maxOutput"], 201);
    assert_eq!(model["fields"]["reasoning"], false);
    f.host.now.store(100, SeqCst);
    assert_eq!(
        f.raw(
            "catalog.override",
            json!({"id":"vendor/model","revision":3,"fields":null}),
            "expired"
        )["problem"]["status"],
        409
    );
}
#[test]
fn templates_preview_and_lock() {
    let f = fixture();
    f.seed();
    let p = json!({"id":"b","template":"flagship","revision":1});
    let preview = f.ok("bot.templates.autofill", p.clone());
    assert_eq!(preview["bot"]["slots"]["planner"]["model"], "manual");
    assert_eq!(preview["bot"]["slots"]["reviewer"]["model"], "vendor/model");
    assert!(
        f.ok("bot.list", json!({}))[0]["slots"]
            .get("reviewer")
            .is_none()
    );
    assert_eq!(preview, f.ok("bot.templates.apply", p));
    assert_eq!(
        f.ok("bot.templates.list", json!({}))
            .as_array()
            .unwrap()
            .len(),
        3
    );
}
#[test]
fn rotation_cooldown_and_no_plaintext() {
    let f = fixture();
    f.seed();
    let mut p = json!({"botId":"b","chatId":"c","channelId":"primary","message":"send"});
    f.ok("chat.send", p.clone());
    f.ok("chat.send", p.clone());
    assert_eq!(
        *f.host.attempts.lock().unwrap(),
        ["ref_one", "ref_two", "ref_three", "ref_three"]
    );
    f.host.now.store(60, SeqCst);
    p["message"] = json!("reject");
    let rejected = f.raw("chat.send", p, "reject");
    assert_eq!(rejected["problem"]["status"], 422);
    assert_eq!(rejected["problem"]["retryable"], false);
    assert_eq!(f.host.attempts.lock().unwrap().len(), 5);
    let list = f.ok("channel.list", json!({}));
    assert!(!list.to_string().contains("ref_one"));
    assert_eq!(list[0]["endpoint"], "https://example.org/v1");
    let secret = "sk-sensitive-material";
    let bad=f.raw("channel.upsert",json!({"channel":{"id":"bad","provider":"vendor","keys":[{"name":"x","credentialRef":secret}],"protocols":["Gemini"]}}),"secret");
    assert_eq!(bad["problem"]["status"], 401);
    assert!(!bad.to_string().contains(secret));
    drop(f.rpc);
    let bytes = std::fs::read(f.root.0.join("rpc.redb")).unwrap();
    assert!(!bytes.windows(secret.len()).any(|b| b == secret.as_bytes()));
}
#[test]
fn passive_accounts_and_updater() {
    let f = fixture();
    for name in ["a", "b"] {
        f.ok(
            "accounts.upsert",
            json!({"alias":name,"cli":"codex","homeRef":name,"autoSwitchAccount":true}),
        );
    }
    let a = "a".parse().unwrap();
    let next = f
        .rpc
        .record_account_outcome(&a, AccountOutcome::RateLimited { retry_at_ms: 42 })
        .unwrap();
    assert_eq!(next.unwrap().as_str(), "b");
    assert_eq!(
        f.ok("accounts.quota", json!({"alias":"a"}))["outcome"]["status"],
        "rate_limited"
    );
    assert_eq!(f.ok("accounts.list", json!({}))["active"]["codex"], "b");
    f.host.now.store(42, SeqCst);
    f.ok("accounts.switch", json!({"alias":"a"}));
    assert_eq!(f.ok("cli.list", json!({})).as_array().unwrap().len(), 5);
    f.ok("cli.install_plan", json!({"id":"agy"}));
    assert_eq!(
        f.ok("updater.set_mirror", json!({"candidates":["slow","fast"]}))["mirror"],
        "fast"
    );
    f.ok("updater.verify_package", json!({"packageId":"good"}));
    for id in ["hash", "signer"] {
        assert_eq!(
            f.raw("updater.verify_package", json!({"packageId":id}), id)["problem"]["status"],
            403
        );
    }
}
#[test]
fn projects_and_reopen() {
    let f = fixture();
    let id = json!({"id":"p"});
    f.ok(
        "project.upsert",
        json!({"id":"p","name":"Phone","workspace":"code","ruleRoutes":[]}),
    );
    assert_eq!(
        f.ok("project.list", json!({}))[0]["effective"]["external_storage"],
        true
    );
    f.ok(
        "project.set_permission_override",
        json!({"id":"p","permissions":{"external_storage":false,"privileged_execution":false}}),
    );
    assert_eq!(
        f.ok("project.list", json!({}))[0]["effective"]["external_storage"],
        false
    );
    f.ok("project.delete", id);
    f.seed();
    f.ok("channel.delete", json!({"id":"primary"}));
    f.ok("bot.delete", json!({"id":"b"}));
    drop(f.rpc);
    let store = ConfigStore::open_existing(&f.root.0).unwrap();
    assert_eq!(
        store
            .load::<Settings>(DOMAIN)
            .unwrap()
            .1
            .routes
            .channels
            .len(),
        1
    );
}
#[test]
fn full_host_table_dispatch() {
    let f = fixture();
    f.ok("worker.list", json!({"projectId":"p"}));
    for method in HOST_METHODS {
        let p = match method.name {
            "system.state" | "system.backup" | "provider.list" | "automation.list"
            | "skill.list" | "mcp.list" | "browser.tabs" | "updater.status" | "updater.check" => {
                json!({})
            }
            "system.restore" => json!({"backupId":"b"}),
            "events.pull" => json!({"limit":1}),
            "provider.upsert" | "mcp.upsert" => {
                json!({"id":"m","endpoint":"https://example.org","credentialRef":"ref_key"})
            }
            "chat.list" | "item.list" | "decision.list" | "artifact.list" => {
                json!({"projectId":"p"})
            }
            "chat.create" => json!({"projectId":"p","botId":"b","id":"c"}),
            "item.get" => json!({"projectId":"p","id":"i"}),
            "item.create" => json!({"projectId":"p","chatId":"c","id":"i","todos":[]}),
            "item.upsert" => {
                json!({"projectId":"p","chatId":"c","id":"i","version":0,"todos":[{"text":{"zh":"你好","en":"Hello"},"status":"pending"}]})
            }
            "item.transition" => json!({"projectId":"p","id":"i","command":"Start","version":0}),
            "decision.answer" => {
                json!({"id":"d","answers":[{"question_id":"q","answer":{"Options":[1]}}]})
            }
            "worker.spawn" => {
                json!({"spawn":{"worker":"w","bot":"b","run":"r","project":"p","item":"i","model":"m","execution":"e","owned_paths":["src"]}})
            }
            "worker.send" => json!({"from":"w","to":"x","kind":"Handoff","body":"ready"}),
            "automation.upsert" => {
                json!({"spec":{"name":"wake","id":"a","trigger":{"type":"once","run_at_ms":100},"action":{"kind":"notify_model","bot_id":"b","chat_id":"c","prompt_template":"hi","wakeup_mode":"immediate"}}})
            }
            "automation.toggle" | "skill.toggle" => json!({"id":"x","enabled":true}),
            "artifact.export" => json!({"id":"a","path":"export/a.txt"}),
            "skill.import" => {
                json!({"document":"---\nname: demo\ndescription: example\n---\nText"})
            }
            "mcp.call_test" => json!({"id":"m","tool":"ping","arguments":{}}),
            "browser.open" => json!({"url":"https://example.org"}),
            "browser.snapshot" | "browser.screenshot" | "browser.extract_article" => {
                json!({"tab":"t"})
            }
            "browser.click" => json!({"tab":"t","selector":"#a"}),
            "browser.type" => json!({"tab":"t","selector":"#a","text":"hi"}),
            "browser.scroll" => json!({"tab":"t","delta":1}),
            "browser.wait_for" => json!({"tab":"t","selector":"#a","timeoutMs":20}),
            "browser.sync_site_cookies" => json!({"tab":"t","enabled":true}),
            "run.status"
            | "run.cancel"
            | "run.retry"
            | "provider.probe"
            | "worker.cancel"
            | "decision.cancel"
            | "artifact.get"
            | "artifact.read_meta"
            | "artifact.delete"
            | "mcp.probe"
            | "mcp.tools"
            | "automation.trigger_once"
            | "automation.runs"
            | "cli.status" => json!({"id":"x"}),
            name => panic!("missing fixture: {name}"),
        };
        let result = f.ok(method.name, p);
        if method.name == "browser.sync_site_cookies" {
            assert_eq!(result, json!({"memoryOnly":true}))
        } else {
            assert_eq!(result["method"], method.name)
        }
    }
}
