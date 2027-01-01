use super::*;
use std::io::Cursor;

fn frame(value: &str) -> Vec<u8> {
    let mut out = (value.len() as u32).to_be_bytes().to_vec();
    out.extend_from_slice(value.as_bytes());
    out
}
#[test]
fn ping_round_trip() {
    let server = Server::default();
    let mut output = Vec::new();
    server
        .handle(
            Cursor::new(frame(r#"{"op":"ping","id":"p"}"#)),
            &mut output,
            || false,
        )
        .unwrap();
    assert_eq!(
        u32::from_be_bytes(output[..4].try_into().unwrap()) as usize,
        output.len() - 4
    );
    let reply: serde_json::Value = serde_json::from_slice(&output[4..]).unwrap();
    assert_eq!(reply["id"], "p");
    assert_eq!(reply["ok"], true);
    assert_eq!(reply["exitCode"], 0);
}
#[test]
fn command_is_argv_not_shell() {
    let server = Server::default();
    let mut output = Vec::new();
    let command = if cfg!(windows) {
        r#"cmd"#
    } else {
        r#"/bin/printf"#
    };
    let args = if cfg!(windows) {
        r#"["/c","echo","ok"]"#
    } else {
        r#"["%s","ok"]"#
    };
    let json = format!(
        r#"{{"op":"exec","id":"e","cmd":"{command}","args":{args},"env":{{}},"timeoutMs":1000}}"#
    );
    server
        .handle(Cursor::new(frame(&json)), &mut output, || false)
        .unwrap();
    assert!(String::from_utf8_lossy(&output).contains("ok"));
}
#[test]
fn rejects_oversized_frame() {
    assert!(read_request(Cursor::new((1_048_577u32).to_be_bytes())).is_err());
}
