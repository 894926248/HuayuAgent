#![forbid(unsafe_code)]
//! Single-owner scheduling domain. The host supplies measured budgets and resolved
//! route keys, persists transcripts by WorkerId and stops the returned cancellation set.
use huayu_agent_events::WorkerStatus;
use huayu_agent_ports::ResultRef;
use huayu_agent_types::{BotId, ItemId, NormalizedRelPath, RunId, ScopeId, WorkerId};
use serde::{Deserialize, Serialize};
use std::{
    collections::{BTreeMap, BTreeSet, VecDeque},
    num::NonZeroUsize,
};
use thiserror::Error;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ProjectId(pub ScopeId);
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ModelRoute(pub ScopeId);
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ExecutionRoute(pub ScopeId);

#[derive(Debug, Clone, Copy)]
pub struct Budget {
    pub slots: NonZeroUsize,
    pub inbox_capacity: NonZeroUsize,
    pub max_hops: NonZeroUsize,
}

#[derive(Debug, Clone, Deserialize)]
pub struct Spawn {
    pub worker: WorkerId,
    pub bot: BotId,
    pub run: RunId,
    pub parent: Option<WorkerId>,
    pub project: ProjectId,
    pub item: ItemId,
    pub model: ModelRoute,
    pub execution: ExecutionRoute,
    /// Canonical project-relative file or subtree keys. Physical alias resolution
    /// and symlink confinement belong to the host filesystem boundary.
    pub owned_paths: BTreeSet<NormalizedRelPath>,
}

#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(try_from = "String")]
pub struct Summary(String);
impl TryFrom<String> for Summary {
    type Error = DispatchError;
    fn try_from(value: String) -> Result<Self, Self::Error> {
        if value.trim().is_empty()
            || value.chars().count() > 150
            || value.chars().any(char::is_control)
        {
            return Err(DispatchError::InvalidSummary);
        }
        Ok(Self(value))
    }
}
impl std::fmt::Debug for Summary {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("Summary([redacted])")
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "lowercase")]
pub enum Badge {
    Working,
    Waiting,
    Done,
    Failed,
}

/// Only this projection goes to the parent chat. `detail_ref` opens the separate transcript.
#[derive(Debug, Clone, Serialize)]
pub struct Card {
    pub detail_ref: WorkerId,
    pub status: WorkerStatus,
    pub badge: Badge,
    pub summary: Summary,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum MailKind {
    Question,
    Handoff,
    Reply,
}

/// A delivered message is the continuation token; the caller cannot supply a hop count.
#[derive(Serialize)]
pub struct Mail {
    from: WorkerId,
    to: WorkerId,
    hops: usize,
    pub kind: MailKind,
    pub body: String,
}
impl Mail {
    pub fn from(&self) -> &WorkerId {
        &self.from
    }
    pub fn to(&self) -> &WorkerId {
        &self.to
    }
    pub fn hops(&self) -> usize {
        self.hops
    }
}
impl std::fmt::Debug for Mail {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Mail")
            .field("kind", &self.kind)
            .field("hops", &self.hops)
            .finish_non_exhaustive()
    }
}

#[derive(Debug, Error, Clone, Copy, PartialEq, Eq)]
pub enum DispatchError {
    #[error("no free worker slot")]
    Busy,
    #[error("worker id already allocated")]
    Duplicate,
    #[error("unknown worker")]
    Unknown,
    #[error("run cancelled")]
    RunCancelled,
    #[error("invalid worker state")]
    InvalidState,
    #[error("worker has live children or unread messages")]
    Pending,
    #[error("run or project mismatch")]
    ScopeMismatch,
    #[error("overlapping write lease")]
    LeaseConflict,
    #[error("recipient mailbox full")]
    InboxFull,
    #[error("same bot cannot mail itself")]
    SelfMail,
    #[error("mail hop budget exhausted")]
    HopLimit,
    #[error("reply must target the previous sender")]
    InvalidReply,
    #[error("expected one nonempty line of at most 150 characters")]
    InvalidSummary,
}
use DispatchError as Error;

/// Deliver this action to the existing child transcript, never to the parent card.
pub struct Resume<'a> {
    pub context: &'a Spawn,
    pub prompt: String,
}
impl std::fmt::Debug for Resume<'_> {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Resume")
            .field("worker", &self.context.worker)
            .finish_non_exhaustive()
    }
}

#[derive(Debug)]
struct Session {
    spec: Spawn,
    card: Card,
    inbox: VecDeque<Mail>,
}
impl Session {
    fn transition(&mut self, next: WorkerStatus) -> Result<(), Error> {
        self.card.status = self
            .card
            .status
            .transition(next)
            .map_err(|_| Error::InvalidState)?
            .0;
        self.card.badge = match next {
            WorkerStatus::WaitingParent => Badge::Waiting,
            WorkerStatus::Completed | WorkerStatus::Cancelled => Badge::Done,
            WorkerStatus::Failed => Badge::Failed,
            WorkerStatus::Running | WorkerStatus::Stopping | WorkerStatus::Spawning => {
                Badge::Working
            }
        };
        Ok(())
    }
}

/// Live sessions (including waiting parents) reserve their slot and leases until
/// settlement. A wake exists exactly once per non-empty inbox, hence <= slots.
#[derive(Debug)]
pub struct Dispatcher {
    budget: Budget,
    live: BTreeMap<WorkerId, Session>,
    archived: BTreeMap<WorkerId, Card>,
    cancelled_runs: BTreeSet<RunId>,
    ready: VecDeque<WorkerId>,
}

fn overlaps(a: &NormalizedRelPath, b: &NormalizedRelPath) -> bool {
    fn covers(root: &str, path: &str) -> bool {
        path.strip_prefix(root)
            .is_some_and(|tail| tail.is_empty() || tail.starts_with('/'))
    }
    covers(a.as_str(), b.as_str()) || covers(b.as_str(), a.as_str())
}

impl Dispatcher {
    pub fn new(budget: Budget) -> Self {
        Self {
            budget,
            live: BTreeMap::new(),
            archived: BTreeMap::new(),
            cancelled_runs: BTreeSet::new(),
            ready: VecDeque::new(),
        }
    }

    pub fn status(&self, id: &WorkerId) -> Result<&Card, Error> {
        self.live
            .get(id)
            .map(|s| &s.card)
            .or_else(|| self.archived.get(id))
            .ok_or(Error::Unknown)
    }
    pub fn active(&self) -> impl Iterator<Item = &Card> {
        self.live.values().map(|s| &s.card)
    }
    fn session(&self, id: &WorkerId) -> Result<&Session, Error> {
        self.live.get(id).ok_or_else(|| {
            if self.archived.contains_key(id) {
                Error::InvalidState
            } else {
                Error::Unknown
            }
        })
    }
    pub fn dispatch(&self, id: &WorkerId) -> Result<&Spawn, Error> {
        Ok(&self.session(id)?.spec)
    }
    /// The returned worker reference is the result of the host's spawn reservation.
    pub fn spawn(&mut self, spec: Spawn, summary: Summary) -> Result<ResultRef, Error> {
        if self.cancelled_runs.contains(&spec.run) {
            return Err(Error::RunCancelled);
        }
        if self.live.contains_key(&spec.worker) || self.archived.contains_key(&spec.worker) {
            return Err(Error::Duplicate);
        }
        if let Some(id) = &spec.parent {
            let parent = self.dispatch(id)?;
            if parent.run != spec.run || parent.project != spec.project {
                return Err(Error::ScopeMismatch);
            }
        }
        if self.live.len() >= self.budget.slots.get() {
            return Err(Error::Busy);
        }
        for other in self
            .live
            .values()
            .map(|s| &s.spec)
            .filter(|s| s.project == spec.project)
        {
            if spec
                .owned_paths
                .iter()
                .any(|a| other.owned_paths.iter().any(|b| overlaps(a, b)))
            {
                return Err(Error::LeaseConflict);
            }
        }
        let card = Card {
            detail_ref: spec.worker.clone(),
            status: WorkerStatus::Spawning,
            badge: Badge::Working,
            summary,
        };
        let mut session = Session {
            spec,
            card,
            inbox: VecDeque::new(),
        };
        session.transition(WorkerStatus::Running)?;
        let result = ResultRef::Worker(session.spec.worker.clone());
        self.live.insert(session.spec.worker.clone(), session);
        Ok(result)
    }

    pub fn wait_for_parent(&mut self, id: &WorkerId, summary: Summary) -> Result<(), Error> {
        let session = self.live.get_mut(id).ok_or(Error::InvalidState)?;
        if !session.inbox.is_empty() {
            return Err(Error::Pending);
        }
        session.transition(WorkerStatus::WaitingParent)?;
        session.card.summary = summary;
        Ok(())
    }
    /// Resume the same transcript and routing context. The host appends the
    /// follow-up to that transcript, not to the parent chat.
    pub fn send_follow_up(
        &mut self,
        id: &WorkerId,
        prompt: String,
        summary: Summary,
    ) -> Result<Resume<'_>, Error> {
        let session = self.live.get_mut(id).ok_or(Error::InvalidState)?;
        session.transition(WorkerStatus::Running)?;
        session.card.summary = summary;
        Ok(Resume {
            context: &session.spec,
            prompt,
        })
    }

    pub fn send(
        &mut self,
        from: &WorkerId,
        to: &WorkerId,
        kind: MailKind,
        body: String,
    ) -> Result<(), Error> {
        if kind == MailKind::Reply {
            return Err(Error::InvalidReply);
        }
        self.enqueue(from, to, kind, body, 1)
    }
    pub fn continue_mail(
        &mut self,
        prior: &Mail,
        to: &WorkerId,
        kind: MailKind,
        body: String,
    ) -> Result<(), Error> {
        if kind == MailKind::Reply && to != &prior.from {
            return Err(Error::InvalidReply);
        }
        if prior.hops >= self.budget.max_hops.get() {
            return Err(Error::HopLimit);
        }
        self.enqueue(&prior.to, to, kind, body, prior.hops + 1)
    }
    fn enqueue(
        &mut self,
        from: &WorkerId,
        to: &WorkerId,
        kind: MailKind,
        body: String,
        hops: usize,
    ) -> Result<(), Error> {
        let sender = self.dispatch(from)?;
        let recipient = self.dispatch(to)?;
        if sender.project != recipient.project || sender.run != recipient.run {
            return Err(Error::ScopeMismatch);
        }
        if sender.bot == recipient.bot {
            return Err(Error::SelfMail);
        }
        let session = self.live.get_mut(to).ok_or(Error::Unknown)?;
        if session.inbox.len() >= self.budget.inbox_capacity.get() {
            return Err(Error::InboxFull);
        }
        if session.card.status == WorkerStatus::WaitingParent {
            session.transition(WorkerStatus::Running)?;
        }
        if session.inbox.is_empty() {
            self.ready.push_back(to.clone());
        }
        session.inbox.push_back(Mail {
            from: from.clone(),
            to: to.clone(),
            kind,
            body,
            hops,
        });
        Ok(())
    }
    /// Round-robin over ready sessions, FIFO within each inbox.
    pub fn next_wake(&mut self) -> Option<Mail> {
        let id = self.ready.pop_front()?;
        let Some(session) = self.live.get_mut(&id) else {
            unreachable!("wake references a live session")
        };
        let Some(mail) = session.inbox.pop_front() else {
            unreachable!("wake references a nonempty inbox")
        };
        if !session.inbox.is_empty() {
            self.ready.push_back(id);
        }
        Some(mail)
    }

    pub fn complete(&mut self, id: &WorkerId, summary: Summary) -> Result<(), Error> {
        if !self.session(id)?.inbox.is_empty()
            || self
                .live
                .values()
                .any(|s| s.spec.parent.as_ref() == Some(id))
        {
            return Err(Error::Pending);
        }
        self.settle(id, WorkerStatus::Completed, Some(summary))
    }
    /// Returns descendants to stop; a failed worker cannot leave live children.
    pub fn fail(&mut self, id: &WorkerId, summary: Summary) -> Result<Vec<WorkerId>, Error> {
        self.settle(id, WorkerStatus::Failed, Some(summary))?;
        Ok(self.cancel_set(self.descendants(id)))
    }
    pub fn cancel(&mut self, id: &WorkerId) -> Result<Vec<WorkerId>, Error> {
        self.session(id)?;
        let mut ids = self.descendants(id);
        ids.push(id.clone());
        Ok(self.cancel_set(ids))
    }
    pub fn cancel_run(&mut self, run: &RunId) -> Vec<WorkerId> {
        self.cancelled_runs.insert(run.clone());
        let ids = self
            .live
            .values()
            .filter(|s| &s.spec.run == run)
            .map(|s| s.spec.worker.clone())
            .collect();
        self.cancel_set(ids)
    }
    fn descendants(&self, root: &WorkerId) -> Vec<WorkerId> {
        let mut children = BTreeMap::<_, Vec<_>>::new();
        for s in self.live.values() {
            if let Some(parent) = &s.spec.parent {
                children.entry(parent).or_default().push(&s.spec.worker);
            }
        }
        let mut stack = vec![root];
        let mut ids = Vec::new();
        while let Some(parent) = stack.pop() {
            if let Some(group) = children.remove(parent) {
                ids.extend(group.iter().copied().cloned());
                stack.extend(group);
            }
        }
        ids
    }
    fn cancel_set(&mut self, ids: Vec<WorkerId>) -> Vec<WorkerId> {
        for id in &ids {
            assert!(
                self.settle(id, WorkerStatus::Cancelled, None).is_ok(),
                "all live states allow cancellation"
            );
        }
        self.ready.retain(|id| self.live.contains_key(id));
        ids
    }
    fn settle(
        &mut self,
        id: &WorkerId,
        status: WorkerStatus,
        summary: Option<Summary>,
    ) -> Result<(), Error> {
        let session = self.live.get_mut(id).ok_or(Error::InvalidState)?;
        if status == WorkerStatus::Failed && session.card.status == WorkerStatus::WaitingParent {
            session.transition(WorkerStatus::Stopping)?;
        }
        session.transition(status)?;
        if let Some(text) = summary {
            session.card.summary = text;
        }
        let Some(session) = self.live.remove(id) else {
            unreachable!("settled session is live")
        };
        self.archived.insert(id.clone(), session.card);
        Ok(())
    }
}

#[cfg(test)]
mod tests;
