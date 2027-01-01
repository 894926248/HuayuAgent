use crate::model::{
    BackoffPolicy, DedupEntry, DedupPolicy, JitterPolicy, NotifyCondition, ScriptExecutionResult,
};
use huayu_agent_types::AutomationId;

/// Evaluates whether a `ScriptThenNotify` script result should wake the model.
pub fn should_notify_model(condition: &NotifyCondition, result: &ScriptExecutionResult) -> bool {
    match condition {
        NotifyCondition::Always => true,
        NotifyCondition::NonZeroExit => result.timed_out || result.exit_code != 0,
        NotifyCondition::TimedOut => result.timed_out,
        NotifyCondition::StdoutContains {
            keyword,
            case_insensitive,
        } => contains_keyword(&result.stdout, keyword, *case_insensitive),
        NotifyCondition::StderrContains {
            keyword,
            case_insensitive,
        } => contains_keyword(&result.stderr, keyword, *case_insensitive),
        NotifyCondition::OutputContains {
            keyword,
            case_insensitive,
        } => {
            contains_keyword(&result.stdout, keyword, *case_insensitive)
                || contains_keyword(&result.stderr, keyword, *case_insensitive)
        }
        NotifyCondition::NonZeroOrContains {
            keyword,
            case_insensitive,
        } => {
            result.timed_out
                || result.exit_code != 0
                || contains_keyword(&result.stdout, keyword, *case_insensitive)
                || contains_keyword(&result.stderr, keyword, *case_insensitive)
        }
        NotifyCondition::AnyOf { conditions } => conditions
            .iter()
            .any(|child| should_notify_model(child, result)),
        NotifyCondition::AllOf { conditions } => conditions
            .iter()
            .all(|child| should_notify_model(child, result)),
    }
}

fn contains_keyword(haystack: &str, needle: &str, case_insensitive: bool) -> bool {
    if case_insensitive {
        haystack.to_lowercase().contains(&needle.to_lowercase())
    } else {
        haystack.contains(needle)
    }
}

/// Renders a prompt template with optional script execution result placeholders.
///
/// Supported placeholders: `{{exit_code}}`, `{{stdout}}`, `{{stderr}}`,
/// `{{timed_out}}`, `{{duration_ms}}`.
pub fn render_prompt_template(template: &str, result: Option<&ScriptExecutionResult>) -> String {
    let Some(res) = result else {
        return template.to_owned();
    };
    template
        .replace("{{exit_code}}", &res.exit_code.to_string())
        .replace("{{stdout}}", &res.stdout)
        .replace("{{stderr}}", &res.stderr)
        .replace(
            "{{timed_out}}",
            if res.timed_out { "true" } else { "false" },
        )
        .replace("{{duration_ms}}", &res.duration_ms.to_string())
}

/// Checks and records `key` in the bounded deduplication ledger.
///
/// Returns `true` if the key is fresh and was recorded; `false` if suppressed
/// because the same key appeared within `policy.window_ms`.
pub fn check_and_record_dedup(
    entries: &mut Vec<DedupEntry>,
    policy: &DedupPolicy,
    key: &str,
    now_ms: i64,
) -> bool {
    if policy.window_ms == 0 {
        return true;
    }

    let cutoff_ms = now_ms.saturating_sub(i64::try_from(policy.window_ms).unwrap_or(i64::MAX));
    entries.retain(|entry| entry.recorded_at_ms > cutoff_ms);

    if entries.iter().any(|entry| entry.key == key) {
        return false;
    }

    while entries.len() >= policy.max_entries {
        entries.remove(0);
    }
    entries.push(DedupEntry {
        key: key.to_owned(),
        recorded_at_ms: now_ms,
    });
    true
}

/// Computes bounded exponential backoff delay (in milliseconds) after
/// `consecutive_failures` failed attempts (`1`-based).
pub fn compute_backoff_delay_ms(policy: &BackoffPolicy, consecutive_failures: u32) -> u64 {
    if consecutive_failures <= 1 {
        return policy.initial_delay_ms.min(policy.max_delay_ms);
    }

    let mut delay = policy.initial_delay_ms;
    let multiplier = u64::from(policy.multiplier.max(1));
    for _ in 1..consecutive_failures {
        delay = delay.saturating_mul(multiplier);
        if delay >= policy.max_delay_ms {
            return policy.max_delay_ms;
        }
    }
    delay.min(policy.max_delay_ms)
}

/// Computes a deterministic non-negative stagger offset within `[0, max_jitter_ms]`
/// using FNV-1a over `(automation_id, base_wake_ms)`.
pub fn compute_jitter_offset_ms(
    policy: &JitterPolicy,
    automation_id: &AutomationId,
    base_wake_ms: i64,
) -> u64 {
    if policy.max_jitter_ms == 0 {
        return 0;
    }

    const FNV_OFFSET_BASIS: u64 = 0xcbf2_9ce4_8422_2325;
    const FNV_PRIME: u64 = 0x0000_0100_0000_01b3;

    let mut hash = FNV_OFFSET_BASIS;
    for byte in automation_id.as_str().bytes() {
        hash ^= u64::from(byte);
        hash = hash.wrapping_mul(FNV_PRIME);
    }
    for byte in base_wake_ms.to_le_bytes() {
        hash ^= u64::from(byte);
        hash = hash.wrapping_mul(FNV_PRIME);
    }

    match policy.max_jitter_ms.checked_add(1) {
        Some(span) => hash % span,
        None => hash,
    }
}
