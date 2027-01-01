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
    let reply: serde_json::Value = serde_json::from_slice(&output[4..]).unwrap();
    assert_eq!(reply["ok"], true);
    assert_eq!(reply["stdout"].as_str().unwrap().trim(), "ok");
}
fn rpc(server: &Server, value: serde_json::Value) -> serde_json::Value {
    let mut out = vec![];
    server
        .handle(Cursor::new(frame(&value.to_string())), &mut out, || false)
        .unwrap();
    serde_json::from_slice(&out[4..]).unwrap()
}
#[test]
fn missing_command_is_127() {
    let reply = rpc(
        &Server::default(),
        serde_json::json!({"op":"exec","id":"e","cmd":"hyvm-no-such-binary","args":[],"env":{},"timeoutMs":1000}),
    );
    assert_eq!(reply["errorCode"], "COMMAND_NOT_FOUND");
    assert_eq!(reply["exitCode"], 127);
}
fn fixture(name: &[u8]) -> Vec<u8> {
    let mut tar = tar::Builder::new(flate2::write::GzEncoder::new(
        Vec::new(),
        flate2::Compression::fast(),
    ));
    let mut header = tar::Header::new_ustar();
    header.as_mut_bytes()[..name.len()].copy_from_slice(name);
    header.set_size(2);
    header.set_mode(0o755);
    header.set_cksum();
    tar.append(&header, &b"ok"[..]).unwrap();
    tar.into_inner().unwrap().finish().unwrap()
}
fn upload(server: &Server, data: &[u8], sha: &str) -> serde_json::Value {
    use base64::{Engine, engine::general_purpose::STANDARD};
    let mid = data.len() / 2;
    let send = |offset, bytes, finish| {
        rpc(
            server,
            serde_json::json!({"op":"rootfs_put_chunk","id":"u","sha256":sha,"totalSize":data.len(),"offset":offset,"dataBase64":STANDARD.encode(bytes),"finish":finish}),
        )
    };
    assert_eq!(send(0, &data[..mid], false)["ok"], true);
    send(mid, &data[mid..], true)
}
#[test]
fn selects_first_writable_directory_and_removes_probe() {
    let dir = tempfile::tempdir().unwrap();
    let blocked = dir.path().join("blocked");
    std::fs::write(&blocked, b"not a directory").unwrap();
    let chosen = dir.path().join("chosen");
    let unused = dir.path().join("unused");
    let store =
        rootfs::Store::select([Ok(blocked), Ok(chosen.clone()), Ok(unused.clone())]).unwrap();
    assert_eq!(store.root, chosen.join("hyruntime/rootfs"));
    assert_eq!(
        std::fs::read_dir(chosen.join("hyruntime")).unwrap().count(),
        0
    );
    assert!(!unused.exists());
}

#[test]
fn unavailable_storage_reports_probe_errors_without_raw_messages() {
    let store = rootfs::Store::select([Err(io::Error::new(
        io::ErrorKind::PermissionDenied,
        "secret",
    ))]);
    let server = Server(Mutex::default(), std::sync::RwLock::new(store));
    let reply = rpc(&server, serde_json::json!({"op":"rootfs_status","id":"s"}));
    assert_eq!(reply["errorCode"], "ROOTFS_STORAGE_FAILED");
    assert_eq!(
        reply["stderr"],
        "no writable directory: current_dir: PermissionDenied"
    );
    assert_eq!(
        rpc(&server, serde_json::json!({"op":"ping","id":"p"}))["ok"],
        true
    );
}

#[test]
fn selected_directory_loss_reports_path_and_kind() {
    let dir = tempfile::tempdir().unwrap();
    let store = rootfs::Store::select([Ok(dir.path().to_owned())]).unwrap();
    let base = dir.path().join("hyruntime");
    std::fs::remove_dir(&base).unwrap();
    let server = Server(Mutex::default(), std::sync::RwLock::new(Ok(store)));
    let reply = rpc(
        &server,
        serde_json::json!({"op":"rootfs_put_chunk","id":"u","sha256":"0".repeat(64),"totalSize":1,"offset":0,"dataBase64":"YQ==","finish":true}),
    );
    assert_eq!(reply["errorCode"], "ROOTFS_STORAGE_FAILED");
    assert_eq!(
        reply["stderr"],
        format!("{}: create_upload: NotFound", base.display())
    );
}

#[test]
fn named_upload_is_removed_on_drop() {
    let dir = tempfile::tempdir().unwrap();
    let server = Server(
        Mutex::default(),
        std::sync::RwLock::new(Ok(rootfs::Store::new(dir.path().to_owned()))),
    );
    let reply = rpc(
        &server,
        serde_json::json!({"op":"rootfs_put_chunk","id":"u","sha256":"0".repeat(64),"totalSize":2,"offset":0,"dataBase64":"YQ==","finish":false}),
    );
    assert_eq!(reply["ok"], true);
    let path = std::fs::read_dir(dir.path())
        .unwrap()
        .next()
        .unwrap()
        .unwrap()
        .path();
    assert_eq!(std::fs::read(&path).unwrap(), b"a");
    drop(server);
    assert!(!path.exists());
}

#[test]
fn upload_status_and_checksum() {
    use sha2::{Digest, Sha256};
    let dir = tempfile::tempdir().unwrap();
    let server = Server(
        Mutex::default(),
        std::sync::RwLock::new(Ok(rootfs::Store::new(dir.path().to_owned()))),
    );
    let status = || rpc(&server, serde_json::json!({"op":"rootfs_status","id":"s"}));
    assert_eq!(status()["ready"], false);
    let data = fixture(b"bin/app");
    let sha = format!("{:x}", Sha256::digest(&data));
    assert_eq!(upload(&server, &data, &sha)["ok"], true);
    assert_eq!(status()["ready"], true);
    assert_eq!(
        upload(&server, &data, &"0".repeat(64))["errorCode"],
        "ROOTFS_CHECKSUM_MISMATCH"
    );
    assert_eq!(status()["sha256"], sha);
    assert_eq!(std::fs::read_dir(dir.path()).unwrap().count(), 1);
    assert_eq!(
        std::fs::read(dir.path().join("rootfs/bin/app")).unwrap(),
        b"ok"
    );
}
#[test]
fn rejects_traversal() {
    use sha2::{Digest, Sha256};
    let dir = tempfile::tempdir().unwrap();
    let server = Server(
        Mutex::default(),
        std::sync::RwLock::new(Ok(rootfs::Store::new(dir.path().to_owned()))),
    );
    for name in [b"../escape".as_slice(), b"/outside"] {
        let data = fixture(name);
        assert_eq!(
            upload(&server, &data, &format!("{:x}", Sha256::digest(&data)))["errorCode"],
            "ROOTFS_EXTRACTION_FAILED"
        );
    }
    assert!(!dir.path().join("escape").exists());
}
#[test]
fn bundled_archive_uses_normalizable_links() {
    let assets = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../android/app/src/main/assets/hyruntime");
    let manifest: serde_json::Value =
        serde_json::from_reader(std::fs::File::open(assets.join("manifest.json")).unwrap())
            .unwrap();
    let archive = std::fs::File::open(assets.join(format!(
        "{}.bin",
        manifest["relativePath"].as_str().unwrap()
    )))
    .unwrap();
    let mut tar = tar::Archive::new(flate2::read::GzDecoder::new(archive));
    let mut shell = false;
    for item in tar.entries().unwrap().raw(true) {
        let entry = item.unwrap();
        let kind = entry.header().entry_type();
        assert!(kind.is_file() || kind.is_dir() || kind.is_symlink());
        if kind.is_symlink() {
            let path = entry.path().unwrap();
            let target = entry.link_name().unwrap().unwrap();
            let relative = rootfs::relative_target(path.parent().unwrap(), &target).unwrap();
            if path == std::path::Path::new("bin/sh") {
                assert_eq!(relative, std::path::Path::new("../bin/busybox"));
                shell = true;
            }
        }
    }
    assert!(shell);
}

#[test]
fn rejects_oversized_frame() {
    assert!(read_request(Cursor::new((1_048_577u32).to_be_bytes())).is_err());
}
