use crate::error::SkillError;

/// Validates a path glob pattern used in skill frontmatter triggers.
///
/// Rejects empty patterns, leading `/`, backslashes, `..` traversal segments,
/// colons, control chars, and percent-encoded escapes.
pub fn validate_glob_pattern(pattern: &str) -> Result<(), SkillError> {
    if pattern.is_empty() {
        return Err(SkillError::InvalidPath("empty glob pattern"));
    }
    if pattern.starts_with('/') {
        return Err(SkillError::InvalidPath("absolute glob pattern forbidden"));
    }
    if pattern.contains('\\') {
        return Err(SkillError::InvalidPath(
            "backslash forbidden in glob pattern",
        ));
    }
    if pattern.contains(':') {
        return Err(SkillError::InvalidPath("colon forbidden in glob pattern"));
    }
    if pattern.chars().any(char::is_control) {
        return Err(SkillError::InvalidPath(
            "control char forbidden in glob pattern",
        ));
    }
    let lower = pattern.to_ascii_lowercase();
    if lower.contains("%2e")
        || lower.contains("%2f")
        || lower.contains("%5c")
        || lower.contains("%00")
    {
        return Err(SkillError::InvalidPath(
            "percent-encoded traversal forbidden in glob pattern",
        ));
    }
    for segment in pattern.split('/') {
        if segment.is_empty() {
            return Err(SkillError::InvalidPath("empty segment in glob pattern"));
        }
        if segment == ".." {
            return Err(SkillError::InvalidPath(
                "parent traversal forbidden in glob pattern",
            ));
        }
        if segment == "." {
            return Err(SkillError::InvalidPath(
                "dot segment forbidden in glob pattern",
            ));
        }
    }
    Ok(())
}

/// Linear-time segment-aware path glob matcher supporting `*`, `**`, and `?`.
///
/// Returns `(matched, specificity)` where higher specificity rewards longer
/// literal matches and more concrete segments.
pub fn match_path_glob(pattern: &str, path: &str) -> Option<u32> {
    if pattern.is_empty() || path.is_empty() {
        return None;
    }
    let p_segs: Vec<&str> = pattern.split('/').collect();
    let t_segs: Vec<&str> = path.split('/').collect();

    let m = p_segs.len();
    let n = t_segs.len();

    // DP table: dp[i][j] = p_segs[..i] matches t_segs[..j]. O(m * n) worst-case.
    let mut dp = vec![vec![false; n + 1]; m + 1];
    dp[0][0] = true;
    for i in 1..=m {
        if p_segs[i - 1] == "**" {
            dp[i][0] = dp[i - 1][0];
        }
    }

    for i in 1..=m {
        let p = p_segs[i - 1];
        for j in 1..=n {
            let t = t_segs[j - 1];
            dp[i][j] = if p == "**" {
                dp[i - 1][j] || dp[i][j - 1]
            } else {
                dp[i - 1][j - 1] && match_segment(p, t)
            };
        }
    }

    if !dp[m][n] {
        return None;
    }

    let mut specificity = 0u32;
    for seg in &p_segs {
        if *seg == "**" {
            continue;
        }
        specificity = specificity.saturating_add(5);
        for ch in seg.chars() {
            if !matches!(ch, '*' | '?') {
                specificity = specificity.saturating_add(1);
            }
        }
    }
    Some(specificity)
}

/// Matches a tool name (case-sensitive) against an exact name or glob pattern (`*`, `?`).
pub fn match_tool_pattern(pattern: &str, tool_name: &str) -> Option<u32> {
    if pattern.is_empty() || tool_name.is_empty() {
        return None;
    }
    if pattern == tool_name {
        return Some(80);
    }
    if match_wildcard(pattern, tool_name) {
        let literals = pattern.chars().filter(|c| !matches!(c, '*' | '?')).count() as u32;
        return Some(50u32.saturating_add(literals.min(25)));
    }
    None
}

fn match_segment(pattern: &str, segment: &str) -> bool {
    if pattern == "*" {
        return true;
    }
    match_wildcard(pattern, segment)
}

fn match_wildcard(pattern: &str, text: &str) -> bool {
    let p: Vec<char> = pattern.chars().collect();
    let t: Vec<char> = text.chars().collect();
    let (mut pi, mut ti) = (0usize, 0usize);
    let mut star_idx: Option<usize> = None;
    let mut match_idx = 0usize;

    while ti < t.len() {
        if pi < p.len() && (p[pi] == '?' || p[pi] == t[ti]) {
            pi += 1;
            ti += 1;
        } else if pi < p.len() && p[pi] == '*' {
            star_idx = Some(pi);
            match_idx = ti;
            pi += 1;
        } else if let Some(star) = star_idx {
            pi = star + 1;
            match_idx += 1;
            ti = match_idx;
        } else {
            return false;
        }
    }
    while pi < p.len() && p[pi] == '*' {
        pi += 1;
    }
    pi == p.len()
}
