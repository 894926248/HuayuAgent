use base64::{Engine, engine::general_purpose::STANDARD};
use flate2::read::GzDecoder;
use sha2::{Digest, Sha256};
use std::{
    collections::{BTreeMap, HashSet},
    fs::{self, File},
    io::{self, Read, Seek, Write},
    path::{Component, Path, PathBuf},
};

const CHUNK: usize = 256 << 10;
// tmpfs shares RAM with the OS, previous tree, upload and new tree.
#[cfg(target_os = "android")]
fn tree_budget() -> io::Result<u64> {
    // SAFETY: sysconf takes only a property selector, no pointers.
    let (pages, size) = unsafe {
        (
            libc::sysconf(libc::_SC_PHYS_PAGES),
            libc::sysconf(libc::_SC_PAGESIZE),
        )
    };
    if pages <= 0 || size <= 0 {
        return Err(io::Error::other("guest memory unavailable"));
    }
    Ok(pages as u64 * size as u64 / 4)
}
#[cfg(not(target_os = "android"))]
fn tree_budget() -> io::Result<u64> {
    Ok((512 << 20) / 4)
}
const MARKER: &str = ".extracted-sha256";

#[derive(serde::Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub(super) struct Chunk {
    pub id: String,
    sha256: String,
    offset: u64,
    total_size: u64,
    data_base64: String,
    finish: bool,
}
struct Transfer {
    file: tempfile::NamedTempFile,
    hash: Sha256,
    sha: String,
    total: u64,
    offset: u64,
    id: String,
}
pub(super) struct Store {
    pub root: PathBuf,
    upload: Option<Transfer>,
}
pub(super) enum PutError {
    Protocol(&'static str),
    Storage(&'static str, io::ErrorKind),
}

fn probe(base: &Path) -> io::Result<()> {
    let mut builder = fs::DirBuilder::new();
    #[cfg(unix)]
    std::os::unix::fs::DirBuilderExt::mode(&mut builder, 0o700);
    builder.recursive(true).create(base)?;
    let mut file = tempfile::NamedTempFile::new_in(base)?;
    file.write_all(b"1")?;
    file.close()
}

#[cfg(target_os = "android")]
fn payload_directories() -> impl Iterator<Item = PathBuf> {
    use std::{
        ffi::{CStr, OsStr},
        os::unix::ffi::OsStrExt,
    };
    [
        c"AVmPayload_getEncryptedStoragePath",
        c"AVmPayload_getVmTempDirectory",
    ]
    .into_iter()
    .filter_map(|name| {
        let symbol = crate::vsock::payload_symbol(name);
        if symbol.is_null() {
            return None;
        }
        // SAFETY: both optional payload getters have the const char *(void)
        // ABI. Copy the borrowed path immediately; null means unavailable.
        unsafe {
            let get: unsafe extern "C" fn() -> *const libc::c_char = std::mem::transmute(symbol);
            let ptr = get();
            if ptr.is_null() {
                return None;
            }
            let bytes = CStr::from_ptr(ptr).to_bytes();
            (!bytes.is_empty()).then(|| PathBuf::from(OsStr::from_bytes(bytes)))
        }
    })
}

impl Store {
    #[cfg(target_os = "android")]
    pub fn discover() -> Result<Self, String> {
        let tmp = std::env::var_os("TMPDIR")
            .filter(|dir| !dir.is_empty())
            .map(PathBuf::from);
        let candidates = payload_directories().chain(tmp).chain(
            [
                "/data/local/tmp",
                "/mnt/encryptedstore",
                "/mnt/scratch",
                "/dev/shm",
                "/tmp",
            ]
            .map(PathBuf::from),
        );
        // Resolve cwd only if all earlier candidates failed.
        Self::select(
            candidates
                .map(Ok)
                .chain(std::iter::once_with(std::env::current_dir)),
        )
    }

    pub fn select(
        candidates: impl IntoIterator<Item = io::Result<PathBuf>>,
    ) -> Result<Self, String> {
        let mut failures = Vec::new();
        for path in candidates {
            let base = match path {
                Ok(dir) => dir.join("hyruntime"),
                Err(e) => {
                    failures.push(format!("current_dir: {:?}", e.kind()));
                    continue;
                }
            };
            match probe(&base) {
                Ok(()) => return Ok(Self::new(base)),
                Err(e) => failures.push(format!("{}: {:?}", base.display(), e.kind())),
            }
        }
        Err(format!("no writable directory: {}", failures.join("; ")))
    }
    pub fn new(base: PathBuf) -> Self {
        Self {
            root: base.join("rootfs"),
            upload: None,
        }
    }
    pub fn status(&self) -> io::Result<Option<String>> {
        let mut sha = String::new();
        match File::open(self.root.join(MARKER))
            .and_then(|file| file.take(65).read_to_string(&mut sha))
        {
            Ok(_) if valid_hash(&sha) => Ok(Some(sha)),
            Ok(_) => Err(io::ErrorKind::InvalidData.into()),
            Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(None),
            Err(e) => Err(e),
        }
    }
    pub fn put(&mut self, chunk: Chunk) -> Result<(), PutError> {
        let invalid = || PutError::Protocol("ROOTFS_INVALID_CHUNK");
        let io_error = |step: &'static str| move |e: io::Error| PutError::Storage(step, e.kind());
        let data = STANDARD.decode(chunk.data_base64).map_err(|_| invalid())?;
        let end = chunk
            .offset
            .checked_add(data.len() as u64)
            .ok_or_else(invalid)?;
        if data.is_empty()
            || data.len() > CHUNK
            || !valid_hash(&chunk.sha256)
            || chunk.total_size > tree_budget().map_err(io_error("tree_budget"))?
            || end > chunk.total_size
            || chunk.finish != (end == chunk.total_size)
        {
            return Err(invalid());
        }
        let base = self.root.parent().unwrap();
        if chunk.offset == 0 {
            self.upload = Some(Transfer {
                // Match the successful probe: anonymous O_TMPFILE may be denied on this mount.
                file: tempfile::NamedTempFile::new_in(base).map_err(io_error("create_upload"))?,
                hash: Sha256::new(),
                sha: chunk.sha256.clone(),
                total: chunk.total_size,
                offset: 0,
                id: chunk.id.clone(),
            });
        }
        let upload = self.upload.as_mut().ok_or_else(invalid)?;
        if (upload.offset, upload.total, &upload.sha, &upload.id)
            != (chunk.offset, chunk.total_size, &chunk.sha256, &chunk.id)
        {
            return Err(invalid());
        }
        upload
            .file
            .write_all(&data)
            .map_err(io_error("write_upload"))?;
        upload.hash.update(data);
        upload.offset = end;
        if !chunk.finish {
            return Ok(());
        }
        let mut done = self.upload.take().unwrap();
        if done
            .file
            .as_file()
            .metadata()
            .map_err(io_error("stat_upload"))?
            .len()
            != done.total
            || format!("{:x}", done.hash.finalize()) != done.sha
        {
            return Err(PutError::Protocol("ROOTFS_CHECKSUM_MISMATCH"));
        }
        done.file.rewind().map_err(io_error("rewind_upload"))?;
        let stage = tempfile::tempdir_in(base).map_err(io_error("create_stage"))?;
        unpack(done.file.as_file(), stage.path())?;
        File::create_new(stage.path().join(MARKER))
            .and_then(|mut f| f.write_all(done.sha.as_bytes()))
            .map_err(io_error("marker"))?;
        publish(stage.path(), &self.root).map_err(io_error("publish"))
    }
}
fn valid_hash(s: &str) -> bool {
    s.len() == 64
        && s.bytes()
            .all(|b| b.is_ascii_hexdigit() && !b.is_ascii_uppercase())
}
fn publish(stage: &Path, root: &Path) -> io::Result<()> {
    #[cfg(target_os = "android")]
    if root.try_exists()? {
        use std::{ffi::CString, os::unix::ffi::OsStrExt};
        let a = CString::new(stage.as_os_str().as_bytes())?;
        let b = CString::new(root.as_os_str().as_bytes())?;
        // SAFETY: NUL-terminated paths live through renameat2. TempDir then owns the old tree.
        if unsafe {
            libc::syscall(
                libc::SYS_renameat2,
                libc::AT_FDCWD,
                a.as_ptr(),
                libc::AT_FDCWD,
                b.as_ptr(),
                libc::RENAME_EXCHANGE,
            )
        } != 0
        {
            return Err(io::Error::last_os_error());
        }
        return Ok(());
    }
    fs::rename(stage, root)
}

// Normalize before creating any links. Every resulting target first walks up
// real directories to the tree root, then descends without parent components.
pub(super) fn relative_target(parent: &Path, target: &Path) -> io::Result<PathBuf> {
    let mut normalized: PathBuf = parent
        .components()
        .filter(|c| matches!(c, Component::Normal(_)))
        .collect();
    let depth = normalized.components().count();
    for part in target.components() {
        match part {
            Component::RootDir => normalized.clear(),
            Component::Normal(s) => normalized.push(s),
            Component::CurDir => (),
            Component::ParentDir if normalized.pop() => (),
            _ => return Err(io::ErrorKind::InvalidData.into()),
        }
    }
    let mut result = PathBuf::new();
    for _ in 0..depth {
        result.push("..");
    }
    result.push(normalized);
    Ok(result)
}

#[test]
fn links_remain_inside_root() {
    assert_eq!(
        relative_target(Path::new("./bin"), Path::new("/bin/busybox")).unwrap(),
        Path::new("../bin/busybox")
    );
    for target in ["../../escape", "/../escape"] {
        assert!(relative_target(Path::new("./bin"), Path::new(target)).is_err());
    }
}

fn seed_resolver(
    stage: &Path,
    read_config: impl FnOnce() -> io::Result<Vec<u8>>,
) -> io::Result<()> {
    let resolver = stage.join("etc/resolv.conf");
    if resolver.try_exists()? {
        return Ok(());
    }
    fs::create_dir_all(stage.join("etc"))?;
    // The guest OS resolver is optional and may be inaccessible to the payload.
    // Only source reads are optional; never suppress failures writing the staged tree.
    let config = read_config().unwrap_or_else(|_| b"nameserver 127.0.0.1\n".to_vec());
    File::create_new(resolver)?.write_all(&config)
}

#[test]
fn resolver_falls_back_on_denied_read_and_preserves_existing_config() {
    let stage = tempfile::tempdir().unwrap();
    let resolver = stage.path().join("etc/resolv.conf");
    seed_resolver(stage.path(), || Err(io::ErrorKind::PermissionDenied.into())).unwrap();
    assert_eq!(fs::read(&resolver).unwrap(), b"nameserver 127.0.0.1\n");
    fs::write(&resolver, b"custom").unwrap();
    seed_resolver(stage.path(), || {
        panic!("existing resolver must not be replaced")
    })
    .unwrap();
    assert_eq!(fs::read(resolver).unwrap(), b"custom");
}

// On mounts without either link type, share BusyBox through its applet
// interface. The shebang interpreter itself must remain a native executable.
fn copy_or_wrap(source: &Path, dest: &Path, _meta: &fs::Metadata) -> io::Result<()> {
    #[cfg(unix)]
    use std::os::unix::fs::PermissionsExt;
    let mut output = File::create_new(dest)?;
    if source.file_name().is_some_and(|name| name == "busybox")
        && let Some(applet) = dest.file_name().and_then(|name| name.to_str())
        && applet != "sh"
        && applet
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"._+-".contains(&b))
    {
        writeln!(output, "#!/bin/sh\nexec /bin/busybox {applet} \"$@\"")?;
        #[cfg(unix)]
        output.set_permissions(fs::Permissions::from_mode(0o755))?;
    } else {
        drop(output);
        fs::copy(source, dest)?;
        #[cfg(unix)]
        fs::set_permissions(
            dest,
            fs::Permissions::from_mode(_meta.permissions().mode() & 0o777),
        )?;
    }
    Ok(())
}

#[test]
fn wraps_only_safe_busybox_applets_and_copies_interpreter_and_libraries() {
    let temp = tempfile::tempdir().unwrap();
    let dir = temp.path();
    let busybox = dir.join("busybox");
    let library = dir.join("libtest.so.1");
    fs::write(&busybox, b"native shell").unwrap();
    fs::write(&library, b"library").unwrap();
    let alias = dir.join("ls");
    copy_or_wrap(&busybox, &alias, &fs::metadata(&busybox).unwrap()).unwrap();
    assert_eq!(
        fs::read(&alias).unwrap(),
        b"#!/bin/sh\nexec /bin/busybox ls \"$@\"\n"
    );
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        assert_eq!(
            fs::metadata(alias).unwrap().permissions().mode() & 0o777,
            0o755
        );
    }
    for (source, name) in [
        (&busybox, "sh"),
        (&busybox, "["),
        (&busybox, "bad;name"),
        (&library, "libtest.so"),
    ] {
        let dest = dir.join(name);
        copy_or_wrap(source, &dest, &fs::metadata(source).unwrap()).unwrap();
        assert_eq!(fs::read(dest).unwrap(), fs::read(source).unwrap());
    }
}

// All archive links (including those already created) are in this map. Resolve
// their components ourselves, never letting the OS follow an unchecked link.
fn materialize_link(
    stage: &Path,
    dest: &Path,
    links: &BTreeMap<PathBuf, PathBuf>,
) -> io::Result<()> {
    let invalid = io::ErrorKind::InvalidData;
    let mut pending = dest.strip_prefix(stage).map_err(|_| invalid)?.to_owned();
    let mut seen = HashSet::new();
    'resolve: loop {
        let mut path = stage.to_owned();
        let mut parts = pending.components();
        while let Some(part) = parts.next() {
            match part {
                Component::Normal(name) => path.push(name),
                Component::CurDir => continue,
                _ => return Err(invalid.into()),
            }
            if let Some(target) = links.get(&path) {
                if seen.len() == 16 || !seen.insert(path.clone()) {
                    return Err(invalid.into());
                }
                let mut next = path
                    .parent()
                    .unwrap()
                    .strip_prefix(stage)
                    .map_err(|_| invalid)?
                    .to_owned();
                for component in target.components() {
                    match component {
                        Component::Normal(name) => next.push(name),
                        Component::CurDir => (),
                        Component::ParentDir if next.pop() => (),
                        _ => return Err(invalid.into()),
                    }
                }
                next.push(parts.as_path());
                pending = next;
                continue 'resolve;
            }
            let meta = match fs::symlink_metadata(&path) {
                Ok(meta) => meta,
                Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(()),
                Err(e) => return Err(e),
            };
            if meta.is_symlink() {
                return Err(invalid.into());
            }
            if meta.is_file() && parts.as_path().as_os_str().is_empty() {
                return match fs::hard_link(&path, dest) {
                    Err(e)
                        if matches!(
                            e.kind(),
                            io::ErrorKind::PermissionDenied | io::ErrorKind::CrossesDevices
                        ) =>
                    {
                        copy_or_wrap(&path, dest, &meta)
                    }
                    result => result,
                };
            }
        }
        return Ok(()); // directory targets have no regular-file equivalent
    }
}

#[test]
fn materializes_deferred_file_chain_and_rejects_escapes_and_cycles() {
    let temp = tempfile::tempdir().unwrap();
    let stage = temp.path();
    let bin = stage.join("bin");
    fs::create_dir(&bin).unwrap();
    let source = bin.join("busybox");
    fs::write(&source, b"payload").unwrap();
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        fs::set_permissions(&source, fs::Permissions::from_mode(0o751)).unwrap();
    }
    let shell = bin.join("sh");
    let alias = bin.join("alias");
    let mut links = BTreeMap::from([
        (shell.clone(), PathBuf::from("../bin/alias")),
        (alias.clone(), PathBuf::from("../bin/busybox")),
    ]);
    materialize_link(stage, &shell, &links).unwrap();
    assert_eq!(fs::read(&shell).unwrap(), b"payload");
    assert_eq!(
        fs::metadata(&shell).unwrap().permissions(),
        fs::metadata(source).unwrap().permissions()
    );
    for target in ["../../outside", "../bin/sh"] {
        links.insert(alias.clone(), target.into());
        assert_eq!(
            materialize_link(stage, &alias, &links).unwrap_err().kind(),
            io::ErrorKind::InvalidData
        );
    }
}

fn unpack(file: &File, stage: &Path) -> Result<(), PutError> {
    let invalid = || PutError::Protocol("ROOTFS_EXTRACTION_FAILED");
    let archive = |e: io::Error| match e.kind() {
        io::ErrorKind::PermissionDenied | io::ErrorKind::ReadOnlyFilesystem => {
            PutError::Storage("unpack_file", e.kind())
        }
        _ => invalid(),
    };
    let storage = |step: &'static str| move |e: io::Error| PutError::Storage(step, e.kind());
    let mut tar = tar::Archive::new(
        GzDecoder::new(file).take(tree_budget().map_err(storage("tree_budget"))?),
    );
    let mut links = BTreeMap::new();
    let mut files = 0;
    // Same entry ceiling as the host HyRuntimeArchiveExtractor. Raw entries
    // disallow extension records allocating unbounded names or sparse files.
    for (index, item) in tar.entries().map_err(archive)?.raw(true).enumerate() {
        let mut entry = item.map_err(archive)?;
        let path = entry.path().map_err(archive)?.into_owned();
        if index >= 65536
            || path
                .components()
                .any(|c| !matches!(c, Component::Normal(_) | Component::CurDir))
        {
            return Err(invalid());
        }
        let dest = stage.join(&path);
        let kind = entry.header().entry_type();
        if kind.is_dir() {
            fs::create_dir_all(dest).map_err(storage("unpack_dir"))?;
            continue;
        }
        let parent = path.parent().ok_or_else(invalid)?;
        fs::create_dir_all(stage.join(parent)).map_err(storage("unpack_dir"))?;
        if kind.is_file() {
            let mut output = File::create_new(dest).map_err(storage("unpack_file"))?;
            if io::copy(&mut entry, &mut output).map_err(|e| match e.kind() {
                io::ErrorKind::InvalidData | io::ErrorKind::UnexpectedEof => invalid(),
                _ => storage("unpack_file")(e),
            })? != entry.size()
            {
                return Err(invalid());
            }
            #[cfg(unix)]
            {
                use std::os::unix::fs::PermissionsExt;
                output
                    .set_permissions(fs::Permissions::from_mode(
                        entry.header().mode().map_err(archive)? & 0o777,
                    ))
                    .map_err(storage("unpack_chmod"))?;
            }
            files += 1;
        } else if kind.is_symlink() {
            let target = entry.link_name().map_err(archive)?.ok_or_else(invalid)?;
            if links
                .insert(dest, relative_target(parent, &target).map_err(archive)?)
                .is_some()
            {
                return Err(invalid());
            }
        } else {
            return Err(invalid());
        }
    }
    let mut stream = tar.into_inner();
    io::copy(&mut stream, &mut io::sink()).map_err(archive)?;
    if stream.limit() == 0 || files == 0 {
        return Err(invalid());
    }
    #[cfg(target_os = "android")]
    if !links.contains_key(&stage.join("etc/resolv.conf")) {
        seed_resolver(stage, || fs::read("/etc/resolv.conf")).map_err(storage("unpack_resolv"))?;
    }
    for (dest, target) in &links {
        #[cfg(unix)]
        let result = std::os::unix::fs::symlink(target, dest);
        #[cfg(windows)]
        let result = std::os::windows::fs::symlink_file(target, dest);
        match result {
            Ok(()) => (),
            Err(e)
                if matches!(
                    e.kind(),
                    io::ErrorKind::PermissionDenied | io::ErrorKind::Unsupported
                ) =>
            {
                materialize_link(stage, dest, &links)
                    .map_err(storage("unpack_symlink_fallback"))?;
            }
            Err(e) => return Err(storage("unpack_symlink")(e)),
        }
    }
    Ok(())
}
