use crate::error::SkillError;
use huayu_agent_types::{ExperienceLesson, FrozenH0Policy, NormalizedRelPath};

/// Logical Harness² 3-Layer ownership zone for a repository path.
#[derive(Clone, Copy, Debug, Eq, PartialEq, Hash)]
pub enum HarnessZone {
    /// Layer 0 frozen core (`AGENTS.md`, `REVIEW.md`).
    H0RedZone,
    /// Layer 1 on-demand Markdown skills (`skills/...`).
    L1Skills,
    /// Layer 2 green-zone experience library (`references/EXPERIENCE.md`, `experience-library.json`).
    L2GreenZone,
    /// Regular workspace path outside Harness² control files.
    Other,
}

impl HarnessZone {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::H0RedZone => "h0_red_zone",
            Self::L1Skills => "l1_skills",
            Self::L2GreenZone => "l2_green_zone",
            Self::Other => "other",
        }
    }
}

/// Actor attempting to mutate a Harness²-managed path.
#[derive(Clone, Copy, Debug, Eq, PartialEq, Hash)]
pub enum WriteActor {
    /// Loop-2 self-improvement distiller: may ONLY write to `L2GreenZone`.
    Loop2Distiller,
    /// Skill importer: may write to `L1Skills` only.
    SkillImporter,
    /// Explicit human administrator: allowed in all zones, still bound by H0 byte budget.
    HumanAdmin,
}

impl WriteActor {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Loop2Distiller => "loop2_distiller",
            Self::SkillImporter => "skill_importer",
            Self::HumanAdmin => "human_admin",
        }
    }
}

/// Classifies a normalized repository path into its Harness² governance zone.
pub fn classify_zone(
    path: &NormalizedRelPath,
    policy: &FrozenH0Policy,
    green_zone_files: &[NormalizedRelPath],
) -> HarnessZone {
    if policy.protects(path) {
        return HarnessZone::H0RedZone;
    }
    if green_zone_files.iter().any(|g| g == path) {
        return HarnessZone::L2GreenZone;
    }
    if path.as_str().starts_with("skills/") {
        return HarnessZone::L1Skills;
    }
    HarnessZone::Other
}

/// Checks whether `byte_len` stays within the `H₀` red-zone byte budget.
pub fn check_h0_budget(
    path: &NormalizedRelPath,
    byte_len: usize,
    policy: &FrozenH0Policy,
) -> Result<(), SkillError> {
    if policy.protects(path) {
        let max = policy.max_bytes.get();
        if byte_len > max {
            return Err(SkillError::H0BudgetExceeded {
                path: path.as_str().to_owned(),
                actual: byte_len,
                max,
            });
        }
    }
    Ok(())
}

/// Enforces Harness² zone isolation before any mutation occurs.
///
/// - Automated actors (`Loop2Distiller`, `SkillImporter`) are unconditionally blocked
///   from mutating `H₀` red-zone files (`AGENTS.md`, `REVIEW.md`).
/// - `Loop2Distiller` may ONLY mutate configured `L2GreenZone` files.
/// - `SkillImporter` may ONLY mutate `L1Skills` files.
/// - Even `HumanAdmin` mutations to `H₀` must respect `policy.max_bytes`.
pub fn check_write_allowed(
    actor: WriteActor,
    path: &NormalizedRelPath,
    content_len: usize,
    policy: &FrozenH0Policy,
    green_zone_files: &[NormalizedRelPath],
) -> Result<HarnessZone, SkillError> {
    let zone = classify_zone(path, policy, green_zone_files);

    match (actor, zone) {
        (WriteActor::HumanAdmin, HarnessZone::H0RedZone) => {
            check_h0_budget(path, content_len, policy)?;
            Ok(zone)
        }
        (WriteActor::HumanAdmin, _) => Ok(zone),
        (WriteActor::Loop2Distiller | WriteActor::SkillImporter, HarnessZone::H0RedZone) => {
            Err(SkillError::H0RedZoneViolation {
                path: path.as_str().to_owned(),
            })
        }
        (WriteActor::Loop2Distiller, HarnessZone::L2GreenZone) => Ok(zone),
        (WriteActor::SkillImporter, HarnessZone::L1Skills) => Ok(zone),
        (other_actor, other_zone) => Err(SkillError::ZoneWriteForbidden {
            actor: other_actor.as_str(),
            zone: other_zone.as_str(),
        }),
    }
}

/// Validates a Loop-2 distilled lesson records a complete `BLOCK -> fix -> PASS` cycle.
pub fn validate_experience_lesson(
    lesson: &ExperienceLesson,
    policy: &FrozenH0Policy,
) -> Result<(), SkillError> {
    if lesson.paths.is_empty() {
        return Err(SkillError::InvalidLesson(
            "lesson must reference at least one path",
        ));
    }
    if lesson.block.trim().is_empty() {
        return Err(SkillError::InvalidLesson(
            "lesson block summary cannot be empty",
        ));
    }
    if lesson.fix.trim().is_empty() {
        return Err(SkillError::InvalidLesson(
            "lesson fix summary cannot be empty",
        ));
    }
    if lesson.pass.trim().is_empty() {
        return Err(SkillError::InvalidLesson(
            "lesson pass evidence cannot be empty",
        ));
    }
    // Loop-2 lessons may not claim to patch H0 red-zone files directly.
    if lesson.paths.iter().any(|p| policy.protects(p)) {
        return Err(SkillError::H0RedZoneViolation {
            path: lesson
                .paths
                .iter()
                .find(|p| policy.protects(p))
                .map(|p| p.as_str().to_owned())
                .unwrap_or_default(),
        });
    }
    Ok(())
}
