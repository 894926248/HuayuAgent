//! Single method registry: authorization, write policy, schema and dispatch share one declaration.
use crate::{
    catalog::Fields,
    routes::{Bot, Channel},
};
use huayu_agent_automations::AutomationSpec;
use huayu_agent_orchestration::{Command, Response, Todo};
use huayu_agent_storage::Permissions;
use huayu_agent_types::*;
use huayu_agent_workers::{MailKind, Spawn};
use serde::{Deserialize, Serialize};
use std::num::{NonZeroU64, NonZeroUsize};

#[derive(Clone, Copy, Debug, Serialize)]
pub struct Method {
    pub name: &'static str,
    pub plane: AuthzPlane,
    pub mutation: bool,
    pub maturity: &'static str,
}
macro_rules! methods {
    ($( $name:literal $plane:ident $write:literal $stage:ident $variant:ident {$($args:tt)*} )*)=>{
        pub(crate) const METHODS:&[Method]=&[$(Method{name:$name,plane:AuthzPlane::$plane,mutation:$write,maturity:stringify!($stage)},)*];
        #[derive(Deserialize)]
        #[serde(deny_unknown_fields,rename_all_fields="camelCase")]
        pub(crate) enum Call {$(#[serde(rename=$name)] $variant {$($args)*},)*}
    }
}
// Methods that require the host's storage writer, execution engine or paired device
// are typed before they cross that boundary, never passed as arbitrary method strings.
macro_rules! host_methods {
    ($( $name:literal $plane:ident $write:literal $stage:ident $variant:ident {$($args:tt)*} )*)=>{
        pub(crate) const HOST_METHODS:&[Method]=&[$(Method{name:$name,plane:AuthzPlane::$plane,mutation:$write,maturity:stringify!($stage)},)*];
        #[derive(Deserialize)]
        #[serde(deny_unknown_fields,rename_all_fields="camelCase")]
        pub enum HostCall {$(#[serde(rename=$name)] $variant {$($args)*},)*}
        impl std::fmt::Debug for HostCall {
            fn fmt(&self,f:&mut std::fmt::Formatter<'_>)->std::fmt::Result{f.write_str(match self {$(Self::$variant{..}=>$name,)*})}
        }
    }
}
methods! {
    "accounts.list" Admin false Experimental Accounts {}
    "accounts.upsert" Admin true Experimental AccountUpsert {alias:ScopeId,cli:ScopeId,home_ref:ScopeId,auto_switch_account:bool}
    "accounts.switch" Admin true Experimental AccountSwitch {alias:ScopeId}
    "accounts.quota" Admin false Experimental Quota {alias:ScopeId}
    "cli.list" Admin false Experimental CliList {}
    "cli.install_plan" Admin false Experimental InstallPlan {id:ScopeId}
    "system.capabilities" Pair false Stable Capabilities {}
    "project.list" Admin false Beta Projects {}
    "project.upsert" Admin true Beta ProjectUpsert {id:ScopeId,name:String,workspace:NormalizedRelPath,rule_routes:Vec<NormalizedRelPath>}
    "project.delete" Admin true Beta ProjectDelete {id:ScopeId}
    "project.set_permission_override" Admin true Beta ProjectOverride {id:ScopeId,permissions:Option<Permissions>}
    "bot.list" Admin false Beta Bots {}
    "bot.upsert" Admin true Beta BotUpsert {bot:Bot}
    "bot.delete" Admin true Beta BotDelete {id:BotId}
    "bot.templates.list" Admin false Beta Templates {}
    "bot.templates.apply" Admin true Beta Apply {id:BotId,template:String,revision:u64}
    "bot.templates.autofill" Admin false Beta Autofill {id:BotId,template:String,revision:u64}
    "catalog.list" Admin false Beta Catalog {}
    "catalog.sync" Admin true Beta Sync {revision:u64,digest:Option<crate::Sha256Digest>,expected_digest:Option<crate::Sha256Digest>}
    "catalog.override" Admin true Beta Override {revision:u64,digest:Option<crate::Sha256Digest>,id:String,fields:Option<Fields>}
    "channel.list" Admin false Beta Channels {}
    "channel.upsert" Admin true Beta ChannelUpsert {channel:Channel}
    "channel.delete" Admin true Beta ChannelDelete {id:ScopeId}
    "chat.send" Data true Beta Send {chat_id:ChatId,bot_id:BotId,channel_id:ScopeId,message:String}
    "worker.list" Data false Beta Workers {project_id:ScopeId}
    "updater.set_mirror" Admin true Beta Mirror {candidates:Vec<ScopeId>}
    "updater.verify_package" Admin false Beta Verify {package_id:ArtifactId}
}
host_methods! {
    "cli.status" Admin false Experimental CliStatus {id:ScopeId}
    "system.state" Data false Stable State {}
    "system.backup" Admin true Beta Backup {}
    "system.restore" Admin true Beta Restore {backup_id:ArtifactId}
    "events.pull" Data false Stable Events {limit:NonZeroUsize}
    "provider.list" Admin false Beta Providers {}
    "provider.upsert" Admin true Beta ProviderUpsert {id:ScopeId,endpoint:String,credential_ref:CredentialRef}
    "provider.probe" Admin false Beta ProviderProbe {id:ScopeId}
    "chat.list" Data false Beta Chats {project_id:ScopeId}
    "chat.create" Data true Beta CreateChat {project_id:ScopeId,bot_id:BotId,id:ChatId}
    "run.status" Data false Beta RunStatus {id:RunId}
    "run.cancel" Data true Beta RunCancel {id:RunId}
    "run.retry" Data true Beta RunRetry {id:RunId}
    "item.list" Data false Beta Items {project_id:ScopeId}
    "item.get" Data false Beta Item {project_id:ScopeId,id:ItemId}
    "item.create" Data true Beta ItemCreate {project_id:ScopeId,chat_id:ChatId,id:ItemId,todos:Vec<Todo>}
    "item.upsert" Data true Beta ItemUpsert {project_id:ScopeId,chat_id:ChatId,id:ItemId,todos:Vec<Todo>,version:u64}
    "item.transition" Data true Beta Transition {project_id:ScopeId,id:ItemId,version:u64,command:Command}
    "decision.list" Data false Beta Decisions {project_id:ScopeId}
    "decision.answer" Data true Beta Answer {id:DecisionId,answers:Vec<Response>}
    "decision.cancel" Data true Beta DecisionCancel {id:DecisionId}
    "worker.spawn" Data true Beta Spawn {spawn:Spawn}
    "worker.send" Data true Beta Mail {from:WorkerId,to:WorkerId,kind:MailKind,body:String}
    "worker.cancel" Data true Beta WorkerCancel {id:WorkerId}
    "automation.list" Admin false Beta Automations {}
    "automation.upsert" Admin true Beta AutomationUpsert {spec:Box<AutomationSpec>}
    "automation.toggle" Admin true Beta AutomationToggle {id:AutomationId,enabled:bool}
    "automation.trigger_once" Admin true Beta TriggerOnce {id:AutomationId}
    "automation.runs" Admin false Beta AutomationRuns {id:AutomationId}
    "artifact.list" Data false Beta Artifacts {project_id:ScopeId}
    "artifact.get" Data false Beta Artifact {id:ArtifactId}
    "artifact.read_meta" Data false Beta Metadata {id:ArtifactId}
    "artifact.export" Data true Beta Export {id:ArtifactId,path:NormalizedRelPath}
    "artifact.delete" Data true Beta ArtifactDelete {id:ArtifactId}
    "skill.list" Admin false Beta Skills {}
    "skill.import" Admin true Beta Import {document:String}
    "skill.toggle" Admin true Beta SkillToggle {id:SkillId,enabled:bool}
    "mcp.list" Admin false Beta Servers {}
    "mcp.upsert" Admin true Beta ServerUpsert {id:McpServerId,endpoint:String,credential_ref:Option<CredentialRef>}
    "mcp.probe" Pair false Beta ServerProbe {id:McpServerId}
    "mcp.tools" Admin false Beta Tools {id:McpServerId}
    "mcp.call_test" Admin true Beta CallTool {id:McpServerId,tool:String,arguments:serde_json::Map<String,serde_json::Value>}
    "browser.open" Data true Experimental Open {url:String}
    "browser.tabs" Data false Experimental Tabs {}
    "browser.snapshot" Data false Experimental Snapshot {tab:ScopeId}
    "browser.click" Data true Experimental Click {tab:ScopeId,selector:String}
    "browser.type" Data true Experimental Type {tab:ScopeId,selector:String,text:String}
    "browser.scroll" Data true Experimental Scroll {tab:ScopeId,delta:i64}
    "browser.wait_for" Data false Experimental WaitFor {tab:ScopeId,selector:String,timeout_ms:NonZeroU64}
    "browser.screenshot" Data false Experimental Screenshot {tab:ScopeId}
    "browser.extract_article" Data false Experimental Extract {tab:ScopeId}
    "browser.sync_site_cookies" Admin true Experimental SyncSiteCookies {tab:ScopeId,enabled:bool}
    "updater.status" Admin false Beta UpdateStatus {}
    "updater.check" Admin false Beta CheckUpdate {}
}
