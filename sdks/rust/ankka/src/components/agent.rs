//! Agents: a request planned here, run by the runtime. A handler describes what to ask the model
//! — messages, tools and guardrails by name — and the runtime runs the loop: the model call, the
//! session's memory, and calls back into the module to run a tool or check a guardrail.
//!
//! ```ignore
//! impl Agent for Assistant {
//!     const COMPONENT_ID: &'static str = "assistant";
//!     fn handlers() -> AgentHandlers<Self> { AgentHandlers::new().command("ask", Self::ask) }
//!     fn tools() -> Tools<Self> {
//!         Tools::new().tool("lookup", "Looks up a cart by its id.", Schema::object().string("cartId", "the cart"), Self::lookup)
//!     }
//!     fn guardrails() -> Guardrails<Self> { Guardrails::new().guardrail("no-secrets", Self::no_secrets) }
//! }
//! ```

use std::marker::PhantomData;
use std::rc::Rc;

use serde::de::DeserializeOwned;
use serde_json::{Map, Value, json};

use super::{ComponentOf, Registered, Running, Shape, failure, kinds, name_problem};
use crate::codec::decode_payload;
use crate::context::{Context, Metadata};
use crate::effects::ErrorCode;
use crate::effects::agent::AgentEffect;
use crate::proto::{self, Kind, Payload};

/// An agent. Implement it on a unit struct and register the struct's value. Its instances are
/// sessions: the id a caller names is the session's.
pub trait Agent: Sized + 'static {
    /// The component's id.
    const COMPONENT_ID: &'static str;

    /// A short description of the agent's role, for the console and for other agents.
    const ROLE: &'static str = "";

    /// The most tool calls one request may make before the runtime stops the loop.
    fn max_tool_call_steps() -> u32 {
        100
    }

    /// The request handlers, by wire name.
    fn handlers() -> AgentHandlers<Self>;

    /// The tools a request may offer the model, by name.
    fn tools() -> Tools<Self> {
        Tools::new()
    }

    /// The guardrails a request may be checked by, by name.
    fn guardrails() -> Guardrails<Self> {
        Guardrails::new()
    }

    /// The MCP servers whose tools are offered beside the agent's own (protocol 1.11).
    #[cfg(all(feature = "process", not(target_arch = "wasm32")))]
    fn mcp_servers() -> Vec<crate::live::McpServer> {
        Vec::new()
    }
}

/// The JSON schema of a tool's arguments, which the model is shown. Built by hand, since a Rust
/// type carries no description of its fields at run time; the arguments are decoded into the
/// tool's own type, so a schema that disagrees with it is an error the model is told about.
#[derive(Debug, Clone, PartialEq)]
pub struct Schema {
    properties: Map<String, Value>,
    required: Vec<String>,
}

impl Schema {
    /// An object with no properties yet.
    pub fn object() -> Schema {
        Schema {
            properties: Map::new(),
            required: Vec::new(),
        }
    }

    fn property(mut self, name: &str, kind: &str, description: &str, required: bool) -> Schema {
        self.properties.insert(
            name.to_string(),
            json!({ "type": kind, "description": description }),
        );
        if required {
            self.required.push(name.to_string());
        }
        self
    }

    /// A required string property.
    pub fn string(self, name: &str, description: &str) -> Schema {
        self.property(name, "string", description, true)
    }

    /// A required integer property.
    pub fn integer(self, name: &str, description: &str) -> Schema {
        self.property(name, "integer", description, true)
    }

    /// A required number property.
    pub fn number(self, name: &str, description: &str) -> Schema {
        self.property(name, "number", description, true)
    }

    /// A required boolean property.
    pub fn boolean(self, name: &str, description: &str) -> Schema {
        self.property(name, "boolean", description, true)
    }

    /// A required property that is an array of strings.
    pub fn string_array(mut self, name: &str, description: &str) -> Schema {
        self.properties.insert(
            name.to_string(),
            json!({ "type": "array", "items": { "type": "string" }, "description": description }),
        );
        self.required.push(name.to_string());
        self
    }

    /// An optional string property.
    pub fn optional_string(self, name: &str, description: &str) -> Schema {
        self.property(name, "string", description, false)
    }

    /// This schema with a required string property `name` put first: what a reference tool adds
    /// for the id it is told to read.
    pub(crate) fn with_leading_string(&self, name: &str, description: &str) -> Schema {
        let mut properties = Map::new();
        properties.insert(
            name.to_string(),
            json!({ "type": "string", "description": description }),
        );
        for (k, v) in &self.properties {
            if k != name {
                properties.insert(k.clone(), v.clone());
            }
        }
        let mut required = vec![name.to_string()];
        required.extend(self.required.iter().filter(|r| *r != name).cloned());
        Schema {
            properties,
            required,
        }
    }

    /// The schema as JSON.
    pub fn to_json(&self) -> String {
        json!({
            "type": "object",
            "properties": Value::Object(self.properties.clone()),
            "required": self.required,
        })
        .to_string()
    }
}

/// Which side of the model a guardrail checks.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Stage {
    /// The request, before the model sees it.
    Input,
    /// The model's reply, before the caller sees it.
    Output,
}

type Plan =
    Box<dyn for<'a> Fn(&'a Payload, &'a Context) -> Running<'a, Result<AgentEffect, String>>>;
type ToolRun = Box<dyn for<'a> Fn(&'a str, &'a Context) -> Running<'a, Result<String, String>>>;
/// A check of what an MCP server's tool answered: the tool, and its text.
#[cfg(all(feature = "process", not(target_arch = "wasm32")))]
type ResultCheck =
    Box<dyn for<'a> Fn(&'a str, &'a str, &'a Context) -> Running<'a, Result<(), String>>>;
type Check = Box<dyn for<'a> Fn(Stage, &'a str, &'a Context) -> Running<'a, Result<(), String>>>;

/// An agent's request handlers, by wire name.
pub struct AgentHandlers<C: Agent> {
    entries: Vec<(String, bool, Plan)>,
    problems: Vec<String>,
    marker: PhantomData<fn() -> C>,
}

impl<C: Agent> Default for AgentHandlers<C> {
    fn default() -> AgentHandlers<C> {
        AgentHandlers::new()
    }
}

impl<C: Agent> AgentHandlers<C> {
    /// No handlers yet.
    pub fn new() -> AgentHandlers<C> {
        AgentHandlers {
            entries: Vec::new(),
            problems: Vec::new(),
            marker: PhantomData,
        }
    }

    /// A request handler under wire name `name`, an `async fn`: it plans the request, and the runtime runs it.
    pub fn command<In, F>(self, name: &str, handler: F) -> AgentHandlers<C>
    where
        In: DeserializeOwned + 'static,
        F: AsyncFn(In, &Context) -> AgentEffect + 'static,
    {
        self.handler(name, false, handler)
    }

    /// A request handler whose reply the caller reads as the model writes it, with
    /// [`Client::invoke_stream`](crate::Client::invoke_stream).
    #[cfg(all(feature = "process", not(target_arch = "wasm32")))]
    pub fn streaming<In, F>(self, name: &str, handler: F) -> AgentHandlers<C>
    where
        In: DeserializeOwned + 'static,
        F: AsyncFn(In, &Context) -> AgentEffect + 'static,
    {
        self.handler(name, true, handler)
    }

    fn handler<In, F>(mut self, name: &str, streaming: bool, handler: F) -> AgentHandlers<C>
    where
        In: DeserializeOwned + 'static,
        F: AsyncFn(In, &Context) -> AgentEffect + 'static,
    {
        let taken = self.entries.iter().any(|(n, ..)| n == name);
        if let Some(problem) = name_problem("agent", C::COMPONENT_ID, name, taken) {
            self.problems.push(problem);
            if taken {
                return self;
            }
        }
        let handler = Rc::new(handler);
        let plan: Plan = Box::new(move |payload, ctx| {
            let handler = handler.clone();
            Box::pin(async move {
                let input: In = decode_payload(payload).map_err(|e| {
                    format!(
                        "the input to '{}' is not a {}: {e}",
                        ctx.component_id(),
                        std::any::type_name::<In>()
                    )
                })?;
                Ok(handler(input, ctx).await)
            })
        });
        self.entries.push((name.to_string(), streaming, plan));
        self
    }
}

/// An agent's tools, by name: an [`Agent`]'s or an
/// [`AutonomousAgent`](super::AutonomousAgent)'s.
pub struct Tools<C> {
    pub(super) entries: Vec<(String, String, Schema, ToolRun)>,
    /// The tools that wait for a person, and for how long.
    approvals: Vec<(String, proto::Approval)>,
    problems: Vec<Declared>,
    marker: PhantomData<fn() -> C>,
}

/// Something wrong with a tool or a guardrail, said once its owner is known.
#[derive(Debug, Clone)]
enum Declared {
    NoName(&'static str),
    Twice(&'static str, String),
    NoDescription(String),
}

fn render(problems: &[Declared], owner: &str) -> Vec<String> {
    problems
        .iter()
        .map(|p| match p {
            Declared::NoName(what) => format!("{owner} declares {what} '' with no name"),
            Declared::Twice(what, name) => format!("{owner} declares {what} '{name}' twice"),
            Declared::NoDescription(name) => {
                format!("{owner}: tool '{name}' has no description; the model decides by it")
            }
        })
        .collect()
}

impl<C> Default for Tools<C> {
    fn default() -> Tools<C> {
        Tools::new()
    }
}

impl<C> Tools<C> {
    /// No tools yet.
    pub fn new() -> Tools<C> {
        Tools {
            entries: Vec::new(),
            approvals: Vec::new(),
            problems: Vec::new(),
            marker: PhantomData,
        }
    }

    /// Tool `name`, an `async fn`: the model decides whether to call it by `description`, and is shown `schema`.
    /// `Err` is a message for the model, which carries on; a panic fails the request.
    pub fn tool<Args, F>(
        mut self,
        name: &str,
        description: &str,
        schema: Schema,
        tool: F,
    ) -> Tools<C>
    where
        Args: DeserializeOwned + 'static,
        F: AsyncFn(Args, &Context) -> Result<String, String> + 'static,
    {
        if name.is_empty() {
            self.problems.push(Declared::NoName("tool"));
            return self;
        }
        if self.entries.iter().any(|(n, ..)| n == name) {
            self.problems
                .push(Declared::Twice("tool", name.to_string()));
            return self;
        }
        if description.is_empty() {
            self.problems
                .push(Declared::NoDescription(name.to_string()));
        }
        let tool = Rc::new(tool);
        let run: ToolRun = Box::new(move |arguments, ctx| {
            let tool = tool.clone();
            Box::pin(async move {
                let arguments = if arguments.trim().is_empty() {
                    "{}"
                } else {
                    arguments
                };
                let args: Args = serde_json::from_str(arguments)
                    .map_err(|e| format!("the arguments do not match the tool's schema: {e}"))?;
                tool(args, ctx).await
            })
        });
        self.entries
            .push((name.to_string(), description.to_string(), schema, run));
        self
    }

    /// Tool `name`, as [`tool`](Tools::tool) declares one, that runs only once a person has approved
    /// the call ([`Client::decide`](crate::Client::decide)): refused when nobody has decided `within` a
    /// time, or waiting for as long as it takes when none is given. Needs a runtime speaking
    /// protocol 1.11.
    #[cfg(all(feature = "process", not(target_arch = "wasm32")))]
    pub fn tool_requiring_approval<Args, F>(
        mut self,
        name: &str,
        description: &str,
        schema: Schema,
        within: Option<crate::Duration>,
        tool: F,
    ) -> Tools<C>
    where
        Args: DeserializeOwned + 'static,
        F: AsyncFn(Args, &Context) -> Result<String, String> + 'static,
    {
        let approval = crate::live::approval_within(within);
        self.approvals.push((name.to_string(), approval));
        self.tool(name, description, schema, tool)
    }

    /// What is wrong with the tools, each naming `owner` (`agent 'assistant'`).
    pub(super) fn problems(&self, owner: &str) -> Vec<String> {
        render(&self.problems, owner)
    }

    /// The tools as discovery describes them.
    pub(super) fn to_proto(&self) -> Vec<proto::Tool> {
        self.entries
            .iter()
            .map(|(name, description, schema, _)| proto::Tool {
                name: name.clone(),
                description: description.clone(),
                input_schema_json: schema.to_json(),
                approval: self
                    .approvals
                    .iter()
                    .find(|(n, _)| n == name)
                    .map(|(_, approval)| *approval),
            })
            .collect()
    }

    /// Runs one tool for `owner`, answering what the model is told.
    pub(super) async fn invoke(
        &self,
        owner: &str,
        request: &proto::ToolRequest,
    ) -> proto::ToolResult {
        use proto::tool_result::Result as R;
        // What the runtime says about the tool's run: its trace, and the agent's handler as the
        // caller of whatever the tool calls. A runtime before 1.3 sends none.
        let ctx = session_context(
            &request.component_id,
            &request.session_id,
            request.metadata.as_ref(),
        );
        let result = match self.entries.iter().find(|(n, ..)| *n == request.tool) {
            None => R::Error(format!("{owner} has no tool '{}'", request.tool)),
            Some((.., run)) => match run(&request.arguments_json, &ctx).await {
                Ok(text) => R::Ok(text),
                Err(text) => R::Error(text),
            },
        };
        proto::ToolResult {
            result: Some(result),
        }
    }
}

/// An agent's guardrails, by name: an [`Agent`]'s or an
/// [`AutonomousAgent`](super::AutonomousAgent)'s.
pub struct Guardrails<C> {
    pub(super) entries: Vec<(String, Check)>,
    #[cfg(all(feature = "process", not(target_arch = "wasm32")))]
    results: Vec<(String, ResultCheck)>,
    problems: Vec<Declared>,
    marker: PhantomData<fn() -> C>,
}

impl<C> Default for Guardrails<C> {
    fn default() -> Guardrails<C> {
        Guardrails::new()
    }
}

impl<C> Guardrails<C> {
    /// No guardrails yet.
    pub fn new() -> Guardrails<C> {
        Guardrails {
            entries: Vec::new(),
            #[cfg(all(feature = "process", not(target_arch = "wasm32")))]
            results: Vec::new(),
            problems: Vec::new(),
            marker: PhantomData,
        }
    }

    /// Guardrail `name`, an `async fn`: `Err` blocks the text, and the reason is what the caller is told.
    pub fn guardrail<F>(mut self, name: &str, check: F) -> Guardrails<C>
    where
        F: AsyncFn(Stage, &str, &Context) -> Result<(), String> + 'static,
    {
        if name.is_empty() {
            self.problems.push(Declared::NoName("guardrail"));
            return self;
        }
        if self.entries.iter().any(|(n, _)| n == name) {
            self.problems
                .push(Declared::Twice("guardrail", name.to_string()));
            return self;
        }
        let check = Rc::new(check);
        let run: Check = Box::new(move |stage, text, ctx| {
            let check = check.clone();
            Box::pin(async move { check(stage, text, ctx).await })
        });
        self.entries.push((name.to_string(), run));
        self
    }

    /// Guardrail `name` over what an [`McpServer`](crate::live::McpServer)'s tool answered, before the
    /// model reads it: the check is given the tool's name and its text, and `Err` keeps the text from
    /// the model, which is told the reason. Needs a runtime speaking protocol 1.11.
    #[cfg(all(feature = "process", not(target_arch = "wasm32")))]
    pub fn result_guardrail<F>(mut self, name: &str, check: F) -> Guardrails<C>
    where
        F: AsyncFn(&str, &str, &Context) -> Result<(), String> + 'static,
    {
        if name.is_empty() {
            self.problems.push(Declared::NoName("result guardrail"));
            return self;
        }
        if self.results.iter().any(|(n, _)| n == name) {
            let twice = Declared::Twice("result guardrail", name.to_string());
            self.problems.push(twice);
            return self;
        }
        let check = Rc::new(check);
        let run: ResultCheck = Box::new(move |tool, text, ctx| {
            let check = check.clone();
            Box::pin(async move { check(tool, text, ctx).await })
        });
        self.results.push((name.to_string(), run));
        self
    }

    /// The result guardrails' names, as discovery lists them.
    pub(super) fn result_names(&self) -> Vec<String> {
        #[cfg(all(feature = "process", not(target_arch = "wasm32")))]
        {
            self.results.iter().map(|(n, _)| n.clone()).collect()
        }
        #[cfg(not(all(feature = "process", not(target_arch = "wasm32"))))]
        {
            Vec::new()
        }
    }

    /// What is wrong with the guardrails, each naming `owner`.
    pub(super) fn problems(&self, owner: &str) -> Vec<String> {
        render(&self.problems, owner)
    }

    /// The guardrails' names, as discovery lists them.
    pub(super) fn names(&self) -> Vec<String> {
        self.entries.iter().map(|(n, _)| n.clone()).collect()
    }

    /// Checks one guardrail for `owner`.
    pub(super) async fn check(
        &self,
        owner: &str,
        request: &proto::GuardrailRequest,
    ) -> proto::GuardrailResult {
        use proto::guardrail_result::Result as R;
        // What the runtime says about this check: its trace, and the agent's handler as the caller
        // of whatever the guardrail calls. A runtime before 1.3 sends none.
        let ctx = session_context(
            &request.component_id,
            &request.session_id,
            request.metadata.as_ref(),
        );
        #[cfg(all(feature = "process", not(target_arch = "wasm32")))]
        if request.stage == proto::guardrail_request::Stage::Result as i32 {
            let named = self.results.iter().find(|(n, _)| *n == request.guardrail);
            let result = match named {
                None => R::Block(format!("{owner} has no guardrail '{}'", request.guardrail)),
                Some((_, check)) => match check(request.tool(), &request.text, &ctx).await {
                    Ok(()) => R::Pass(proto::Empty {}),
                    Err(reason) => R::Block(reason),
                },
            };
            return proto::GuardrailResult {
                result: Some(result),
            };
        }
        let stage = if request.stage == proto::guardrail_request::Stage::Output as i32 {
            Stage::Output
        } else {
            Stage::Input
        };
        let result = match self.entries.iter().find(|(n, _)| *n == request.guardrail) {
            None => R::Block(format!("{owner} has no guardrail '{}'", request.guardrail)),
            Some((_, check)) => match check(stage, &request.text, &ctx).await {
                Ok(()) => R::Pass(proto::Empty {}),
                Err(reason) => R::Block(reason),
            },
        };
        proto::GuardrailResult {
            result: Some(result),
        }
    }
}

pub(crate) struct Registration<C: Agent> {
    handlers: AgentHandlers<C>,
    tools: Tools<C>,
    guardrails: Guardrails<C>,
}

impl<C: Agent> ComponentOf<kinds::Agent> for C {
    fn kind() -> Kind {
        Kind::Agent
    }

    fn component_id() -> &'static str {
        C::COMPONENT_ID
    }

    fn registration() -> Box<dyn Registered> {
        Box::new(Registration::<C> {
            handlers: C::handlers(),
            tools: C::tools(),
            guardrails: C::guardrails(),
        })
    }
}

pub(super) fn session_context(
    component_id: &str,
    session_id: &str,
    metadata: Option<&proto::Metadata>,
) -> Context {
    Context::new(component_id, session_id, 0, Metadata::from_proto(metadata))
        .with_secrets()
        .with_client_keys()
        .with_storage()
        .with_services()
}

impl<C: Agent> Registered for Registration<C> {
    fn id(&self) -> &str {
        C::COMPONENT_ID
    }

    fn kind(&self) -> Kind {
        Kind::Agent
    }

    fn shape(&self) -> Shape {
        Shape::Stateless
    }

    fn to_component(&self) -> proto::Component {
        let mut handlers: Vec<proto::Handler> = self
            .handlers
            .entries
            .iter()
            .map(|(name, streaming, _)| proto::Handler {
                name: name.clone(),
                read_only: false,
                streaming: *streaming,
            })
            .collect();
        handlers.sort_by(|a, b| a.name.cmp(&b.name));
        #[cfg(all(feature = "process", not(target_arch = "wasm32")))]
        let mcp_servers = C::mcp_servers().iter().map(|s| s.to_proto()).collect();
        #[cfg(not(all(feature = "process", not(target_arch = "wasm32"))))]
        let mcp_servers = Vec::new();
        proto::Component {
            kind: Kind::Agent as i32,
            id: C::COMPONENT_ID.to_string(),
            handlers,
            detail: Some(proto::component::Detail::Agent(proto::AgentDetail {
                role: C::ROLE.to_string(),
                max_tool_call_steps: C::max_tool_call_steps() as i32,
                tools: self.tools.to_proto(),
                guardrails: self.guardrails.names(),
                mcp_servers,
                result_guardrails: self.guardrails.result_names(),
            })),
        }
    }

    fn problems(&self) -> Vec<String> {
        let owner = format!("agent '{}'", C::COMPONENT_ID);
        let mut problems = self.handlers.problems.clone();
        problems.extend(self.tools.problems(&owner));
        problems.extend(self.guardrails.problems(&owner));
        #[cfg(all(feature = "process", not(target_arch = "wasm32")))]
        problems.extend(crate::live::mcp_problems(&owner, &C::mcp_servers()));
        if C::COMPONENT_ID.is_empty() {
            problems.push("an agent has an empty component id".to_string());
        }
        if C::max_tool_call_steps() == 0 {
            problems.push(format!(
                "agent '{}': max_tool_call_steps must be positive",
                C::COMPONENT_ID
            ));
        }
        problems
    }

    fn plan(&self, request: proto::PlanRequest) -> Option<Running<'_, proto::PlanReply>> {
        Some(Box::pin(self.planned(request)))
    }

    fn invoke_tool(&self, request: proto::ToolRequest) -> Option<Running<'_, proto::ToolResult>> {
        Some(Box::pin(async move {
            let owner = format!("agent '{}'", C::COMPONENT_ID);
            self.tools.invoke(&owner, &request).await
        }))
    }

    fn check_guardrail(
        &self,
        request: proto::GuardrailRequest,
    ) -> Option<Running<'_, proto::GuardrailResult>> {
        Some(Box::pin(async move {
            let owner = format!("agent '{}'", C::COMPONENT_ID);
            self.guardrails.check(&owner, &request).await
        }))
    }
}

impl<C: Agent> Registration<C> {
    async fn planned(&self, request: proto::PlanRequest) -> proto::PlanReply {
        use proto::plan_reply::Message;
        let ctx = session_context(
            C::COMPONENT_ID,
            &request.session_id,
            request.metadata.as_ref(),
        );
        let message = match self
            .handlers
            .entries
            .iter()
            .find(|(n, ..)| *n == request.name)
        {
            None => Message::Failure(failure(
                0,
                ErrorCode::NotFound,
                format!(
                    "agent '{}' has no handler '{}'",
                    C::COMPONENT_ID,
                    request.name
                ),
            )),
            Some((.., plan)) => match plan(&request.payload.unwrap_or_default(), &ctx).await {
                Ok(effect) => Message::Plan(effect.to_proto()),
                Err(message) => Message::Failure(failure(0, ErrorCode::Internal, message)),
            },
        };
        proto::PlanReply {
            message: Some(message),
        }
    }
}
