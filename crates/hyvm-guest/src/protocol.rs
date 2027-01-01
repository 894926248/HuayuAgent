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
        }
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

#[derive(Default)]
pub struct Server(Mutex<HashMap<String, Arc<AtomicBool>>>);
impl Server {
    pub fn handle(
        &self,
        reader: impl Read,
        writer: impl Write,
        disconnected: impl Fn() -> bool,
    ) -> io::Result<()> {
        let response = match read_request(reader)? {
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
                let mut command = Command::new(cmd);
                command.args(args).envs(env);
                if let Some(dir) = cwd {
                    command.current_dir(dir);
                }
                let result = execute(
                    command,
                    Duration::from_millis(timeout_ms.get()),
                    || flag.load(Ordering::Acquire) || disconnected(),
                    &mut response,
                );
                self.0
                    .lock()
                    .map_err(|_| io::Error::other("registry"))?
                    .remove(&response.id);
                if result.is_err() {
                    response.fail("EXEC_FAILED");
                }
                response
            }
        };
        write_response(writer, response)
    }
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

fn execute(
    mut command: Command,
    timeout: Duration,
    cancelled: impl Fn() -> bool,
    response: &mut Response,
) -> io::Result<()> {
    #[cfg(target_os = "android")]
    std::os::unix::process::CommandExt::process_group(&mut command, 0);
    let start = Instant::now();
    let mut child = command
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()?;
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
