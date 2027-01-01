#![forbid(unsafe_code)]
#![warn(missing_debug_implementations, unreachable_pub)]
//! Pure L1 domain core for Markdown Skills and Harness² 3-Layer routing.
//!
//! Covers:
//! - Strict YAML-subset Markdown Frontmatter parsing and content hashing.
//! - Linear-time (ReDoS-free) path and tool glob matching.
//! - Harness² `H₀` red-zone immutability & byte-budget protection.
//! - Loop-2 green-zone `EXPERIENCE.md` / `experience-library.json` Top-N lesson injection.
//! - On-demand 3-Layer matching router combining `H₀` guards, L1 skills, and L2 lessons.

mod error;
mod experience;
mod frontmatter;
mod glob_match;
mod guard;
mod router;

pub use error::SkillError;
pub use experience::{
    EXPERIENCE_SCHEMA_VERSION, ExperienceLibrary, MarkdownLesson, ScoredLesson,
    parse_experience_json, parse_experience_markdown, render_experience_injection,
    select_top_n_lessons,
};
pub use frontmatter::{
    MAX_FRONTMATTER_BYTES, MAX_SKILL_BODY_BYTES, ParsedSkill, SkillManifest, SkillTriggers,
    parse_skill_document, parse_skill_document_with_id,
};
pub use glob_match::{match_path_glob, match_tool_pattern, validate_glob_pattern};
pub use guard::{
    HarnessZone, WriteActor, check_h0_budget, check_write_allowed, classify_zone,
    validate_experience_lesson,
};
pub use router::{
    DEFAULT_MAX_INJECTED_LESSONS, DEFAULT_MAX_MATCHED_SKILLS, HarnessLayer, MatchReason,
    MatchedSkill, RoutePlan, RouteRequest, SkillRegistry,
};
