use huayu_agent_types::{ErrorCode, ProblemDetails, SkillId};
use thiserror::Error;

/// Domain errors produced by `huayu-agent-skills`.
#[derive(Clone, Debug, Eq, PartialEq, Error)]
pub enum SkillError {
    #[error("skill document missing opening frontmatter fence")]
    MissingFrontmatter,
    #[error("skill frontmatter closing fence not found")]
    UnterminatedFrontmatter,
    #[error("invalid frontmatter: {0}")]
    InvalidFrontmatter(&'static str),
    #[error("invalid skill field '{field}': {reason}")]
    InvalidField { field: String, reason: &'static str },
    #[error("invalid skill trigger path: {0}")]
    InvalidPath(&'static str),
    #[error("mutation to frozen H0 red-zone file '{path}' is forbidden")]
    H0RedZoneViolation { path: String },
    #[error("H0 red-zone file '{path}' size {actual} exceeds budget {max}")]
    H0BudgetExceeded {
        path: String,
        actual: usize,
        max: usize,
    },
    #[error("actor '{actor}' may not mutate zone '{zone}'")]
    ZoneWriteForbidden {
        actor: &'static str,
        zone: &'static str,
    },
    #[error("invalid experience lesson: {0}")]
    InvalidLesson(&'static str),
    #[error("invalid experience library: {0}")]
    InvalidExperienceLibrary(&'static str),
    #[error("skill already registered")]
    DuplicateSkill(SkillId),
    #[error("skill not found")]
    NotFound(SkillId),
    #[error("skill body size {actual} exceeds limit {max}")]
    BodyTooLarge { actual: usize, max: usize },
}

impl SkillError {
    /// Maps domain errors to the closed `HuayuAgent/1` error catalog.
    pub fn error_code(&self) -> ErrorCode {
        match self {
            Self::MissingFrontmatter
            | Self::UnterminatedFrontmatter
            | Self::InvalidFrontmatter(_)
            | Self::InvalidField { .. }
            | Self::H0BudgetExceeded { .. }
            | Self::InvalidLesson(_)
            | Self::InvalidExperienceLibrary(_)
            | Self::BodyTooLarge { .. } => ErrorCode::InvalidArgument,
            Self::InvalidPath(_)
            | Self::H0RedZoneViolation { .. }
            | Self::ZoneWriteForbidden { .. } => ErrorCode::PermissionDenied,
            Self::DuplicateSkill(_) => ErrorCode::InvalidStateTransition,
            Self::NotFound(_) => ErrorCode::NotFound,
        }
    }

    /// Converts to a redacted RFC 9457 problem response.
    pub fn to_problem(&self) -> ProblemDetails {
        ProblemDetails::new(self.error_code())
    }
}
