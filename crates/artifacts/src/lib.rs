#![forbid(unsafe_code)]
#![warn(missing_debug_implementations, unreachable_pub)]
//! Pure L1 domain core for HuayuAgent artifacts.
//!
//! Covers:
//! - Strict path normalization and rejection of `..`, symlink, backslash, SQLite,
//!   and multi-pass percent-encoding escape attacks.
//! - Pure-Rust SHA-256 content digests (`Sha256Digest`).
//! - Typed metadata extraction for Markdown, code, unified diffs, and images.
//! - Deterministic artifact indexing, query filtering, retention cleanup planning,
//!   and safe export planning.

mod digest;
mod error;
mod index;
mod metadata;
mod path_guard;

pub use digest::{Sha256Digest, sha256_bytes};
pub use error::{ArtifactError, PathRejectReason};
pub use index::{
    ARTIFACT_RECORD_SCHEMA_VERSION, ArtifactIndex, ArtifactOrigin, ArtifactQuery, ArtifactRecord,
    CleanupPlan, ExportPlan, ExportRequest, RetentionPolicy, plan_cleanup, plan_export,
};
pub use metadata::{
    ArtifactKind, ArtifactMeta, CodeMeta, DiffFileStat, DiffHunk, DiffLineKind, DiffMeta,
    ImageFormat, ImageMeta, MarkdownMeta, detect_language, extract_code_meta,
    extract_markdown_meta, inspect_image_meta, parse_unified_diff,
};
pub use path_guard::{
    DEFAULT_MAX_SYMLINK_HOPS, InMemoryLinkInspector, LinkInspector, MAX_REL_PATH_BYTES,
    MAX_SEGMENT_BYTES, PathNodeKind, SymlinkPolicy, artifact_storage_path,
    has_forbidden_sqlite_extension, sanitize_export_filename, validate_safe_rel_path,
    verify_no_symlink_escape,
};
