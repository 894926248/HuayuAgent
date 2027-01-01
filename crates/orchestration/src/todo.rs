use crate::Error;
use serde::{Deserialize, Serialize};

#[derive(Clone, Copy, Debug, Serialize, Deserialize)]
pub enum Locale {
    #[serde(rename = "zh-CN")]
    ZhCn,
    #[serde(rename = "en-US")]
    EnUs,
}

#[derive(Debug, Deserialize)]
struct Translations {
    zh: Option<String>,
    en: Option<String>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(try_from = "Translations")]
pub struct BilingualText {
    zh: Option<String>,
    en: Option<String>,
}
impl TryFrom<Translations> for BilingualText {
    type Error = Error;
    fn try_from(value: Translations) -> Result<Self, Error> {
        Self::new(value.zh, value.en)
    }
}
impl BilingualText {
    pub fn new(zh: Option<String>, en: Option<String>) -> Result<Self, Error> {
        let zh = zh.filter(|s| !s.trim().is_empty());
        let en = en.filter(|s| !s.trim().is_empty());
        if zh.is_none() && en.is_none() {
            return Err(Error::EmptyText);
        }
        Ok(Self { zh, en })
    }
    pub fn localized(&self, locale: Locale) -> &str {
        match (&self.zh, &self.en, locale) {
            (Some(text), _, Locale::ZhCn) | (Some(text), None, Locale::EnUs) => text,
            (_, Some(text), Locale::EnUs) | (None, Some(text), Locale::ZhCn) => text,
            (None, None, _) => unreachable!("a translation is required at construction"),
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum TodoStatus {
    Pending,
    InProgress,
    Done,
    Skipped,
    Failed,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Todo {
    pub text: BilingualText,
    pub status: TodoStatus,
}
