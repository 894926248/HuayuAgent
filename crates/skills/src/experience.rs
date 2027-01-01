use crate::error::SkillError;
use crate::guard::validate_experience_lesson;
use huayu_agent_types::{ExperienceLesson, FrozenH0Policy, LessonId, NormalizedRelPath};
use serde::{Deserialize, Serialize};
use std::collections::BTreeSet;

/// Current schema version for `references/experience-library.json`.
pub const EXPERIENCE_SCHEMA_VERSION: u16 = 2;

/// Parsed representation of the Harness² Loop-2 green-zone JSON library.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct ExperienceLibrary {
    pub schema_version: u16,
    pub project_slug: String,
    #[serde(default)]
    pub lessons: Vec<ExperienceLesson>,
}

/// Structured lesson section parsed from `references/EXPERIENCE.md`.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct MarkdownLesson {
    pub id: LessonId,
    pub paths: Vec<NormalizedRelPath>,
    pub block: String,
    pub fix: String,
    pub pass: String,
}

impl From<MarkdownLesson> for ExperienceLesson {
    fn from(value: MarkdownLesson) -> Self {
        Self {
            id: value.id,
            paths: value.paths,
            block: value.block,
            fix: value.fix,
            pass: value.pass,
        }
    }
}

/// Green-zone lesson paired with its relevance score and matched paths.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct ScoredLesson {
    pub lesson: ExperienceLesson,
    pub score: u32,
    pub matched_paths: Vec<String>,
}

/// Parses and validates `references/experience-library.json`.
pub fn parse_experience_json(
    raw: &str,
    policy: &FrozenH0Policy,
) -> Result<ExperienceLibrary, SkillError> {
    let lib: ExperienceLibrary = serde_json::from_str(raw)
        .map_err(|_| SkillError::InvalidExperienceLibrary("malformed experience json"))?;
    if lib.schema_version != EXPERIENCE_SCHEMA_VERSION {
        return Err(SkillError::InvalidExperienceLibrary(
            "unsupported experience library schema_version",
        ));
    }
    if lib.project_slug.trim().is_empty() {
        return Err(SkillError::InvalidExperienceLibrary("empty project_slug"));
    }
    for lesson in &lib.lessons {
        validate_experience_lesson(lesson, policy)?;
    }
    Ok(lib)
}

/// Parses structured `## <lesson_id>` entries from `references/EXPERIENCE.md`.
///
/// Expected per-entry bullet format:
/// - `paths: a/b.rs, c/d.rs`
/// - `block: ...`
/// - `fix: ...`
/// - `pass: ...`
pub fn parse_experience_markdown(raw: &str) -> Result<Vec<MarkdownLesson>, SkillError> {
    let cleaned = raw.strip_prefix('\u{feff}').unwrap_or(raw);
    let mut lessons = Vec::new();
    let mut current_id: Option<LessonId> = None;
    let mut paths: Vec<NormalizedRelPath> = Vec::new();
    let mut block: Option<String> = None;
    let mut fix: Option<String> = None;
    let mut pass: Option<String> = None;

    let flush = |out: &mut Vec<MarkdownLesson>,
                 id_slot: &mut Option<LessonId>,
                 paths_slot: &mut Vec<NormalizedRelPath>,
                 block_slot: &mut Option<String>,
                 fix_slot: &mut Option<String>,
                 pass_slot: &mut Option<String>|
     -> Result<(), SkillError> {
        let Some(id) = id_slot.take() else {
            return Ok(());
        };
        let b = block_slot
            .take()
            .filter(|s| !s.trim().is_empty())
            .ok_or(SkillError::InvalidLesson("markdown lesson missing block"))?;
        let f = fix_slot
            .take()
            .filter(|s| !s.trim().is_empty())
            .ok_or(SkillError::InvalidLesson("markdown lesson missing fix"))?;
        let p = pass_slot
            .take()
            .filter(|s| !s.trim().is_empty())
            .ok_or(SkillError::InvalidLesson("markdown lesson missing pass"))?;
        if paths_slot.is_empty() {
            return Err(SkillError::InvalidLesson("markdown lesson missing paths"));
        }
        out.push(MarkdownLesson {
            id,
            paths: std::mem::take(paths_slot),
            block: b,
            fix: f,
            pass: p,
        });
        Ok(())
    };

    for raw_line in cleaned.lines() {
        let line = raw_line.trim();
        if let Some(heading) = line.strip_prefix("## ") {
            flush(
                &mut lessons,
                &mut current_id,
                &mut paths,
                &mut block,
                &mut fix,
                &mut pass,
            )?;
            let id_token = heading.split_whitespace().next().unwrap_or("");
            let id = id_token
                .parse::<LessonId>()
                .map_err(|_| SkillError::InvalidLesson("invalid markdown lesson heading id"))?;
            current_id = Some(id);
            continue;
        }
        if current_id.is_none() {
            continue;
        }
        if let Some(bullet) = line.strip_prefix("- ") {
            if let Some(val) = strip_field(bullet, "paths") {
                for raw_path in val.split(',') {
                    let trimmed = raw_path.trim().trim_matches('`');
                    if trimmed.is_empty() {
                        continue;
                    }
                    let parsed = trimmed.parse::<NormalizedRelPath>().map_err(|_| {
                        SkillError::InvalidPath("invalid path in experience markdown")
                    })?;
                    paths.push(parsed);
                }
            } else if let Some(val) = strip_field(bullet, "block") {
                block = Some(val.to_owned());
            } else if let Some(val) = strip_field(bullet, "fix") {
                fix = Some(val.to_owned());
            } else if let Some(val) = strip_field(bullet, "pass") {
                pass = Some(val.to_owned());
            }
        }
    }

    flush(
        &mut lessons,
        &mut current_id,
        &mut paths,
        &mut block,
        &mut fix,
        &mut pass,
    )?;

    Ok(lessons)
}

fn strip_field<'a>(bullet: &'a str, name: &str) -> Option<&'a str> {
    let lower = bullet.to_ascii_lowercase();
    let plain = format!("{name}:");
    if lower.starts_with(&plain) {
        return Some(bullet[plain.len()..].trim());
    }
    let bold = format!("**{name}**:");
    if lower.starts_with(&bold) {
        return Some(bullet[bold.len()..].trim());
    }
    None
}

/// Selects the Top-N most relevant green-zone lessons for the current paths and task keywords.
///
/// Only strictly matching lessons (`score > 0`) are returned; ties break deterministically
/// by `lesson.id` ascending.
pub fn select_top_n_lessons(
    lessons: &[ExperienceLesson],
    target_paths: &[NormalizedRelPath],
    keywords: &[String],
    max_lessons: usize,
) -> Vec<ScoredLesson> {
    if max_lessons == 0 || lessons.is_empty() {
        return Vec::new();
    }

    let lower_keywords: Vec<String> = keywords
        .iter()
        .map(|k| k.trim().to_ascii_lowercase())
        .filter(|k| !k.is_empty())
        .collect();

    let mut scored: Vec<ScoredLesson> = Vec::new();
    for lesson in lessons {
        let mut score = 0u32;
        let mut matched_paths = BTreeSet::new();

        for lpath in &lesson.paths {
            let ls = lpath.as_str();
            let ldir = parent_dir(ls);
            let lfile = filename(ls);

            for tpath in target_paths {
                let ts = tpath.as_str();
                if ls == ts {
                    score = score.saturating_add(100);
                    matched_paths.insert(ls.to_owned());
                } else if !ldir.is_empty() && ts.starts_with(&format!("{ldir}/")) {
                    score = score.saturating_add(40);
                    matched_paths.insert(ls.to_owned());
                } else if ts.starts_with(&format!("{ls}/")) {
                    score = score.saturating_add(50);
                    matched_paths.insert(ls.to_owned());
                } else if !lfile.is_empty() && lfile == filename(ts) {
                    score = score.saturating_add(25);
                    matched_paths.insert(ls.to_owned());
                }
            }
        }

        if !lower_keywords.is_empty() {
            let haystack = format!(
                "{} {} {}",
                lesson.block.to_ascii_lowercase(),
                lesson.fix.to_ascii_lowercase(),
                lesson.pass.to_ascii_lowercase()
            );
            let mut matched_kw = BTreeSet::new();
            for kw in &lower_keywords {
                if haystack.contains(kw.as_str()) && matched_kw.insert(kw.as_str()) {
                    score = score.saturating_add(10);
                }
            }
        }

        if score > 0 {
            scored.push(ScoredLesson {
                lesson: lesson.clone(),
                score,
                matched_paths: matched_paths.into_iter().collect(),
            });
        }
    }

    scored.sort_by(|a, b| {
        b.score
            .cmp(&a.score)
            .then_with(|| a.lesson.id.cmp(&b.lesson.id))
    });
    scored.truncate(max_lessons);
    scored
}

/// Renders selected Loop-2 green-zone lessons into a concise prompt-injection Markdown block.
pub fn render_experience_injection(selected: &[ScoredLesson]) -> String {
    if selected.is_empty() {
        return String::new();
    }
    let mut out = String::from("### Harness² Loop-2 Lessons (Green Zone · Read-Only Injection)\n");
    for item in selected {
        let paths = item
            .lesson
            .paths
            .iter()
            .map(NormalizedRelPath::as_str)
            .collect::<Vec<_>>()
            .join(", ");
        out.push_str(&format!(
            "- [{}] ({}) BLOCK: {} | FIX: {} | PASS: {}\n",
            item.lesson.id.as_str(),
            paths,
            item.lesson.block.trim(),
            item.lesson.fix.trim(),
            item.lesson.pass.trim(),
        ));
    }
    out
}

fn parent_dir(path: &str) -> &str {
    match path.rsplit_once('/') {
        Some((dir, _)) => dir,
        None => "",
    }
}

fn filename(path: &str) -> &str {
    match path.rsplit_once('/') {
        Some((_, file)) => file,
        None => path,
    }
}
