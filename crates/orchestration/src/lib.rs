#![forbid(unsafe_code)]
//! Pure project and task aggregates. Persistence and atomic reservations belong to ports.
mod decision;
mod todo;
pub use decision::*;
use huayu_agent_events::{DecisionStatus, ItemStatus, TransitionError};
use huayu_agent_ports::{Claim, IdempotencyStorePort, Reservation, ResultRef, WriteLease};
use huayu_agent_types::{
    ArtifactId, AutomationId, BotId, ChatId, DecisionId, ErrorCode, ItemId, NormalizedRelPath,
    ScopeId, SkillId, WorkerId,
};
use serde::{Deserialize, Serialize};
use thiserror::Error;
pub use todo::{BilingualText, Locale, Todo, TodoStatus};

#[derive(Debug, Error, PartialEq, Eq)]
pub enum Error {
    #[error("resource belongs to another project")]
    WrongProject,
    #[error("archived resource")]
    Archived,
    #[error("lifecycle already in requested state")]
    Unchanged,
    #[error("version conflict: expected {expected}, current {current}")]
    VersionConflict { expected: u64, current: u64 },
    #[error("at least one translation is required")]
    EmptyText,
    #[error("cannot edit a terminal task")]
    TerminalItem,
    #[error("version exhausted")]
    VersionExhausted,
    #[error(transparent)]
    ItemTransition(#[from] TransitionError<ItemStatus>),
    #[error(transparent)]
    DecisionTransition(#[from] TransitionError<DecisionStatus>),
    #[error("decision does not match the active card")]
    StaleDecision,
    #[error("invalid question or recommendation")]
    InvalidQuestion,
    #[error("invalid, duplicate or unknown answer")]
    InvalidAnswer,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct ProjectId(pub ScopeId);

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Permissions {
    pub files: bool,
    pub privileged: bool,
}
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Overrides {
    pub files: Option<bool>,
    pub privileged: Option<bool>,
}

/// Paths are relative to a host-authorized local root. The host must resolve links
/// beneath that root before I/O; this crate never opens filesystem paths.
#[derive(Debug, Serialize, Deserialize)]
pub struct Project {
    id: ProjectId,
    pub workspace: NormalizedRelPath,
    pub rule_routes: Vec<NormalizedRelPath>,
    pub overrides: Overrides,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub enum Resource {
    Chat(ChatId),
    Item(ItemId),
    Worker(WorkerId),
    Automation(AutomationId),
    Artifact(ArtifactId),
}

/// Persist the complete key (not just the local ID) in resource indexes.
#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct ProjectKey {
    project: ProjectId,
    resource: Resource,
}
impl ProjectKey {
    pub fn project(&self) -> &ProjectId {
        &self.project
    }
    pub fn resource(&self) -> &Resource {
        &self.resource
    }
}
impl Project {
    pub fn new(
        id: ProjectId,
        workspace: NormalizedRelPath,
        rule_routes: Vec<NormalizedRelPath>,
        overrides: Overrides,
    ) -> Self {
        Self {
            id,
            workspace,
            rule_routes,
            overrides,
        }
    }
    pub fn id(&self) -> &ProjectId {
        &self.id
    }
    pub fn permissions(&self, global: Permissions) -> Permissions {
        Permissions {
            files: self.overrides.files.unwrap_or(global.files),
            privileged: self.overrides.privileged.unwrap_or(global.privileged),
        }
    }
    pub fn key(&self, resource: Resource) -> ProjectKey {
        ProjectKey {
            project: self.id.clone(),
            resource,
        }
    }
    pub fn require_owner(&self, key: &ProjectKey) -> Result<(), Error> {
        if self.id != key.project {
            return Err(Error::WrongProject);
        }
        Ok(())
    }
    pub fn create_chat(&self, bot: &Bot, id: ChatId) -> Result<Chat, Error> {
        bot.lifecycle.require_active()?;
        Ok(Chat {
            key: self.key(Resource::Chat(id)),
            bot: bot.id.clone(),
            lifecycle: Lifecycle::default(),
        })
    }
    pub fn create_item(&self, chat: &Chat, id: ItemId) -> Result<Item, Error> {
        self.require_owner(&chat.key)?;
        chat.lifecycle.require_active()?;
        Ok(Item {
            key: self.key(Resource::Item(id)),
            chat: chat.key.clone(),
            version: 0,
            status: ItemStatus::Draft,
            decision: None,
            todos: Vec::new(),
        })
    }
}

fn next_version(current: u64, expected: u64) -> Result<u64, Error> {
    if current != expected {
        return Err(Error::VersionConflict { expected, current });
    }
    current.checked_add(1).ok_or(Error::VersionExhausted)
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize)]
pub enum Availability {
    #[default]
    Active,
    Archived,
}
#[derive(Debug, Default, Serialize)]
pub struct Lifecycle {
    state: Availability,
    version: u64,
}
impl Lifecycle {
    pub fn state(&self) -> Availability {
        self.state
    }
    pub fn version(&self) -> u64 {
        self.version
    }
    fn require_active(&self) -> Result<(), Error> {
        match self.state {
            Availability::Active => Ok(()),
            Availability::Archived => Err(Error::Archived),
        }
    }
    pub fn transition(&mut self, expected_version: u64, target: Availability) -> Result<(), Error> {
        let version = next_version(self.version, expected_version)?;
        if self.state == target {
            return Err(Error::Unchanged);
        }
        self.state = target;
        self.version = version;
        Ok(())
    }
}

#[derive(Debug, Serialize)]
pub struct Bot {
    id: BotId,
    model_route: ScopeId,
    skills: Vec<SkillId>,
    lifecycle: Lifecycle,
}
impl Bot {
    pub fn new(id: BotId, model_route: ScopeId, skills: Vec<SkillId>) -> Self {
        Self {
            id,
            model_route,
            skills,
            lifecycle: Lifecycle::default(),
        }
    }
    pub fn id(&self) -> &BotId {
        &self.id
    }
    pub fn model_route(&self) -> &ScopeId {
        &self.model_route
    }
    pub fn skills(&self) -> &[SkillId] {
        &self.skills
    }
    pub fn lifecycle(&self) -> &Lifecycle {
        &self.lifecycle
    }
    pub fn transition(&mut self, expected_version: u64, target: Availability) -> Result<(), Error> {
        self.lifecycle.transition(expected_version, target)
    }
}
#[derive(Debug, Serialize)]
pub struct Chat {
    key: ProjectKey,
    bot: BotId,
    lifecycle: Lifecycle,
}
impl Chat {
    pub fn key(&self) -> &ProjectKey {
        &self.key
    }
    pub fn bot(&self) -> &BotId {
        &self.bot
    }
    pub fn lifecycle(&self) -> &Lifecycle {
        &self.lifecycle
    }
    pub fn transition(&mut self, expected_version: u64, target: Availability) -> Result<(), Error> {
        self.lifecycle.transition(expected_version, target)
    }
}

/// Board projection; retain the exact queue phase and failure outcome in `status`.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
pub enum ItemState {
    Planned,
    InProgress,
    Waiting,
    NeedsYou,
    Done,
    Canceled,
    Failed,
}
impl From<ItemStatus> for ItemState {
    fn from(status: ItemStatus) -> Self {
        match status {
            ItemStatus::Draft | ItemStatus::Queued => Self::Planned,
            ItemStatus::Running => Self::InProgress,
            ItemStatus::Blocked => Self::Waiting,
            ItemStatus::AwaitingDecision => Self::NeedsYou,
            ItemStatus::Done => Self::Done,
            ItemStatus::Cancelled => Self::Canceled,
            ItemStatus::Failed => Self::Failed,
        }
    }
}

#[derive(Debug, Deserialize)]
pub enum Command {
    Queue,
    Start,
    Wait,
    Complete,
    Fail,
    Cancel,
    Ask {
        id: DecisionId,
        questions: Vec<Question>,
    },
    Answer {
        id: DecisionId,
        answers: Vec<Response>,
    },
    Expire {
        id: DecisionId,
    },
    CancelDecision {
        id: DecisionId,
    },
}

#[derive(Debug, Serialize)]
pub struct Item {
    key: ProjectKey,
    chat: ProjectKey,
    version: u64,
    status: ItemStatus,
    decision: Option<Decision>,
    todos: Vec<Todo>,
}
impl Item {
    pub fn key(&self) -> &ProjectKey {
        &self.key
    }
    pub fn chat(&self) -> &ProjectKey {
        &self.chat
    }
    pub fn version(&self) -> u64 {
        self.version
    }
    pub fn status(&self) -> ItemStatus {
        self.status
    }
    pub fn state(&self) -> ItemState {
        self.status.into()
    }
    pub fn decision(&self) -> Option<&Decision> {
        self.decision.as_ref()
    }

    pub fn todos(&self) -> &[Todo] {
        &self.todos
    }

    /// The caller supplies the ordered list as one versioned snapshot.
    pub fn replace_todos(&mut self, expected_version: u64, todos: Vec<Todo>) -> Result<(), Error> {
        let version = next_version(self.version, expected_version)?;
        if self.status.successors().is_empty() {
            return Err(Error::TerminalItem);
        }
        self.todos = todos;
        self.version = version;
        Ok(())
    }

    /// One optimistic write covers both the task and its card. Only a matching
    /// answer may resume an awaiting task; terminal task changes close its card.
    pub fn transition(&mut self, expected_version: u64, command: Command) -> Result<(), Error> {
        let version = next_version(self.version, expected_version)?;
        let target = match &command {
            Command::Queue => ItemStatus::Queued,
            Command::Start | Command::Answer { .. } => ItemStatus::Running,
            Command::Wait => ItemStatus::Blocked,
            Command::Complete => ItemStatus::Done,
            Command::Fail | Command::Expire { .. } => ItemStatus::Failed,
            Command::Cancel | Command::CancelDecision { .. } => ItemStatus::Cancelled,
            Command::Ask { .. } => ItemStatus::AwaitingDecision,
        };
        self.status.transition(target)?;
        match command {
            Command::Ask { id, questions } => self.decision = Some(Decision::open(id, questions)?),
            Command::Answer { id, answers } => self.card(&id)?.answer(answers)?,
            Command::Expire { id } => self.card(&id)?.close(DecisionStatus::Expired)?,
            Command::CancelDecision { id } => self.card(&id)?.close(DecisionStatus::Cancelled)?,
            Command::Start if self.status == ItemStatus::AwaitingDecision => {
                return Err(Error::StaleDecision);
            }
            Command::Fail | Command::Cancel => {
                if self.status == ItemStatus::AwaitingDecision {
                    self.decision
                        .as_mut()
                        .ok_or(Error::StaleDecision)?
                        .close(DecisionStatus::Cancelled)?;
                }
            }
            Command::Queue | Command::Start | Command::Wait | Command::Complete => {}
        }
        self.status = target;
        self.version = version;
        Ok(())
    }
    fn card(&mut self, id: &DecisionId) -> Result<&mut Decision, Error> {
        self.decision
            .as_mut()
            .filter(|d| d.id() == id)
            .ok_or(Error::StaleDecision)
    }
}

#[derive(Debug, PartialEq, Eq)]
pub enum Mutation {
    Write(WriteLease),
    Replay(ResultRef),
}

/// The port compares (plane, IdempotencyKey) and RequestDigest atomically;
/// never split this into lookup and insert or acquire a second lease on retry.
pub fn evaluate_idempotency(
    store: &dyn IdempotencyStorePort,
    request: Reservation,
) -> Result<Mutation, ErrorCode> {
    match store.reserve(request.clone())? {
        Claim::Acquired(lease) => Ok(Mutation::Write(lease)),
        Claim::InFlight { lease_epoch, .. } => {
            store.wait(&request, lease_epoch).map(Mutation::Replay)
        }
        Claim::Committed { result_ref, .. } => Ok(Mutation::Replay(result_ref)),
    }
}

#[cfg(test)]
mod tests;
