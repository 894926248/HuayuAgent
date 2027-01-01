use huayu_agent_events::AutomationStatus;
use huayu_agent_types::{ErrorCode, ProblemDetails};
use thiserror::Error;

/// Domain errors produced while parsing, validating, or scheduling automations.
#[derive(Clone, Debug, Eq, PartialEq, Error)]
pub enum AutomationError {
    #[error("invalid cron expression: {0}")]
    InvalidCron(&'static str),
    #[error("invalid trigger configuration: {0}")]
    InvalidTrigger(&'static str),
    #[error("invalid action configuration: {0}")]
    InvalidAction(&'static str),
    #[error("invalid policy configuration: {0}")]
    InvalidPolicy(&'static str),
    #[error("invalid automation transition from {from:?} to {to:?}")]
    InvalidTransition {
        from: AutomationStatus,
        to: AutomationStatus,
    },
    #[error("automation timestamp out of supported range")]
    TimestampOverflow,
    #[error("automation cannot run in state {0:?}")]
    NotRunnable(AutomationStatus),
    #[error("automation trigger suppressed by deduplication window")]
    DuplicateSuppressed,
    #[error("automation is in failure backoff until {retry_at_ms}")]
    InBackoff { retry_at_ms: i64 },
}

impl AutomationError {
    /// Maps domain errors to the closed `HuayuAgent/1` error catalog.
    pub fn error_code(&self) -> ErrorCode {
        match self {
            Self::InvalidCron(_)
            | Self::InvalidTrigger(_)
            | Self::InvalidAction(_)
            | Self::InvalidPolicy(_)
            | Self::TimestampOverflow => ErrorCode::InvalidArgument,
            Self::InvalidTransition { .. }
            | Self::NotRunnable(_)
            | Self::DuplicateSuppressed
            | Self::InBackoff { .. } => ErrorCode::InvalidStateTransition,
        }
    }

    /// Converts to a redacted RFC 9457 problem response.
    pub fn to_problem(&self) -> ProblemDetails {
        ProblemDetails::new(self.error_code())
    }
}
