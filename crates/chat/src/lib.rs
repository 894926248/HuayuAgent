#![forbid(unsafe_code)]
//! Synchronous per-run domain driver. Run on a blocking worker; route tools
//! through the supplied bridge. Only complete exchanges enter model history.
mod compaction;
pub use compaction::{Compaction, RateDistortion};
mod history;
pub use history::{History, Snapshots};
use huayu_agent_events::{RunState, ToolCallState, TurnState};
use huayu_agent_ports::{
    ExternalBridgePort, ProviderDelta, ProviderPort, ProviderRequest, ToolRequest,
};
use huayu_agent_types::{ChatId, CredentialRef, ErrorCode, RunId, ToolCallId, TurnId};
use serde_json::{Value, json};
use std::{
    num::NonZeroUsize,
    sync::atomic::{AtomicBool, Ordering},
    time::Duration,
};

#[derive(Debug)]
pub struct Chat {
    pub id: ChatId,
    pub history: History,
}
#[derive(Debug)]
pub struct Policy {
    pub model: String,
    pub credential: CredentialRef,
    pub context_bytes: NonZeroUsize,
    pub compaction: Compaction,
    pub tool_timeout: Duration,
    pub tool_output_bytes: NonZeroUsize,
}
#[derive(Debug)]
pub struct Run {
    pub id: RunId,
    state: RunState,
    turns: Vec<Turn>,
}
#[derive(Debug)]
pub struct Turn {
    pub id: TurnId,
    state: TurnState,
    pub text: String,
    pub reasoning: Vec<String>,
    thinking: bool,
    pub calls: Vec<ToolCall>,
}
#[derive(Debug)]
pub struct ToolCall {
    pub id: ToolCallId,
    pub name: String,
    pub arguments: Value,
    pub state: ToolCallState,
    pub result: Option<Value>,
}

macro_rules! lifecycle {
    ($object:ident,$state:ident) => {
        impl $object {
            pub fn state(&self) -> $state {
                self.state
            }
            fn advance(&mut self, target: $state) {
                self.state = self
                    .state
                    .transition(target)
                    .unwrap_or_else(|e| panic!("{e}"))
                    .0;
            }
        }
    };
}
lifecycle!(Run, RunState);
lifecycle!(Turn, TurnState);
lifecycle!(ToolCall, ToolCallState);

impl Turn {
    pub fn thinking(&self) -> bool {
        self.thinking
    }
    fn push(&mut self, delta: ProviderDelta) -> Result<(), ErrorCode> {
        let continuing = self.thinking;
        self.thinking = matches!(delta, ProviderDelta::Reasoning(_));
        match delta {
            ProviderDelta::Text(s) => self.text.push_str(&s),
            ProviderDelta::Reasoning(s) => {
                if continuing {
                    self.reasoning
                        .last_mut()
                        .unwrap_or_else(|| unreachable!("open reasoning block"))
                        .push_str(&s);
                } else {
                    self.reasoning.push(s)
                }
            }
            ProviderDelta::ToolCall {
                id,
                name,
                arguments,
            } => {
                if self.calls.iter().any(|c| c.id == id) {
                    return Err(ErrorCode::ProviderUnavailable);
                }
                self.calls.push(ToolCall {
                    id,
                    name,
                    arguments,
                    state: ToolCallState::Requested,
                    result: None,
                });
            }
        }
        Ok(())
    }
    fn dispatch(
        &mut self,
        driver: &mut Driver<'_>,
        group: &mut Vec<Value>,
    ) -> Result<(), ErrorCode> {
        let mut assistant = json!({"role":"assistant","content":self.text});
        if self.calls.is_empty() {
            group.push(assistant);
            return Ok(());
        }
        self.advance(TurnState::WaitingTools);
        (driver.observe)(self);
        assistant["tool_calls"] = Value::Array(
            self.calls
                .iter()
                .map(|call| {
                    json!({"type":"function","id":call.id,
                "function":{"name":call.name,"arguments":call.arguments.to_string()}})
                })
                .collect(),
        );
        group.push(assistant);
        for index in 0..self.calls.len() {
            driver.check()?;
            self.calls[index].advance(ToolCallState::Dispatching);
            (driver.observe)(self);
            driver.check()?;
            let call = &mut self.calls[index];
            let result = driver.tools.invoke(ToolRequest {
                id: call.id.clone(),
                name: call.name.clone(),
                arguments: call.arguments.clone(),
                timeout: driver.policy.tool_timeout,
                max_output_bytes: driver.policy.tool_output_bytes,
            });
            driver.check()?;
            let output = result?;
            call.advance(ToolCallState::Succeeded);
            group.push(json!({"role":"tool","tool_call_id":call.id,"content":output.to_string()}));
            call.result = Some(output);
        }
        Ok(())
    }
    fn abort(&mut self, cancelled: bool) {
        for call in &mut self.calls {
            match call.state {
                ToolCallState::Requested => call.advance(ToolCallState::Cancelled),
                ToolCallState::Dispatching => call.advance(if cancelled {
                    ToolCallState::Cancelled
                } else {
                    ToolCallState::Failed
                }),
                ToolCallState::Succeeded
                | ToolCallState::Failed
                | ToolCallState::TimedOut
                | ToolCallState::Cancelled => (),
            }
        }
        self.advance(if cancelled {
            TurnState::Cancelled
        } else {
            TurnState::Failed
        });
    }
}

/// The host sets `cancelled` before interrupting the active port via cancel.
#[allow(missing_debug_implementations)]
pub struct Driver<'a> {
    pub policy: &'a Policy,
    pub provider: &'a dyn ProviderPort,
    pub tools: &'a dyn ExternalBridgePort,
    pub cancelled: &'a AtomicBool,
    pub observe: &'a mut dyn FnMut(&Turn),
}
impl Driver<'_> {
    fn check(&self) -> Result<(), ErrorCode> {
        if self.cancelled.load(Ordering::Acquire) {
            Err(ErrorCode::InvalidStateTransition)
        } else {
            Ok(())
        }
    }
    fn stream(
        &mut self,
        run: &RunId,
        turn: &mut Turn,
        messages: Vec<Value>,
    ) -> Result<(), ErrorCode> {
        (self.observe)(turn);
        self.check()?;
        turn.advance(TurnState::Streaming);
        (self.observe)(turn);
        self.check()?;
        let response = self.provider.generate(
            ProviderRequest {
                run_id: run.clone(),
                turn_id: turn.id.clone(),
                model: self.policy.model.clone(),
                credential: self.policy.credential.clone(),
                messages,
                stream: true,
            },
            &mut |delta| {
                self.check()?;
                turn.push(delta)?;
                (self.observe)(turn);
                Ok(())
            },
        );
        turn.thinking = false;
        self.check()?;
        response
    }
}
impl Run {
    pub fn new(id: RunId) -> Self {
        Self {
            id,
            state: RunState::Pending,
            turns: Vec::new(),
        }
    }
    pub fn turns(&self) -> &[Turn] {
        &self.turns
    }
    /// The finite list of reserved IDs is also the route's tool-loop budget.
    pub fn execute(
        &mut self,
        chat: &mut Chat,
        user: String,
        ids: &[TurnId],
        driver: &mut Driver<'_>,
    ) -> Result<(), ErrorCode> {
        if self.state != RunState::Pending {
            return Err(ErrorCode::InvalidStateTransition);
        }
        if ids.is_empty() || ids.iter().collect::<std::collections::HashSet<_>>().len() != ids.len()
        {
            return Err(ErrorCode::InvalidArgument);
        }
        let budget = driver
            .policy
            .compaction
            .budget(driver.policy.context_bytes.get(), chat.history.bytes())?;
        if driver.cancelled.load(Ordering::Acquire) {
            self.advance(RunState::Cancelled);
            return Ok(());
        }
        self.advance(RunState::Running);
        let mut group = vec![json!({"role":"user","content":user})];
        for (index, id) in ids.iter().enumerate() {
            let mut turn = Turn {
                id: id.clone(),
                state: TurnState::Prepared,
                text: String::new(),
                reasoning: Vec::new(),
                thinking: false,
                calls: Vec::new(),
            };
            let cost: usize = group.iter().map(|m| m.to_string().len() + 1).sum();
            let Some(remaining) = driver.policy.context_bytes.get().checked_sub(cost) else {
                self.advance(RunState::Failed);
                return Err(ErrorCode::InvalidArgument);
            };
            let mut messages = chat.history.suffix(remaining.min(budget));
            messages.extend_from_slice(&group);
            let result = driver.stream(&self.id, &mut turn, messages).and_then(|()| {
                // Never start side effects without a reserved follow-up turn.
                if !turn.calls.is_empty() && index + 1 == ids.len() {
                    return Err(ErrorCode::InvalidStateTransition);
                }
                turn.dispatch(driver, &mut group)
            });
            if let Err(error) = result {
                let cancelled = driver.cancelled.load(Ordering::Acquire);
                turn.abort(cancelled);
                (driver.observe)(&turn);
                self.turns.push(turn);
                self.advance(if cancelled {
                    RunState::Cancelled
                } else {
                    RunState::Failed
                });
                return if cancelled { Ok(()) } else { Err(error) };
            }
            turn.advance(TurnState::Completed);
            (driver.observe)(&turn);
            let complete = turn.calls.is_empty();
            self.turns.push(turn);
            if complete {
                chat.history.commit(group);
                self.advance(RunState::Completed);
                return Ok(());
            }
        }
        self.advance(RunState::Failed);
        Err(ErrorCode::InvalidStateTransition)
    }
}
#[cfg(test)]
mod tests;
