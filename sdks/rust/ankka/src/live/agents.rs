//! Tools a person decides on, and the MCP servers whose tools an agent offers beside its own.

use serde::{Deserialize, Serialize};
use serde_json::Value;

use crate::client::{Client, InstanceCalls};
use crate::codec::time::{Duration, Instant};
use crate::components::{ComponentOf, kinds};
use crate::effects::{CommandError, ErrorCode};
use crate::host;
use crate::proto::{self, Kind};

/// A call of a tool that waits for a person to decide whether it runs.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ApprovalRequest {
    /// What a decision names it by.
    pub id: String,
    /// The tool the model called.
    pub tool: String,
    /// What the model called it with.
    #[serde(default)]
    pub arguments: Value,
    /// When it was asked, in milliseconds since the epoch.
    pub requested_at: i64,
    /// When it is refused if nobody has decided, in milliseconds since the epoch.
    #[serde(skip_serializing_if = "Option::is_none", default)]
    pub expires_at: Option<i64>,
}

impl ApprovalRequest {
    pub(crate) fn all(awaited: proto::ApprovalAwaited) -> Vec<ApprovalRequest> {
        let request = |r: proto::ApprovalRequest| ApprovalRequest {
            id: r.id,
            tool: r.tool,
            arguments: serde_json::from_str(&r.arguments_json)
                .unwrap_or(Value::String(r.arguments_json)),
            requested_at: r.requested_at_millis,
            expires_at: r.expires_at_millis,
        };
        awaited.requests.into_iter().map(request).collect()
    }

    /// When it was asked.
    pub fn requested(&self) -> Instant {
        Instant::from_epoch_millis(self.requested_at)
    }
}

/// The requests of an instance's current task that nobody has decided, as its record holds them.
pub(crate) fn undecided(current: &Value) -> Vec<ApprovalRequest> {
    let all = current.get("approvals").and_then(Value::as_array);
    all.into_iter()
        .flatten()
        .filter(|r| r.get("decision").is_none_or(Value::is_null))
        .filter_map(|r| serde_json::from_value(r.clone()).ok())
        .collect()
}

/// The detail of an error that holds the requests an agent's turn waits on.
const AWAITED: &str = "approvals";

/// What a call to an agent answers when its turn waits for a person.
pub(crate) fn approval_awaited(requests: &[ApprovalRequest]) -> CommandError {
    let mut error = CommandError::new(
        ErrorCode::Conflict,
        format!("the agent's turn waits for {} approval(s)", requests.len()),
    );
    let requests = serde_json::to_string(requests).expect("plain fields");
    error.details.insert(AWAITED.to_string(), requests);
    error
}

impl CommandError {
    /// The approval requests an agent's turn waits on, when that is why the call has no reply;
    /// [`Client::decide`] goes on. Empty for any other error.
    pub fn awaited_approvals(&self) -> Vec<ApprovalRequest> {
        self.details
            .get(AWAITED)
            .and_then(|requests| serde_json::from_str(requests).ok())
            .unwrap_or_default()
    }
}

/// A person's decision of an [`ApprovalRequest`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Decision {
    approved: bool,
    by: String,
    note: Option<String>,
}

impl Decision {
    /// The tool runs. `by` is who decided.
    pub fn approve(by: impl Into<String>) -> Decision {
        Decision {
            approved: true,
            by: by.into(),
            note: None,
        }
    }

    /// The tool does not run, and the model is told so. `by` is who decided.
    pub fn refuse(by: impl Into<String>) -> Decision {
        Decision {
            approved: false,
            ..Decision::approve(by)
        }
    }

    /// This decision with the reason for it, which the model is told when the tool is refused.
    pub fn note(mut self, note: impl Into<String>) -> Decision {
        self.note = Some(note.into());
        self
    }
}

impl Client {
    /// Decides an approval request that a turn of the agent's session waits on. `name` is the
    /// handler that was called. It answers as that call would have: the reply as `R` once the turn
    /// goes on to its end, or an error whose [`awaited_approvals`](CommandError::awaited_approvals)
    /// says what it waits on next. Needs a runtime speaking protocol 1.11.
    pub async fn decide<C, R>(
        &self,
        agent: C,
        session_id: &str,
        name: &str,
        approval_id: &str,
        decision: Decision,
    ) -> Result<R, CommandError>
    where
        C: ComponentOf<kinds::Agent>,
        R: serde::de::DeserializeOwned + 'static,
    {
        let _ = agent;
        let whose = (Kind::Agent, C::component_id(), session_id, name);
        crate::client::answered(self.decided(whose, approval_id, decision).await?)
    }

    async fn decided(
        &self,
        (kind, component_id, entity_id, name): (Kind, &str, &str, &str),
        approval_id: &str,
        decision: Decision,
    ) -> Result<proto::InvokeReply, CommandError> {
        if decision.by.trim().is_empty() {
            return Err(CommandError::new(
                ErrorCode::BadRequest,
                "a decision names who decided",
            ));
        }
        host::decide(proto::DecideRequest {
            kind: kind as i32,
            component_id: component_id.to_string(),
            entity_id: entity_id.to_string(),
            name: name.to_string(),
            approval_id: approval_id.to_string(),
            approved: decision.approved,
            by: decision.by,
            note: decision.note,
            metadata: Some(self.metadata_for(kind).to_proto()),
        })
        .await
    }
}

impl InstanceCalls {
    /// Decides one of the instance's approval requests. Approved, the tool runs and its task goes
    /// on; refused, the model is told so. One already decided is a `Conflict`.
    pub async fn decide(&self, approval_id: &str, decision: Decision) -> Result<(), CommandError> {
        let whose = (
            Kind::AutonomousAgent,
            self.component_id.as_str(),
            self.instance_id.as_str(),
            "",
        );
        let reply = self.client.decided(whose, approval_id, decision).await?;
        match reply.result {
            Some(proto::invoke_reply::Result::Error(error)) => {
                Err(CommandError::from_proto(&error))
            }
            _ => Ok(()),
        }
    }
}

pub(crate) fn approval_within(within: Option<Duration>) -> proto::Approval {
    proto::Approval {
        within_millis: within.map(|w| w.to_millis()),
    }
}

/// An MCP server whose tools an agent offers the model beside its own, as `mcp__<name>__<tool>`. The
/// platform connects to it, reads its tools and calls them; this process is never asked to. Needs a
/// runtime speaking protocol 1.11.
#[derive(Debug, Clone, PartialEq)]
pub struct McpServer(proto::McpServer);

impl McpServer {
    /// The server `name`, in lower-case letters, digits and `-`. Its address is the runtime's
    /// `ANKKA_MCP_<NAME>_URL` unless it is said here.
    pub fn new(name: &str) -> McpServer {
        McpServer(proto::McpServer {
            name: name.to_string(),
            ..Default::default()
        })
    }

    /// At `url`.
    pub fn at(mut self, url: &str) -> McpServer {
        self.0.address = Some(proto::mcp_server::Address::Url(url.to_string()));
        self
    }

    /// Another service's, in this project, at `path`.
    pub fn service(mut self, name: &str, path: &str) -> McpServer {
        self.0.address = Some(proto::mcp_server::Address::Service(
            proto::mcp_server::Service {
                project: None,
                name: name.to_string(),
                path: path.to_string(),
            },
        ));
        self
    }

    /// The project of the service it was given, when it is another's.
    pub fn in_project(mut self, project: &str) -> McpServer {
        if let Some(proto::mcp_server::Address::Service(service)) = &mut self.0.address {
            service.project = Some(project.to_string());
        }
        self
    }

    /// Every tool of it waits for a person's decision, refused when none comes `within` a time.
    pub fn requiring_approval(mut self, within: Option<Duration>) -> McpServer {
        self.0.approval = Some(approval_within(within));
        self
    }

    /// Sent with the header `name`, whose value the runtime reads from its variable `variable`: one
    /// that begins `ANKKA_MCP_`, which no service's code is given.
    pub fn header(mut self, name: &str, variable: &str) -> McpServer {
        self.0.headers.push(proto::mcp_server::Header {
            name: name.to_string(),
            variable: variable.to_string(),
        });
        self
    }

    pub(crate) fn to_proto(&self) -> proto::McpServer {
        self.0.clone()
    }
}

/// What is wrong with the MCP servers of `owner`.
pub(crate) fn mcp_problems(owner: &str, servers: &[McpServer]) -> Vec<String> {
    let mut problems = Vec::new();
    for (n, McpServer(server)) in servers.iter().enumerate() {
        let name = &server.name;
        let plain = |c: char| c.is_ascii_lowercase() || c.is_ascii_digit() || c == '-';
        if name.is_empty() || !name.chars().all(plain) {
            problems.push(format!(
                "{owner}: the MCP server '{name}' is named in lower-case letters, digits and '-'"
            ));
        }
        if servers[..n].iter().any(|s| s.0.name == *name) {
            problems.push(format!("{owner} declares the MCP server '{name}' twice"));
        }
        for header in &server.headers {
            if !header.variable.starts_with("ANKKA_MCP_") {
                problems.push(format!(
                    "{owner}: the MCP server '{name}' reads its header {} from '{}'; such a \
                     variable begins ANKKA_MCP_",
                    header.name, header.variable
                ));
            }
        }
    }
    problems
}
