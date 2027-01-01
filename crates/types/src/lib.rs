#![forbid(unsafe_code)]
//! HuayuAgent/1 wire primitives. Raw identifiers enter only through parsing.

use serde::{Deserialize, Serialize};
use std::num::NonZeroUsize;
use thiserror::Error;

pub const PROTOCOL_ID: &str = "HuayuAgent/1";
pub const HEADER_PREFIX: &str = "X-HuayuAgent-";
pub const ENV_PREFIX: &str = "HUAYUAGENT_";

#[derive(Clone, Copy, Debug, Eq, PartialEq, Error)]
pub enum ParseError {
    #[error("invalid compact identifier")]
    Identifier,
    #[error("expected a nonempty RFC 8941 quoted key of at most 128 bytes")]
    IdempotencyKey,
    #[error("expected a normalized relative path")]
    Path,
    #[error("problem status or retry policy conflicts with error code")]
    Problem,
    #[error("sequence exhausted")]
    Overflow,
}

// Use the same wire budget as the idempotency field for compact IDs.
pub const MAX_ID_BYTES: usize = 128;
fn compact(value: &str) -> Result<(), ParseError> {
    if (1..=MAX_ID_BYTES).contains(&value.len())
        && value
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
    {
        Ok(())
    } else {
        Err(ParseError::Identifier)
    }
}

fn quoted_key(value: &str) -> Result<(), ParseError> {
    let err = ParseError::IdempotencyKey;
    let body = value
        .strip_prefix('"')
        .and_then(|s| s.strip_suffix('"'))
        .ok_or(err)?;
    if body.is_empty() || value.len() > 128 {
        return Err(err);
    }
    let mut bytes = body.bytes();
    while let Some(byte) = bytes.next() {
        match byte {
            b'\\' if matches!(bytes.next(), Some(b'"' | b'\\')) => (),
            0x20..=0x21 | 0x23..=0x5b | 0x5d..=0x7e => (),
            _ => return Err(err),
        }
    }
    Ok(())
}

fn relative_path(value: &str) -> Result<(), ParseError> {
    if value.contains(['\\', ':'])
        || value.chars().any(char::is_control)
        || value
            .split('/')
            .any(|s| matches!(s, "" | "." | "..") || s.ends_with([' ', '.']))
    {
        return Err(ParseError::Path);
    }
    Ok(())
}

macro_rules! strings {
    ($parse:ident: $($name:ident),+ $(,)?) => {$(
        #[derive(Clone, Eq, PartialEq, Hash, Ord, PartialOrd, Serialize, Deserialize)]
        #[serde(try_from = "String")]
        pub struct $name(String);
        impl $name {
            pub fn as_str(&self) -> &str { &self.0 }
        }
        impl TryFrom<String> for $name {
            type Error = ParseError;
            fn try_from(value: String) -> Result<Self, Self::Error> {
                $parse(&value)?;
                Ok(Self(value))
            }
        }
        impl std::str::FromStr for $name {
            type Err = ParseError;
            fn from_str(s: &str) -> Result<Self, Self::Err> { Self::try_from(s.to_owned()) }
        }
        impl std::fmt::Debug for $name {
            fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
                f.write_str(concat!(stringify!($name), "([redacted])"))
            }
        }
    )+};
}
strings!(compact: BotId, ChatId, ItemId, DecisionId, RunId, TurnId, ToolCallId, WorkerId,
    AutomationId, ArtifactId, ScopeId, McpServerId, SkillId, CredentialRef, DeviceId, LessonId);
strings!(quoted_key: IdempotencyKey);
strings!(relative_path: NormalizedRelPath);

#[derive(Clone, Copy, Debug, Eq, PartialEq, Hash, Serialize, Deserialize)]
pub struct RequestDigest(pub [u8; 32]);

macro_rules! counters {
    ($($name:ident),+) => {$(
        #[derive(Clone, Copy, Debug, Eq, PartialEq, Ord, PartialOrd, Hash, Serialize, Deserialize)]
        pub struct $name(pub u64);
        impl $name {
            pub fn next(self) -> Result<Self, ParseError> {
                self.0.checked_add(1).map(Self).ok_or(ParseError::Overflow)
            }
        }
    )+};
}
counters!(LeaseEpoch, WriterEpoch, BatchSeq);
impl BatchSeq {
    pub fn immediately_follows(self, previous: Self) -> bool {
        previous.0.checked_add(1) == Some(self.0)
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq, Hash, Serialize, Deserialize)]
pub enum AuthzPlane {
    Admin,
    Data,
    Pair,
}
impl AuthzPlane {
    pub fn allows_admin_mutation(self) -> bool {
        self == Self::Admin
    }
    pub fn allows_telemetry_read(self) -> bool {
        self == Self::Data
    }
    pub fn allows_pairing(self) -> bool {
        self == Self::Pair
    }
}

#[derive(Clone, Debug, Eq, PartialEq, Hash, Serialize, Deserialize)]
pub struct ScopeTuple {
    pub plane: AuthzPlane,
    pub bot_id: Option<BotId>,
    pub chat_id: Option<ChatId>,
    pub device_id: DeviceId,
    pub auth_epoch: u64,
}

/// Harness² Loop-2 evidence. A lesson records a complete block/fix/pass cycle.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct ExperienceLesson {
    pub id: LessonId,
    pub paths: Vec<NormalizedRelPath>,
    pub block: String,
    pub fix: String,
    pub pass: String,
}

/// Parsed from `h0_red_zone`; the frozen file set is configuration, not code.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
pub struct FrozenH0Policy {
    pub max_bytes: NonZeroUsize,
    pub files: Vec<NormalizedRelPath>,
}
impl FrozenH0Policy {
    pub fn protects(&self, path: &NormalizedRelPath) -> bool {
        self.files.contains(path)
    }
}

macro_rules! error_codes {
    ($($name:ident => ($wire:literal, $status:literal, $retry:literal, $detail:literal)),+ $(,)?) => {
        #[derive(Clone, Copy, Debug, Eq, PartialEq, Serialize, Deserialize, Error)]
        pub enum ErrorCode { $(#[serde(rename = $wire)] #[error($detail)] $name),+ }
        impl ErrorCode {
            pub fn status(self) -> u16 { match self { $(Self::$name => $status),+ } }
            pub fn retryable(self) -> bool { match self { $(Self::$name => $retry),+ } }
            pub fn as_str(self) -> &'static str { match self { $(Self::$name => $wire),+ } }
        }
    };
}
error_codes! {
    InvalidArgument => ("INVALID_ARGUMENT",400,false,"Invalid request argument"),
    Unauthenticated => ("UNAUTHENTICATED",401,false,"Authentication required"),
    PermissionDenied => ("PERMISSION_DENIED",403,false,"Access denied"),
    NotFound => ("NOT_FOUND",404,false,"Resource not found"),
    IdempotencyConflict => ("IDEMPOTENCY_CONFLICT",409,false,"Key was used with different arguments"),
    InvalidStateTransition => ("INVALID_STATE_TRANSITION",409,false,"Invalid state transition"),
    StaleLeaseEpoch => ("STALE_LEASE_EPOCH",409,false,"Write lease expired"),
    CursorOutOfRange => ("CURSOR_OUT_OF_RANGE",410,false,"Cursor must be reset"),
    RateLimited => ("RATE_LIMITED",429,true,"Request rate limited"),
    ProviderDeterministic4xx => ("PROVIDER_DETERMINISTIC_4XX",422,false,"Provider rejected the request"),
    ProviderUnavailable => ("PROVIDER_UNAVAILABLE",502,true,"Provider temporarily unavailable"),
    StorageSchemaMismatch => ("STORAGE_SCHEMA_MISMATCH",500,false,"Unsupported storage schema"),
    StorageCorrupted => ("STORAGE_CORRUPTED",500,false,"Storage integrity check failed"),
    BridgeUnavailable => ("BRIDGE_UNAVAILABLE",503,true,"External bridge unavailable"),
    ScopeRecovering => ("SCOPE_RECOVERING",503,true,"Scope recovery in progress"),
    InternalError => ("INTERNAL_ERROR",500,false,"Internal operation failed"),
}

/// RFC 9457. Never retain untrusted diagnostic strings, including extension keys.
/// All output (including Debug) is rebuilt from the closed error catalog.
#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
#[serde(try_from = "IncomingProblem")]
pub struct ProblemDetails {
    #[serde(rename = "type")]
    type_uri: String,
    title: String,
    status: u16,
    code: ErrorCode,
    detail: String,
    retryable: bool,
    user_action: Option<String>,
    instance: Option<String>,
}

#[derive(Deserialize)]
struct IncomingProblem {
    status: u16,
    code: ErrorCode,
    retryable: bool,
}
impl TryFrom<IncomingProblem> for ProblemDetails {
    type Error = ParseError;
    fn try_from(raw: IncomingProblem) -> Result<Self, ParseError> {
        if raw.retryable != raw.code.retryable() {
            return Err(ParseError::Problem);
        }
        Self::try_new(raw.code, raw.status)
    }
}
impl ProblemDetails {
    pub fn try_new(code: ErrorCode, status: u16) -> Result<Self, ParseError> {
        if status != code.status() || status == 426 {
            return Err(ParseError::Problem);
        }
        Ok(Self::new(code))
    }
    pub fn new(code: ErrorCode) -> Self {
        Self {
            type_uri: format!("urn:huayu-agent:problem:{}", code.as_str()),
            title: code.as_str().to_owned(),
            status: code.status(),
            code,
            detail: code.to_string(),
            retryable: code.retryable(),
            user_action: None,
            instance: None,
        }
    }
    pub fn code(&self) -> ErrorCode {
        self.code
    }
    pub fn status(&self) -> u16 {
        self.status
    }
    pub fn retryable(&self) -> bool {
        self.retryable
    }
    pub fn detail(&self) -> &str {
        &self.detail
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::{from_value, json, to_value};

    #[test]
    fn compact_ids_are_checked_on_both_entry_paths() {
        for raw in [
            "",
            " ",
            "a/b",
            "a\0b",
            "..",
            "é",
            &"a".repeat(MAX_ID_BYTES + 1),
        ] {
            assert!(raw.parse::<RunId>().is_err());
            assert!(from_value::<BotId>(json!(raw)).is_err());
        }
        let id: ChatId = "chat_0-1".parse().unwrap();
        assert_eq!(to_value(id).unwrap(), "chat_0-1");
        assert!("x".repeat(MAX_ID_BYTES).parse::<WorkerId>().is_ok());
        assert!(from_value::<RequestDigest>(json!([1, 2])).is_err());
    }
    #[test]
    fn quoted_field_syntax_and_budget() {
        for raw in [
            "",
            "key",
            "\"\"",
            "\"a\"b\"",
            "\"a\\n\"",
            "\"a\n\"",
            &format!("\"{}\"", "x".repeat(127)),
        ] {
            assert!(raw.parse::<IdempotencyKey>().is_err());
        }
        assert!(r#""a\"b\\c""#.parse::<IdempotencyKey>().is_ok());
        assert!(
            format!("\"{}\"", "x".repeat(126))
                .parse::<IdempotencyKey>()
                .is_ok()
        );
    }
    #[test]
    fn paths_and_frozen_policy() {
        for raw in ["", "/tmp", "../a", "C:/x", "x\\y", "a/./b", "a//b", "a\0"] {
            assert!(raw.parse::<NormalizedRelPath>().is_err());
        }
        let policy: FrozenH0Policy =
            from_value(json!({"max_bytes":5120,"files":["AGENTS.md"]})).unwrap();
        assert!(policy.protects(&"AGENTS.md".parse().unwrap()));
        assert!(!policy.protects(&"references/经验.md".parse().unwrap()));
    }
    #[test]
    fn planes_are_disjoint() {
        for plane in [AuthzPlane::Admin, AuthzPlane::Data, AuthzPlane::Pair] {
            assert_eq!(plane.allows_admin_mutation(), plane == AuthzPlane::Admin);
            assert_eq!(plane.allows_telemetry_read(), plane == AuthzPlane::Data);
            assert_eq!(plane.allows_pairing(), plane == AuthzPlane::Pair);
        }
    }
    #[test]
    fn problem_redacts_all_untrusted_fields() {
        let canonical = ProblemDetails::new(ErrorCode::Unauthenticated);
        let mut raw = to_value(&canonical).unwrap();
        for key in [
            "type",
            "title",
            "detail",
            "instance",
            "user_action",
            "extensions",
            "api_key",
        ] {
            raw[key] = json!("Bearer secret /home/private");
        }
        let parsed: ProblemDetails = from_value(raw).unwrap();
        assert_eq!(parsed, canonical);
        assert!(!format!("{parsed:?}").contains("secret"));
        assert_eq!(to_value(parsed).unwrap(), to_value(canonical).unwrap());
    }
    #[test]
    fn forbidden_status_and_retry_override() {
        use ErrorCode::*;
        for code in [
            InvalidArgument,
            Unauthenticated,
            PermissionDenied,
            NotFound,
            IdempotencyConflict,
            InvalidStateTransition,
            StaleLeaseEpoch,
            CursorOutOfRange,
            ProviderDeterministic4xx,
        ] {
            assert!(!code.retryable());
            assert!(ProblemDetails::try_new(code, 426).is_err());
            let mut raw = to_value(ProblemDetails::new(code)).unwrap();
            raw["status"] = json!(426);
            assert!(from_value::<ProblemDetails>(raw.clone()).is_err());
            raw["status"] = json!(code.status());
            raw["retryable"] = json!(true);
            assert!(from_value::<ProblemDetails>(raw).is_err());
        }
        assert!(RateLimited.retryable());
    }
}
