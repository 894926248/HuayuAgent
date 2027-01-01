use crate::cron_expr::{CronExpr, validate_timezone_offset};
use crate::error::AutomationError;
use huayu_agent_events::{AutomationStatus, EventEnvelope, EventPayload};
use huayu_agent_types::{AutomationId, BotId, ChatId, ErrorCode, ScopeId};
use serde::{Deserialize, Serialize};

const MAX_CONDITION_DEPTH: usize = 4;

/// Trigger definition controlling when an automation becomes eligible to run.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum TriggerSpec {
    /// Recurring 5-field cron schedule (UTC plus optional fixed offset in minutes).
    Cron {
        expression: CronExpr,
        #[serde(default)]
        timezone_offset_minutes: i16,
    },
    /// One-shot trigger (`--once`); transitions to `CompletedOnce` after succeeding.
    Once { run_at_ms: i64 },
    /// Event-driven trigger matched against `EventEnvelope` frames.
    Event { rule: EventRule },
}

impl TriggerSpec {
    pub fn validate(&self) -> Result<(), AutomationError> {
        match self {
            Self::Cron {
                timezone_offset_minutes,
                ..
            } => validate_timezone_offset(*timezone_offset_minutes),
            Self::Once { .. } => Ok(()),
            Self::Event { rule } => rule.validate(),
        }
    }

    pub fn is_once(&self) -> bool {
        matches!(self, Self::Once { .. })
    }
}

/// Filter rule matching incoming domain `EventEnvelope` frames.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct EventRule {
    /// Wire event types such as `"run.state"`, `"tool.state"`, or `"*"` for any event.
    pub event_types: Vec<String>,
    #[serde(default)]
    pub scope_id: Option<ScopeId>,
    #[serde(default)]
    pub contains_text: Option<String>,
    #[serde(default)]
    pub target_state: Option<String>,
}

impl EventRule {
    pub fn validate(&self) -> Result<(), AutomationError> {
        if self.event_types.is_empty() || self.event_types.iter().any(|item| item.trim().is_empty())
        {
            return Err(AutomationError::InvalidTrigger(
                "event rule requires at least one non-empty event type",
            ));
        }
        if self.contains_text.as_deref().is_some_and(str::is_empty) {
            return Err(AutomationError::InvalidTrigger(
                "contains_text filter cannot be empty when specified",
            ));
        }
        if self.target_state.as_deref().is_some_and(str::is_empty) {
            return Err(AutomationError::InvalidTrigger(
                "target_state filter cannot be empty when specified",
            ));
        }
        Ok(())
    }

    /// Evaluates whether `event` satisfies this rule.
    pub fn matches(&self, event: &EventEnvelope) -> bool {
        if let Some(expected_scope) = &self.scope_id
            && &event.cursor.scope_id != expected_scope
        {
            return false;
        }

        let (event_type, state_label, text_body) = event_fields(&event.payload);
        let type_matches = self
            .event_types
            .iter()
            .any(|pattern| pattern == "*" || pattern == event_type);
        if !type_matches {
            return false;
        }

        if let Some(expected_state) = &self.target_state
            && state_label != Some(expected_state.as_str())
        {
            return false;
        }

        if let Some(needle) = &self.contains_text {
            match text_body {
                Some(text) if text.contains(needle.as_str()) => {}
                _ => return false,
            }
        }

        true
    }
}

fn event_fields(payload: &EventPayload) -> (&'static str, Option<&'static str>, Option<&str>) {
    match payload {
        EventPayload::RunCreated { .. } => ("run.created", None, None),
        EventPayload::RunStateChanged { state, .. } => {
            let label = match state {
                huayu_agent_events::RunState::Pending => "Pending",
                huayu_agent_events::RunState::Running => "Running",
                huayu_agent_events::RunState::AwaitingDecision => "AwaitingDecision",
                huayu_agent_events::RunState::Completed => "Completed",
                huayu_agent_events::RunState::Failed => "Failed",
                huayu_agent_events::RunState::Cancelled => "Cancelled",
            };
            ("run.state", Some(label), None)
        }
        EventPayload::UserMessage { text, .. } => ("chat.message", None, Some(text.as_str())),
        EventPayload::TextDelta { text, .. } => ("chat.delta", None, Some(text.as_str())),
        EventPayload::TurnStateChanged { state, .. } => {
            let label = match state {
                huayu_agent_events::TurnState::Prepared => "Prepared",
                huayu_agent_events::TurnState::Streaming => "Streaming",
                huayu_agent_events::TurnState::WaitingTools => "WaitingTools",
                huayu_agent_events::TurnState::Completed => "Completed",
                huayu_agent_events::TurnState::Failed => "Failed",
                huayu_agent_events::TurnState::Cancelled => "Cancelled",
            };
            ("turn.state", Some(label), None)
        }
        EventPayload::ToolCallChanged { state, .. } => {
            let label = match state {
                huayu_agent_events::ToolCallState::Requested => "Requested",
                huayu_agent_events::ToolCallState::Dispatching => "Dispatching",
                huayu_agent_events::ToolCallState::Succeeded => "Succeeded",
                huayu_agent_events::ToolCallState::Failed => "Failed",
                huayu_agent_events::ToolCallState::TimedOut => "TimedOut",
                huayu_agent_events::ToolCallState::Cancelled => "Cancelled",
            };
            ("tool.state", Some(label), None)
        }
        EventPayload::ItemChanged { status, .. } => {
            let label = match status {
                huayu_agent_events::ItemStatus::Draft => "Draft",
                huayu_agent_events::ItemStatus::Queued => "Queued",
                huayu_agent_events::ItemStatus::Running => "Running",
                huayu_agent_events::ItemStatus::Blocked => "Blocked",
                huayu_agent_events::ItemStatus::AwaitingDecision => "AwaitingDecision",
                huayu_agent_events::ItemStatus::Done => "Done",
                huayu_agent_events::ItemStatus::Failed => "Failed",
                huayu_agent_events::ItemStatus::Cancelled => "Cancelled",
            };
            ("item.state", Some(label), None)
        }
        EventPayload::DecisionChanged { status, .. } => {
            let label = match status {
                huayu_agent_events::DecisionStatus::Open => "Open",
                huayu_agent_events::DecisionStatus::Answered => "Answered",
                huayu_agent_events::DecisionStatus::Expired => "Expired",
                huayu_agent_events::DecisionStatus::Cancelled => "Cancelled",
            };
            ("decision.state", Some(label), None)
        }
        EventPayload::WorkerChanged { status, .. } => {
            let label = match status {
                huayu_agent_events::WorkerStatus::Spawning => "Spawning",
                huayu_agent_events::WorkerStatus::Running => "Running",
                huayu_agent_events::WorkerStatus::WaitingParent => "WaitingParent",
                huayu_agent_events::WorkerStatus::Stopping => "Stopping",
                huayu_agent_events::WorkerStatus::Completed => "Completed",
                huayu_agent_events::WorkerStatus::Failed => "Failed",
                huayu_agent_events::WorkerStatus::Cancelled => "Cancelled",
            };
            ("worker.state", Some(label), None)
        }
        EventPayload::AutomationChanged { status, .. } => {
            let label = match status {
                AutomationStatus::Enabled => "Enabled",
                AutomationStatus::Paused => "Paused",
                AutomationStatus::CompletedOnce => "CompletedOnce",
                AutomationStatus::ErrorLatched => "ErrorLatched",
            };
            ("automation.state", Some(label), None)
        }
    }
}

/// Wakeup policy governing how model notification runs are scheduled.
#[derive(Clone, Copy, Debug, Eq, PartialEq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum WakeupMode {
    Immediate,
    Coalesce,
    DeferIfBusy,
}

/// Payload used to wake a model turn and optionally run tools.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct NotifyModelAction {
    pub bot_id: BotId,
    pub chat_id: ChatId,
    pub prompt_template: String,
    pub wakeup_mode: WakeupMode,
}

impl NotifyModelAction {
    pub fn validate(&self) -> Result<(), AutomationError> {
        if self.prompt_template.trim().is_empty() {
            return Err(AutomationError::InvalidAction(
                "prompt_template must not be empty",
            ));
        }
        Ok(())
    }
}

/// Execution backend routed through `HyExecRouter`.
#[derive(Clone, Copy, Debug, Eq, PartialEq, Hash, Serialize, Deserialize)]
pub enum ScriptBackend {
    HyShell,
    HySandbox,
    HyVm,
    HyExtBridge,
}

/// Script execution payload consuming zero model tokens.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct ScriptAction {
    pub backend: ScriptBackend,
    pub target: String,
    #[serde(default)]
    pub args: Vec<String>,
    pub timeout_ms: u64,
    #[serde(default)]
    pub notify_on_failure: bool,
}

impl ScriptAction {
    pub fn validate(&self) -> Result<(), AutomationError> {
        if self.target.trim().is_empty() {
            return Err(AutomationError::InvalidAction(
                "script target must not be empty",
            ));
        }
        if self.timeout_ms == 0 {
            return Err(AutomationError::InvalidAction(
                "script timeout_ms must be greater than zero",
            ));
        }
        Ok(())
    }
}

/// Condition deciding whether `ScriptThenNotify` wakes the model after script execution.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
#[serde(tag = "mode", rename_all = "snake_case")]
pub enum NotifyCondition {
    Always,
    NonZeroExit,
    StdoutContains {
        keyword: String,
        #[serde(default)]
        case_insensitive: bool,
    },
    StderrContains {
        keyword: String,
        #[serde(default)]
        case_insensitive: bool,
    },
    OutputContains {
        keyword: String,
        #[serde(default)]
        case_insensitive: bool,
    },
    NonZeroOrContains {
        keyword: String,
        #[serde(default)]
        case_insensitive: bool,
    },
    TimedOut,
    AnyOf {
        conditions: Vec<NotifyCondition>,
    },
    AllOf {
        conditions: Vec<NotifyCondition>,
    },
}

impl NotifyCondition {
    pub fn validate(&self) -> Result<(), AutomationError> {
        self.validate_depth(0)
    }

    fn validate_depth(&self, depth: usize) -> Result<(), AutomationError> {
        if depth > MAX_CONDITION_DEPTH {
            return Err(AutomationError::InvalidAction(
                "notify condition nesting exceeds maximum depth",
            ));
        }
        match self {
            Self::Always | Self::NonZeroExit | Self::TimedOut => Ok(()),
            Self::StdoutContains { keyword, .. }
            | Self::StderrContains { keyword, .. }
            | Self::OutputContains { keyword, .. }
            | Self::NonZeroOrContains { keyword, .. } => {
                if keyword.is_empty() {
                    Err(AutomationError::InvalidAction(
                        "notify condition keyword must not be empty",
                    ))
                } else {
                    Ok(())
                }
            }
            Self::AnyOf { conditions } | Self::AllOf { conditions } => {
                if conditions.is_empty() {
                    return Err(AutomationError::InvalidAction(
                        "composite notify condition must not be empty",
                    ));
                }
                for child in conditions {
                    child.validate_depth(depth + 1)?;
                }
                Ok(())
            }
        }
    }
}

/// The three supported automation action modes.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum AutomationAction {
    /// Scheduled model wakeup for inference and tool calls.
    NotifyModel {
        bot_id: BotId,
        chat_id: ChatId,
        prompt_template: String,
        wakeup_mode: WakeupMode,
    },
    /// Zero-token scheduled script run through `HyExecRouter`.
    RunScript {
        backend: ScriptBackend,
        target: String,
        #[serde(default)]
        args: Vec<String>,
        timeout_ms: u64,
        #[serde(default)]
        notify_on_failure: bool,
    },
    /// Run a script first, then wake the model only when `notify_if` matches.
    ScriptThenNotify {
        script: ScriptAction,
        notify_if: NotifyCondition,
        model_action: NotifyModelAction,
    },
}

impl AutomationAction {
    pub fn validate(&self) -> Result<(), AutomationError> {
        match self {
            Self::NotifyModel {
                prompt_template, ..
            } => {
                if prompt_template.trim().is_empty() {
                    return Err(AutomationError::InvalidAction(
                        "prompt_template must not be empty",
                    ));
                }
                Ok(())
            }
            Self::RunScript {
                target, timeout_ms, ..
            } => {
                if target.trim().is_empty() {
                    return Err(AutomationError::InvalidAction(
                        "script target must not be empty",
                    ));
                }
                if *timeout_ms == 0 {
                    return Err(AutomationError::InvalidAction(
                        "script timeout_ms must be greater than zero",
                    ));
                }
                Ok(())
            }
            Self::ScriptThenNotify {
                script,
                notify_if,
                model_action,
            } => {
                script.validate()?;
                notify_if.validate()?;
                model_action.validate()
            }
        }
    }
}

/// Idempotency deduplication window configuration.
#[derive(Clone, Copy, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct DedupPolicy {
    pub window_ms: u64,
    pub max_entries: usize,
}

impl Default for DedupPolicy {
    fn default() -> Self {
        Self {
            window_ms: 60_000,
            max_entries: 64,
        }
    }
}

impl DedupPolicy {
    pub fn validate(&self) -> Result<(), AutomationError> {
        if self.window_ms > 0 && self.max_entries == 0 {
            return Err(AutomationError::InvalidPolicy(
                "max_entries must be >= 1 when dedup window is enabled",
            ));
        }
        Ok(())
    }
}

/// Exponential failure backoff and `ErrorLatched` threshold.
#[derive(Clone, Copy, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct BackoffPolicy {
    pub initial_delay_ms: u64,
    pub max_delay_ms: u64,
    pub multiplier: u32,
    pub max_consecutive_failures: u32,
}

impl Default for BackoffPolicy {
    fn default() -> Self {
        Self {
            initial_delay_ms: 5_000,
            max_delay_ms: 3_600_000,
            multiplier: 2,
            max_consecutive_failures: 5,
        }
    }
}

impl BackoffPolicy {
    pub fn validate(&self) -> Result<(), AutomationError> {
        if self.max_delay_ms < self.initial_delay_ms {
            return Err(AutomationError::InvalidPolicy(
                "max_delay_ms must be >= initial_delay_ms",
            ));
        }
        if self.multiplier == 0 {
            return Err(AutomationError::InvalidPolicy(
                "backoff multiplier must be >= 1",
            ));
        }
        if self.max_consecutive_failures == 0 {
            return Err(AutomationError::InvalidPolicy(
                "max_consecutive_failures must be >= 1",
            ));
        }
        Ok(())
    }
}

/// Deterministic staggering policy to avoid thundering-herd wakeups.
#[derive(Clone, Copy, Debug, Default, Eq, PartialEq, Serialize, Deserialize)]
pub struct JitterPolicy {
    pub max_jitter_ms: u64,
}

/// Complete declarative specification of an automation.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct AutomationSpec {
    pub id: AutomationId,
    pub name: String,
    pub trigger: TriggerSpec,
    pub action: AutomationAction,
    #[serde(default)]
    pub dedup: DedupPolicy,
    #[serde(default)]
    pub backoff: BackoffPolicy,
    #[serde(default)]
    pub jitter: JitterPolicy,
}

impl AutomationSpec {
    pub fn validate(&self) -> Result<(), AutomationError> {
        if self.name.trim().is_empty() {
            return Err(AutomationError::InvalidTrigger(
                "automation name must not be empty",
            ));
        }
        self.trigger.validate()?;
        self.action.validate()?;
        self.dedup.validate()?;
        self.backoff.validate()
    }
}

/// Recorded deduplication key paired with its trigger timestamp.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct DedupEntry {
    pub key: String,
    pub recorded_at_ms: i64,
}

/// Result returned by a `RunScript` or `ScriptThenNotify` script stage.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct ScriptExecutionResult {
    pub exit_code: i32,
    pub stdout: String,
    pub stderr: String,
    pub timed_out: bool,
    pub duration_ms: u64,
}

/// Redacted execution outcome recorded back into the automation state machine.
#[derive(Clone, Copy, Debug, Eq, PartialEq, Serialize, Deserialize)]
#[serde(tag = "status", rename_all = "snake_case")]
pub enum ExecutionOutcome {
    Succeeded {
        notified_model: bool,
    },
    Failed {
        error_code: ErrorCode,
        retryable: bool,
        #[serde(default)]
        exit_code: Option<i32>,
    },
}

/// Persistent automation state projection stored in `redb`.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct AutomationRecord {
    pub spec: AutomationSpec,
    pub status: AutomationStatus,
    pub next_run_at_ms: Option<i64>,
    pub last_run_at_ms: Option<i64>,
    pub last_outcome: Option<ExecutionOutcome>,
    pub consecutive_failures: u32,
    pub retry_after_ms: Option<i64>,
    pub run_count: u64,
    #[serde(default)]
    pub last_error_code: Option<ErrorCode>,
    #[serde(default)]
    pub recent_dedup_keys: Vec<DedupEntry>,
}

impl AutomationRecord {
    /// Creates an enabled automation record and validates its specification.
    pub fn try_new(spec: AutomationSpec, now_ms: i64) -> Result<Self, AutomationError> {
        spec.validate()?;
        let next_run_at_ms = crate::scheduler::compute_initial_wake_at_ms(&spec, now_ms)?;
        Ok(Self {
            spec,
            status: AutomationStatus::Enabled,
            next_run_at_ms,
            last_run_at_ms: None,
            last_outcome: None,
            consecutive_failures: 0,
            retry_after_ms: None,
            run_count: 0,
            last_error_code: None,
            recent_dedup_keys: Vec::new(),
        })
    }

    /// Returns the effective wake timestamp considering active failure backoff.
    pub fn effective_wake_at_ms(&self) -> Option<i64> {
        if self.status != AutomationStatus::Enabled {
            return None;
        }
        self.retry_after_ms.or(self.next_run_at_ms)
    }
}
