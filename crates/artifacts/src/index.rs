use crate::digest::{Sha256Digest, sha256_bytes};
use crate::error::ArtifactError;
use crate::metadata::{ArtifactKind, ArtifactMeta};
use crate::path_guard::{
    has_forbidden_sqlite_extension, sanitize_export_filename, validate_safe_rel_path,
};
use huayu_agent_types::{ArtifactId, BotId, ChatId, NormalizedRelPath, RunId, ToolCallId};
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, BTreeSet};

/// Current wire/storage schema version for `ArtifactRecord`.
pub const ARTIFACT_RECORD_SCHEMA_VERSION: u16 = 1;

/// Provenance linking an artifact back to its producing run/chat/bot/tool call.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct ArtifactOrigin {
    pub run_id: RunId,
    pub chat_id: Option<ChatId>,
    pub bot_id: Option<BotId>,
    pub tool_call_id: Option<ToolCallId>,
}

/// Strongly typed `ArtifactIndexV1` record persisted in `redb` table `artifacts`.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct ArtifactRecord {
    pub schema_version: u16,
    pub id: ArtifactId,
    pub kind: ArtifactKind,
    pub rel_path: NormalizedRelPath,
    pub display_name: String,
    pub mime_type: String,
    pub size_bytes: u64,
    pub sha256: Sha256Digest,
    pub origin: ArtifactOrigin,
    pub created_at_ms: i64,
    pub pinned: bool,
    pub meta: ArtifactMeta,
    #[serde(default)]
    pub tags: Vec<String>,
}

impl ArtifactRecord {
    /// Validates invariants before insertion into the index or persistence.
    pub fn validate(&self) -> Result<(), ArtifactError> {
        if self.schema_version != ARTIFACT_RECORD_SCHEMA_VERSION {
            return Err(ArtifactError::UnsupportedSchemaVersion(self.schema_version));
        }
        validate_safe_rel_path(self.rel_path.as_str())?;
        if has_forbidden_sqlite_extension(&self.display_name) {
            return Err(ArtifactError::InvalidPath {
                reason: crate::error::PathRejectReason::ForbiddenSqliteExtension,
            });
        }
        if self.display_name.trim().is_empty() {
            return Err(ArtifactError::InvalidMetadata("empty display_name"));
        }
        if self.mime_type.trim().is_empty() {
            return Err(ArtifactError::InvalidMetadata("empty mime_type"));
        }
        Ok(())
    }
}

/// Query filter for listing indexed artifacts deterministically.
#[derive(Clone, Debug, Default, Eq, PartialEq, Serialize, Deserialize)]
pub struct ArtifactQuery {
    pub run_id: Option<RunId>,
    pub chat_id: Option<ChatId>,
    pub kind: Option<ArtifactKind>,
    pub tag: Option<String>,
    pub pinned_only: bool,
    pub path_prefix: Option<String>,
    pub text_filter: Option<String>,
    pub offset: usize,
    pub limit: Option<usize>,
}

/// Deterministic in-memory artifact index (`BTreeMap` keyed by `ArtifactId`).
#[derive(Clone, Debug, Default)]
pub struct ArtifactIndex {
    records: BTreeMap<ArtifactId, ArtifactRecord>,
}

impl ArtifactIndex {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn len(&self) -> usize {
        self.records.len()
    }

    pub fn is_empty(&self) -> bool {
        self.records.is_empty()
    }

    pub fn insert(&mut self, record: ArtifactRecord) -> Result<(), ArtifactError> {
        record.validate()?;
        if self.records.contains_key(&record.id) {
            return Err(ArtifactError::DuplicateArtifact(record.id));
        }
        self.records.insert(record.id.clone(), record);
        Ok(())
    }

    pub fn upsert(
        &mut self,
        record: ArtifactRecord,
    ) -> Result<Option<ArtifactRecord>, ArtifactError> {
        record.validate()?;
        Ok(self.records.insert(record.id.clone(), record))
    }

    pub fn get(&self, id: &ArtifactId) -> Option<&ArtifactRecord> {
        self.records.get(id)
    }

    pub fn remove(&mut self, id: &ArtifactId) -> Result<ArtifactRecord, ArtifactError> {
        self.records
            .remove(id)
            .ok_or_else(|| ArtifactError::NotFound(id.clone()))
    }

    pub fn set_pinned(&mut self, id: &ArtifactId, pinned: bool) -> Result<(), ArtifactError> {
        let rec = self
            .records
            .get_mut(id)
            .ok_or_else(|| ArtifactError::NotFound(id.clone()))?;
        rec.pinned = pinned;
        Ok(())
    }

    pub fn total_bytes(&self) -> u64 {
        self.records
            .values()
            .fold(0u64, |acc, r| acc.saturating_add(r.size_bytes))
    }

    pub fn find_by_digest(&self, digest: &Sha256Digest) -> Vec<&ArtifactRecord> {
        self.records
            .values()
            .filter(|r| r.sha256.constant_time_eq(digest))
            .collect()
    }

    pub fn verify_integrity(
        &self,
        id: &ArtifactId,
        actual_bytes: &[u8],
    ) -> Result<(), ArtifactError> {
        let rec = self
            .records
            .get(id)
            .ok_or_else(|| ArtifactError::NotFound(id.clone()))?;
        if actual_bytes.len() as u64 != rec.size_bytes {
            return Err(ArtifactError::DigestMismatch);
        }
        let actual_digest = sha256_bytes(actual_bytes);
        if !rec.sha256.constant_time_eq(&actual_digest) {
            return Err(ArtifactError::DigestMismatch);
        }
        Ok(())
    }

    /// Returns matching records ordered by `created_at_ms` descending, then `id` ascending.
    pub fn list(&self, query: &ArtifactQuery) -> Vec<&ArtifactRecord> {
        let needle = query.text_filter.as_deref().map(str::to_ascii_lowercase);
        let mut matched: Vec<&ArtifactRecord> = self
            .records
            .values()
            .filter(|rec| matches_query(rec, query, needle.as_deref()))
            .collect();
        matched.sort_by(|a, b| {
            b.created_at_ms
                .cmp(&a.created_at_ms)
                .then_with(|| a.id.cmp(&b.id))
        });

        let iter = matched.into_iter().skip(query.offset);
        match query.limit {
            Some(limit) => iter.take(limit).collect(),
            None => iter.collect(),
        }
    }

    pub fn all_records(&self) -> Vec<&ArtifactRecord> {
        self.records.values().collect()
    }
}

fn matches_query(rec: &ArtifactRecord, q: &ArtifactQuery, needle: Option<&str>) -> bool {
    if let Some(run_id) = &q.run_id
        && &rec.origin.run_id != run_id
    {
        return false;
    }
    if let Some(chat_id) = &q.chat_id
        && rec.origin.chat_id.as_ref() != Some(chat_id)
    {
        return false;
    }
    if let Some(kind) = q.kind
        && rec.kind != kind
    {
        return false;
    }
    if q.pinned_only && !rec.pinned {
        return false;
    }
    if let Some(tag) = &q.tag
        && !rec.tags.iter().any(|t| t == tag)
    {
        return false;
    }
    if let Some(prefix) = &q.path_prefix
        && !rec.rel_path.as_str().starts_with(prefix.as_str())
    {
        return false;
    }
    if let Some(text) = needle {
        let in_name = rec.display_name.to_ascii_lowercase().contains(text);
        let in_path = rec.rel_path.as_str().to_ascii_lowercase().contains(text);
        let in_tags = rec
            .tags
            .iter()
            .any(|t| t.to_ascii_lowercase().contains(text));
        if !(in_name || in_path || in_tags) {
            return false;
        }
    }
    true
}

/// Retention thresholds for pure artifact cleanup planning.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct RetentionPolicy {
    pub max_total_bytes: Option<u64>,
    pub max_count: Option<usize>,
    pub max_age_ms: Option<i64>,
    pub keep_pinned: bool,
    #[serde(default)]
    pub protected_runs: Vec<RunId>,
}

/// Result of evaluating a `RetentionPolicy` over the current index snapshot.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct CleanupPlan {
    pub delete_ids: Vec<ArtifactId>,
    pub freed_bytes: u64,
    pub remaining_bytes: u64,
    pub kept_count: usize,
}

/// Computes which unpinned, unprotected artifacts should be evicted oldest-first.
pub fn plan_cleanup(
    records: &[&ArtifactRecord],
    policy: &RetentionPolicy,
    now_ms: i64,
) -> Result<CleanupPlan, ArtifactError> {
    if let Some(max_age) = policy.max_age_ms
        && max_age < 0
    {
        return Err(ArtifactError::InvalidRetentionPolicy("negative max_age_ms"));
    }

    let protected: BTreeSet<&RunId> = policy.protected_runs.iter().collect();
    let mut ordered: Vec<&ArtifactRecord> = records.to_vec();
    ordered.sort_by(|a, b| {
        a.created_at_ms
            .cmp(&b.created_at_ms)
            .then_with(|| a.id.cmp(&b.id))
    });

    let mut total_bytes = ordered
        .iter()
        .fold(0u64, |acc, r| acc.saturating_add(r.size_bytes));
    let mut kept_count = ordered.len();
    let mut marked: BTreeSet<ArtifactId> = BTreeSet::new();
    let mut delete_ids = Vec::new();
    let mut freed_bytes = 0u64;

    let is_evictable = |rec: &ArtifactRecord| -> bool {
        if policy.keep_pinned && rec.pinned {
            return false;
        }
        if protected.contains(&rec.origin.run_id) {
            return false;
        }
        true
    };

    // Pass 1: age expiration.
    if let Some(max_age) = policy.max_age_ms {
        let cutoff = now_ms.saturating_sub(max_age);
        for rec in &ordered {
            if rec.created_at_ms < cutoff && is_evictable(rec) && marked.insert(rec.id.clone()) {
                delete_ids.push(rec.id.clone());
                freed_bytes = freed_bytes.saturating_add(rec.size_bytes);
                total_bytes = total_bytes.saturating_sub(rec.size_bytes);
                kept_count = kept_count.saturating_sub(1);
            }
        }
    }

    // Pass 2: count and byte budget trimming, oldest-first.
    for rec in &ordered {
        let over_count = policy.max_count.is_some_and(|max| kept_count > max);
        let over_bytes = policy.max_total_bytes.is_some_and(|max| total_bytes > max);
        if !(over_count || over_bytes) {
            break;
        }
        if is_evictable(rec) && marked.insert(rec.id.clone()) {
            delete_ids.push(rec.id.clone());
            freed_bytes = freed_bytes.saturating_add(rec.size_bytes);
            total_bytes = total_bytes.saturating_sub(rec.size_bytes);
            kept_count = kept_count.saturating_sub(1);
        }
    }

    Ok(CleanupPlan {
        delete_ids,
        freed_bytes,
        remaining_bytes: total_bytes,
        kept_count,
    })
}

/// Request to export an indexed artifact to a caller-supplied relative path.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct ExportRequest {
    pub artifact_id: ArtifactId,
    pub target_dir: Option<String>,
    pub target_filename: String,
    pub max_bytes: u64,
}

/// Validated export plan safe to hand off to an adapter (e.g. SAF).
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct ExportPlan {
    pub artifact_id: ArtifactId,
    pub source_rel_path: NormalizedRelPath,
    pub dest_rel_path: NormalizedRelPath,
    pub expected_sha256: Sha256Digest,
    pub size_bytes: u64,
}

/// Validates destination safety, SQLite ban, and size limit before exporting an artifact.
pub fn plan_export(
    index: &ArtifactIndex,
    request: &ExportRequest,
) -> Result<ExportPlan, ArtifactError> {
    let record = index
        .get(&request.artifact_id)
        .ok_or_else(|| ArtifactError::NotFound(request.artifact_id.clone()))?;
    if record.size_bytes > request.max_bytes {
        return Err(ArtifactError::SizeLimitExceeded {
            actual: record.size_bytes,
            limit: request.max_bytes,
        });
    }
    let filename = sanitize_export_filename(&request.target_filename)?;
    let dest_rel_path = match &request.target_dir {
        Some(dir) if !dir.is_empty() => {
            let safe_dir = validate_safe_rel_path(dir)?;
            validate_safe_rel_path(&format!("{}/{filename}", safe_dir.as_str()))?
        }
        _ => validate_safe_rel_path(&filename)?,
    };

    Ok(ExportPlan {
        artifact_id: record.id.clone(),
        source_rel_path: record.rel_path.clone(),
        dest_rel_path,
        expected_sha256: record.sha256,
        size_bytes: record.size_bytes,
    })
}
