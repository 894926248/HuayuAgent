//! Blocking, application-private UniFFI facade. Android owns the IO dispatcher.
mod host;

use host::{AndroidHost, Clock};
use huayu_agent_events::{BatchCursor, BatchPosition};
use huayu_agent_rpc::{
    AuthzPlane, ConfigStore, CoreRpc, ErrorCode, ModelsDev, ProjectionStorePort, Storage,
};
use huayu_agent_types::{BatchSeq, ProblemDetails, ScopeId};
use serde_json::{Value, json};
use std::{
    num::NonZeroUsize,
    panic::{AssertUnwindSafe, catch_unwind},
    path::Path,
    sync::{Arc, RwLock},
    time::Duration,
};

uniffi::setup_scaffolding!();

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum FfiError {
    #[error("Core operation failed: {code}")]
    Failed { code: String },
}

impl From<ErrorCode> for FfiError {
    fn from(error: ErrorCode) -> Self {
        Self::Failed {
            code: error.as_str().into(),
        }
    }
}

// Do not forward panic payloads or OS/Keystore diagnostics to foreign callers.
fn boundary<T>(op: impl FnOnce() -> Result<T, ErrorCode>) -> Result<T, FfiError> {
    catch_unwind(AssertUnwindSafe(op))
        .map_err(|_| ErrorCode::InternalError)?
        .map_err(Into::into)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum Plane {
    Admin,
    Data,
    Pair,
}

impl From<Plane> for AuthzPlane {
    fn from(value: Plane) -> Self {
        match value {
            Plane::Admin => Self::Admin,
            Plane::Data => Self::Data,
            Plane::Pair => Self::Pair,
        }
    }
}

#[uniffi::export]
pub fn plane_for(method: String) -> Option<Plane> {
    CoreRpc::methods()
        .find(|m| m.name == method)
        .map(|m| match m.plane {
            AuthzPlane::Admin => Plane::Admin,
            AuthzPlane::Data => Plane::Data,
            AuthzPlane::Pair => Plane::Pair,
        })
}

#[uniffi::export(callback_interface)]
pub trait HostBridgeCallback: Send + Sync {
    // No plaintext crosses the ABI merely to check a reference.
    fn credential_exists(&self, credential_ref: String) -> bool;
}

#[uniffi::export(callback_interface)]
pub trait EventStreamListener: Send + Sync {
    fn on_events_json(&self, batch_json: String);
    fn on_stream_closed(&self, reason_json: String);
}

#[derive(Debug)]
struct State {
    rpc: CoreRpc,
    storage: Arc<Storage>,
}

#[derive(Debug, uniffi::Object)]
pub struct HuayuAgentEngine(RwLock<Option<State>>);

impl HuayuAgentEngine {
    fn start(
        root: String,
        init: bool,
        callback: Box<dyn HostBridgeCallback>,
    ) -> Result<Arc<Self>, FfiError> {
        boundary(|| {
            let root = Path::new(&root);
            let (storage, config) = if init {
                // Keep the generation exactly representable by Android's signed Long.
                let generation = std::time::SystemTime::now()
                    .duration_since(std::time::UNIX_EPOCH)
                    .map_err(|_| ErrorCode::InternalError)?
                    .as_micros();
                let store = Storage::initialize(
                    root,
                    u64::try_from(generation).map_err(|_| ErrorCode::InternalError)?,
                )?;
                store.set_global_permissions(huayu_agent_rpc::Permissions {
                    external_storage: false,
                    privileged_execution: false,
                })?;
                (store, ConfigStore::initialize(root)?)
            } else {
                (
                    Storage::open_existing(root)?,
                    ConfigStore::open_existing(root)?,
                )
            };
            let storage = Arc::new(storage);
            let host = AndroidHost {
                storage: storage.clone(),
                callback,
            };
            let source = ModelsDev {
                timeout: Duration::from_secs(4),
                byte_budget: NonZeroUsize::new(16 << 20).ok_or(ErrorCode::InternalError)?,
                max_age: Duration::from_secs(86400),
            };
            let rpc = CoreRpc::new(
                config,
                Arc::new(host),
                Arc::new(source),
                Arc::new(Clock::default()),
            );
            Ok(Arc::new(Self(RwLock::new(Some(State { rpc, storage })))))
        })
    }

    fn with_state<T>(
        &self,
        op: impl FnOnce(&State) -> Result<T, ErrorCode>,
    ) -> Result<T, ErrorCode> {
        let guard = self.0.read().map_err(|_| ErrorCode::InternalError)?;
        op(guard.as_ref().ok_or(ErrorCode::InvalidStateTransition)?)
    }
}

#[uniffi::export]
impl HuayuAgentEngine {
    #[uniffi::constructor]
    pub fn initialize(
        root: String,
        host: Box<dyn HostBridgeCallback>,
    ) -> Result<Arc<Self>, FfiError> {
        Self::start(root, true, host)
    }

    #[uniffi::constructor]
    pub fn open(root: String, host: Box<dyn HostBridgeCallback>) -> Result<Arc<Self>, FfiError> {
        Self::start(root, false, host)
    }

    pub fn call_rpc(&self, trusted_plane: Plane, input: String) -> Result<String, FfiError> {
        boundary(|| self.with_state(|s| Ok(s.rpc.call_json(trusted_plane.into(), &input))))
    }

    /// One bounded page per call. The Android subscription owns cancellation and backpressure.
    pub fn poll_events(
        &self,
        scope_id: String,
        cursor_json: Option<String>,
        listener: Box<dyn EventStreamListener>,
    ) -> Result<Option<String>, FfiError> {
        boundary(|| {
            let response = self.with_state(|state| {
                let scope_id = ScopeId::try_from(scope_id).map_err(|_| ErrorCode::InvalidArgument)?;
                let cursor = match cursor_json {
                    Some(raw) => serde_json::from_str::<BatchCursor>(&raw).map_err(|_| ErrorCode::InvalidArgument)?,
                    None => BatchCursor { stream_incarnation: state.storage.watermark(&scope_id)?.stream_incarnation, scope_id: scope_id.clone(), batch_seq: BatchSeq(0), batch_pos: BatchPosition::BatchEnd },
                };
                if cursor.scope_id != scope_id { return Err(ErrorCode::InvalidArgument); }
                let request = json!({"protocol":huayu_agent_types::PROTOCOL_ID,"requestId":"stream","plane":"Data","method":"events.pull","params":{"limit":128},"cursor":cursor});
                let response = state.rpc.call_json(AuthzPlane::Data, &request.to_string());
                serde_json::from_str::<Value>(&response).map_err(|_| ErrorCode::InternalError)
            });
            // Foreign listeners may re-enter or cancel: never call them under the lifecycle lock.
            match response {
                Err(error) => {
                    listener.on_stream_closed(json!(ProblemDetails::new(error)).to_string())
                }
                Ok(reply) if reply["ok"] == false => {
                    listener.on_stream_closed(reply["problem"].to_string())
                }
                Ok(reply) => {
                    let batch = reply["result"].as_array().ok_or(ErrorCode::InternalError)?;
                    if !batch.is_empty() {
                        listener.on_events_json(reply["result"].to_string());
                    }
                    return Ok(Some(reply["nextCursor"].to_string()));
                }
            }
            Ok(None)
        })
    }

    pub fn shutdown(&self) -> Result<(), FfiError> {
        boundary(|| {
            let state = self.0.write().map_err(|_| ErrorCode::InternalError)?.take();
            drop(state);
            Ok(())
        })
    }
}

#[cfg(test)]
mod tests;
