use huayu_agent_types::{ArtifactId, ErrorCode, ProblemDetails};
use thiserror::Error;

/// Specific reason an untrusted artifact or export path was rejected.
#[derive(Clone, Copy, Debug, Eq, PartialEq, Hash)]
pub enum PathRejectReason {
    Empty,
    AbsolutePath,
    DriveOrColon,
    Backslash,
    ParentTraversal,
    DotSegment,
    EmptySegment,
    TrailingSpaceOrDot,
    ControlChar,
    PercentEncodedEscape,
    InvalidPercentEncoding,
    OverlongUtf8,
    UnicodeConfusable,
    ReservedWindowsName,
    OverlongPath,
    OverlongSegment,
    ForbiddenSqliteExtension,
}

/// Domain errors produced by `huayu-agent-artifacts`.
#[derive(Clone, Debug, Eq, PartialEq, Error)]
pub enum ArtifactError {
    #[error("rejected unsafe path ({reason:?})")]
    InvalidPath { reason: PathRejectReason },
    #[error("symlink escape detected")]
    SymlinkEscape,
    #[error("symlink resolution exceeded hop limit")]
    SymlinkLoop,
    #[error("invalid artifact metadata: {0}")]
    InvalidMetadata(&'static str),
    #[error("invalid sha256 digest")]
    InvalidDigest,
    #[error("invalid unified diff: {0}")]
    InvalidDiff(&'static str),
    #[error("unsupported or corrupt image header: {0}")]
    InvalidImage(&'static str),
    #[error("invalid retention policy: {0}")]
    InvalidRetentionPolicy(&'static str),
    #[error("artifact already exists")]
    DuplicateArtifact(ArtifactId),
    #[error("artifact not found")]
    NotFound(ArtifactId),
    #[error("artifact size {actual} exceeds limit {limit}")]
    SizeLimitExceeded { actual: u64, limit: u64 },
    #[error("artifact digest mismatch")]
    DigestMismatch,
    #[error("unsupported artifact schema version {0}")]
    UnsupportedSchemaVersion(u16),
}

impl ArtifactError {
    /// Maps domain errors to the closed `HuayuAgent/1` error catalog.
    pub fn error_code(&self) -> ErrorCode {
        match self {
            Self::InvalidPath { .. } | Self::SymlinkEscape | Self::SymlinkLoop => {
                ErrorCode::PermissionDenied
            }
            Self::InvalidMetadata(_)
            | Self::InvalidDigest
            | Self::InvalidDiff(_)
            | Self::InvalidImage(_)
            | Self::InvalidRetentionPolicy(_)
            | Self::SizeLimitExceeded { .. }
            | Self::UnsupportedSchemaVersion(_) => ErrorCode::InvalidArgument,
            Self::DuplicateArtifact(_) | Self::DigestMismatch => ErrorCode::InvalidStateTransition,
            Self::NotFound(_) => ErrorCode::NotFound,
        }
    }

    /// Converts to a redacted RFC 9457 problem response.
    pub fn to_problem(&self) -> ProblemDetails {
        ProblemDetails::new(self.error_code())
    }
}
