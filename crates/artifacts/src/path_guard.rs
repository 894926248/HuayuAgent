use crate::error::{ArtifactError, PathRejectReason};
use huayu_agent_types::{ArtifactId, NormalizedRelPath};
use std::collections::BTreeMap;

/// Maximum UTF-8 byte length of a normalized relative artifact path.
pub const MAX_REL_PATH_BYTES: usize = 512;
/// Maximum UTF-8 byte length of a single path segment.
pub const MAX_SEGMENT_BYTES: usize = 128;
/// Default maximum symlink dereference hops before flagging a loop.
pub const DEFAULT_MAX_SYMLINK_HOPS: usize = 8;
/// Bounded number of recursive percent-decoding passes to catch multi-encoded escapes.
const MAX_DECODE_PASSES: usize = 4;

/// Node classification reported by an external filesystem or in-memory test inspector.
#[derive(Clone, Debug, Eq, PartialEq)]
pub enum PathNodeKind {
    Missing,
    RegularFile,
    Directory,
    Symlink { target: String },
}

/// Policy controlling whether intra-root symlinks are permitted during path verification.
#[derive(Clone, Copy, Debug, Default, Eq, PartialEq)]
pub enum SymlinkPolicy {
    /// Strict default: reject any symlink along the resolved path or its ancestors.
    #[default]
    RejectAll,
    /// Allow symlinks only if every hop stays strictly inside the artifact root.
    AllowIntraRoot { max_hops: usize },
}

/// Runtime-independent boundary for inspecting path entries without OS syscalls in L1.
pub trait LinkInspector: Send + Sync {
    /// Inspects `path` relative to the artifact root without following `path` itself.
    fn inspect(&self, path: &NormalizedRelPath) -> PathNodeKind;
}

/// Deterministic in-memory `LinkInspector` for unit tests and dry-run verification.
#[derive(Clone, Debug, Default)]
pub struct InMemoryLinkInspector {
    entries: BTreeMap<NormalizedRelPath, PathNodeKind>,
}

impl InMemoryLinkInspector {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn insert(&mut self, path: NormalizedRelPath, kind: PathNodeKind) {
        self.entries.insert(path, kind);
    }

    pub fn add_symlink(&mut self, path: NormalizedRelPath, target: impl Into<String>) {
        self.entries.insert(
            path,
            PathNodeKind::Symlink {
                target: target.into(),
            },
        );
    }

    pub fn add_file(&mut self, path: NormalizedRelPath) {
        self.entries.insert(path, PathNodeKind::RegularFile);
    }

    pub fn add_dir(&mut self, path: NormalizedRelPath) {
        self.entries.insert(path, PathNodeKind::Directory);
    }
}

impl LinkInspector for InMemoryLinkInspector {
    fn inspect(&self, path: &NormalizedRelPath) -> PathNodeKind {
        self.entries
            .get(path)
            .cloned()
            .unwrap_or(PathNodeKind::Missing)
    }
}

/// Validates and normalizes an untrusted relative artifact path.
///
/// Rejects empty paths, leading `/`, drive letters/`:`, backslashes, `..`/`.`/empty segments,
/// trailing spaces or dots, control chars, Unicode confusable separators/bidi overrides,
/// multi-pass percent-encoding escapes, overlong UTF-8 sequences, Windows reserved names,
/// and forbidden SQLite/WAL/SHM extensions.
pub fn validate_safe_rel_path(raw: &str) -> Result<NormalizedRelPath, ArtifactError> {
    if raw.is_empty() {
        return Err(reject(PathRejectReason::Empty));
    }
    if raw.len() > MAX_REL_PATH_BYTES {
        return Err(reject(PathRejectReason::OverlongPath));
    }

    // Check raw string first, then iteratively percent-decode to stop %2e%2e%2f / %252e%252e%252f.
    check_raw_surface(raw)?;
    check_percent_encoded_escapes(raw)?;

    // Delegate final structural invariant verification to L0 `NormalizedRelPath`.
    let normalized: NormalizedRelPath = raw.parse().map_err(|_| reject(PathRejectReason::Empty))?;
    if has_forbidden_sqlite_extension(normalized.as_str()) {
        return Err(reject(PathRejectReason::ForbiddenSqliteExtension));
    }
    Ok(normalized)
}

/// Validates a single-segment export filename (no path separators allowed).
pub fn sanitize_export_filename(raw: &str) -> Result<String, ArtifactError> {
    if raw.is_empty() {
        return Err(reject(PathRejectReason::Empty));
    }
    if raw.contains('/') {
        return Err(reject(PathRejectReason::ParentTraversal));
    }
    let normalized = validate_safe_rel_path(raw)?;
    if normalized.as_str().contains('/') {
        return Err(reject(PathRejectReason::ParentTraversal));
    }
    Ok(normalized.as_str().to_owned())
}

/// Builds the canonical storage path `<artifact_id>/<safe_name>`.
pub fn artifact_storage_path(
    id: &ArtifactId,
    safe_name: &str,
) -> Result<NormalizedRelPath, ArtifactError> {
    let filename = sanitize_export_filename(safe_name)?;
    validate_safe_rel_path(&format!("{}/{filename}", id.as_str()))
}

/// Returns true if a path targets a forbidden SQLite database or sidecar file.
pub fn has_forbidden_sqlite_extension(path: &str) -> bool {
    let lower = path.to_ascii_lowercase();
    let leaf = lower.rsplit('/').next().unwrap_or(&lower);
    const FORBIDDEN_SUFFIXES: &[&str] = &[
        ".sqlite",
        ".sqlite3",
        ".sqlite-wal",
        ".sqlite-shm",
        ".sqlite3-wal",
        ".sqlite3-shm",
        ".db",
        ".db-wal",
        ".db-shm",
        "-wal",
        "-shm",
    ];
    FORBIDDEN_SUFFIXES
        .iter()
        .any(|suffix| leaf.ends_with(suffix))
}

/// Verifies every prefix segment of `rel_path` (plus any symlink targets) stays inside the root.
///
/// With `SymlinkPolicy::RejectAll`, encountering any symlink anywhere on the path immediately
/// returns `ArtifactError::SymlinkEscape`. With `SymlinkPolicy::AllowIntraRoot`, symlinks are
/// resolved component-by-component with hop-limit loop protection, rejecting any target that
/// escapes the root, uses absolute/encoded syntax, or exceeds `max_hops`.
pub fn verify_no_symlink_escape(
    rel_path: &NormalizedRelPath,
    inspector: &dyn LinkInspector,
    policy: SymlinkPolicy,
) -> Result<NormalizedRelPath, ArtifactError> {
    let max_hops = match policy {
        SymlinkPolicy::RejectAll => 0,
        SymlinkPolicy::AllowIntraRoot { max_hops } => max_hops,
    };

    let mut pending: Vec<String> = rel_path.as_str().split('/').map(str::to_owned).collect();
    let mut resolved: Vec<String> = Vec::with_capacity(pending.len());
    let mut hops = 0usize;

    let mut cursor = 0usize;
    while cursor < pending.len() {
        let segment = pending[cursor].clone();
        cursor += 1;

        if segment.is_empty() || segment == "." {
            continue;
        }
        if segment == ".." {
            if resolved.is_empty() {
                return Err(ArtifactError::SymlinkEscape);
            }
            resolved.pop();
            continue;
        }

        let mut candidate_parts = resolved.clone();
        candidate_parts.push(segment.clone());
        let candidate_str = candidate_parts.join("/");
        let candidate = validate_safe_rel_path(&candidate_str)?;

        match inspector.inspect(&candidate) {
            PathNodeKind::Symlink { target } => {
                if matches!(policy, SymlinkPolicy::RejectAll) {
                    return Err(ArtifactError::SymlinkEscape);
                }
                hops += 1;
                if hops > max_hops {
                    return Err(ArtifactError::SymlinkLoop);
                }
                let target_segments = parse_symlink_target(&target)?;
                let remaining = pending[cursor..].to_vec();
                pending.truncate(cursor);
                pending.extend(target_segments);
                pending.extend(remaining);
                if pending.len() > 256 {
                    return Err(ArtifactError::SymlinkLoop);
                }
            }
            PathNodeKind::Missing | PathNodeKind::RegularFile | PathNodeKind::Directory => {
                resolved.push(segment);
            }
        }
    }

    if resolved.is_empty() {
        return Err(reject(PathRejectReason::Empty));
    }
    validate_safe_rel_path(&resolved.join("/"))
}

fn parse_symlink_target(target: &str) -> Result<Vec<String>, ArtifactError> {
    if target.is_empty() {
        return Err(ArtifactError::SymlinkEscape);
    }
    if target.starts_with('/')
        || target.contains(['\\', ':'])
        || target.chars().any(is_confusable_or_control)
    {
        return Err(ArtifactError::SymlinkEscape);
    }
    // Reject percent-encoded traversal inside symlink targets too.
    if target.contains('%') {
        check_percent_encoded_escapes(target).map_err(|_| ArtifactError::SymlinkEscape)?;
    }

    let mut segments = Vec::new();
    for part in target.split('/') {
        if part.is_empty() || part == "." {
            continue;
        }
        if part == ".." {
            segments.push("..".to_owned());
            continue;
        }
        validate_segment(part).map_err(|_| ArtifactError::SymlinkEscape)?;
        segments.push(part.to_owned());
    }
    if segments.is_empty() {
        return Err(ArtifactError::SymlinkEscape);
    }
    Ok(segments)
}

fn check_raw_surface(raw: &str) -> Result<(), ArtifactError> {
    if raw.starts_with('/') {
        return Err(reject(PathRejectReason::AbsolutePath));
    }
    if raw.contains('\\') {
        return Err(reject(PathRejectReason::Backslash));
    }
    if raw.contains(':') {
        return Err(reject(PathRejectReason::DriveOrColon));
    }
    if raw.chars().any(char::is_control) {
        return Err(reject(PathRejectReason::ControlChar));
    }
    if raw.chars().any(is_unicode_confusable) {
        return Err(reject(PathRejectReason::UnicodeConfusable));
    }
    for segment in raw.split('/') {
        validate_segment(segment)?;
    }
    Ok(())
}

fn validate_segment(segment: &str) -> Result<(), ArtifactError> {
    if segment.is_empty() {
        return Err(reject(PathRejectReason::EmptySegment));
    }
    if segment.len() > MAX_SEGMENT_BYTES {
        return Err(reject(PathRejectReason::OverlongSegment));
    }
    if segment == "." {
        return Err(reject(PathRejectReason::DotSegment));
    }
    if segment == ".." {
        return Err(reject(PathRejectReason::ParentTraversal));
    }
    if segment.ends_with([' ', '.']) {
        return Err(reject(PathRejectReason::TrailingSpaceOrDot));
    }
    if is_windows_reserved_name(segment) {
        return Err(reject(PathRejectReason::ReservedWindowsName));
    }
    Ok(())
}

fn check_percent_encoded_escapes(raw: &str) -> Result<(), ArtifactError> {
    if !raw.contains('%') {
        return Ok(());
    }
    let mut current = raw.to_owned();
    for _ in 0..MAX_DECODE_PASSES {
        if !current.contains('%') {
            break;
        }
        let decoded_bytes = percent_decode_strict(&current)?;
        check_overlong_utf8_patterns(&decoded_bytes)?;
        let decoded = std::str::from_utf8(&decoded_bytes)
            .map_err(|_| reject(PathRejectReason::PercentEncodedEscape))?;

        // Any percent-encoding that introduces path separators, dots, colons, control chars,
        // or confusables is strictly rejected as an encoding escape attempt.
        if decoded.starts_with('/')
            || decoded.contains(['\\', ':'])
            || decoded.matches('/').count() != current.matches('/').count()
            || decoded.chars().any(is_confusable_or_control)
            || decoded
                .split('/')
                .any(|seg| matches!(seg, "" | "." | "..") || seg.ends_with([' ', '.']))
        {
            return Err(reject(PathRejectReason::PercentEncodedEscape));
        }
        if has_forbidden_sqlite_extension(decoded) {
            return Err(reject(PathRejectReason::ForbiddenSqliteExtension));
        }
        if decoded == current {
            break;
        }
        current = decoded.to_owned();
    }
    // Reject residual percent signs after bounded passes to block deep multi-encoding bypasses.
    if current.contains('%') {
        return Err(reject(PathRejectReason::PercentEncodedEscape));
    }
    Ok(())
}

fn percent_decode_strict(input: &str) -> Result<Vec<u8>, ArtifactError> {
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut idx = 0usize;
    while idx < bytes.len() {
        if bytes[idx] == b'%' {
            if idx + 2 >= bytes.len() {
                return Err(reject(PathRejectReason::InvalidPercentEncoding));
            }
            let hi = hex_nibble(bytes[idx + 1])
                .ok_or_else(|| reject(PathRejectReason::InvalidPercentEncoding))?;
            let lo = hex_nibble(bytes[idx + 2])
                .ok_or_else(|| reject(PathRejectReason::InvalidPercentEncoding))?;
            let val = (hi << 4) | lo;
            if val == 0 {
                return Err(reject(PathRejectReason::ControlChar));
            }
            out.push(val);
            idx += 3;
        } else {
            out.push(bytes[idx]);
            idx += 1;
        }
    }
    Ok(out)
}

fn check_overlong_utf8_patterns(bytes: &[u8]) -> Result<(), ArtifactError> {
    // Classic overlong UTF-8 lead bytes (e.g. 0xC0 0xAF for '/', 0xE0 0x80 0xAF).
    for window in bytes.windows(2) {
        if matches!(window[0], 0xC0 | 0xC1) {
            return Err(reject(PathRejectReason::OverlongUtf8));
        }
        if window[0] == 0xE0 && window[1] < 0xA0 {
            return Err(reject(PathRejectReason::OverlongUtf8));
        }
        if window[0] == 0xF0 && window[1] < 0x90 {
            return Err(reject(PathRejectReason::OverlongUtf8));
        }
    }
    Ok(())
}

fn hex_nibble(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

fn is_unicode_confusable(ch: char) -> bool {
    matches!(
        ch,
        '\u{2215}' // DIVISION SLASH
        | '\u{2044}' // FRACTION SLASH
        | '\u{FF0F}' // FULLWIDTH SOLIDUS
        | '\u{FF3C}' // FULLWIDTH REVERSE SOLIDUS
        | '\u{29F5}' // REVERSE SOLIDUS OPERATOR
        | '\u{FF0E}' // FULLWIDTH FULL STOP
        | '\u{2024}' // ONE DOT LEADER
        | '\u{2025}' // TWO DOT LEADER
        | '\u{202A}'..='\u{202E}' // BiDi embedding / RTL override
        | '\u{2066}'..='\u{2069}' // BiDi isolates
    )
}

fn is_confusable_or_control(ch: char) -> bool {
    ch.is_control() || is_unicode_confusable(ch)
}

fn is_windows_reserved_name(segment: &str) -> bool {
    let stem = segment.split('.').next().unwrap_or(segment);
    let upper = stem.to_ascii_uppercase();
    matches!(
        upper.as_str(),
        "CON"
            | "PRN"
            | "AUX"
            | "NUL"
            | "COM1"
            | "COM2"
            | "COM3"
            | "COM4"
            | "COM5"
            | "COM6"
            | "COM7"
            | "COM8"
            | "COM9"
            | "LPT1"
            | "LPT2"
            | "LPT3"
            | "LPT4"
            | "LPT5"
            | "LPT6"
            | "LPT7"
            | "LPT8"
            | "LPT9"
    )
}

fn reject(reason: PathRejectReason) -> ArtifactError {
    ArtifactError::InvalidPath { reason }
}
