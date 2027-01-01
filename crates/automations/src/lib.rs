#![forbid(unsafe_code)]
#![warn(missing_debug_implementations, unreachable_pub)]
//! Pure L1 domain core for scheduled and event-driven automations.
//!
//! Covers:
//! - 5-field pure-Rust cron expressions, one-shot (`--once`) triggers, and event rules.
//! - Three action modes: `NotifyModel`, `RunScript`, and `ScriptThenNotify`.
//! - Deduplication windows, deterministic staggering, exponential backoff, and `ErrorLatched`.

mod cron_expr;
mod decision;
mod error;
mod model;
mod scheduler;

pub use cron_expr::{CronExpr, MAX_TIMEZONE_OFFSET_MINUTES, MIN_TIMEZONE_OFFSET_MINUTES};
pub use decision::{
    check_and_record_dedup, compute_backoff_delay_ms, compute_jitter_offset_ms,
    render_prompt_template, should_notify_model,
};
pub use error::AutomationError;
pub use model::{
    AutomationAction, AutomationRecord, AutomationSpec, BackoffPolicy, DedupEntry, DedupPolicy,
    EventRule, ExecutionOutcome, JitterPolicy, NotifyCondition, NotifyModelAction, ScriptAction,
    ScriptBackend, ScriptExecutionResult, TriggerSpec, WakeupMode,
};
pub use scheduler::{
    DispatchIntent, ScheduleEffect, ScheduledDispatch, apply_alarm_effects,
    compute_initial_wake_at_ms, evaluate_due, evaluate_event, evaluate_script_then_notify,
    record_outcome, transition_status, trigger_once_now,
};
