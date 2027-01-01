use crate::decision::{
    check_and_record_dedup, compute_backoff_delay_ms, compute_jitter_offset_ms, should_notify_model,
};
use crate::error::AutomationError;
use crate::model::{
    AutomationAction, AutomationRecord, AutomationSpec, ExecutionOutcome, NotifyCondition,
    NotifyModelAction, ScriptAction, ScriptExecutionResult, TriggerSpec,
};
use huayu_agent_events::{AutomationStatus, EventEnvelope};
use huayu_agent_ports::KeepAlivePort;
use huayu_agent_types::{AutomationId, ErrorCode};

/// Concrete execution intent emitted when a trigger fires.
#[derive(Clone, Debug, Eq, PartialEq)]
pub enum DispatchIntent {
    NotifyModel(NotifyModelAction),
    RunScript(ScriptAction),
    RunScriptThenEvaluate {
        script: ScriptAction,
        notify_if: NotifyCondition,
        model_action: NotifyModelAction,
    },
}

impl From<&AutomationAction> for DispatchIntent {
    fn from(action: &AutomationAction) -> Self {
        match action {
            AutomationAction::NotifyModel {
                bot_id,
                chat_id,
                prompt_template,
                wakeup_mode,
            } => Self::NotifyModel(NotifyModelAction {
                bot_id: bot_id.clone(),
                chat_id: chat_id.clone(),
                prompt_template: prompt_template.clone(),
                wakeup_mode: *wakeup_mode,
            }),
            AutomationAction::RunScript {
                backend,
                target,
                args,
                timeout_ms,
                notify_on_failure,
            } => Self::RunScript(ScriptAction {
                backend: *backend,
                target: target.clone(),
                args: args.clone(),
                timeout_ms: *timeout_ms,
                notify_on_failure: *notify_on_failure,
            }),
            AutomationAction::ScriptThenNotify {
                script,
                notify_if,
                model_action,
            } => Self::RunScriptThenEvaluate {
                script: script.clone(),
                notify_if: notify_if.clone(),
                model_action: model_action.clone(),
            },
        }
    }
}

/// Dispatch payload handed to the host runtime after the pure scheduler fires.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct ScheduledDispatch {
    pub automation_id: AutomationId,
    pub scheduled_for_ms: i64,
    pub dedup_key: String,
    pub intent: DispatchIntent,
    pub is_once: bool,
}

/// Side-effect instructions returned by pure scheduling transitions.
#[derive(Clone, Debug, Eq, PartialEq)]
pub enum ScheduleEffect {
    StateChanged {
        automation_id: AutomationId,
        from: AutomationStatus,
        to: AutomationStatus,
    },
    SyncAlarm {
        automation_id: AutomationId,
        wake_at_ms: Option<i64>,
    },
    Dispatch(ScheduledDispatch),
    NotifyScriptFailure {
        automation_id: AutomationId,
        error_code: ErrorCode,
        exit_code: Option<i32>,
    },
    DedupSuppressed {
        automation_id: AutomationId,
        dedup_key: String,
    },
}

/// Computes the initial wake timestamp for a newly enabled or resumed automation.
pub fn compute_initial_wake_at_ms(
    spec: &AutomationSpec,
    now_ms: i64,
) -> Result<Option<i64>, AutomationError> {
    match &spec.trigger {
        TriggerSpec::Cron {
            expression,
            timezone_offset_minutes,
        } => match expression.next_after_ms_with_offset(now_ms, *timezone_offset_minutes)? {
            Some(base_ms) => apply_jitter(spec, base_ms).map(Some),
            None => Ok(None),
        },
        TriggerSpec::Once { run_at_ms } => apply_jitter(spec, *run_at_ms).map(Some),
        TriggerSpec::Event { .. } => Ok(None),
    }
}

fn apply_jitter(spec: &AutomationSpec, base_ms: i64) -> Result<i64, AutomationError> {
    let offset = compute_jitter_offset_ms(&spec.jitter, &spec.id, base_ms);
    let offset_i64 = i64::try_from(offset).map_err(|_| AutomationError::TimestampOverflow)?;
    base_ms
        .checked_add(offset_i64)
        .ok_or(AutomationError::TimestampOverflow)
}

/// Evaluates whether a time-based (`Cron` or `Once`) automation is due at `now_ms`.
pub fn evaluate_due(
    record: &mut AutomationRecord,
    now_ms: i64,
) -> Result<Vec<ScheduleEffect>, AutomationError> {
    if record.status != AutomationStatus::Enabled {
        return Ok(Vec::new());
    }
    if let Some(retry_at_ms) = record.retry_after_ms
        && now_ms < retry_at_ms
    {
        return Ok(Vec::new());
    }

    let Some(due_at_ms) = record.effective_wake_at_ms() else {
        return Ok(Vec::new());
    };
    if now_ms < due_at_ms {
        return Ok(Vec::new());
    }

    let is_retry = record.retry_after_ms.is_some();
    let dedup_key = match &record.spec.trigger {
        TriggerSpec::Cron { .. } if is_retry => {
            format!("cron-retry:{due_at_ms}:{}", record.consecutive_failures)
        }
        TriggerSpec::Cron { .. } => format!("cron:{due_at_ms}"),
        TriggerSpec::Once { run_at_ms } if is_retry => {
            format!("once:{run_at_ms}:retry:{}", record.consecutive_failures)
        }
        TriggerSpec::Once { run_at_ms } => format!("once:{run_at_ms}"),
        TriggerSpec::Event { .. } => return Ok(Vec::new()),
    };

    if !check_and_record_dedup(
        &mut record.recent_dedup_keys,
        &record.spec.dedup,
        &dedup_key,
        now_ms,
    ) {
        return Ok(vec![ScheduleEffect::DedupSuppressed {
            automation_id: record.spec.id.clone(),
            dedup_key,
        }]);
    }

    let mut effects = Vec::with_capacity(2);
    record.last_run_at_ms = Some(now_ms);
    record.run_count = record.run_count.saturating_add(1);

    effects.push(ScheduleEffect::Dispatch(ScheduledDispatch {
        automation_id: record.spec.id.clone(),
        scheduled_for_ms: due_at_ms,
        dedup_key,
        intent: DispatchIntent::from(&record.spec.action),
        is_once: record.spec.trigger.is_once(),
    }));

    match &record.spec.trigger {
        TriggerSpec::Cron {
            expression,
            timezone_offset_minutes,
        } => {
            let next_base =
                expression.next_after_ms_with_offset(now_ms, *timezone_offset_minutes)?;
            record.next_run_at_ms = match next_base {
                Some(base_ms) => Some(apply_jitter(&record.spec, base_ms)?),
                None => None,
            };
            record.retry_after_ms = None;
            effects.push(ScheduleEffect::SyncAlarm {
                automation_id: record.spec.id.clone(),
                wake_at_ms: record.effective_wake_at_ms(),
            });
        }
        TriggerSpec::Once { .. } => {
            // Keep `next_run_at_ms` cleared until outcome confirms success or schedules retry.
            record.next_run_at_ms = None;
            record.retry_after_ms = None;
            effects.push(ScheduleEffect::SyncAlarm {
                automation_id: record.spec.id.clone(),
                wake_at_ms: None,
            });
        }
        TriggerSpec::Event { .. } => {}
    }

    Ok(effects)
}

/// Evaluates whether an incoming event matches an `Event`-triggered automation.
pub fn evaluate_event(
    record: &mut AutomationRecord,
    event: &EventEnvelope,
    now_ms: i64,
) -> Result<Vec<ScheduleEffect>, AutomationError> {
    if record.status != AutomationStatus::Enabled {
        return Ok(Vec::new());
    }
    if let Some(retry_at_ms) = record.retry_after_ms
        && now_ms < retry_at_ms
    {
        return Ok(Vec::new());
    }

    let TriggerSpec::Event { rule } = &record.spec.trigger else {
        return Ok(Vec::new());
    };
    if !rule.matches(event) {
        return Ok(Vec::new());
    }

    let dedup_key = format!(
        "event:{}:{}:{}",
        event.cursor.scope_id.as_str(),
        event.cursor.stream_incarnation,
        event.seq.0
    );
    if !check_and_record_dedup(
        &mut record.recent_dedup_keys,
        &record.spec.dedup,
        &dedup_key,
        now_ms,
    ) {
        return Ok(vec![ScheduleEffect::DedupSuppressed {
            automation_id: record.spec.id.clone(),
            dedup_key,
        }]);
    }

    record.last_run_at_ms = Some(now_ms);
    record.run_count = record.run_count.saturating_add(1);
    Ok(vec![ScheduleEffect::Dispatch(ScheduledDispatch {
        automation_id: record.spec.id.clone(),
        scheduled_for_ms: event.ts_ms,
        dedup_key,
        intent: DispatchIntent::from(&record.spec.action),
        is_once: false,
    })])
}

/// Manually triggers an enabled automation once (e.g., via `automation.trigger_once`).
pub fn trigger_once_now(
    record: &mut AutomationRecord,
    dedup_key: &str,
    now_ms: i64,
) -> Result<Vec<ScheduleEffect>, AutomationError> {
    if record.status != AutomationStatus::Enabled {
        return Err(AutomationError::NotRunnable(record.status));
    }
    if let Some(retry_at_ms) = record.retry_after_ms
        && now_ms < retry_at_ms
    {
        return Err(AutomationError::InBackoff { retry_at_ms });
    }
    if !check_and_record_dedup(
        &mut record.recent_dedup_keys,
        &record.spec.dedup,
        dedup_key,
        now_ms,
    ) {
        return Err(AutomationError::DuplicateSuppressed);
    }

    record.last_run_at_ms = Some(now_ms);
    record.run_count = record.run_count.saturating_add(1);
    Ok(vec![ScheduleEffect::Dispatch(ScheduledDispatch {
        automation_id: record.spec.id.clone(),
        scheduled_for_ms: now_ms,
        dedup_key: dedup_key.to_owned(),
        intent: DispatchIntent::from(&record.spec.action),
        is_once: record.spec.trigger.is_once(),
    })])
}

/// Evaluates the post-script verdict for `ScriptThenNotify`.
pub fn evaluate_script_then_notify(
    action: &AutomationAction,
    result: &ScriptExecutionResult,
) -> Option<NotifyModelAction> {
    match action {
        AutomationAction::ScriptThenNotify {
            notify_if,
            model_action,
            ..
        } if should_notify_model(notify_if, result) => Some(model_action.clone()),
        _ => None,
    }
}

/// Records the outcome of an automation run, applying `--once` completion,
/// retry backoff, deterministic-error latching, and `ErrorLatched` transitions.
pub fn record_outcome(
    record: &mut AutomationRecord,
    outcome: ExecutionOutcome,
    now_ms: i64,
) -> Result<Vec<ScheduleEffect>, AutomationError> {
    let mut effects = Vec::new();
    record.last_outcome = Some(outcome);

    match outcome {
        ExecutionOutcome::Succeeded { .. } => {
            record.consecutive_failures = 0;
            record.retry_after_ms = None;
            record.last_error_code = None;

            if record.spec.trigger.is_once() && record.status == AutomationStatus::Enabled {
                let mut state_effects =
                    transition_status(record, AutomationStatus::CompletedOnce, now_ms)?;
                effects.append(&mut state_effects);
            } else {
                effects.push(ScheduleEffect::SyncAlarm {
                    automation_id: record.spec.id.clone(),
                    wake_at_ms: record.effective_wake_at_ms(),
                });
            }
        }
        ExecutionOutcome::Failed {
            error_code,
            retryable,
            exit_code,
        } => {
            record.consecutive_failures = record.consecutive_failures.saturating_add(1);
            record.last_error_code = Some(error_code);

            if matches!(
                &record.spec.action,
                AutomationAction::RunScript {
                    notify_on_failure: true,
                    ..
                }
            ) {
                effects.push(ScheduleEffect::NotifyScriptFailure {
                    automation_id: record.spec.id.clone(),
                    error_code,
                    exit_code,
                });
            }

            let allow_retry = retryable && error_code.retryable();
            let exceeds_limit =
                record.consecutive_failures >= record.spec.backoff.max_consecutive_failures;

            if !allow_retry || exceeds_limit {
                if record.status == AutomationStatus::Enabled {
                    let mut state_effects =
                        transition_status(record, AutomationStatus::ErrorLatched, now_ms)?;
                    effects.append(&mut state_effects);
                } else {
                    record.retry_after_ms = None;
                }
            } else {
                let delay_ms =
                    compute_backoff_delay_ms(&record.spec.backoff, record.consecutive_failures);
                let delay_i64 = i64::try_from(delay_ms).unwrap_or(i64::MAX);
                record.retry_after_ms = Some(now_ms.saturating_add(delay_i64));
                effects.push(ScheduleEffect::SyncAlarm {
                    automation_id: record.spec.id.clone(),
                    wake_at_ms: record.effective_wake_at_ms(),
                });
            }
        }
    }

    Ok(effects)
}

/// Applies an explicit lifecycle transition using `huayu_agent_events::AutomationStatus`.
pub fn transition_status(
    record: &mut AutomationRecord,
    target: AutomationStatus,
    now_ms: i64,
) -> Result<Vec<ScheduleEffect>, AutomationError> {
    let from = record.status;
    let (next, _) = from
        .transition(target)
        .map_err(|err| AutomationError::InvalidTransition {
            from: err.from,
            to: err.to,
        })?;
    record.status = next;

    match next {
        AutomationStatus::Enabled => {
            record.consecutive_failures = 0;
            record.retry_after_ms = None;
            record.last_error_code = None;
            record.next_run_at_ms = compute_initial_wake_at_ms(&record.spec, now_ms)?;
        }
        AutomationStatus::Paused
        | AutomationStatus::CompletedOnce
        | AutomationStatus::ErrorLatched => {
            record.retry_after_ms = None;
            record.next_run_at_ms = None;
        }
    }

    Ok(vec![
        ScheduleEffect::StateChanged {
            automation_id: record.spec.id.clone(),
            from,
            to: next,
        },
        ScheduleEffect::SyncAlarm {
            automation_id: record.spec.id.clone(),
            wake_at_ms: record.effective_wake_at_ms(),
        },
    ])
}

/// Applies any `SyncAlarm` effects to a host `KeepAlivePort`.
pub fn apply_alarm_effects(
    port: &dyn KeepAlivePort,
    effects: &[ScheduleEffect],
) -> Result<(), ErrorCode> {
    for effect in effects {
        if let ScheduleEffect::SyncAlarm {
            automation_id,
            wake_at_ms,
        } = effect
        {
            port.schedule(automation_id, *wake_at_ms)?;
        }
    }
    Ok(())
}
