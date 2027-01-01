//! No network probes or HOME inspection. Only the trusted request executor may
//! report an outcome. A switch affects the next invocation, never retries a 401.
use crate::{ErrorCode::*, Result};
use huayu_agent_types::ScopeId;
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

#[derive(Serialize)]
pub(crate) struct Installer {
    pub id: &'static str,
    official: &'static str,
    package: Option<&'static str>,
}
// Declarative metadata only. No shell interpolation, download or bundled executable.
pub(crate) const INSTALLERS: &[Installer] = &[
    Installer {
        id: "agy",
        official: "https://antigravity.google/cli",
        package: None,
    },
    Installer {
        id: "codex",
        official: "https://developers.openai.com/codex/cli/",
        package: Some("@openai/codex"),
    },
    Installer {
        id: "claude",
        official: "https://claude.ai/install.sh",
        package: None,
    },
    Installer {
        id: "gemini",
        official: "https://geminicli.com/",
        package: Some("@google/gemini-cli"),
    },
    Installer {
        id: "opencode",
        official: "https://opencode.ai/install",
        package: None,
    },
];
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct QuotaSummary {
    pub remaining: u64,
    pub reset_at_ms: Option<i64>,
}
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "status", rename_all = "snake_case")]
pub enum AccountOutcome {
    Success { quota: Option<QuotaSummary> },
    RateLimited { retry_at_ms: i64 },
    Unauthorized,
    QuotaExhausted { reset_at_ms: Option<i64> },
}
#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct Profile {
    cli: ScopeId,
    home_ref: ScopeId,
    auto_switch_account: bool,
    outcome: Option<AccountOutcome>,
}
impl Profile {
    fn available(&self, now: i64) -> bool {
        match &self.outcome {
            None => true,
            Some(
                AccountOutcome::Success {
                    quota:
                        Some(QuotaSummary {
                            remaining: 0,
                            reset_at_ms,
                        }),
                }
                | AccountOutcome::QuotaExhausted { reset_at_ms },
            ) => reset_at_ms.is_some_and(|t| t <= now),
            Some(AccountOutcome::Success { .. }) => true,
            Some(AccountOutcome::RateLimited { retry_at_ms }) => *retry_at_ms <= now,
            Some(AccountOutcome::Unauthorized) => false,
        }
    }
}
#[derive(Default, Serialize, Deserialize)]
pub(crate) struct Accounts {
    profiles: BTreeMap<ScopeId, Profile>,
    active: BTreeMap<ScopeId, ScopeId>,
}
impl Accounts {
    pub(crate) fn upsert(
        &mut self,
        alias: ScopeId,
        cli: ScopeId,
        home_ref: ScopeId,
        auto_switch_account: bool,
    ) -> Result<()> {
        if self
            .profiles
            .iter()
            .any(|(a, p)| a != &alias && p.home_ref == home_ref)
        {
            return Err(InvalidArgument);
        }
        if let Some(old) = self.profiles.get_mut(&alias) {
            if old.cli != cli || old.home_ref != home_ref {
                return Err(InvalidStateTransition);
            }
            old.auto_switch_account = auto_switch_account;
        } else {
            self.active
                .entry(cli.clone())
                .or_insert_with(|| alias.clone());
            self.profiles.insert(
                alias,
                Profile {
                    cli,
                    home_ref,
                    auto_switch_account,
                    outcome: None,
                },
            );
        }
        Ok(())
    }
    pub(crate) fn switch(&mut self, alias: &ScopeId, now: i64) -> Result<()> {
        let p = self.profiles.get(alias).ok_or(NotFound)?;
        if !p.available(now) {
            return Err(InvalidStateTransition);
        }
        self.active.insert(p.cli.clone(), alias.clone());
        Ok(())
    }
    pub(crate) fn quota(&self, alias: &ScopeId) -> Result<&Option<AccountOutcome>> {
        Ok(&self.profiles.get(alias).ok_or(NotFound)?.outcome)
    }
    pub(crate) fn observe(
        &mut self,
        alias: &ScopeId,
        outcome: AccountOutcome,
        now: i64,
    ) -> Result<Option<ScopeId>> {
        let p = self.profiles.get_mut(alias).ok_or(NotFound)?;
        if matches!(outcome, AccountOutcome::RateLimited { retry_at_ms } if retry_at_ms <= now) {
            return Err(InvalidArgument);
        }
        p.outcome = Some(outcome);
        if !p.auto_switch_account || p.available(now) || self.active.get(&p.cli) != Some(alias) {
            return Ok(None);
        }
        let cli = p.cli.clone();
        let next = self
            .profiles
            .iter()
            .filter(|(_, p)| p.cli == cli && p.available(now))
            // Prefer confirmed healthy profiles, then untried ones, then expired cooldowns.
            .min_by_key(|(a, p)| {
                let rank = match &p.outcome {
                    Some(AccountOutcome::Success { quota: Some(q) }) if q.remaining == 0 => 2,
                    Some(AccountOutcome::Success { .. }) => 0,
                    None => 1,
                    Some(_) => 2,
                };
                (rank, *a <= alias, *a)
            })
            .map(|(a, _)| a.clone());
        if let Some(id) = &next {
            self.active.insert(cli, id.clone());
        }
        Ok(next)
    }
}
