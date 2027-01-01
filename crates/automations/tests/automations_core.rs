use huayu_agent_automations::{
    AutomationAction, AutomationError, AutomationRecord, AutomationSpec, BackoffPolicy, CronExpr,
    DedupEntry, DedupPolicy, DispatchIntent, EventRule, ExecutionOutcome, JitterPolicy,
    NotifyCondition, NotifyModelAction, ScheduleEffect, ScriptAction, ScriptBackend,
    ScriptExecutionResult, TriggerSpec, WakeupMode, apply_alarm_effects, check_and_record_dedup,
    compute_backoff_delay_ms, compute_jitter_offset_ms, evaluate_due, evaluate_event,
    evaluate_script_then_notify, record_outcome, render_prompt_template, should_notify_model,
    transition_status, trigger_once_now,
};
use huayu_agent_events::{
    AutomationStatus, BatchCursor, BatchPosition, EventEnvelope, EventPayload, EventSeq, RunState,
    ToolCallState,
};
use huayu_agent_ports::KeepAlivePort;
use huayu_agent_types::{AutomationId, BatchSeq, ErrorCode, RunId, ScopeId};
use serde_json::{from_value, to_value};
use std::sync::Mutex;

#[derive(Default)]
struct MockKeepAlive {
    scheduled: Mutex<Vec<(AutomationId, Option<i64>)>>,
}

impl KeepAlivePort for MockKeepAlive {
    fn acquire(&self, _run: &RunId) -> Result<(), ErrorCode> {
        Ok(())
    }

    fn release(&self, _run: &RunId) -> Result<(), ErrorCode> {
        Ok(())
    }

    fn schedule(
        &self,
        automation: &AutomationId,
        wake_at_ms: Option<i64>,
    ) -> Result<(), ErrorCode> {
        if let Ok(mut guard) = self.scheduled.lock() {
            guard.push((automation.clone(), wake_at_ms));
        }
        Ok(())
    }
}

fn id(raw: &str) -> AutomationId {
    raw.parse().expect("valid automation id")
}

fn scope(raw: &str) -> ScopeId {
    raw.parse().expect("valid scope id")
}

fn utc_ms(year: i64, month: u8, day: u8, hour: u8, minute: u8) -> i64 {
    let y = year - i64::from(month <= 2);
    let era = if y >= 0 { y } else { y - 399 } / 400;
    let yoe = y - era * 400;
    let m = i64::from(month);
    let d = i64::from(day);
    let doy = (153 * (if m > 2 { m - 3 } else { m + 9 }) + 2) / 5 + d - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    let days = era * 146_097 + doe - 719_468;
    ((days * 24 + i64::from(hour)) * 60 + i64::from(minute)) * 60_000
}

fn model_action(prompt: &str, wakeup_mode: WakeupMode) -> NotifyModelAction {
    NotifyModelAction {
        bot_id: "bot_1".parse().expect("bot id"),
        chat_id: "chat_1".parse().expect("chat id"),
        prompt_template: prompt.to_owned(),
        wakeup_mode,
    }
}

fn make_event(scope_id: &str, seq: u64, ts_ms: i64, payload: EventPayload) -> EventEnvelope {
    EventEnvelope {
        cursor: BatchCursor {
            scope_id: scope(scope_id),
            stream_incarnation: 1,
            batch_seq: BatchSeq(seq),
            batch_pos: BatchPosition::BatchEnd,
        },
        seq: EventSeq(seq),
        mutation: None,
        ts_ms,
        payload,
        crc32: 0,
    }
}

#[test]
fn cron_parses_and_computes_next_triggers() {
    let every_15: CronExpr = "*/15   * * * *".parse().expect("valid cron");
    assert_eq!(every_15.as_str(), "*/15 * * * *");
    assert_eq!(
        every_15
            .next_after_ms(utc_ms(2027, 1, 2, 10, 0))
            .expect("ok"),
        Some(utc_ms(2027, 1, 2, 10, 15))
    );
    assert_eq!(
        every_15
            .next_after_ms(utc_ms(2027, 1, 2, 10, 14) + 59_999)
            .expect("ok"),
        Some(utc_ms(2027, 1, 2, 10, 15))
    );

    // 2027-01-02 is Saturday; next Monday 09:00 is 2027-01-04.
    let weekday: CronExpr = "0 9 * * 1-5".parse().expect("valid weekday cron");
    assert_eq!(
        weekday
            .next_after_ms(utc_ms(2027, 1, 2, 10, 0))
            .expect("ok"),
        Some(utc_ms(2027, 1, 4, 9, 0))
    );

    // Sunday accepts both 0 and 7.
    let sun_seven: CronExpr = "30 8 * * 7".parse().expect("valid sunday cron");
    assert_eq!(
        sun_seven
            .next_after_ms(utc_ms(2027, 1, 2, 10, 0))
            .expect("ok"),
        Some(utc_ms(2027, 1, 3, 8, 30))
    );

    // Leap day Feb 29 skips non-leap years.
    let leap: CronExpr = "0 0 29 2 *".parse().expect("valid leap cron");
    assert_eq!(
        leap.next_after_ms(utc_ms(2025, 1, 1, 0, 0)).expect("ok"),
        Some(utc_ms(2028, 2, 29, 0, 0))
    );

    // Step with explicit start range.
    let ranged: CronExpr = "10-25/10 6-8/2 1,15 * *"
        .parse()
        .expect("valid ranged cron");
    assert_eq!(
        ranged.next_after_ms(utc_ms(2027, 1, 1, 6, 10)).expect("ok"),
        Some(utc_ms(2027, 1, 1, 6, 20))
    );

    // Fixed timezone offset (+08:00): local 09:00 == UTC 01:00.
    let daily_nine: CronExpr = "0 9 * * *".parse().expect("valid daily cron");
    assert_eq!(
        daily_nine
            .next_after_ms_with_offset(utc_ms(2027, 1, 2, 0, 30), 480)
            .expect("ok"),
        Some(utc_ms(2027, 1, 2, 1, 0))
    );

    // Both DOM and DOW restricted -> POSIX OR semantics (Jan 3 is Sunday, Jan 5 is Tuesday).
    let dom_or_dow: CronExpr = "0 12 5 * 0".parse().expect("valid dom/dow cron");
    assert_eq!(
        dom_or_dow
            .next_after_ms(utc_ms(2027, 1, 2, 12, 0))
            .expect("ok"),
        Some(utc_ms(2027, 1, 3, 12, 0))
    );

    // Impossible calendar date returns None within 400-year horizon.
    let impossible: CronExpr = "0 0 31 2 *".parse().expect("syntactically valid");
    assert_eq!(
        impossible
            .next_after_ms(utc_ms(2027, 1, 1, 0, 0))
            .expect("ok"),
        None
    );

    // Serde round-trip keeps canonical string form.
    let json = to_value(&weekday).expect("serialize");
    assert_eq!(json, "0 9 * * 1-5");
    assert_eq!(from_value::<CronExpr>(json).expect("deserialize"), weekday);
}

#[test]
fn cron_rejects_invalid_expressions() {
    for bad in [
        "",
        "* * * *",
        "* * * * * *",
        "60 * * * *",
        "* 24 * * *",
        "* * 0 * *",
        "* * * 13 *",
        "* * * * 8",
        "*/0 * * * *",
        "5-2 * * * *",
        "1,,2 * * * *",
        "1/2/3 * * * *",
        "abc * * * *",
    ] {
        let err = bad.parse::<CronExpr>().expect_err("must reject bad cron");
        assert_eq!(err.error_code(), ErrorCode::InvalidArgument);
        assert_ne!(err.to_problem().status(), 426);
    }
}

#[test]
fn all_three_action_modes_serialize_and_evaluate() {
    let notify = AutomationAction::NotifyModel {
        bot_id: "bot_a".parse().expect("bot"),
        chat_id: "chat_a".parse().expect("chat"),
        prompt_template: "Daily summary".to_owned(),
        wakeup_mode: WakeupMode::Coalesce,
    };
    let notify_json = to_value(&notify).expect("serialize notify");
    assert_eq!(notify_json["kind"], "notify_model");
    assert_eq!(
        from_value::<AutomationAction>(notify_json).expect("deserialize notify"),
        notify
    );

    for backend in [
        ScriptBackend::HyShell,
        ScriptBackend::HySandbox,
        ScriptBackend::HyVm,
        ScriptBackend::HyExtBridge,
    ] {
        let script = AutomationAction::RunScript {
            backend,
            target: "scripts/check.sh".to_owned(),
            args: vec!["--quiet".to_owned()],
            timeout_ms: 15_000,
            notify_on_failure: true,
        };
        let json = to_value(&script).expect("serialize script");
        assert_eq!(json["kind"], "run_script");
        assert_eq!(
            from_value::<AutomationAction>(json).expect("deserialize script"),
            script
        );
    }

    let script_then_notify = AutomationAction::ScriptThenNotify {
        script: ScriptAction {
            backend: ScriptBackend::HySandbox,
            target: "monitor.wasm".to_owned(),
            args: vec![],
            timeout_ms: 5_000,
            notify_on_failure: false,
        },
        notify_if: NotifyCondition::AnyOf {
            conditions: vec![
                NotifyCondition::NonZeroExit,
                NotifyCondition::OutputContains {
                    keyword: "CRITICAL".to_owned(),
                    case_insensitive: true,
                },
            ],
        },
        model_action: model_action(
            "exit={{exit_code}} err={{stderr}} timeout={{timed_out}} ms={{duration_ms}}",
            WakeupMode::Immediate,
        ),
    };
    let stn_json = to_value(&script_then_notify).expect("serialize script_then_notify");
    assert_eq!(stn_json["kind"], "script_then_notify");
    assert_eq!(
        from_value::<AutomationAction>(stn_json).expect("deserialize script_then_notify"),
        script_then_notify
    );

    let ok_res = ScriptExecutionResult {
        exit_code: 0,
        stdout: "all green".to_owned(),
        stderr: String::new(),
        timed_out: false,
        duration_ms: 42,
    };
    assert!(evaluate_script_then_notify(&script_then_notify, &ok_res).is_none());

    let alert_res = ScriptExecutionResult {
        exit_code: 0,
        stdout: "critical: disk at 98%".to_owned(),
        stderr: String::new(),
        timed_out: false,
        duration_ms: 91,
    };
    let woken = evaluate_script_then_notify(&script_then_notify, &alert_res).expect("should wake");
    assert_eq!(
        render_prompt_template(&woken.prompt_template, Some(&alert_res)),
        "exit=0 err= timeout=false ms=91"
    );

    // Timeout always triggers NonZeroExit and TimedOut.
    let timeout_res = ScriptExecutionResult {
        exit_code: 0,
        stdout: String::new(),
        stderr: "killed".to_owned(),
        timed_out: true,
        duration_ms: 5_000,
    };
    assert!(should_notify_model(
        &NotifyCondition::NonZeroExit,
        &timeout_res
    ));
    assert!(should_notify_model(
        &NotifyCondition::TimedOut,
        &timeout_res
    ));
    assert!(!should_notify_model(
        &NotifyCondition::AllOf {
            conditions: vec![
                NotifyCondition::TimedOut,
                NotifyCondition::StdoutContains {
                    keyword: "oom".to_owned(),
                    case_insensitive: true,
                },
            ],
        },
        &timeout_res
    ));
}

#[test]
fn once_trigger_retries_then_completes_once() {
    let run_at = utc_ms(2027, 1, 2, 12, 0);
    let spec = AutomationSpec {
        id: id("auto_once"),
        name: "One-shot check".to_owned(),
        trigger: TriggerSpec::Once { run_at_ms: run_at },
        action: AutomationAction::NotifyModel {
            bot_id: "bot_1".parse().expect("bot"),
            chat_id: "chat_1".parse().expect("chat"),
            prompt_template: "Run once".to_owned(),
            wakeup_mode: WakeupMode::Immediate,
        },
        dedup: DedupPolicy::default(),
        backoff: BackoffPolicy {
            initial_delay_ms: 5_000,
            max_delay_ms: 30_000,
            multiplier: 2,
            max_consecutive_failures: 3,
        },
        jitter: JitterPolicy::default(),
    };
    let mut rec = AutomationRecord::try_new(spec, run_at - 10_000).expect("record");
    assert_eq!(rec.effective_wake_at_ms(), Some(run_at));

    // Not due yet.
    assert!(evaluate_due(&mut rec, run_at - 1).expect("ok").is_empty());

    // First due dispatch clears next_run_at_ms while waiting for outcome.
    let effects = evaluate_due(&mut rec, run_at).expect("dispatch");
    assert!(matches!(
        effects.as_slice(),
        [
            ScheduleEffect::Dispatch(d),
            ScheduleEffect::SyncAlarm { wake_at_ms: None, .. }
        ] if d.is_once
    ));

    // Retryable failure schedules backoff retry.
    let fail_effects = record_outcome(
        &mut rec,
        ExecutionOutcome::Failed {
            error_code: ErrorCode::ProviderUnavailable,
            retryable: true,
            exit_code: None,
        },
        run_at + 100,
    )
    .expect("record fail");
    assert_eq!(rec.status, AutomationStatus::Enabled);
    assert_eq!(rec.retry_after_ms, Some(run_at + 5_100));
    assert!(fail_effects.iter().any(|e| matches!(
        e,
        ScheduleEffect::SyncAlarm {
            wake_at_ms: Some(ts),
            ..
        } if *ts == run_at + 5_100
    )));

    // Before backoff expires, nothing dispatches.
    assert!(
        evaluate_due(&mut rec, run_at + 5_099)
            .expect("ok")
            .is_empty()
    );

    // After backoff expires, retry is NOT suppressed by initial slot dedup.
    let retry_effects = evaluate_due(&mut rec, run_at + 5_100).expect("retry dispatch");
    assert!(matches!(
        retry_effects.first(),
        Some(ScheduleEffect::Dispatch(d)) if d.is_once && d.dedup_key.contains(":retry:")
    ));

    // Success transitions --once automation to terminal CompletedOnce and clears alarm.
    let ok_effects = record_outcome(
        &mut rec,
        ExecutionOutcome::Succeeded {
            notified_model: true,
        },
        run_at + 6_000,
    )
    .expect("record success");
    assert_eq!(rec.status, AutomationStatus::CompletedOnce);
    assert_eq!(rec.effective_wake_at_ms(), None);

    let mock = MockKeepAlive::default();
    apply_alarm_effects(&mock, &ok_effects).expect("sync alarm");
    assert_eq!(
        mock.scheduled.lock().expect("lock").as_slice(),
        &[(id("auto_once"), None)]
    );

    // Terminal CompletedOnce rejects re-enabling.
    let err = transition_status(&mut rec, AutomationStatus::Enabled, run_at + 7_000)
        .expect_err("must reject terminal transition");
    assert!(matches!(err, AutomationError::InvalidTransition { .. }));
}

#[test]
fn deterministic_error_latches_immediately_and_can_reset() {
    let spec = AutomationSpec {
        id: id("auto_script"),
        name: "Nightly cleanup".to_owned(),
        trigger: TriggerSpec::Cron {
            expression: "0 3 * * *".parse().expect("cron"),
            timezone_offset_minutes: 0,
        },
        action: AutomationAction::RunScript {
            backend: ScriptBackend::HyShell,
            target: "cleanup.sh".to_owned(),
            args: vec![],
            timeout_ms: 10_000,
            notify_on_failure: true,
        },
        dedup: DedupPolicy::default(),
        backoff: BackoffPolicy {
            initial_delay_ms: 1_000,
            max_delay_ms: 8_000,
            multiplier: 2,
            max_consecutive_failures: 5,
        },
        jitter: JitterPolicy::default(),
    };
    let now = utc_ms(2027, 1, 2, 2, 0);
    let mut rec = AutomationRecord::try_new(spec, now).expect("record");

    let effects = record_outcome(
        &mut rec,
        ExecutionOutcome::Failed {
            error_code: ErrorCode::ProviderDeterministic4xx,
            retryable: true, // ErrorCode::retryable() overrides to false -> zero retry!
            exit_code: Some(2),
        },
        now,
    )
    .expect("record deterministic failure");

    assert_eq!(rec.status, AutomationStatus::ErrorLatched);
    assert_eq!(rec.retry_after_ms, None);
    assert_eq!(
        rec.last_error_code,
        Some(ErrorCode::ProviderDeterministic4xx)
    );
    assert!(effects.iter().any(|e| matches!(
        e,
        ScheduleEffect::NotifyScriptFailure {
            exit_code: Some(2),
            error_code: ErrorCode::ProviderDeterministic4xx,
            ..
        }
    )));

    // Resetting ErrorLatched -> Enabled clears error counters and schedules next cron slot.
    let reset_effects = transition_status(&mut rec, AutomationStatus::Enabled, now).expect("reset");
    assert_eq!(rec.status, AutomationStatus::Enabled);
    assert_eq!(rec.consecutive_failures, 0);
    assert_eq!(rec.last_error_code, None);
    assert_eq!(rec.effective_wake_at_ms(), Some(utc_ms(2027, 1, 2, 3, 0)));
    assert!(matches!(
        reset_effects.as_slice(),
        [
            ScheduleEffect::StateChanged {
                from: AutomationStatus::ErrorLatched,
                to: AutomationStatus::Enabled,
                ..
            },
            ScheduleEffect::SyncAlarm {
                wake_at_ms: Some(_),
                ..
            }
        ]
    ));
}

#[test]
fn backoff_caps_and_latches_after_threshold() {
    let policy = BackoffPolicy {
        initial_delay_ms: 1_000,
        max_delay_ms: 5_000,
        multiplier: 2,
        max_consecutive_failures: 3,
    };
    assert_eq!(compute_backoff_delay_ms(&policy, 1), 1_000);
    assert_eq!(compute_backoff_delay_ms(&policy, 2), 2_000);
    assert_eq!(compute_backoff_delay_ms(&policy, 3), 4_000);
    assert_eq!(compute_backoff_delay_ms(&policy, 4), 5_000);

    let spec = AutomationSpec {
        id: id("auto_retry"),
        name: "Poll feed".to_owned(),
        trigger: TriggerSpec::Cron {
            expression: "*/5 * * * *".parse().expect("cron"),
            timezone_offset_minutes: 0,
        },
        action: AutomationAction::NotifyModel {
            bot_id: "bot_1".parse().expect("bot"),
            chat_id: "chat_1".parse().expect("chat"),
            prompt_template: "Check feed".to_owned(),
            wakeup_mode: WakeupMode::DeferIfBusy,
        },
        dedup: DedupPolicy::default(),
        backoff: policy,
        jitter: JitterPolicy::default(),
    };
    let mut rec = AutomationRecord::try_new(spec, 0).expect("record");

    record_outcome(
        &mut rec,
        ExecutionOutcome::Failed {
            error_code: ErrorCode::RateLimited,
            retryable: true,
            exit_code: None,
        },
        10_000,
    )
    .expect("fail 1");
    assert_eq!(rec.status, AutomationStatus::Enabled);
    assert_eq!(rec.retry_after_ms, Some(11_000));

    record_outcome(
        &mut rec,
        ExecutionOutcome::Failed {
            error_code: ErrorCode::RateLimited,
            retryable: true,
            exit_code: None,
        },
        20_000,
    )
    .expect("fail 2");
    assert_eq!(rec.status, AutomationStatus::Enabled);
    assert_eq!(rec.retry_after_ms, Some(22_000));

    record_outcome(
        &mut rec,
        ExecutionOutcome::Failed {
            error_code: ErrorCode::RateLimited,
            retryable: true,
            exit_code: None,
        },
        30_000,
    )
    .expect("fail 3");
    assert_eq!(rec.status, AutomationStatus::ErrorLatched);
    assert_eq!(rec.retry_after_ms, None);
}

#[test]
fn dedup_window_event_matching_and_jitter() {
    let dedup = DedupPolicy {
        window_ms: 10_000,
        max_entries: 2,
    };
    let mut entries: Vec<DedupEntry> = Vec::new();
    assert!(check_and_record_dedup(&mut entries, &dedup, "k1", 1_000));
    assert!(!check_and_record_dedup(&mut entries, &dedup, "k1", 5_000));
    assert!(check_and_record_dedup(&mut entries, &dedup, "k2", 6_000));
    assert!(check_and_record_dedup(&mut entries, &dedup, "k3", 7_000));
    // Bounded at max_entries=2: k1 evicted.
    assert_eq!(entries.len(), 2);
    // Window expiry releases k2.
    assert!(check_and_record_dedup(&mut entries, &dedup, "k2", 16_000));

    // Event trigger matching + dedup suppression.
    let spec = AutomationSpec {
        id: id("auto_evt"),
        name: "On tool fail".to_owned(),
        trigger: TriggerSpec::Event {
            rule: EventRule {
                event_types: vec!["tool.state".to_owned()],
                scope_id: Some(scope("proj_1")),
                contains_text: None,
                target_state: Some("Failed".to_owned()),
            },
        },
        action: AutomationAction::NotifyModel {
            bot_id: "bot_1".parse().expect("bot"),
            chat_id: "chat_1".parse().expect("chat"),
            prompt_template: "Inspect tool failure".to_owned(),
            wakeup_mode: WakeupMode::Immediate,
        },
        dedup: DedupPolicy {
            window_ms: 30_000,
            max_entries: 16,
        },
        backoff: BackoffPolicy::default(),
        jitter: JitterPolicy::default(),
    };
    let mut rec = AutomationRecord::try_new(spec, 0).expect("record");

    let non_matching = make_event(
        "proj_1",
        1,
        1_000,
        EventPayload::RunStateChanged {
            run_id: "r1".parse().expect("run"),
            state: RunState::Failed,
        },
    );
    assert!(
        evaluate_event(&mut rec, &non_matching, 1_000)
            .expect("ok")
            .is_empty()
    );

    let matching = make_event(
        "proj_1",
        2,
        2_000,
        EventPayload::ToolCallChanged {
            tool_call_id: "tc_1".parse().expect("tool"),
            state: ToolCallState::Failed,
        },
    );
    let first = evaluate_event(&mut rec, &matching, 2_000).expect("match");
    assert!(matches!(
        first.as_slice(),
        [ScheduleEffect::Dispatch(d)] if matches!(d.intent, DispatchIntent::NotifyModel(_))
    ));

    let dup = evaluate_event(&mut rec, &matching, 3_000).expect("dup");
    assert!(matches!(
        dup.as_slice(),
        [ScheduleEffect::DedupSuppressed { .. }]
    ));

    // Manual trigger_once_now respects dedup key.
    assert!(trigger_once_now(&mut rec, "manual-1", 4_000).is_ok());
    assert_eq!(
        trigger_once_now(&mut rec, "manual-1", 4_500),
        Err(AutomationError::DuplicateSuppressed)
    );

    // Deterministic jitter stays bounded in [0, max_jitter_ms].
    let jitter = JitterPolicy {
        max_jitter_ms: 60_000,
    };
    let j1 = compute_jitter_offset_ms(&jitter, &id("auto_1"), 1_000_000);
    let j1_again = compute_jitter_offset_ms(&jitter, &id("auto_1"), 1_000_000);
    assert_eq!(j1, j1_again);
    assert!(j1 <= 60_000);
    assert_eq!(
        compute_jitter_offset_ms(&JitterPolicy::default(), &id("auto_1"), 1_000_000),
        0
    );
}
