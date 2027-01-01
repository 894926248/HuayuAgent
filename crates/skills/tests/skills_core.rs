use huayu_agent_skills::{
    HarnessLayer, HarnessZone, RouteRequest, SkillError, SkillRegistry, WriteActor,
    check_write_allowed, classify_zone, match_path_glob, parse_experience_json,
    parse_experience_markdown, parse_skill_document, select_top_n_lessons,
    validate_experience_lesson,
};
use huayu_agent_types::{ErrorCode, ExperienceLesson, FrozenH0Policy, NormalizedRelPath};
use std::num::NonZeroUsize;

fn h0_policy() -> FrozenH0Policy {
    FrozenH0Policy {
        max_bytes: NonZeroUsize::new(5120).unwrap(),
        files: vec!["AGENTS.md".parse().unwrap(), "REVIEW.md".parse().unwrap()],
    }
}

fn green_files() -> Vec<NormalizedRelPath> {
    vec![
        "references/EXPERIENCE.md".parse().unwrap(),
        "references/experience-library.json".parse().unwrap(),
    ]
}

#[test]
fn parses_markdown_frontmatter_with_flow_and_block_lists() {
    let doc = "\u{feff}---\r\n\
id: rust_l1_guard\r\n\
name: Rust L1 Guard\r\n\
description: >\r\n\
\x20\x20Enforce pure L1 domain boundaries\r\n\
\x20\x20without OS or DB dependencies.\r\n\
version: \"1.2.0\"\r\n\
priority: 15\r\n\
max_tokens: 120\r\n\
enabled: true\r\n\
paths: [\"crates/*/src/**/*.rs\", \"crates/artifacts/**\"]\r\n\
tools:\r\n\
\x20\x20- artifact.export\r\n\
\x20\x20- mcp.*\r\n\
keywords:\r\n\
\x20\x20- symlink\r\n\
\x20\x20- frontmatter\r\n\
tags: [l1, harness2]\r\n\
---\r\n\
# Rust L1 Rules\r\n\
\r\n\
Keep crates pure and deterministic.\r\n";

    let parsed = parse_skill_document(doc).unwrap();
    assert_eq!(parsed.manifest.id.as_str(), "rust_l1_guard");
    assert_eq!(parsed.manifest.name, "Rust L1 Guard");
    assert_eq!(
        parsed.manifest.description,
        "Enforce pure L1 domain boundaries without OS or DB dependencies."
    );
    assert_eq!(parsed.manifest.version, "1.2.0");
    assert_eq!(parsed.manifest.layer, HarnessLayer::L1Skill);
    assert_eq!(parsed.manifest.priority, 15);
    assert_eq!(parsed.manifest.max_tokens_hint, Some(120));
    assert!(parsed.manifest.enabled);
    assert_eq!(parsed.manifest.triggers.paths.len(), 2);
    assert_eq!(
        parsed.manifest.triggers.tools,
        vec!["artifact.export", "mcp.*"]
    );
    assert_eq!(
        parsed.manifest.triggers.keywords,
        vec!["symlink", "frontmatter"]
    );
    assert_eq!(parsed.manifest.tags, vec!["l1", "harness2"]);
    assert_eq!(parsed.manifest.content_hash.len(), 64);
    assert!(parsed.body.contains("Keep crates pure"));
}

#[test]
fn rejects_malformed_or_unsafe_skill_frontmatter() {
    assert_eq!(
        parse_skill_document("# No frontmatter"),
        Err(SkillError::MissingFrontmatter)
    );
    assert_eq!(
        parse_skill_document("---\nname: x\n"),
        Err(SkillError::UnterminatedFrontmatter)
    );
    assert!(matches!(
        parse_skill_document("---\nname: x\ndescription: d\nname: dup\n---\nbody"),
        Err(SkillError::InvalidFrontmatter(_))
    ));
    assert!(matches!(
        parse_skill_document("---\nname: x\ndescription: d\npaths: [\"../escape/**\"]\n---\nbody"),
        Err(SkillError::InvalidPath(_))
    ));
    assert!(matches!(
        parse_skill_document("---\nname: x\ndescription: d\npaths: [\"%2e%2e/a\"]\n---\nbody"),
        Err(SkillError::InvalidPath(_))
    ));
    assert!(matches!(
        parse_skill_document("---\nname: x\ndescription: d\n\tpriority: 1\n---\nbody"),
        Err(SkillError::InvalidFrontmatter(_))
    ));
}

#[test]
fn glob_matcher_supports_double_star_and_segment_wildcards() {
    assert!(match_path_glob("crates/**/src/*.rs", "crates/artifacts/src/lib.rs").is_some());
    assert!(match_path_glob("crates/**/lib.rs", "crates/lib.rs").is_some());
    assert!(match_path_glob("crates/skills/*.toml", "crates/skills/Cargo.toml").is_some());
    assert!(match_path_glob("crates/skills/*.toml", "crates/skills/src/lib.rs").is_none());
    let specific =
        match_path_glob("crates/artifacts/src/*.rs", "crates/artifacts/src/lib.rs").unwrap();
    let generic = match_path_glob("crates/**/*.rs", "crates/artifacts/src/lib.rs").unwrap();
    assert!(specific > generic);
}

#[test]
fn h0_red_zone_blocks_loop2_and_skill_importer_mutations() {
    let policy = h0_policy();
    let green = green_files();
    let agents: NormalizedRelPath = "AGENTS.md".parse().unwrap();
    let exp_md: NormalizedRelPath = "references/EXPERIENCE.md".parse().unwrap();
    let skill_md: NormalizedRelPath = "skills/rust_guard/SKILL.md".parse().unwrap();

    assert_eq!(
        classify_zone(&agents, &policy, &green),
        HarnessZone::H0RedZone
    );
    assert_eq!(
        classify_zone(&exp_md, &policy, &green),
        HarnessZone::L2GreenZone
    );
    assert_eq!(
        classify_zone(&skill_md, &policy, &green),
        HarnessZone::L1Skills
    );

    // Automated Loop-2 distiller and skill importer can NEVER mutate H0.
    for actor in [WriteActor::Loop2Distiller, WriteActor::SkillImporter] {
        let err = check_write_allowed(actor, &agents, 128, &policy, &green).unwrap_err();
        assert!(matches!(err, SkillError::H0RedZoneViolation { .. }));
        assert_eq!(err.error_code(), ErrorCode::PermissionDenied);
    }

    // Loop-2 can ONLY write green zone, not skills.
    assert_eq!(
        check_write_allowed(WriteActor::Loop2Distiller, &exp_md, 512, &policy, &green).unwrap(),
        HarnessZone::L2GreenZone
    );
    assert!(matches!(
        check_write_allowed(WriteActor::Loop2Distiller, &skill_md, 512, &policy, &green),
        Err(SkillError::ZoneWriteForbidden { .. })
    ));

    // Skill importer can write skills, not green zone.
    assert_eq!(
        check_write_allowed(WriteActor::SkillImporter, &skill_md, 512, &policy, &green).unwrap(),
        HarnessZone::L1Skills
    );
    assert!(matches!(
        check_write_allowed(WriteActor::SkillImporter, &exp_md, 512, &policy, &green),
        Err(SkillError::ZoneWriteForbidden { .. })
    ));

    // Even HumanAdmin is bound by H0 max_bytes budget.
    assert!(matches!(
        check_write_allowed(WriteActor::HumanAdmin, &agents, 5121, &policy, &green),
        Err(SkillError::H0BudgetExceeded {
            actual: 5121,
            max: 5120,
            ..
        })
    ));
    assert!(check_write_allowed(WriteActor::HumanAdmin, &agents, 4096, &policy, &green).is_ok());

    // Lesson referencing H0 red-zone path is rejected.
    let bad_lesson = ExperienceLesson {
        id: "les_bad".parse().unwrap(),
        paths: vec![agents],
        block: "tried editing H0".to_owned(),
        fix: "do not touch".to_owned(),
        pass: "blocked".to_owned(),
    };
    assert!(matches!(
        validate_experience_lesson(&bad_lesson, &policy),
        Err(SkillError::H0RedZoneViolation { .. })
    ));
}

#[test]
fn parses_experience_json_and_markdown_and_selects_top_n() {
    let policy = h0_policy();
    let json_raw = r#"{
        "schema_version": 2,
        "project_slug": "huayu-agent",
        "lessons": [
            {
                "id": "les_artifact_escape",
                "paths": ["crates/artifacts/src/path_guard.rs"],
                "block": "double percent-encoding bypassed naive .. check",
                "fix": "decode iteratively up to 4 passes before validation",
                "pass": "unit tests reject %252e%252e%252f"
            },
            {
                "id": "les_artifact_dir",
                "paths": ["crates/artifacts/src/index.rs"],
                "block": "unsorted query results broke snapshot tests",
                "fix": "sort by created_at_ms desc then id asc",
                "pass": "deterministic index list test green"
            },
            {
                "id": "les_unrelated",
                "paths": ["android/design-dawn/DawnControls.kt"],
                "block": "spring damping overshoot",
                "fix": "use cubic-bezier(.34,1.56,.64,1)",
                "pass": "visual check passed"
            }
        ]
    }"#;
    let lib = parse_experience_json(json_raw, &policy).unwrap();
    assert_eq!(lib.lessons.len(), 3);

    let targets = vec!["crates/artifacts/src/path_guard.rs".parse().unwrap()];
    let top1 = select_top_n_lessons(&lib.lessons, &targets, &["encoding".to_owned()], 1);
    assert_eq!(top1.len(), 1);
    assert_eq!(top1[0].lesson.id.as_str(), "les_artifact_escape");

    // Unrelated lesson is NOT injected even with high limit.
    let top5 = select_top_n_lessons(&lib.lessons, &targets, &[], 5);
    assert_eq!(top5.len(), 2);
    assert_eq!(top5[0].lesson.id.as_str(), "les_artifact_escape");
    assert_eq!(top5[1].lesson.id.as_str(), "les_artifact_dir");

    let md = "\
# Experience Log

## les_md_01
- **paths**: `crates/skills/src/frontmatter.rs`, `crates/skills/src/router.rs`
- **block**: tabs in frontmatter silently broke list parsing
- **fix**: reject tab indentation with InvalidFrontmatter
- **pass**: parser rejects tab test passed
";
    let parsed_md = parse_experience_markdown(md).unwrap();
    assert_eq!(parsed_md.len(), 1);
    assert_eq!(parsed_md[0].id.as_str(), "les_md_01");
    assert_eq!(parsed_md[0].paths.len(), 2);
}

#[test]
fn harness2_router_matches_top_n_on_demand_and_respects_disabled_and_budget() {
    let mut registry = SkillRegistry::new();
    let skill_artifact = parse_skill_document(
        "---\nid: skill_artifact\nname: Artifact Security\ndescription: Path guard rules\npriority: 10\npaths: [\"crates/artifacts/**\"]\ntools: [\"artifact.*\"]\nkeywords: [\"escape\"]\n---\nBlock traversal and symlink escapes.",
    )
    .unwrap();
    let skill_skills = parse_skill_document(
        "---\nid: skill_skills\nname: Skills Router\ndescription: Harness2 routing\npriority: 5\npaths: [\"crates/skills/**\"]\ntools: [\"skill.import\"]\n---\nMatch skills on demand.",
    )
    .unwrap();
    let skill_disabled = parse_skill_document(
        "---\nid: skill_disabled\nname: Disabled Skill\ndescription: Must not load\nenabled: false\npaths: [\"crates/artifacts/**\"]\n---\nShould never appear.",
    )
    .unwrap();
    let skill_general = parse_skill_document(
        "---\nid: skill_general\nname: General Rust\ndescription: General Rust checks\npaths: [\"crates/**/*.rs\"]\n---\nRun rustfmt and clippy.",
    )
    .unwrap();
    let skill_unrelated = parse_skill_document(
        "---\nid: skill_android\nname: Android UI\ndescription: DawnUI rules\npaths: [\"android/**\"]\n---\nUse DawnControls.",
    )
    .unwrap();

    for s in [
        skill_artifact,
        skill_skills,
        skill_disabled,
        skill_general,
        skill_unrelated,
    ] {
        registry.register(s).unwrap();
    }

    let lessons = vec![
        ExperienceLesson {
            id: "les_1".parse().unwrap(),
            paths: vec!["crates/artifacts/src/path_guard.rs".parse().unwrap()],
            block: "symlink escape bypassed leaf check".to_owned(),
            fix: "inspect every prefix segment".to_owned(),
            pass: "dir symlink test green".to_owned(),
        },
        ExperienceLesson {
            id: "les_2".parse().unwrap(),
            paths: vec!["crates/artifacts/src/metadata.rs".parse().unwrap()],
            block: "diff header accepted parent traversal".to_owned(),
            fix: "validate diff paths through path_guard".to_owned(),
            pass: "malicious diff test green".to_owned(),
        },
        ExperienceLesson {
            id: "les_3".parse().unwrap(),
            paths: vec!["android/app/Main.kt".parse().unwrap()],
            block: "main thread io".to_owned(),
            fix: "move off main thread".to_owned(),
            pass: "verified".to_owned(),
        },
    ];

    let plan = registry.route(
        &RouteRequest {
            target_paths: vec!["crates/artifacts/src/path_guard.rs".parse().unwrap()],
            active_tools: vec!["artifact.export".to_owned()],
            task_keywords: vec!["escape".to_owned()],
            max_skills: 2,
            max_lessons: 1,
            token_budget: None,
        },
        &h0_policy(),
        &lessons,
    );

    assert_eq!(plan.h0_guards.len(), 2);
    assert_eq!(plan.skills.len(), 2);
    assert_eq!(plan.skills[0].id.as_str(), "skill_artifact");
    assert_eq!(plan.skills[1].id.as_str(), "skill_general");
    assert_eq!(plan.lessons.len(), 1);
    assert_eq!(plan.lessons[0].lesson.id.as_str(), "les_1");
    assert_eq!(plan.dropped_lessons, 1);

    let rendered = plan.render_prompt_context();
    assert!(rendered.contains("Harness² H0 Guards"));
    assert!(rendered.contains("AGENTS.md"));
    assert!(rendered.contains("skill_artifact"));
    assert!(rendered.contains("les_1"));
    assert!(!rendered.contains("skill_disabled"));
    assert!(!rendered.contains("skill_android"));
    assert!(!rendered.contains("les_3"));

    // Token budget strictly caps injected skills and lessons.
    let tight = registry.route(
        &RouteRequest {
            target_paths: vec!["crates/artifacts/src/path_guard.rs".parse().unwrap()],
            active_tools: vec!["artifact.export".to_owned()],
            task_keywords: vec!["escape".to_owned()],
            max_skills: 5,
            max_lessons: 5,
            token_budget: Some(12),
        },
        &h0_policy(),
        &lessons,
    );
    assert!(tight.estimated_tokens <= 12);
    assert!(tight.skills.len() <= 1);
    assert!(tight.dropped_skills >= 1);
}
