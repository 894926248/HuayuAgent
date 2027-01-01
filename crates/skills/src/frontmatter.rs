use crate::error::SkillError;
use crate::glob_match::validate_glob_pattern;
use crate::router::HarnessLayer;
use huayu_agent_types::SkillId;
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

/// Maximum frontmatter header size in UTF-8 bytes (16 KiB).
pub const MAX_FRONTMATTER_BYTES: usize = 16 * 1024;
/// Maximum Markdown body size in UTF-8 bytes (128 KiB).
pub const MAX_SKILL_BODY_BYTES: usize = 128 * 1024;

/// Trigger conditions declaring when a Markdown skill should be injected on demand.
#[derive(Clone, Debug, Default, Eq, PartialEq, Serialize, Deserialize)]
pub struct SkillTriggers {
    #[serde(default)]
    pub paths: Vec<String>,
    #[serde(default)]
    pub tools: Vec<String>,
    #[serde(default)]
    pub keywords: Vec<String>,
    #[serde(default)]
    pub always: bool,
}

/// Persisted `SkillManifestV1` metadata stored in `redb` table `skills_index`.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct SkillManifest {
    pub id: SkillId,
    pub name: String,
    pub description: String,
    pub version: String,
    pub layer: HarnessLayer,
    pub enabled: bool,
    pub priority: i32,
    pub triggers: SkillTriggers,
    pub max_tokens_hint: Option<u32>,
    #[serde(default)]
    pub tags: Vec<String>,
    pub body_bytes: usize,
    pub content_hash: String,
}

/// Parsed Markdown skill pairing its validated manifest with the body text.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct ParsedSkill {
    pub manifest: SkillManifest,
    pub body: String,
}

#[derive(Clone, Debug, Eq, PartialEq)]
enum FmValue {
    Scalar(String),
    List(Vec<String>),
}

/// Parses a Markdown skill document with YAML-subset frontmatter delimited by `---`.
///
/// Uses frontmatter `id` if present, otherwise derives a `SkillId` from `name`.
pub fn parse_skill_document(raw: &str) -> Result<ParsedSkill, SkillError> {
    parse_internal(None, raw)
}

/// Parses a Markdown skill document using an explicit caller-supplied `SkillId`.
pub fn parse_skill_document_with_id(id: SkillId, raw: &str) -> Result<ParsedSkill, SkillError> {
    parse_internal(Some(id), raw)
}

fn parse_internal(explicit_id: Option<SkillId>, raw: &str) -> Result<ParsedSkill, SkillError> {
    let cleaned = raw.strip_prefix('\u{feff}').unwrap_or(raw);
    let normalized = cleaned.replace("\r\n", "\n");
    let (header, body) = split_frontmatter(&normalized)?;
    if header.len() > MAX_FRONTMATTER_BYTES {
        return Err(SkillError::InvalidFrontmatter(
            "frontmatter exceeds size limit",
        ));
    }
    let body_trimmed = body.trim().to_owned();
    if body_trimmed.len() > MAX_SKILL_BODY_BYTES {
        return Err(SkillError::BodyTooLarge {
            actual: body_trimmed.len(),
            max: MAX_SKILL_BODY_BYTES,
        });
    }

    let entries = parse_yaml_subset(header)?;

    let name = take_required_scalar(&entries, "name")?;
    let description = take_required_scalar(&entries, "description")?;

    let id = match explicit_id {
        Some(id) => id,
        None => {
            let raw_id = take_optional_scalar(&entries, "id")?.unwrap_or_else(|| name.clone());
            raw_id
                .parse::<SkillId>()
                .map_err(|_| SkillError::InvalidField {
                    field: "id".to_owned(),
                    reason: "must be a compact ASCII identifier",
                })?
        }
    };

    let version = take_optional_scalar(&entries, "version")?.unwrap_or_else(|| "1.0.0".to_owned());
    let enabled = match take_optional_scalar(&entries, "enabled")? {
        Some(val) => parse_bool(&val, "enabled")?,
        None => true,
    };
    let priority = match take_optional_scalar(&entries, "priority")? {
        Some(val) => val.parse::<i32>().map_err(|_| SkillError::InvalidField {
            field: "priority".to_owned(),
            reason: "expected signed 32-bit integer",
        })?,
        None => 0,
    };
    let max_tokens_hint = match take_optional_scalar(&entries, "max_tokens")? {
        Some(val) => Some(val.parse::<u32>().map_err(|_| SkillError::InvalidField {
            field: "max_tokens".to_owned(),
            reason: "expected unsigned integer",
        })?),
        None => None,
    };
    let layer = match take_optional_scalar(&entries, "layer")? {
        Some(val) => parse_layer(&val)?,
        None => HarnessLayer::L1Skill,
    };

    let paths = take_list(&entries, "paths")?;
    for pattern in &paths {
        validate_glob_pattern(pattern)?;
    }
    let tools = take_list(&entries, "tools")?;
    for tool in &tools {
        if tool.trim().is_empty() {
            return Err(SkillError::InvalidField {
                field: "tools".to_owned(),
                reason: "empty tool trigger entry",
            });
        }
    }
    let keywords = take_list(&entries, "keywords")?
        .into_iter()
        .map(|k| k.trim().to_owned())
        .filter(|k| !k.is_empty())
        .collect();
    let tags = take_list(&entries, "tags")?;
    let always = match take_optional_scalar(&entries, "always")? {
        Some(val) => parse_bool(&val, "always")?,
        None => false,
    };

    let content_hash = content_hash_hex(normalized.as_bytes());
    let body_bytes = body_trimmed.len();

    Ok(ParsedSkill {
        manifest: SkillManifest {
            id,
            name,
            description,
            version,
            layer,
            enabled,
            priority,
            triggers: SkillTriggers {
                paths,
                tools,
                keywords,
                always,
            },
            max_tokens_hint,
            tags,
            body_bytes,
            content_hash,
        },
        body: body_trimmed,
    })
}

fn split_frontmatter(normalized: &str) -> Result<(&str, &str), SkillError> {
    let rest = normalized
        .strip_prefix("---\n")
        .ok_or(SkillError::MissingFrontmatter)?;
    // Handle empty frontmatter immediately closed by "---".
    if let Some(after) = rest.strip_prefix("---\n") {
        return Ok(("", after));
    }
    if rest == "---" {
        return Ok(("", ""));
    }
    if let Some(pos) = rest.find("\n---\n") {
        Ok((&rest[..pos], &rest[pos + 5..]))
    } else if let Some(stripped) = rest.strip_suffix("\n---") {
        Ok((stripped, ""))
    } else {
        Err(SkillError::UnterminatedFrontmatter)
    }
}

fn parse_yaml_subset(header: &str) -> Result<BTreeMap<String, FmValue>, SkillError> {
    let mut map: BTreeMap<String, FmValue> = BTreeMap::new();
    let lines: Vec<&str> = header.lines().collect();
    let mut i = 0usize;

    while i < lines.len() {
        let raw_line = lines[i];
        i += 1;
        if raw_line.contains('\t') {
            return Err(SkillError::InvalidFrontmatter(
                "tab indentation is forbidden",
            ));
        }
        let trimmed = raw_line.trim();
        if trimmed.is_empty() || trimmed.starts_with('#') {
            continue;
        }
        if raw_line.starts_with(' ') {
            return Err(SkillError::InvalidFrontmatter("unexpected indented line"));
        }
        let (key_raw, val_raw) = trimmed
            .split_once(':')
            .ok_or(SkillError::InvalidFrontmatter("expected key: value entry"))?;
        let key = key_raw.trim();
        if key.is_empty()
            || !key
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-'))
        {
            return Err(SkillError::InvalidFrontmatter("invalid frontmatter key"));
        }
        if map.contains_key(key) {
            return Err(SkillError::InvalidFrontmatter("duplicate frontmatter key"));
        }
        let val = val_raw.trim();

        if val.is_empty() {
            // Collect block list items (`- ...`).
            let mut items = Vec::new();
            while i < lines.len() {
                let next = lines[i];
                if next.contains('\t') {
                    return Err(SkillError::InvalidFrontmatter(
                        "tab indentation is forbidden",
                    ));
                }
                let next_trimmed = next.trim();
                if next_trimmed.is_empty() || next_trimmed.starts_with('#') {
                    i += 1;
                    continue;
                }
                if let Some(item_raw) = next_trimmed.strip_prefix("- ") {
                    items.push(unquote_scalar(item_raw.trim())?);
                    i += 1;
                } else {
                    break;
                }
            }
            if items.is_empty() {
                map.insert(key.to_owned(), FmValue::Scalar(String::new()));
            } else {
                map.insert(key.to_owned(), FmValue::List(items));
            }
        } else if val == "|" || val == ">" {
            let fold = val == ">";
            let mut block_lines = Vec::new();
            while i < lines.len() {
                let next = lines[i];
                if next.trim().is_empty() {
                    block_lines.push(String::new());
                    i += 1;
                    continue;
                }
                if next.starts_with(' ') {
                    block_lines.push(next.trim().to_owned());
                    i += 1;
                } else {
                    break;
                }
            }
            let joined = if fold {
                block_lines
                    .into_iter()
                    .filter(|l| !l.is_empty())
                    .collect::<Vec<_>>()
                    .join(" ")
            } else {
                block_lines.join("\n").trim().to_owned()
            };
            map.insert(key.to_owned(), FmValue::Scalar(joined));
        } else if val.starts_with('[') {
            let items = parse_flow_list(val)?;
            map.insert(key.to_owned(), FmValue::List(items));
        } else {
            let scalar = unquote_scalar(val)?;
            map.insert(key.to_owned(), FmValue::Scalar(scalar));
        }
    }

    Ok(map)
}

fn parse_flow_list(raw: &str) -> Result<Vec<String>, SkillError> {
    let inner = raw
        .strip_prefix('[')
        .and_then(|s| s.strip_suffix(']'))
        .ok_or(SkillError::InvalidFrontmatter("unterminated flow list"))?;
    if inner.trim().is_empty() {
        return Ok(Vec::new());
    }
    let mut items = Vec::new();
    let mut current = String::new();
    let mut quote: Option<char> = None;
    let mut escaped = false;

    for ch in inner.chars() {
        if escaped {
            current.push(ch);
            escaped = false;
            continue;
        }
        if let Some(q) = quote {
            if ch == '\\' && q == '"' {
                current.push(ch);
                escaped = true;
            } else if ch == q {
                current.push(ch);
                quote = None;
            } else {
                current.push(ch);
            }
            continue;
        }
        match ch {
            '"' | '\'' => {
                quote = Some(ch);
                current.push(ch);
            }
            ',' => {
                let piece = current.trim();
                if piece.is_empty() {
                    return Err(SkillError::InvalidFrontmatter("empty item in flow list"));
                }
                items.push(unquote_scalar(piece)?);
                current.clear();
            }
            _ => current.push(ch),
        }
    }

    if quote.is_some() {
        return Err(SkillError::InvalidFrontmatter(
            "unclosed quote in flow list",
        ));
    }
    let tail = current.trim();
    if !tail.is_empty() {
        items.push(unquote_scalar(tail)?);
    }
    Ok(items)
}

fn unquote_scalar(raw: &str) -> Result<String, SkillError> {
    if let Some(body) = raw.strip_prefix('"') {
        let inner = body
            .strip_suffix('"')
            .ok_or(SkillError::InvalidFrontmatter("unclosed double quote"))?;
        let mut out = String::with_capacity(inner.len());
        let mut chars = inner.chars();
        while let Some(ch) = chars.next() {
            if ch == '\\' {
                match chars.next() {
                    Some('"') => out.push('"'),
                    Some('\\') => out.push('\\'),
                    Some('n') => out.push('\n'),
                    Some('t') => out.push('\t'),
                    _ => return Err(SkillError::InvalidFrontmatter("invalid escape sequence")),
                }
            } else {
                out.push(ch);
            }
        }
        return Ok(out);
    }
    if let Some(body) = raw.strip_prefix('\'') {
        let inner = body
            .strip_suffix('\'')
            .ok_or(SkillError::InvalidFrontmatter("unclosed single quote"))?;
        return Ok(inner.replace("''", "'"));
    }
    Ok(raw.to_owned())
}

fn take_required_scalar(
    entries: &BTreeMap<String, FmValue>,
    key: &str,
) -> Result<String, SkillError> {
    match entries.get(key) {
        Some(FmValue::Scalar(s)) if !s.trim().is_empty() => Ok(s.trim().to_owned()),
        Some(FmValue::Scalar(_)) => Err(SkillError::InvalidField {
            field: key.to_owned(),
            reason: "cannot be empty",
        }),
        Some(FmValue::List(_)) => Err(SkillError::InvalidField {
            field: key.to_owned(),
            reason: "expected scalar string",
        }),
        None => Err(SkillError::InvalidField {
            field: key.to_owned(),
            reason: "required field missing",
        }),
    }
}

fn take_optional_scalar(
    entries: &BTreeMap<String, FmValue>,
    key: &str,
) -> Result<Option<String>, SkillError> {
    match entries.get(key) {
        Some(FmValue::Scalar(s)) => Ok(Some(s.trim().to_owned())),
        Some(FmValue::List(_)) => Err(SkillError::InvalidField {
            field: key.to_owned(),
            reason: "expected scalar value",
        }),
        None => Ok(None),
    }
}

fn take_list(entries: &BTreeMap<String, FmValue>, key: &str) -> Result<Vec<String>, SkillError> {
    match entries.get(key) {
        Some(FmValue::List(items)) => Ok(items.clone()),
        Some(FmValue::Scalar(s)) if s.trim().is_empty() => Ok(Vec::new()),
        Some(FmValue::Scalar(s)) => Ok(vec![s.trim().to_owned()]),
        None => Ok(Vec::new()),
    }
}

fn parse_bool(raw: &str, field: &str) -> Result<bool, SkillError> {
    match raw {
        "true" => Ok(true),
        "false" => Ok(false),
        _ => Err(SkillError::InvalidField {
            field: field.to_owned(),
            reason: "expected true or false",
        }),
    }
}

fn parse_layer(raw: &str) -> Result<HarnessLayer, SkillError> {
    match raw.to_ascii_lowercase().as_str() {
        "0" | "h0" | "h0_frozen" => Ok(HarnessLayer::H0Frozen),
        "1" | "l1" | "skill" | "l1_skill" => Ok(HarnessLayer::L1Skill),
        "2" | "l2" | "experience" | "l2_experience" => Ok(HarnessLayer::L2Experience),
        _ => Err(SkillError::InvalidField {
            field: "layer".to_owned(),
            reason: "expected h0_frozen, l1_skill, or l2_experience",
        }),
    }
}

/// Pure-Rust SHA-256 hex digest for skill content deduplication / cache invalidation.
fn content_hash_hex(data: &[u8]) -> String {
    const K: [u32; 64] = [
        0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4,
        0xab1c5ed5, 0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe,
        0x9bdc06a7, 0xc19bf174, 0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f,
        0x4a7484aa, 0x5cb0a9dc, 0x76f988da, 0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7,
        0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967, 0x27b70a85, 0x2e1b2138, 0x4d2c6dfc,
        0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85, 0xa2bfe8a1, 0xa81a664b,
        0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070, 0x19a4c116,
        0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7,
        0xc67178f2,
    ];
    let mut state: [u32; 8] = [
        0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab,
        0x5be0cd19,
    ];
    let bit_len = (data.len() as u64).wrapping_mul(8);
    let (blocks, rem) = data.as_chunks::<64>();
    for block in blocks {
        compress_sha256(&mut state, block, &K);
    }
    let mut tail = [0u8; 128];
    tail[..rem.len()].copy_from_slice(rem);
    tail[rem.len()] = 0x80;
    let final_len = if rem.len() < 56 { 64 } else { 128 };
    tail[final_len - 8..final_len].copy_from_slice(&bit_len.to_be_bytes());
    compress_sha256(&mut state, &tail[..64], &K);
    if final_len == 128 {
        compress_sha256(&mut state, &tail[64..128], &K);
    }
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(64);
    for word in state {
        for byte in word.to_be_bytes() {
            out.push(HEX[(byte >> 4) as usize] as char);
            out.push(HEX[(byte & 0x0f) as usize] as char);
        }
    }
    out
}

fn compress_sha256(state: &mut [u32; 8], block: &[u8], k: &[u32; 64]) {
    let mut w = [0u32; 64];
    for (idx, word) in w.iter_mut().take(16).enumerate() {
        let off = idx * 4;
        *word = u32::from_be_bytes([block[off], block[off + 1], block[off + 2], block[off + 3]]);
    }
    for i in 16..64 {
        let s0 = w[i - 15].rotate_right(7) ^ w[i - 15].rotate_right(18) ^ (w[i - 15] >> 3);
        let s1 = w[i - 2].rotate_right(17) ^ w[i - 2].rotate_right(19) ^ (w[i - 2] >> 10);
        w[i] = w[i - 16]
            .wrapping_add(s0)
            .wrapping_add(w[i - 7])
            .wrapping_add(s1);
    }
    let [mut a, mut b, mut c, mut d, mut e, mut f, mut g, mut h] = *state;
    for i in 0..64 {
        let s1 = e.rotate_right(6) ^ e.rotate_right(11) ^ e.rotate_right(25);
        let ch = (e & f) ^ ((!e) & g);
        let t1 = h
            .wrapping_add(s1)
            .wrapping_add(ch)
            .wrapping_add(k[i])
            .wrapping_add(w[i]);
        let s0 = a.rotate_right(2) ^ a.rotate_right(13) ^ a.rotate_right(22);
        let maj = (a & b) ^ (a & c) ^ (b & c);
        let t2 = s0.wrapping_add(maj);
        h = g;
        g = f;
        f = e;
        e = d.wrapping_add(t1);
        d = c;
        c = b;
        b = a;
        a = t1.wrapping_add(t2);
    }
    state[0] = state[0].wrapping_add(a);
    state[1] = state[1].wrapping_add(b);
    state[2] = state[2].wrapping_add(c);
    state[3] = state[3].wrapping_add(d);
    state[4] = state[4].wrapping_add(e);
    state[5] = state[5].wrapping_add(f);
    state[6] = state[6].wrapping_add(g);
    state[7] = state[7].wrapping_add(h);
}
