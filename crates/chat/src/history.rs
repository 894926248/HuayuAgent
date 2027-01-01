//! Finalized turns are indivisible pruning units, including all parallel tool results.
use huayu_agent_types::ChatId;
use serde_json::Value;
use std::{collections::VecDeque, num::NonZeroUsize};

#[derive(Clone, Debug, Default)]
pub struct History(VecDeque<(usize, Vec<Value>)>);
impl History {
    pub(crate) fn bytes(&self) -> usize {
        self.0.iter().map(|(n, _)| n).sum()
    }
    pub(crate) fn commit(&mut self, group: Vec<Value>) {
        let bytes = group.iter().map(|m| m.to_string().len() + 1).sum();
        self.0.push_back((bytes, group));
    }
    /// Budget counts canonical JSON bytes plus a separator per message.
    pub fn suffix(&self, mut bytes: usize) -> Vec<Value> {
        let mut first = self.0.len();
        for (cost, _) in self.0.iter().rev() {
            if *cost > bytes {
                break;
            }
            bytes -= cost;
            first -= 1;
        }
        self.0
            .range(first..)
            .flat_map(|(_, messages)| messages.iter().cloned())
            .collect()
    }
}

/// Read-only projections, not the authoritative chat history. Both keys and
/// serialized payloads count against the caller's memory budget.
#[derive(Debug)]
pub struct Snapshots {
    budget: NonZeroUsize,
    used: usize,
    entries: VecDeque<(ChatId, Box<[u8]>)>,
}
impl Snapshots {
    pub fn new(budget: NonZeroUsize) -> Self {
        Self {
            budget,
            used: 0,
            entries: VecDeque::new(),
        }
    }
    fn take(&mut self, id: &ChatId) -> Option<(ChatId, Box<[u8]>)> {
        let index = self.entries.iter().position(|(key, _)| key == id)?;
        self.entries.remove(index)
    }
    pub fn get(&mut self, id: &ChatId) -> Option<&[u8]> {
        let entry = self.take(id)?;
        self.entries.push_back(entry);
        self.entries.back().map(|(_, bytes)| bytes.as_ref())
    }
    /// Oversized replacements invalidate their stale predecessor.
    pub fn insert(&mut self, id: ChatId, snapshot: Box<[u8]>) -> bool {
        let key_bytes = id.as_str().len();
        if let Some((_, old)) = self.take(&id) {
            self.used -= key_bytes + old.len();
        }
        let cost = key_bytes + snapshot.len();
        if cost > self.budget.get() {
            return false;
        }
        while self.budget.get() - self.used < cost {
            let (key, old) = self
                .entries
                .pop_front()
                .unwrap_or_else(|| unreachable!("nonzero snapshot weight"));
            self.used -= key.as_str().len() + old.len();
        }
        self.entries.push_back((id, snapshot));
        self.used += cost;
        true
    }
}
