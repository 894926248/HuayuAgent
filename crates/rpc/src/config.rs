//! Separate, versioned redb configuration projection. No I/O callbacks inside a write txn.
use crate::{ErrorCode::*, Result};
use huayu_agent_artifacts::Sha256Digest;
use huayu_agent_types::IdempotencyKey;
use redb::{Database, ReadableDatabase, ReadableTable, TableDefinition};
use serde::{Serialize, de::DeserializeOwned};
use serde_json::Value;
use std::path::Path;

const CONFIG: TableDefinition<&str, &[u8]> = TableDefinition::new("rpc_config_v1");
const RECEIPTS: TableDefinition<&str, &[u8]> = TableDefinition::new("rpc_admin_receipts_v1");
#[derive(Debug)]
pub struct ConfigStore(Database);
fn storage<E>(_: E) -> crate::ErrorCode {
    StorageCorrupted
}
fn encode<T: Serialize>(value: &T) -> Result<Vec<u8>> {
    serde_json::to_vec(value).map_err(|_| InternalError)
}
fn decode<T: DeserializeOwned>(bytes: &[u8]) -> Result<T> {
    serde_json::from_slice(bytes).map_err(storage)
}
fn replay(bytes: &[u8], digest: Sha256Digest) -> Result<Value> {
    let (previous, result): (Sha256Digest, Value) = decode(bytes)?;
    if digest != previous {
        return Err(IdempotencyConflict);
    }
    Ok(result)
}
impl ConfigStore {
    /// First install only. The caller supplies a private application directory.
    pub fn initialize(root: &Path) -> Result<Self> {
        let path = root.join("rpc.redb");
        std::fs::File::create_new(&path).map_err(storage)?;
        let db = Database::create(path).map_err(storage)?;
        let tx = db.begin_write().map_err(storage)?;
        tx.open_table(CONFIG).map_err(storage)?;
        tx.open_table(RECEIPTS).map_err(storage)?;
        tx.commit().map_err(storage)?;
        Ok(Self(db))
    }
    pub fn open_existing(root: &Path) -> Result<Self> {
        let db = Database::open(root.join("rpc.redb")).map_err(storage)?;
        let tx = db.begin_read().map_err(storage)?;
        tx.open_table(CONFIG).map_err(|_| StorageSchemaMismatch)?;
        tx.open_table(RECEIPTS).map_err(|_| StorageSchemaMismatch)?;
        Ok(Self(db))
    }
    pub(crate) fn load<T: DeserializeOwned + Default>(&self, domain: &str) -> Result<(u64, T)> {
        let tx = self.0.begin_read().map_err(storage)?;
        let table = tx.open_table(CONFIG).map_err(storage)?;
        match table.get(domain).map_err(storage)? {
            Some(bytes) => decode(bytes.value()),
            None => Ok((0, T::default())),
        }
    }
    pub(crate) fn receipt(
        &self,
        key: &IdempotencyKey,
        digest: Sha256Digest,
    ) -> Result<Option<Value>> {
        let tx = self.0.begin_read().map_err(storage)?;
        let table = tx.open_table(RECEIPTS).map_err(storage)?;
        table
            .get(key.as_str())
            .map_err(storage)?
            .map(|v| replay(v.value(), digest))
            .transpose()
    }
    pub(crate) fn save<T: Serialize>(
        &self,
        domain: &str,
        version: u64,
        dependency: Option<(&str, u64)>,
        state: &T,
        mutation: Option<&crate::Mutation>,
        result: Value,
    ) -> Result<Value> {
        let bytes = encode(&(version.checked_add(1).ok_or(InternalError)?, state))?;
        let receipt = mutation.map(|m| encode(&(m.digest, &result))).transpose()?;
        let tx = self.0.begin_write().map_err(storage)?;
        {
            let mut receipts = tx.open_table(RECEIPTS).map_err(storage)?;
            if let Some(m) = mutation
                && let Some(old) = receipts.get(m.key.as_str()).map_err(storage)?
            {
                return replay(old.value(), m.digest);
            }
            let mut table = tx.open_table(CONFIG).map_err(storage)?;
            for (name, expected) in std::iter::once((domain, version)).chain(dependency) {
                let current = match table.get(name).map_err(storage)? {
                    Some(v) => decode::<(u64, serde::de::IgnoredAny)>(v.value())?.0,
                    None => 0,
                };
                if expected != current {
                    return Err(InvalidStateTransition);
                }
            }
            table.insert(domain, bytes.as_slice()).map_err(storage)?;
            if let (Some(m), Some(receipt)) = (mutation, receipt) {
                receipts
                    .insert(m.key.as_str(), receipt.as_slice())
                    .map_err(storage)?;
            }
        }
        tx.commit().map_err(storage)?;
        Ok(result)
    }
}
