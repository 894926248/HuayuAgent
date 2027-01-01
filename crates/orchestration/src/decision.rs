use crate::Error;
use huayu_agent_events::DecisionStatus;
use huayu_agent_types::{DecisionId, ScopeId};
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, BTreeSet};
use std::num::NonZeroUsize;

#[derive(Debug, Serialize, Deserialize)]
pub enum Choice {
    SingleChoice,
    MultiChoice,
}

#[derive(Debug, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Question {
    pub id: ScopeId,
    pub prompt: String,
    pub choice: Choice,
    pub options: Vec<String>,
    /// One-based index in declaration order. Never an implicit answer.
    pub recommended_option_id: Option<NonZeroUsize>,
    pub allow_custom_text: bool,
}

#[derive(Debug, Serialize, Deserialize, PartialEq, Eq)]
pub enum Answer {
    Options(Vec<NonZeroUsize>),
    Custom(String),
    Skipped,
}

#[derive(Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct Response {
    pub question_id: ScopeId,
    pub answer: Answer,
}

impl Question {
    fn accepts(&self, answer: &Answer) -> bool {
        match answer {
            Answer::Skipped => true,
            Answer::Custom(text) => self.allow_custom_text && !text.trim().is_empty(),
            Answer::Options(ids) => {
                let count_ok = match self.choice {
                    Choice::SingleChoice => ids.len() == 1,
                    Choice::MultiChoice => !ids.is_empty(),
                };
                let mut seen = BTreeSet::new();
                count_ok
                    && ids
                        .iter()
                        .all(|id| id.get() <= self.options.len() && seen.insert(id))
            }
        }
    }
}

#[derive(Debug, Serialize)]
pub struct Decision {
    id: DecisionId,
    status: DecisionStatus,
    questions: Vec<Question>,
    answers: Vec<Response>,
}
impl Decision {
    pub fn id(&self) -> &DecisionId {
        &self.id
    }
    pub fn status(&self) -> DecisionStatus {
        self.status
    }
    pub fn questions(&self) -> &[Question] {
        &self.questions
    }
    pub fn answers(&self) -> &[Response] {
        &self.answers
    }

    pub(super) fn open(id: DecisionId, questions: Vec<Question>) -> Result<Self, Error> {
        let mut seen = BTreeSet::new();
        if questions.is_empty()
            || questions.iter().any(|q| {
                !seen.insert(&q.id)
                    || q.prompt.trim().is_empty()
                    || q.options.is_empty()
                    || q.options.iter().any(|label| label.trim().is_empty())
                    || q.recommended_option_id
                        .is_some_and(|id| id.get() > q.options.len())
            })
        {
            return Err(Error::InvalidQuestion);
        }
        Ok(Self {
            id,
            questions,
            status: DecisionStatus::Open,
            answers: Vec::new(),
        })
    }

    /// Resolve by stable ID, not array position. Omitted questions are explicitly
    /// skipped in the snapshot, including when the entire form was skipped.
    pub(super) fn answer(&mut self, responses: Vec<Response>) -> Result<(), Error> {
        let mut incoming = BTreeMap::new();
        for response in responses {
            if incoming
                .insert(response.question_id, response.answer)
                .is_some()
            {
                return Err(Error::InvalidAnswer);
            }
        }
        let mut answers = Vec::with_capacity(self.questions.len());
        for question in &self.questions {
            let answer = incoming.remove(&question.id).unwrap_or(Answer::Skipped);
            if !question.accepts(&answer) {
                return Err(Error::InvalidAnswer);
            }
            answers.push(Response {
                question_id: question.id.clone(),
                answer,
            });
        }
        if !incoming.is_empty() {
            return Err(Error::InvalidAnswer);
        }
        self.close(DecisionStatus::Answered)?;
        self.answers = answers;
        Ok(())
    }
    pub(super) fn close(&mut self, target: DecisionStatus) -> Result<(), Error> {
        self.status = self.status.transition(target)?.0;
        Ok(())
    }
}
