use std::{
    ffi::CString,
    io,
    os::unix::{ffi::OsStrExt, process::CommandExt},
    path::{Component, Path, PathBuf},
    process::Command,
};

const PATH: &str = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin";
fn inside(path: &str) -> io::Result<&Path> {
    let path = Path::new(path.trim_start_matches('/'));
    if path.components().any(|c| c == Component::ParentDir) {
        return Err(io::ErrorKind::InvalidInput.into());
    }
    Ok(path)
}
fn locate(root: &Path, cmd: &str, cwd: &Path) -> io::Result<PathBuf> {
    let name = inside(cmd)?;
    let candidates = if cmd.starts_with('/') {
        vec![name.to_owned()]
    } else if cmd.contains('/') {
        vec![cwd.join(name)]
    } else {
        PATH.split(':')
            .map(|dir| Path::new(&dir[1..]).join(name))
            .collect()
    };
    for relative in candidates {
        match root.join(&relative).metadata() {
            Ok(meta) if meta.is_file() => return Ok(relative),
            Ok(_) => (),
            Err(e) if e.kind() == io::ErrorKind::NotFound => (),
            Err(e) => return Err(e),
        }
    }
    Err(io::ErrorKind::NotFound.into())
}

pub(super) fn prepare(
    root: &Path,
    cmd: &str,
    cwd: Option<&str>,
    chroot: bool,
) -> io::Result<Command> {
    let cwd = inside(cwd.unwrap_or("/"))?;
    let target = locate(root, cmd, cwd)?;
    if chroot {
        let mut command = Command::new(Path::new("/").join(target));
        command.env("PATH", PATH);
        let root = CString::new(root.as_os_str().as_bytes())?;
        let dir = CString::new(Path::new("/").join(cwd).as_os_str().as_bytes())?;
        // SAFETY: only async-signal-safe syscalls and preallocated C strings
        // in the forked child; never alter the multithreaded server's root.
        unsafe {
            command.pre_exec(move || {
                if libc::chroot(root.as_ptr()) != 0 || libc::chdir(dir.as_ptr()) != 0 {
                    return Err(io::Error::last_os_error());
                }
                Ok(())
            });
        }
        Ok(command)
    } else {
        let mut command = Command::new(root.join("lib/ld-musl-aarch64.so.1"));
        let paths = PATH.split(':').map(|p| root.join(&p[1..]));
        command
            .current_dir(root.join(cwd))
            .env(
                "PATH",
                std::env::join_paths(paths).map_err(|_| io::ErrorKind::InvalidInput)?,
            )
            .arg("--library-path")
            .arg(format!("{}/lib:{}/usr/lib", root.display(), root.display()))
            .arg(root.join(target));
        Ok(command)
    }
}
