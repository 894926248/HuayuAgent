#![allow(clippy::unwrap_used)]
use super::*;
use huayu_agent_types::CredentialRef;
use serde_json::json;
use std::{
    io::{BufRead, BufReader, Read, Write},
    net::{TcpListener, TcpStream},
    thread,
};
struct Vault;
impl SecretStorePort for Vault {
    fn with_secret(
        &self,
        _: &CredentialRef,
        inject: &mut dyn FnMut(&[u8]) -> Result<(), ErrorCode>,
    ) -> Result<(), ErrorCode> {
        inject(b"fixture")
    }
}
fn request() -> ProviderRequest {
    ProviderRequest {
        run_id: "run".parse().unwrap(),
        turn_id: "turn".parse().unwrap(),
        model: "model".into(),
        credential: "ref".parse().unwrap(),
        stream: true,
        messages: vec![
            json!({"role":"user","content":"history"}),
            json!({"role":"assistant","content":"answer"}),
        ],
    }
}
fn route(protocol: Protocol) -> Route {
    Route {
        protocol,
        endpoint: "https://example.invalid/{model}".into(),
        idle: Duration::from_secs(1),
        total: Duration::from_secs(2),
        max_response_bytes: 65536.try_into().unwrap(),
        max_tokens: 128.try_into().unwrap(),
        prompt: Prompt {
            h0: "H0".into(),
            tools: Default::default(),
        },
    }
}
fn listen(r: &mut Route) -> TcpListener {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    r.endpoint = format!("http://{}/completion", listener.local_addr().unwrap());
    listener
}
fn accept(listener: &TcpListener) -> TcpStream {
    let (mut stream, _) = listener.accept().unwrap();
    stream
        .set_read_timeout(Some(Duration::from_secs(3)))
        .unwrap();
    let mut reader = BufReader::new(&mut stream);
    let mut length = None;
    for line in reader.by_ref().lines() {
        let line = line.unwrap();
        if line.is_empty() {
            break;
        }
        if let Some(n) = line.to_lowercase().strip_prefix("content-length: ") {
            length = Some(n.parse::<usize>().unwrap());
        }
    }
    reader.read_exact(&mut vec![0; length.unwrap()]).unwrap();
    stream
}
const HEAD: &str = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n\r\n";
#[test]
fn prefix_stability_all_routes() {
    for protocol in [
        Protocol::OpenAi,
        Protocol::OpenRouter,
        Protocol::Anthropic,
        Protocol::Gemini,
    ] {
        let mut r = route(protocol);
        let mut q = request();
        let entries = [
            (
                "beta".into(),
                json!({"type":"object","properties":{"z":{},"a":{}}}),
            ),
            ("alpha".into(), json!({"type":"object"})),
        ];
        r.prompt.tools = entries.clone().into_iter().collect();
        let first = r.encode(&q).unwrap();
        q.turn_id = "other".parse().unwrap();
        r.prompt.tools = entries.into_iter().rev().collect();
        assert_eq!(first, r.encode(&q).unwrap());
        q.messages.push(json!({"role":"user","content":"new tail"}));
        let extended = r.encode(&q).unwrap();
        assert!(extended.starts_with(first.strip_suffix(b"]}").unwrap()));
        q.messages.pop();
        r.prompt.h0.push('!');
        assert_ne!(first, r.encode(&q).unwrap());
    }
}
#[test]
fn gemini_model_in_path() {
    let p = Provider::new(route(Protocol::Gemini), Arc::new(Vault)).unwrap();
    assert_eq!(
        p.url("flash").unwrap().as_str(),
        "https://example.invalid/flash?alt=sse"
    );
}
#[test]
fn deterministic_rejections_never_replay() {
    for status in [400, 401, 403, 404, 409, 422, 429, 503] {
        let mut r = route(Protocol::OpenAi);
        let listener = listen(&mut r);
        let server = thread::spawn(move || {
            let mut s = accept(&listener);
            write!(
                s,
                "HTTP/1.1 {status} Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            )
            .unwrap();
            listener
        });
        let result = Provider::new(r, Arc::new(Vault))
            .unwrap()
            .generate(request(), &mut |_| panic!());
        let expected = match status {
            429 => ErrorCode::RateLimited,
            503 => ProviderUnavailable,
            _ => ErrorCode::ProviderDeterministic4xx,
        };
        assert_eq!(result, Err(expected));
        let listener = server.join().unwrap();
        listener.set_nonblocking(true).unwrap();
        assert_eq!(
            listener.accept().unwrap_err().kind(),
            std::io::ErrorKind::WouldBlock
        );
    }
}
#[test]
fn independent_idle_and_total_deadlines() {
    for heartbeat in [false, true] {
        let mut r = route(Protocol::OpenAi);
        let listener = listen(&mut r);
        r.idle = Duration::from_millis(150);
        r.total = Duration::from_millis(if heartbeat { 450 } else { 1500 });
        let server = thread::spawn(move || {
            let mut s = accept(&listener);
            s.write_all(HEAD.as_bytes()).unwrap();
            if heartbeat {
                for _ in 0..50 {
                    if s.write_all(b": ping\n\n").is_err() {
                        break;
                    }
                    thread::sleep(Duration::from_millis(20));
                }
            } else {
                let mut b = [0];
                assert_eq!(s.read(&mut b).unwrap(), 0);
            }
        });
        let start = Instant::now();
        assert_eq!(
            Provider::new(r, Arc::new(Vault))
                .unwrap()
                .generate(request(), &mut |_| panic!()),
            Err(ProviderUnavailable)
        );
        let elapsed = start.elapsed();
        assert!(
            elapsed >= Duration::from_millis(if heartbeat { 400 } else { 125 })
                && elapsed < Duration::from_millis(950),
            "{elapsed:?}"
        );
        server.join().unwrap();
    }
}
#[test]
fn cancel_interrupts_blocked_read() {
    let mut r = route(Protocol::OpenAi);
    let listener = listen(&mut r);
    let p = Arc::new(Provider::new(r, Arc::new(Vault)).unwrap());
    let worker = p.clone();
    let handle = thread::spawn(move || worker.generate(request(), &mut |_| panic!()));
    let mut s = accept(&listener);
    s.write_all(HEAD.as_bytes()).unwrap();
    p.cancel(&request().turn_id).unwrap();
    assert_eq!(
        handle.join().unwrap(),
        Err(ErrorCode::InvalidStateTransition)
    );
}
#[test]
fn text_and_reported_cache_usage() {
    let mut r = route(Protocol::OpenRouter);
    let listener = listen(&mut r);
    let server = thread::spawn(move || {
        let mut s = accept(&listener);
        s.write_all(HEAD.as_bytes()).unwrap();
        s.write_all("data: {\"choices\":[{\"delta\":{\"content\":\"花雨\"}}]}\r\n\r\ndata: {\"choices\":[],\"usage\":{\"prompt_tokens_details\":{\"cached_tokens\":9}}}\n\ndata: [DONE]\n\n".as_bytes()).unwrap();
    });
    let p = Provider::new(r, Arc::new(Vault)).unwrap();
    let mut out = String::new();
    p.generate(request(), &mut |d| {
        if let ProviderDelta::Text(t) = d {
            out += &t;
        }
        Ok(())
    })
    .unwrap();
    server.join().unwrap();
    assert_eq!(out, "花雨");
    assert_eq!(
        p.cache_stats(),
        CacheStats {
            completed: 1,
            reported: 1,
            hits: 1,
            cached_tokens: 9
        }
    );
}
#[test]
fn fragmented_calls_and_provider_dialects() {
    let samples = [
        (
            Protocol::OpenAi,
            r#"data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"a","function":{"name":"read","arguments":"{"}}]}}]}

data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"}"}}]}}]}

data: [DONE]

"#,
        ),
        (
            Protocol::Anthropic,
            r#"event: content_block_start
data: {"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"a","name":"read","input":{}}}

data: {"type":"message_stop"}

"#,
        ),
        (
            Protocol::Gemini,
            r#"data: {"candidates":[{"content":{"parts":[{"functionCall":{"name":"read","args":{}}}]},"finishReason":"STOP"}]}

"#,
        ),
    ];
    for (protocol, sample) in samples {
        let mut decoder = sse::Decoder::default();
        let mut calls = 0;
        let mut done = false;
        for b in sample.as_bytes() {
            done = decoder
                .feed(protocol, &[*b], &mut |d| {
                    let ProviderDelta::ToolCall {
                        name, arguments, ..
                    } = d
                    else {
                        panic!()
                    };
                    assert_eq!(name, "read");
                    assert_eq!(arguments, json!({}));
                    calls += 1;
                    Ok(())
                })
                .unwrap();
        }
        assert!(done);
        assert_eq!(calls, 1);
    }
}
