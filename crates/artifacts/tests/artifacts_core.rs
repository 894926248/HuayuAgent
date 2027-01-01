use huayu_agent_artifacts::{
    ArtifactError, ArtifactIndex, ArtifactKind, ArtifactMeta, ArtifactOrigin, ArtifactQuery,
    ArtifactRecord, DEFAULT_MAX_SYMLINK_HOPS, ExportRequest, ImageFormat, InMemoryLinkInspector,
    PathRejectReason, RetentionPolicy, Sha256Digest, SymlinkPolicy, artifact_storage_path,
    extract_code_meta, extract_markdown_meta, inspect_image_meta, parse_unified_diff, plan_cleanup,
    plan_export, sanitize_export_filename, sha256_bytes, validate_safe_rel_path,
    verify_no_symlink_escape,
};
use huayu_agent_types::{ArtifactId, ErrorCode, NormalizedRelPath, RunId};

fn sample_record(
    id: &str,
    run: &str,
    path: &str,
    kind: ArtifactKind,
    bytes: &[u8],
    ts: i64,
) -> ArtifactRecord {
    let rel_path = validate_safe_rel_path(path).unwrap();
    ArtifactRecord {
        schema_version: 1,
        id: id.parse::<ArtifactId>().unwrap(),
        kind,
        rel_path,
        display_name: path.rsplit('/').next().unwrap().to_owned(),
        mime_type: "text/plain".to_owned(),
        size_bytes: bytes.len() as u64,
        sha256: sha256_bytes(bytes),
        origin: ArtifactOrigin {
            run_id: run.parse::<RunId>().unwrap(),
            chat_id: None,
            bot_id: None,
            tool_call_id: None,
        },
        created_at_ms: ts,
        pinned: false,
        meta: ArtifactMeta::Generic {
            mime_type: "text/plain".to_owned(),
        },
        tags: vec!["wave2".to_owned()],
    }
}

#[test]
fn rejects_dotdot_absolute_backslash_and_reserved_paths() {
    let cases = [
        ("", PathRejectReason::Empty),
        ("/etc/passwd", PathRejectReason::AbsolutePath),
        ("C:/Windows/win.ini", PathRejectReason::DriveOrColon),
        ("foo:ads", PathRejectReason::DriveOrColon),
        ("a\\b\\c", PathRejectReason::Backslash),
        ("../secret", PathRejectReason::ParentTraversal),
        ("a/../b", PathRejectReason::ParentTraversal),
        ("a/./b", PathRejectReason::DotSegment),
        ("a//b", PathRejectReason::EmptySegment),
        ("a/b/", PathRejectReason::EmptySegment),
        ("a/b ", PathRejectReason::TrailingSpaceOrDot),
        ("a/b.", PathRejectReason::TrailingSpaceOrDot),
        ("a/\0b", PathRejectReason::ControlChar),
        ("a/CON.txt", PathRejectReason::ReservedWindowsName),
        ("nul", PathRejectReason::ReservedWindowsName),
        (
            "dir/data.sqlite",
            PathRejectReason::ForbiddenSqliteExtension,
        ),
        (
            "dir/state.db-wal",
            PathRejectReason::ForbiddenSqliteExtension,
        ),
        ("dir/cache-shm", PathRejectReason::ForbiddenSqliteExtension),
        ("dir/a\u{FF0F}b", PathRejectReason::UnicodeConfusable),
        ("dir/a\u{202E}txt", PathRejectReason::UnicodeConfusable),
    ];

    for (raw, expected) in cases {
        let err = validate_safe_rel_path(raw).unwrap_err();
        assert_eq!(
            err,
            ArtifactError::InvalidPath { reason: expected },
            "unexpected result for {raw:?}"
        );
        assert_eq!(err.error_code(), ErrorCode::PermissionDenied);
    }

    let ok = validate_safe_rel_path("art_01/report-v1.md").unwrap();
    assert_eq!(ok.as_str(), "art_01/report-v1.md");
}

#[test]
fn rejects_url_encoded_and_multi_encoded_escapes() {
    let encoded_cases = [
        "%2e%2e/secret",
        "a/%2e%2e/b",
        "a/%2E%2E%2Fb",
        "a%2fb",
        "a%5cb",
        "a%00b",
        "%252e%252e%252fetc%252fpasswd",
        "%25252e%25252e%25252froot",
        "a/%25252525252e",
        "%c0%afetc%c0%afpasswd",
        "%e0%80%afsecret",
        "a/b%20/c",
        "bad%zzescape",
        "truncated%2",
        "state%2esqlite",
    ];

    for raw in encoded_cases {
        let err = validate_safe_rel_path(raw).unwrap_err();
        assert!(
            matches!(err, ArtifactError::InvalidPath { .. }),
            "expected rejection for encoded path {raw:?}, got {err:?}"
        );
        assert_eq!(err.error_code(), ErrorCode::PermissionDenied);
    }

    assert!(sanitize_export_filename("sub/file.md").is_err());
    assert!(sanitize_export_filename("..").is_err());
    assert_eq!(
        sanitize_export_filename("summary.md").unwrap(),
        "summary.md"
    );
    let id: ArtifactId = "art_42".parse().unwrap();
    assert_eq!(
        artifact_storage_path(&id, "notes.md").unwrap().as_str(),
        "art_42/notes.md"
    );
}

#[test]
fn symlink_guard_blocks_escapes_loops_and_reject_all_policy() {
    let mut inspector = InMemoryLinkInspector::new();
    let link_escape: NormalizedRelPath = "art/escape.md".parse().unwrap();
    let link_abs: NormalizedRelPath = "art/abs.md".parse().unwrap();
    let link_dir: NormalizedRelPath = "art/sub".parse().unwrap();
    let link_dir_leaf: NormalizedRelPath = "art/sub/leaf.md".parse().unwrap();
    let link_encoded: NormalizedRelPath = "art/enc.md".parse().unwrap();
    let link_intra: NormalizedRelPath = "art/alias.md".parse().unwrap();
    let link_loop_a: NormalizedRelPath = "art/loop_a".parse().unwrap();
    let link_loop_b: NormalizedRelPath = "art/loop_b".parse().unwrap();
    let real_file: NormalizedRelPath = "shared/real.md".parse().unwrap();

    inspector.add_symlink(link_escape.clone(), "../../outside/secret.txt");
    inspector.add_symlink(link_abs.clone(), "/etc/passwd");
    inspector.add_symlink(link_dir.clone(), "../../outside");
    inspector.add_symlink(link_encoded.clone(), "%2e%2e/secret.txt");
    inspector.add_symlink(link_intra.clone(), "../shared/real.md");
    inspector.add_symlink(link_loop_a.clone(), "loop_b");
    inspector.add_symlink(link_loop_b.clone(), "loop_a");
    inspector.add_file(real_file.clone());

    let allow = SymlinkPolicy::AllowIntraRoot {
        max_hops: DEFAULT_MAX_SYMLINK_HOPS,
    };

    // Strict default rejects even intra-root symlinks.
    assert_eq!(
        verify_no_symlink_escape(&link_intra, &inspector, SymlinkPolicy::RejectAll),
        Err(ArtifactError::SymlinkEscape)
    );

    // Intra-root symlink resolves cleanly when explicitly allowed.
    let resolved = verify_no_symlink_escape(&link_intra, &inspector, allow).unwrap();
    assert_eq!(resolved, real_file);

    // Relative escape, absolute target, intermediate dir symlink, and encoded target all fail.
    for path in [&link_escape, &link_abs, &link_dir_leaf, &link_encoded] {
        assert_eq!(
            verify_no_symlink_escape(path, &inspector, allow),
            Err(ArtifactError::SymlinkEscape),
            "expected SymlinkEscape for {}",
            path.as_str()
        );
    }

    // Mutually recursive symlink loop triggers SymlinkLoop.
    assert_eq!(
        verify_no_symlink_escape(&link_loop_a, &inspector, allow),
        Err(ArtifactError::SymlinkLoop)
    );
}

#[test]
fn sha256_matches_fips_test_vectors() {
    assert_eq!(
        sha256_bytes(b"").to_hex(),
        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    );
    assert_eq!(
        sha256_bytes(b"abc").to_hex(),
        "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    );
    let parsed: Sha256Digest = "BA7816BF8F01CFEA414140DE5DAE2223B00361A396177A9CB410FF61F20015AD"
        .parse()
        .unwrap();
    assert!(parsed.constant_time_eq(&sha256_bytes(b"abc")));
    assert!("not-a-digest".parse::<Sha256Digest>().is_err());
}

#[test]
fn parses_unified_diff_and_rejects_malicious_diff_paths() {
    let valid = "\
--- a/crates/types/src/lib.rs
+++ b/crates/types/src/lib.rs
@@ -1,3 +1,4 @@
 pub const A: u8 = 1;
-pub const B: u8 = 2;
+pub const B: u8 = 3;
+pub const C: u8 = 4;
--- /dev/null
+++ b/crates/artifacts/README.md
@@ -0,0 +1,2 @@
+# Artifacts
+Docs
";
    let meta = parse_unified_diff(valid).unwrap();
    assert_eq!(meta.files.len(), 2);
    assert_eq!(meta.hunk_count, 2);
    assert_eq!(meta.total_additions, 4);
    assert_eq!(meta.total_deletions, 1);
    assert_eq!(meta.files[1].old_path, None);
    assert_eq!(
        meta.files[1].new_path.as_ref().unwrap().as_str(),
        "crates/artifacts/README.md"
    );

    let malicious = "\
--- a/ok.rs
+++ b/../../evil.rs
@@ -1,1 +1,1 @@
-old
+new
";
    let err = parse_unified_diff(malicious).unwrap_err();
    assert_eq!(
        err,
        ArtifactError::InvalidPath {
            reason: PathRejectReason::ParentTraversal
        }
    );
}

#[test]
fn extracts_markdown_code_and_image_metadata() {
    let md = "---\ntitle: Demo\n---\n# Heading One\n\nSome words.\n\n## Sub\n```rust\n# not heading\nfn main() {}\n```\n";
    let md_meta = extract_markdown_meta(md);
    assert!(md_meta.has_frontmatter);
    assert_eq!(md_meta.title.as_deref(), Some("Heading One"));
    assert_eq!(md_meta.heading_count, 2);
    assert_eq!(md_meta.code_block_count, 1);

    let rs_path = validate_safe_rel_path("src/main.rs").unwrap();
    let code_meta = extract_code_meta(&rs_path, "fn main() {}\n\n// comment\n");
    assert_eq!(code_meta.language, "rust");
    assert_eq!(code_meta.line_count, 3);
    assert_eq!(code_meta.non_empty_lines, 2);
    assert!(code_meta.has_trailing_newline);

    // Minimal valid PNG header (32x16 RGBA).
    let mut png = vec![0x89, b'P', b'N', b'G', b'\r', b'\n', 0x1a, b'\n'];
    png.extend_from_slice(&13u32.to_be_bytes());
    png.extend_from_slice(b"IHDR");
    png.extend_from_slice(&32u32.to_be_bytes());
    png.extend_from_slice(&16u32.to_be_bytes());
    png.push(8); // bit depth
    png.push(6); // RGBA color type
    png.extend_from_slice(&[0, 0, 0]);
    let img = inspect_image_meta(&png).unwrap();
    assert_eq!(img.format, ImageFormat::Png);
    assert_eq!(img.width, 32);
    assert_eq!(img.height, 16);
    assert_eq!(img.has_alpha, Some(true));

    // Minimal valid GIF89a header (64x48).
    let gif = b"GIF89a\x40\x00\x30\x00\x00\x00\x00";
    let gif_meta = inspect_image_meta(gif).unwrap();
    assert_eq!(gif_meta.format, ImageFormat::Gif);
    assert_eq!((gif_meta.width, gif_meta.height), (64, 48));

    assert!(inspect_image_meta(b"not-an-image").is_err());
}

#[test]
fn index_query_cleanup_and_export_planning_work_deterministically() {
    let mut index = ArtifactIndex::new();
    let r1 = sample_record(
        "art_1",
        "run_1",
        "art_1/old.md",
        ArtifactKind::Markdown,
        b"1234",
        100,
    );
    let mut r2 = sample_record(
        "art_2",
        "run_1",
        "art_2/pin.md",
        ArtifactKind::Markdown,
        b"123456",
        150,
    );
    r2.pinned = true;
    let r3 = sample_record(
        "art_3",
        "run_2",
        "art_3/new.patch",
        ArtifactKind::Diff,
        b"12345678",
        300,
    );

    index.insert(r1.clone()).unwrap();
    assert!(matches!(
        index.insert(r1),
        Err(ArtifactError::DuplicateArtifact(_))
    ));
    index.insert(r2).unwrap();
    index.insert(r3).unwrap();

    assert_eq!(index.total_bytes(), 18);
    assert!(
        index
            .verify_integrity(&"art_1".parse().unwrap(), b"1234")
            .is_ok()
    );
    assert_eq!(
        index.verify_integrity(&"art_1".parse().unwrap(), b"9999"),
        Err(ArtifactError::DigestMismatch)
    );

    let listed = index.list(&ArtifactQuery {
        kind: Some(ArtifactKind::Markdown),
        ..ArtifactQuery::default()
    });
    assert_eq!(listed.len(), 2);
    assert_eq!(listed[0].id.as_str(), "art_2"); // newer first
    assert_eq!(listed[1].id.as_str(), "art_1");

    // Cleanup evicts art_1 (oldest unpinned), preserves pinned art_2 and recent art_3.
    let plan = plan_cleanup(
        &index.all_records(),
        &RetentionPolicy {
            max_total_bytes: Some(14),
            max_count: Some(2),
            max_age_ms: Some(180),
            keep_pinned: true,
            protected_runs: vec![],
        },
        350,
    )
    .unwrap();
    assert_eq!(
        plan.delete_ids,
        vec!["art_1".parse::<ArtifactId>().unwrap()]
    );
    assert_eq!(plan.freed_bytes, 4);
    assert_eq!(plan.remaining_bytes, 14);
    assert_eq!(plan.kept_count, 2);

    // Export planning validates destination safety and size limits.
    let ok_export = plan_export(
        &index,
        &ExportRequest {
            artifact_id: "art_3".parse().unwrap(),
            target_dir: Some("exports/run_2".to_owned()),
            target_filename: "fix.patch".to_owned(),
            max_bytes: 1024,
        },
    )
    .unwrap();
    assert_eq!(ok_export.dest_rel_path.as_str(), "exports/run_2/fix.patch");

    assert!(
        plan_export(
            &index,
            &ExportRequest {
                artifact_id: "art_3".parse().unwrap(),
                target_dir: Some("../escape".to_owned()),
                target_filename: "fix.patch".to_owned(),
                max_bytes: 1024,
            },
        )
        .is_err()
    );

    assert!(matches!(
        plan_export(
            &index,
            &ExportRequest {
                artifact_id: "art_3".parse().unwrap(),
                target_dir: None,
                target_filename: "fix.patch".to_owned(),
                max_bytes: 4,
            },
        ),
        Err(ArtifactError::SizeLimitExceeded {
            actual: 8,
            limit: 4
        })
    ));
}
