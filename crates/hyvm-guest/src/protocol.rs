#[cfg(target_os = "android")]
#[path = "command.rs"]
mod command;
#[path = "rootfs.rs"]
mod rootfs;
use serde::{Deserialize, Serialize};
use std::{
    collections::HashMap,
    io::{self, Read, Write},
    num::NonZeroU64,
    process::{Command, Stdio},
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
    },
    thread,
    time::{Duration, Instant},
};

const FRAME: usize = 1 << 20;
const OUTPUT: usize = 256 << 10;

#[derive(Deserialize)]
#[serde(tag = "op", rename_all = "lowercase", deny_unknown_fields)]
enum Request {
    #[serde(rename = "rootfs_status")]
    RootfsStatus {
        id: String,
    },
    #[serde(rename = "rootfs_put_chunk")]
    RootfsPutChunk(rootfs::Chunk),
    Ping {
        id: String,
    },
    Cancel {
        id: String,
    },
    Exec {
        id: String,
        cmd: String,
        args: Vec<String>,
        cwd: Option<String>,
        env: HashMap<String, String>,
        #[serde(rename = "timeoutMs")]
        timeout_ms: NonZeroU64,
    },
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Response {
    id: String,
    ok: bool,
    exit_code: i32,
    stdout: String,
    stderr: String,
    timed_out: bool,
    cancelled: bool,
    truncated: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    error_code: Option<&'static str>,
    #[serde(skip_serializing_if = "Option::is_none")]
    ready: Option<bool>,
    #[serde(skip_serializing_if = "Option::is_none")]
    sha256: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    rootfs_dir: Option<std::path::PathBuf>,
}

impl Response {
    fn ack(id: String) -> Self {
        Self {
            id,
            ok: true,
            exit_code: 0,
            stdout: String::new(),
            stderr: String::new(),
            timed_out: false,
            cancelled: false,
            truncated: false,
            error_code: None,
            ready: None,
            sha256: None,
            rootfs_dir: None,
        }
    }
    fn storage_failure(&mut self, detail: String) {
        self.fail("ROOTFS_STORAGE_FAILED");
        self.stderr = detail;
    }
    fn fail(&mut self, code: &'static str) {
        self.ok = false;
        self.exit_code = 126;
        self.error_code = Some(code);
    }
}

fn read_request(mut reader: impl Read) -> io::Result<Request> {
    let mut size = [0; 4];
    reader.read_exact(&mut size)?;
    let len = u32::from_be_bytes(size) as usize;
    if !(1..=FRAME).contains(&len) {
        return Err(io::ErrorKind::InvalidData.into());
    }
    let mut body = vec![0; len];
    reader.read_exact(&mut body)?;
    Ok(serde_json::from_slice(&body)?)
}

fn write_response(mut writer: impl Write, mut response: Response) -> io::Result<()> {
    // JSON escapes can exceed the wire budget even for byte-capped pipes.
    let mut body = serde_json::to_vec(&response)?;
    while body.len() > FRAME {
        let text = if response.stdout.len() > response.stderr.len() {
            &mut response.stdout
        } else {
            &mut response.stderr
        };
        if text.is_empty() {
            return Err(io::ErrorKind::InvalidData.into());
        }
        text.truncate(text.floor_char_boundary(text.len() / 2));
        response.truncated = true;
        body = serde_json::to_vec(&response)?;
    }
    writer.write_all(&(body.len() as u32).to_be_bytes())?;
    writer.write_all(&body)
}

pub struct Server(
    Mutex<HashMap<String, Arc<AtomicBool>>>,
    std::sync::RwLock<Result<rootfs::Store, String>>,
);
impl Default for Server {
    fn default() -> Self {
        #[cfg(target_os = "android")]
        let store = rootfs::Store::discover();
        #[cfg(not(target_os = "android"))]
        let store = rootfs::Store::select([Ok(std::env::temp_dir())]);
        Self(Mutex::default(), std::sync::RwLock::new(store))
    }
}
impl Server {
    pub fn handle(
        &self,
        reader: impl Read,
        writer: impl Write,
        disconnected: impl Fn() -> bool,
    ) -> io::Result<()> {
        let response = match read_request(reader)? {
            Request::RootfsStatus { id } => {
                let store = self.1.read().expect("rootfs lock");
                let mut reply = Response::ack(id);
                let store = match store.as_ref() {
                    Ok(store) => store,
                    Err(detail) => {
                        reply.storage_failure(detail.clone());
                        return write_response(writer, reply);
                    }
                };
                match store.status() {
                    Ok(sha) => {
                        reply.ready = Some(sha.is_some());
                        reply.sha256 = sha;
                        reply.rootfs_dir = Some(store.root.clone());
                    }
                    Err(e) if e.kind() == io::ErrorKind::InvalidData => {
                        reply.fail("ROOTFS_STATUS_FAILED")
                    }
                    Err(e) => {
                        reply.storage_failure(format!("{}: {:?}", store.root.display(), e.kind()))
                    }
                }
                reply
            }
            Request::RootfsPutChunk(chunk) => {
                let mut reply = Response::ack(chunk.id.clone());
                match self.1.write().expect("rootfs lock").as_mut() {
                    Err(detail) => reply.storage_failure(detail.clone()),
                    Ok(store) => match store.put(chunk) {
                        Ok(()) => (),
                        Err(rootfs::PutError::Protocol(code)) => reply.fail(code),
                        Err(rootfs::PutError::Storage(step, kind)) => {
                            reply.storage_failure(format!(
                                "{}: {step}: {kind:?}",
                                store.root.parent().unwrap().display()
                            ))
                        }
                    },
                }
                reply
            }
            Request::Ping { id } => Response::ack(id),
            Request::Cancel { id } => {
                if let Some(flag) = self
                    .0
                    .lock()
                    .map_err(|_| io::Error::other("registry"))?
                    .get(&id)
                {
                    flag.store(true, Ordering::Release);
                }
                Response::ack(id)
            }
            Request::Exec {
                id,
                cmd,
                args,
                cwd,
                env,
                timeout_ms,
            } => {
                let mut response = Response::ack(id);
                let flag = Arc::new(AtomicBool::new(false));
                {
                    let mut active = self.0.lock().map_err(|_| io::Error::other("registry"))?;
                    if active.contains_key(&response.id) {
                        drop(active);
                        response.fail("DUPLICATE_ID");
                        return write_response(writer, response);
                    }
                    active.insert(response.id.clone(), flag.clone());
                }
                let store = self.1.read().expect("rootfs lock");
                let launch = |diagnostic: &mut Option<String>| {
                    #[cfg(target_os = "android")]
                    {
                        let store = store.as_ref().map_err(|_| io::ErrorKind::NotConnected)?;
                        if store.status()?.is_none() {
                            return Err(io::ErrorKind::NotFound.into());
                        }
                        let mut primary =
                            command::prepare(&store.root, &cmd, cwd.as_deref(), true)?;
                        match spawn(primary.args(&args).envs(&env)) {
                            Err(e) if e.kind() == io::ErrorKind::PermissionDenied => {
                                command::prepare(&store.root, &cmd, cwd.as_deref(), false)
                                    .and_then(|mut loader| spawn(loader.args(&args).envs(&env)))
                                    .inspect_err(|loader| {
                                        *diagnostic = Some(launch_detail(
                                            &store.root,
                                            primary.get_program(),
                                            &e,
                                            loader,
                                        ));
                                    })
                            }
                            result => result,
                        }
                    }
                    #[cfg(not(target_os = "android"))]
                    {
                        let _ = diagnostic;
                        let mut command = Command::new(&cmd);
                        command.args(&args).envs(&env);
                        if let Some(dir) = &cwd {
                            command.current_dir(dir);
                        }
                        spawn(&mut command)
                    }
                };
                let mut diagnostic = None;
                let result = launch(&mut diagnostic).and_then(|child| {
                    execute(
                        child,
                        Duration::from_millis(timeout_ms.get()),
                        || flag.load(Ordering::Acquire) || disconnected(),
                        &mut response,
                    )
                });
                drop(store);
                self.0
                    .lock()
                    .map_err(|_| io::Error::other("registry"))?
                    .remove(&response.id);
                if let Err(e) = result {
                    if let Some(detail) = diagnostic {
                        response.fail("EXEC_FAILED");
                        response.stderr = detail;
                    } else if e.kind() == io::ErrorKind::NotFound {
                        response.fail("COMMAND_NOT_FOUND");
                        response.exit_code = 127;
                        let name = cmd.rsplit('/').next().unwrap();
                        response.stderr = if !name.is_empty()
                            && name
                                .bytes()
                                .all(|b| b.is_ascii_alphanumeric() || b"-_.+".contains(&b))
                        {
                            format!("{name}: not found in HyVm rootfs")
                        } else {
                            "Command not found in HyVm rootfs".into()
                        };
                    } else {
                        response.fail("EXEC_FAILED");
                        response.stderr = e.kind().to_string();
                    }
                }
                response
            }
        };
        write_response(writer, response)
    }
}

fn mount_options(root: &std::path::Path, mounts: &str) -> Option<String> {
    mounts
        .lines()
        .filter_map(|line| {
            let mut fields = line.split_ascii_whitespace();
            let mount = fields
                .nth(1)?
                .replace("\\040", " ")
                .replace("\\011", "\t")
                .replace("\\012", "\n")
                .replace("\\134", "\\");
            let options = fields.nth(1)?;
            root.starts_with(&mount).then_some((mount.len(), options))
        })
        .max_by_key(|(len, _)| *len)
        .map(|(_, options)| {
            // Never echo mount sources, labels or key/value options into RPC errors.
            options
                .split(',')
                .filter(|opt| opt.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_'))
                .collect::<Vec<_>>()
                .join(",")
        })
}

#[test]
fn mount_diagnostic_matches_components_and_omits_values() {
    let mounts = "dev / ext4 ro 0 0\ndev /mnt ext4 rw 0 0\ndev /mnt/vm\\040disk ext4 rw,nosuid,noexec,context=private 0 0\ndev /mnt/vm\\040disk/root ext4 ro 0 0";
    assert_eq!(
        mount_options(std::path::Path::new("/mnt/vm disk/rootfs"), mounts).as_deref(),
        Some("rw,nosuid,noexec")
    );
}

#[cfg(target_os = "android")]
fn launch_detail(
    root: &std::path::Path,
    target: &std::ffi::OsStr,
    primary: &io::Error,
    loader: &io::Error,
) -> String {
    use std::os::unix::fs::PermissionsExt;
    let describe = |error: &io::Error| match error.raw_os_error() {
        Some(errno) => format!("{:?}({errno})", error.kind()),
        None => format!("{:?}(none)", error.kind()),
    };
    let mount = if loader.kind() == io::ErrorKind::PermissionDenied {
        std::fs::read_to_string("/proc/self/mounts")
            .ok()
            .and_then(|s| mount_options(root, &s))
            .unwrap_or_else(|| "unavailable".into())
    } else {
        "not_checked".into()
    };
    let mode = match root.join("lib/ld-musl-aarch64.so.1").metadata() {
        Ok(meta) => format!("{:04o}", meta.permissions().mode() & 0o7777),
        Err(e) => describe(&e),
    };
    let target = target
        .to_str()
        .filter(|s| {
            s.len() <= 256
                && s.bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b"/._+-".contains(&b))
        })
        .unwrap_or("redacted");
    format!(
        "exec_chroot={}; exec_loader={}; mount={mount}; target={target}; loader_mode={mode}",
        describe(primary),
        describe(loader)
    )
}

fn drain(mut pipe: impl Read) -> io::Result<(String, bool)> {
    let mut bytes = Vec::new();
    pipe.by_ref().take(OUTPUT as u64).read_to_end(&mut bytes)?;
    let overflow = io::copy(&mut pipe, &mut io::sink())? > 0;
    let mut text = String::from_utf8_lossy(&bytes).into_owned();
    let truncated = overflow || text.len() > OUTPUT;
    text.truncate(text.floor_char_boundary(OUTPUT));
    Ok((text, truncated))
}

fn spawn(command: &mut Command) -> io::Result<std::process::Child> {
    #[cfg(target_os = "android")]
    std::os::unix::process::CommandExt::process_group(command, 0);
    command
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
}

fn execute(
    mut child: std::process::Child,
    timeout: Duration,
    cancelled: impl Fn() -> bool,
    response: &mut Response,
) -> io::Result<()> {
    let start = Instant::now();
    let out = child.stdout.take().ok_or(io::ErrorKind::BrokenPipe)?;
    let err = child.stderr.take().ok_or(io::ErrorKind::BrokenPipe)?;
    let stdout = thread::spawn(move || drain(out));
    let stderr = thread::spawn(move || drain(err));
    // Keep the group alive until both pipes close, including inherited writers.
    let status = loop {
        if stdout.is_finished()
            && stderr.is_finished()
            && let Some(status) = child.try_wait()?
        {
            break status;
        }
        response.cancelled = cancelled();
        response.timed_out = !response.cancelled && start.elapsed() >= timeout;
        if response.cancelled || response.timed_out {
            #[cfg(target_os = "android")]
            // SAFETY: the unreaped child is leader of its own process group.
            if unsafe { libc::kill(-(child.id() as i32), libc::SIGKILL) } < 0 {
                child.kill()?;
            }
            #[cfg(not(target_os = "android"))]
            child.kill()?;
            break child.wait()?;
        }
        thread::sleep(
            timeout
                .saturating_sub(start.elapsed())
                .min(Duration::from_millis(1000 / 60)),
        );
    };
    let (out, a) = stdout.join().map_err(|_| io::Error::other("stdout"))??;
    let (err, b) = stderr.join().map_err(|_| io::Error::other("stderr"))??;
    response.stdout = out;
    response.stderr = err;
    response.truncated = a || b;
    response.exit_code = if response.timed_out {
        124
    } else if response.cancelled {
        130
    } else {
        status.code().ok_or(io::ErrorKind::Interrupted)?
    };
    response.ok = status.success() && !response.timed_out && !response.cancelled;
    Ok(())
}

#[cfg(test)]
#[path = "tests.rs"]
mod tests;
