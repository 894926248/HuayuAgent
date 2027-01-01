use crate::error::ArtifactError;
use crate::path_guard::validate_safe_rel_path;
use huayu_agent_types::NormalizedRelPath;
use serde::{Deserialize, Serialize};

/// Supported artifact categories.
#[derive(Clone, Copy, Debug, Eq, PartialEq, Hash, Ord, PartialOrd, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ArtifactKind {
    Markdown,
    Code,
    Diff,
    Image,
    Text,
    Json,
    Archive,
    Export,
}

impl ArtifactKind {
    /// Infers an artifact category from a safe relative path extension.
    pub fn from_path(path: &NormalizedRelPath) -> Self {
        let lower = path.as_str().to_ascii_lowercase();
        let ext = lower.rsplit('.').next().unwrap_or("");
        match ext {
            "md" | "markdown" | "mdx" => Self::Markdown,
            "diff" | "patch" => Self::Diff,
            "png" | "jpg" | "jpeg" | "webp" | "gif" | "bmp" | "svg" => Self::Image,
            "json" | "jsonl" => Self::Json,
            "txt" | "log" | "csv" => Self::Text,
            "zip" | "tar" | "gz" | "zst" => Self::Archive,
            "rs" | "kt" | "kts" | "java" | "py" | "ts" | "tsx" | "js" | "jsx" | "go" | "c"
            | "h" | "cpp" | "toml" | "yaml" | "yml" | "xml" | "html" | "css" | "sh" | "ps1"
            | "gradle" => Self::Code,
            _ => Self::Export,
        }
    }
}

/// Summary metadata extracted from a Markdown artifact.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct MarkdownMeta {
    pub title: Option<String>,
    pub heading_count: u32,
    pub code_block_count: u32,
    pub word_count: u32,
    pub line_count: u32,
    pub has_frontmatter: bool,
}

/// Summary metadata extracted from a source code artifact.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct CodeMeta {
    pub language: String,
    pub line_count: u32,
    pub non_empty_lines: u32,
    pub char_count: u64,
    pub has_trailing_newline: bool,
}

/// Line classification inside a unified diff hunk.
#[derive(Clone, Copy, Debug, Eq, PartialEq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum DiffLineKind {
    Context,
    Added,
    Removed,
}

/// Header summary for a single unified diff hunk.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct DiffHunk {
    pub old_start: u32,
    pub old_count: u32,
    pub new_start: u32,
    pub new_count: u32,
    pub additions: u32,
    pub deletions: u32,
}

/// Per-file statistics for a unified diff artifact.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct DiffFileStat {
    pub old_path: Option<NormalizedRelPath>,
    pub new_path: Option<NormalizedRelPath>,
    pub additions: u32,
    pub deletions: u32,
    pub is_binary: bool,
    pub hunks: Vec<DiffHunk>,
}

/// Structured metadata extracted from a unified diff artifact.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct DiffMeta {
    pub files: Vec<DiffFileStat>,
    pub total_additions: u32,
    pub total_deletions: u32,
    pub hunk_count: u32,
}

/// Supported image container formats.
#[derive(Clone, Copy, Debug, Eq, PartialEq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ImageFormat {
    Png,
    Jpeg,
    Webp,
    Gif,
    Bmp,
}

/// Header metadata inspected from raw image bytes without decoding full pixels.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct ImageMeta {
    pub format: ImageFormat,
    pub width: u32,
    pub height: u32,
    pub byte_size: u64,
    pub has_alpha: Option<bool>,
}

/// Strongly typed metadata union stored alongside an `ArtifactRecord`.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
#[serde(tag = "kind", content = "data", rename_all = "snake_case")]
pub enum ArtifactMeta {
    Markdown(MarkdownMeta),
    Code(CodeMeta),
    Diff(DiffMeta),
    Image(ImageMeta),
    Generic { mime_type: String },
}

/// Extracts structural metadata from Markdown content.
pub fn extract_markdown_meta(text: &str) -> MarkdownMeta {
    let normalized = text.strip_prefix('\u{feff}').unwrap_or(text);
    let has_frontmatter = normalized.starts_with("---\n") || normalized.starts_with("---\r\n");

    let mut title = None;
    let mut heading_count = 0u32;
    let mut code_block_count = 0u32;
    let mut in_fence = false;
    let mut line_count = 0u32;

    for line in normalized.lines() {
        line_count = line_count.saturating_add(1);
        let trimmed = line.trim_start();
        if trimmed.starts_with("```") || trimmed.starts_with("~~~") {
            if !in_fence {
                code_block_count = code_block_count.saturating_add(1);
            }
            in_fence = !in_fence;
            continue;
        }
        if !in_fence && trimmed.starts_with('#') {
            let level = trimmed.bytes().take_while(|&b| b == b'#').count();
            if (1..=6).contains(&level) {
                let rest = trimmed[level..].trim();
                if trimmed[level..].starts_with(' ') && !rest.is_empty() {
                    heading_count = heading_count.saturating_add(1);
                    if level == 1 && title.is_none() {
                        title = Some(rest.to_owned());
                    }
                }
            }
        }
    }

    let word_count = normalized
        .split_whitespace()
        .count()
        .try_into()
        .unwrap_or(u32::MAX);

    MarkdownMeta {
        title,
        heading_count,
        code_block_count,
        word_count,
        line_count,
        has_frontmatter,
    }
}

/// Detects a canonical language identifier from a safe file path.
pub fn detect_language(path: &NormalizedRelPath) -> String {
    let lower = path.as_str().to_ascii_lowercase();
    let leaf = lower.rsplit('/').next().unwrap_or(&lower);
    if leaf == "dockerfile" {
        return "dockerfile".to_owned();
    }
    match leaf.rsplit('.').next().unwrap_or("") {
        "rs" => "rust",
        "kt" | "kts" => "kotlin",
        "java" => "java",
        "py" => "python",
        "ts" | "tsx" => "typescript",
        "js" | "jsx" => "javascript",
        "go" => "go",
        "c" | "h" => "c",
        "cpp" | "cc" | "hpp" => "cpp",
        "json" | "jsonl" => "json",
        "toml" => "toml",
        "yaml" | "yml" => "yaml",
        "xml" => "xml",
        "html" => "html",
        "css" => "css",
        "sh" => "shell",
        "ps1" => "powershell",
        "md" | "markdown" => "markdown",
        _ => "plaintext",
    }
    .to_owned()
}

/// Extracts metadata from a source code artifact.
pub fn extract_code_meta(path: &NormalizedRelPath, text: &str) -> CodeMeta {
    let mut line_count = 0u32;
    let mut non_empty_lines = 0u32;
    for line in text.lines() {
        line_count = line_count.saturating_add(1);
        if !line.trim().is_empty() {
            non_empty_lines = non_empty_lines.saturating_add(1);
        }
    }
    CodeMeta {
        language: detect_language(path),
        line_count,
        non_empty_lines,
        char_count: text.chars().count() as u64,
        has_trailing_newline: text.ends_with('\n'),
    }
}

/// Parses a unified diff and strictly validates every referenced file path against escape attacks.
pub fn parse_unified_diff(diff_text: &str) -> Result<DiffMeta, ArtifactError> {
    if diff_text.trim().is_empty() {
        return Err(ArtifactError::InvalidDiff("empty diff"));
    }

    let mut files: Vec<DiffFileStat> = Vec::new();
    let mut current: Option<DiffFileStat> = None;
    let mut current_hunk: Option<DiffHunk> = None;
    let mut pending_old: Option<Option<NormalizedRelPath>> = None;

    for raw_line in diff_text.lines() {
        let line = raw_line.strip_suffix('\r').unwrap_or(raw_line);
        if let Some(old_spec) = line.strip_prefix("--- ") {
            flush_hunk(&mut current, &mut current_hunk);
            flush_file(&mut files, &mut current);
            pending_old = Some(parse_diff_header_path(old_spec, "a/")?);
            continue;
        }
        if let Some(new_spec) = line.strip_prefix("+++ ") {
            let new_path = parse_diff_header_path(new_spec, "b/")?;
            let old_path = pending_old.take().flatten();
            current = Some(DiffFileStat {
                old_path,
                new_path,
                additions: 0,
                deletions: 0,
                is_binary: false,
                hunks: Vec::new(),
            });
            continue;
        }
        if line.starts_with("Binary files ") && line.ends_with(" differ") {
            if let Some(file) = current.as_mut() {
                file.is_binary = true;
            }
            continue;
        }
        if line.starts_with("@@ ") {
            flush_hunk(&mut current, &mut current_hunk);
            let hunk = parse_hunk_header(line)?;
            current_hunk = Some(hunk);
            continue;
        }
        if let Some(hunk) = current_hunk.as_mut()
            && let Some(first) = line.as_bytes().first()
        {
            match first {
                b'+' => {
                    hunk.additions = hunk.additions.saturating_add(1);
                    if let Some(file) = current.as_mut() {
                        file.additions = file.additions.saturating_add(1);
                    }
                }
                b'-' => {
                    hunk.deletions = hunk.deletions.saturating_add(1);
                    if let Some(file) = current.as_mut() {
                        file.deletions = file.deletions.saturating_add(1);
                    }
                }
                _ => {}
            }
        }
    }

    flush_hunk(&mut current, &mut current_hunk);
    flush_file(&mut files, &mut current);

    if files.is_empty() {
        return Err(ArtifactError::InvalidDiff("no file headers found"));
    }

    let mut total_additions = 0u32;
    let mut total_deletions = 0u32;
    let mut hunk_count = 0u32;
    for file in &files {
        total_additions = total_additions.saturating_add(file.additions);
        total_deletions = total_deletions.saturating_add(file.deletions);
        hunk_count = hunk_count.saturating_add(file.hunks.len() as u32);
    }

    Ok(DiffMeta {
        files,
        total_additions,
        total_deletions,
        hunk_count,
    })
}

fn flush_hunk(file: &mut Option<DiffFileStat>, hunk: &mut Option<DiffHunk>) {
    if let (Some(f), Some(h)) = (file.as_mut(), hunk.take()) {
        f.hunks.push(h);
    }
}

fn flush_file(files: &mut Vec<DiffFileStat>, file: &mut Option<DiffFileStat>) {
    if let Some(f) = file.take() {
        files.push(f);
    }
}

fn parse_diff_header_path(
    raw: &str,
    git_prefix: &str,
) -> Result<Option<NormalizedRelPath>, ArtifactError> {
    let field = raw.split('\t').next().unwrap_or(raw).trim();
    if field == "/dev/null" {
        return Ok(None);
    }
    let stripped = field.strip_prefix(git_prefix).unwrap_or(field);
    Ok(Some(validate_safe_rel_path(stripped)?))
}

fn parse_hunk_header(line: &str) -> Result<DiffHunk, ArtifactError> {
    let rest = line
        .strip_prefix("@@ -")
        .ok_or(ArtifactError::InvalidDiff("malformed hunk header"))?;
    let end = rest
        .find(" @@")
        .ok_or(ArtifactError::InvalidDiff("unterminated hunk header"))?;
    let ranges = &rest[..end];
    let (old_part, new_part) = ranges
        .split_once(" +")
        .ok_or(ArtifactError::InvalidDiff("missing new range in hunk"))?;
    let (old_start, old_count) = parse_range(old_part)?;
    let (new_start, new_count) = parse_range(new_part)?;
    Ok(DiffHunk {
        old_start,
        old_count,
        new_start,
        new_count,
        additions: 0,
        deletions: 0,
    })
}

fn parse_range(spec: &str) -> Result<(u32, u32), ArtifactError> {
    if let Some((start, count)) = spec.split_once(',') {
        let s = start
            .parse::<u32>()
            .map_err(|_| ArtifactError::InvalidDiff("invalid hunk start line"))?;
        let c = count
            .parse::<u32>()
            .map_err(|_| ArtifactError::InvalidDiff("invalid hunk line count"))?;
        Ok((s, c))
    } else {
        let s = spec
            .parse::<u32>()
            .map_err(|_| ArtifactError::InvalidDiff("invalid hunk start line"))?;
        Ok((s, 1))
    }
}

/// Inspects raw image header bytes for format and dimensions (PNG, GIF, BMP, JPEG, WebP).
pub fn inspect_image_meta(bytes: &[u8]) -> Result<ImageMeta, ArtifactError> {
    let byte_size = bytes.len() as u64;
    if bytes.starts_with(&[0x89, b'P', b'N', b'G', b'\r', b'\n', 0x1a, b'\n']) {
        return parse_png(bytes, byte_size);
    }
    if bytes.starts_with(b"GIF87a") || bytes.starts_with(b"GIF89a") {
        return parse_gif(bytes, byte_size);
    }
    if bytes.starts_with(b"BM") {
        return parse_bmp(bytes, byte_size);
    }
    if bytes.starts_with(&[0xff, 0xd8, 0xff]) {
        return parse_jpeg(bytes, byte_size);
    }
    if bytes.len() >= 12 && &bytes[0..4] == b"RIFF" && &bytes[8..12] == b"WEBP" {
        return parse_webp(bytes, byte_size);
    }
    Err(ArtifactError::InvalidImage("unrecognized magic bytes"))
}

fn parse_png(bytes: &[u8], byte_size: u64) -> Result<ImageMeta, ArtifactError> {
    if bytes.len() < 26 || &bytes[12..16] != b"IHDR" {
        return Err(ArtifactError::InvalidImage("truncated PNG IHDR"));
    }
    let width = u32::from_be_bytes([bytes[16], bytes[17], bytes[18], bytes[19]]);
    let height = u32::from_be_bytes([bytes[20], bytes[21], bytes[22], bytes[23]]);
    let color_type = bytes[25];
    if width == 0 || height == 0 {
        return Err(ArtifactError::InvalidImage("zero PNG dimensions"));
    }
    let has_alpha = Some(matches!(color_type, 4 | 6));
    Ok(ImageMeta {
        format: ImageFormat::Png,
        width,
        height,
        byte_size,
        has_alpha,
    })
}

fn parse_gif(bytes: &[u8], byte_size: u64) -> Result<ImageMeta, ArtifactError> {
    if bytes.len() < 10 {
        return Err(ArtifactError::InvalidImage("truncated GIF header"));
    }
    let width = u32::from(u16::from_le_bytes([bytes[6], bytes[7]]));
    let height = u32::from(u16::from_le_bytes([bytes[8], bytes[9]]));
    if width == 0 || height == 0 {
        return Err(ArtifactError::InvalidImage("zero GIF dimensions"));
    }
    Ok(ImageMeta {
        format: ImageFormat::Gif,
        width,
        height,
        byte_size,
        has_alpha: Some(true),
    })
}

fn parse_bmp(bytes: &[u8], byte_size: u64) -> Result<ImageMeta, ArtifactError> {
    if bytes.len() < 26 {
        return Err(ArtifactError::InvalidImage("truncated BMP header"));
    }
    let width = i32::from_le_bytes([bytes[18], bytes[19], bytes[20], bytes[21]]);
    let height = i32::from_le_bytes([bytes[22], bytes[23], bytes[24], bytes[25]]);
    let abs_w = width.unsigned_abs();
    let abs_h = height.unsigned_abs();
    if width <= 0 || abs_h == 0 {
        return Err(ArtifactError::InvalidImage("invalid BMP dimensions"));
    }
    Ok(ImageMeta {
        format: ImageFormat::Bmp,
        width: abs_w,
        height: abs_h,
        byte_size,
        has_alpha: None,
    })
}

fn parse_jpeg(bytes: &[u8], byte_size: u64) -> Result<ImageMeta, ArtifactError> {
    let mut i = 2usize;
    while i + 3 < bytes.len() {
        if bytes[i] != 0xff {
            i += 1;
            continue;
        }
        while i < bytes.len() && bytes[i] == 0xff {
            i += 1;
        }
        if i >= bytes.len() {
            break;
        }
        let marker = bytes[i];
        i += 1;
        if marker == 0xd9 || marker == 0xda {
            break;
        }
        if matches!(marker, 0xd0..=0xd8 | 0x01) {
            continue;
        }
        if i + 2 > bytes.len() {
            break;
        }
        let seg_len = usize::from(u16::from_be_bytes([bytes[i], bytes[i + 1]]));
        if seg_len < 2 || i + seg_len > bytes.len() {
            return Err(ArtifactError::InvalidImage("invalid JPEG segment length"));
        }
        // SOF0..=SOF3 markers encode image height/width.
        if matches!(marker, 0xc0..=0xc3) {
            if seg_len < 7 {
                return Err(ArtifactError::InvalidImage("truncated JPEG SOF"));
            }
            let height = u32::from(u16::from_be_bytes([bytes[i + 3], bytes[i + 4]]));
            let width = u32::from(u16::from_be_bytes([bytes[i + 5], bytes[i + 6]]));
            if width == 0 || height == 0 {
                return Err(ArtifactError::InvalidImage("zero JPEG dimensions"));
            }
            return Ok(ImageMeta {
                format: ImageFormat::Jpeg,
                width,
                height,
                byte_size,
                has_alpha: Some(false),
            });
        }
        i += seg_len;
    }
    Err(ArtifactError::InvalidImage("JPEG SOF marker not found"))
}

fn parse_webp(bytes: &[u8], byte_size: u64) -> Result<ImageMeta, ArtifactError> {
    if bytes.len() < 30 {
        return Err(ArtifactError::InvalidImage("truncated WebP header"));
    }
    let chunk = &bytes[12..16];
    let (width, height, has_alpha) = match chunk {
        b"VP8X" => {
            let flags = bytes[20];
            let w = u32::from_le_bytes([bytes[24], bytes[25], bytes[26], 0]) + 1;
            let h = u32::from_le_bytes([bytes[27], bytes[28], bytes[29], 0]) + 1;
            (w, h, Some((flags & 0x10) != 0))
        }
        b"VP8L" => {
            if bytes[20] != 0x2f {
                return Err(ArtifactError::InvalidImage("invalid WebP VP8L signature"));
            }
            let bits = u32::from_le_bytes([bytes[21], bytes[22], bytes[23], bytes[24]]);
            let w = (bits & 0x3fff) + 1;
            let h = ((bits >> 14) & 0x3fff) + 1;
            let alpha = ((bits >> 28) & 1) != 0;
            (w, h, Some(alpha))
        }
        b"VP8 " => {
            if bytes[23..26] != [0x9d, 0x01, 0x2a] {
                return Err(ArtifactError::InvalidImage("invalid WebP VP8 start code"));
            }
            let w = u32::from(u16::from_le_bytes([bytes[26], bytes[27]]) & 0x3fff);
            let h = u32::from(u16::from_le_bytes([bytes[28], bytes[29]]) & 0x3fff);
            (w, h, Some(false))
        }
        _ => return Err(ArtifactError::InvalidImage("unsupported WebP chunk")),
    };
    if width == 0 || height == 0 {
        return Err(ArtifactError::InvalidImage("zero WebP dimensions"));
    }
    Ok(ImageMeta {
        format: ImageFormat::Webp,
        width,
        height,
        byte_size,
        has_alpha,
    })
}
