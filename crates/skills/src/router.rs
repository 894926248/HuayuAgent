use crate::error::SkillError;
use crate::experience::{ScoredLesson, render_experience_injection, select_top_n_lessons};
use crate::frontmatter::ParsedSkill;
use crate::glob_match::{match_path_glob, match_tool_pattern};
use huayu_agent_types::{ExperienceLesson, FrozenH0Policy, NormalizedRelPath, SkillId};
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, BTreeSet};

/// Default cap for injected L1 skills per turn.
pub const DEFAULT_MAX_MATCHED_SKILLS: usize = 3;
/// Default cap for injected L2 lessons (matches `.harness2/config.json`).
pub const DEFAULT_MAX_INJECTED_LESSONS: usize = 5;

/// Harness² 3-Layer classification.
#[derive(Clone, Copy, Debug, Eq, PartialEq, Hash, Ord, PartialOrd, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum HarnessLayer {
    /// Frozen red-zone core rules (`AGENTS.md`, `REVIEW.md`).
    H0Frozen,
    /// On-demand Markdown skill playbooks.
    L1Skill,
    /// Green-zone Loop-2 distilled lessons (`EXPERIENCE.md`).
    L2Experience,
}

/// Explanation for why a skill was selected by the router.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct MatchReason {
    pub matched_paths: Vec<String>,
    pub matched_tools: Vec<String>,
    pub matched_keywords: Vec<String>,
    pub always_on: bool,
}

/// Skill selected for on-demand injection into a prompt context.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct MatchedSkill {
    pub id: SkillId,
    pub name: String,
    pub layer: HarnessLayer,
    pub score: u32,
    pub priority: i32,
    pub reason: MatchReason,
    pub prompt_snippet: String,
    pub estimated_tokens: usize,
}

/// Caller request describing the active turn's context for Harness² routing.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct RouteRequest {
    pub target_paths: Vec<NormalizedRelPath>,
    pub active_tools: Vec<String>,
    pub task_keywords: Vec<String>,
    pub max_skills: usize,
    pub max_lessons: usize,
    pub token_budget: Option<usize>,
}

impl Default for RouteRequest {
    fn default() -> Self {
        Self {
            target_paths: Vec::new(),
            active_tools: Vec::new(),
            task_keywords: Vec::new(),
            max_skills: DEFAULT_MAX_MATCHED_SKILLS,
            max_lessons: DEFAULT_MAX_INJECTED_LESSONS,
            token_budget: None,
        }
    }
}

/// Output plan produced by the Harness² 3-Layer on-demand matching router.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct RoutePlan {
    /// Read-only `H₀` red-zone guard files that govern this session.
    pub h0_guards: Vec<NormalizedRelPath>,
    /// Ranked Top-N L1 skills matched for the current context.
    pub skills: Vec<MatchedSkill>,
    /// Ranked Top-N L2 green-zone lessons matched for the current context.
    pub lessons: Vec<ScoredLesson>,
    pub estimated_tokens: usize,
    pub dropped_skills: usize,
    pub dropped_lessons: usize,
}

impl RoutePlan {
    /// Formats the routed layers into a clean, bounded prompt context block.
    pub fn render_prompt_context(&self) -> String {
        let mut sections = Vec::new();

        if !self.h0_guards.is_empty() {
            let list = self
                .h0_guards
                .iter()
                .map(NormalizedRelPath::as_str)
                .collect::<Vec<_>>()
                .join(", ");
            sections.push(format!(
                "### Harness² H0 Guards (Immutable Red Zone)\nProtected read-only files: {list}"
            ));
        }

        if !self.skills.is_empty() {
            let mut block = String::from("### Harness² L1 Matched Skills (On-Demand)\n");
            for skill in &self.skills {
                block.push_str(&format!(
                    "\n#### {} ({})\n{}\n",
                    skill.name,
                    skill.id.as_str(),
                    skill.prompt_snippet
                ));
            }
            sections.push(block.trim_end().to_owned());
        }

        let exp = render_experience_injection(&self.lessons);
        if !exp.is_empty() {
            sections.push(exp.trim_end().to_owned());
        }

        sections.join("\n\n")
    }
}

/// In-memory registry of parsed Markdown skills with deterministic Harness² routing.
#[derive(Clone, Debug, Default)]
pub struct SkillRegistry {
    skills: BTreeMap<SkillId, ParsedSkill>,
}

impl SkillRegistry {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn len(&self) -> usize {
        self.skills.len()
    }

    pub fn is_empty(&self) -> bool {
        self.skills.is_empty()
    }

    pub fn register(&mut self, skill: ParsedSkill) -> Result<(), SkillError> {
        let id = skill.manifest.id.clone();
        if self.skills.contains_key(&id) {
            return Err(SkillError::DuplicateSkill(id));
        }
        self.skills.insert(id, skill);
        Ok(())
    }

    pub fn upsert(&mut self, skill: ParsedSkill) -> Option<ParsedSkill> {
        self.skills.insert(skill.manifest.id.clone(), skill)
    }

    pub fn get(&self, id: &SkillId) -> Option<&ParsedSkill> {
        self.skills.get(id)
    }

    pub fn remove(&mut self, id: &SkillId) -> Result<ParsedSkill, SkillError> {
        self.skills
            .remove(id)
            .ok_or_else(|| SkillError::NotFound(id.clone()))
    }

    pub fn set_enabled(&mut self, id: &SkillId, enabled: bool) -> Result<(), SkillError> {
        let skill = self
            .skills
            .get_mut(id)
            .ok_or_else(|| SkillError::NotFound(id.clone()))?;
        skill.manifest.enabled = enabled;
        Ok(())
    }

    pub fn list(&self) -> Vec<&ParsedSkill> {
        self.skills.values().collect()
    }

    pub fn list_enabled(&self) -> Vec<&ParsedSkill> {
        self.skills
            .values()
            .filter(|s| s.manifest.enabled)
            .collect()
    }

    /// Routes enabled skills and green-zone lessons on demand under `H₀` constraints.
    pub fn route(
        &self,
        request: &RouteRequest,
        h0_policy: &FrozenH0Policy,
        lessons: &[ExperienceLesson],
    ) -> RoutePlan {
        let lower_keywords: Vec<String> = request
            .task_keywords
            .iter()
            .map(|k| k.trim().to_ascii_lowercase())
            .filter(|k| !k.is_empty())
            .collect();

        let mut candidates: Vec<MatchedSkill> = Vec::new();
        for skill in self.skills.values() {
            if !skill.manifest.enabled {
                continue;
            }
            if let Some(matched) = score_skill(skill, request, &lower_keywords) {
                candidates.push(matched);
            }
        }

        candidates.sort_by(|a, b| {
            b.score
                .cmp(&a.score)
                .then_with(|| b.priority.cmp(&a.priority))
                .then_with(|| a.id.cmp(&b.id))
        });

        let total_candidates = candidates.len();
        let mut selected_skills = Vec::new();
        let mut used_tokens = 0usize;
        let budget = request.token_budget;

        for skill in candidates {
            if selected_skills.len() >= request.max_skills {
                break;
            }
            if let Some(max_tok) = budget
                && used_tokens.saturating_add(skill.estimated_tokens) > max_tok
            {
                continue;
            }
            used_tokens = used_tokens.saturating_add(skill.estimated_tokens);
            selected_skills.push(skill);
        }
        let dropped_skills = total_candidates.saturating_sub(selected_skills.len());

        let all_matching_lessons = select_top_n_lessons(
            lessons,
            &request.target_paths,
            &request.task_keywords,
            usize::MAX,
        );
        let total_matching_lessons = all_matching_lessons.len();
        let mut selected_lessons = Vec::new();
        for item in all_matching_lessons {
            if selected_lessons.len() >= request.max_lessons {
                break;
            }
            let lesson_tokens = estimate_lesson_tokens(&item);
            if let Some(max_tok) = budget
                && used_tokens.saturating_add(lesson_tokens) > max_tok
            {
                continue;
            }
            used_tokens = used_tokens.saturating_add(lesson_tokens);
            selected_lessons.push(item);
        }
        let dropped_lessons = total_matching_lessons.saturating_sub(selected_lessons.len());

        RoutePlan {
            h0_guards: h0_policy.files.clone(),
            skills: selected_skills,
            lessons: selected_lessons,
            estimated_tokens: used_tokens,
            dropped_skills,
            dropped_lessons,
        }
    }
}

fn score_skill(
    skill: &ParsedSkill,
    request: &RouteRequest,
    lower_keywords: &[String],
) -> Option<MatchedSkill> {
    let triggers = &skill.manifest.triggers;
    let mut score = 0u32;
    let mut matched_paths = BTreeSet::new();
    let mut matched_tools = BTreeSet::new();
    let mut matched_keywords = BTreeSet::new();

    if triggers.always {
        score = score.saturating_add(10);
    }

    for pattern in &triggers.paths {
        let mut best_for_pattern: Option<u32> = None;
        for target in &request.target_paths {
            let ts = target.as_str();
            if pattern == ts {
                best_for_pattern = Some(best_for_pattern.unwrap_or(0).max(120));
                matched_paths.insert(pattern.clone());
            } else if let Some(spec) = match_path_glob(pattern, ts) {
                let candidate_score = 70u32.saturating_add(spec.min(40));
                best_for_pattern = Some(best_for_pattern.unwrap_or(0).max(candidate_score));
                matched_paths.insert(pattern.clone());
            }
        }
        if let Some(s) = best_for_pattern {
            score = score.saturating_add(s);
        }
    }

    for tool_pat in &triggers.tools {
        let mut best_tool: Option<u32> = None;
        for active in &request.active_tools {
            if let Some(s) = match_tool_pattern(tool_pat, active) {
                best_tool = Some(best_tool.unwrap_or(0).max(s));
                matched_tools.insert(active.clone());
            }
        }
        if let Some(s) = best_tool {
            score = score.saturating_add(s);
        }
    }

    if !lower_keywords.is_empty() && !triggers.keywords.is_empty() {
        for kw_pat in &triggers.keywords {
            let kw_lower = kw_pat.to_ascii_lowercase();
            if lower_keywords
                .iter()
                .any(|q| q == &kw_lower || q.contains(&kw_lower))
                && matched_keywords.insert(kw_pat.clone())
            {
                score = score.saturating_add(20);
            }
        }
    }

    if score == 0 {
        return None;
    }

    let estimated_tokens = skill
        .manifest
        .max_tokens_hint
        .map(|v| v as usize)
        .unwrap_or_else(|| estimate_tokens(&skill.body));

    Some(MatchedSkill {
        id: skill.manifest.id.clone(),
        name: skill.manifest.name.clone(),
        layer: skill.manifest.layer,
        score,
        priority: skill.manifest.priority,
        reason: MatchReason {
            matched_paths: matched_paths.into_iter().collect(),
            matched_tools: matched_tools.into_iter().collect(),
            matched_keywords: matched_keywords.into_iter().collect(),
            always_on: triggers.always,
        },
        prompt_snippet: skill.body.clone(),
        estimated_tokens,
    })
}

fn estimate_tokens(text: &str) -> usize {
    // Conservative approximation: ~4 bytes per token, minimum 1 for non-empty text.
    if text.is_empty() {
        0
    } else {
        text.len().div_ceil(4)
    }
}

fn estimate_lesson_tokens(scored: &ScoredLesson) -> usize {
    let total_bytes = scored.lesson.id.as_str().len()
        + scored.lesson.block.len()
        + scored.lesson.fix.len()
        + scored.lesson.pass.len();
    total_bytes.div_ceil(4).max(1)
}
