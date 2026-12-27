//! Acting for a person, with their leave (protocol 1.25).
//!
//! The service asks for a leave and shows the person the code it is given. Once they give it, the
//! service reads as them, never more than they may read, until the leave ends:
//!
//! ```ignore
//! let leaves = ctx.leaves().expect("an endpoint may act for a person");
//! let asked = leaves.ask(LeaveTerms::new("meeting-42").organizations(["acme"])).await?;
//! // show the person asked.code, and asked.address when there is one
//! if let LeaveOutcome::Given { leave, .. } = leaves.outcome(&asked.code).await? {
//!     let orders: Orders = leaves.acting(&leave).service("orders").get("/orders").await?;
//! }
//! ```
//!
//! The service's descriptor must declare `actsForPeople`. It is offered where a call to another
//! service is, and [`Context::leaves`](crate::Context::leaves) answers `None` in an entity, a view
//! and a workflow's command handler. Each call is awaited until the control plane answers.

use crate::codec::time::{Duration, Instant};
use crate::context::Metadata;
use crate::effects::{CommandError, ErrorCode, HttpProblem};
use crate::host::{self, Import};
use crate::proto;
use crate::services::{ServiceClient, ServiceResponse};

/// What a leave is asked for.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LeaveTerms {
    reference: String,
    organizations: Option<Vec<String>>,
    lasts: Option<Duration>,
    allows: String,
}

impl LeaveTerms {
    /// A read-only leave for `reference`, the service's own word for what it is for: the person is
    /// shown it, and every record of an act under the leave names it. It reaches every organization
    /// the person is a member of, for as long as the installation allows, unless said.
    pub fn new(reference: impl Into<String>) -> LeaveTerms {
        LeaveTerms {
            reference: reference.into(),
            organizations: None,
            lasts: None,
            allows: "read".to_string(),
        }
    }

    /// The organizations it reaches, at least one.
    pub fn organizations<I, S>(mut self, organizations: I) -> LeaveTerms
    where
        I: IntoIterator<Item = S>,
        S: Into<String>,
    {
        self.organizations = Some(organizations.into_iter().map(Into::into).collect());
        self
    }

    /// How long it lasts from when it is given, in whole seconds.
    pub fn lasts(mut self, lasts: Duration) -> LeaveTerms {
        self.lasts = Some(lasts);
        self
    }

    /// What it allows: `"read"`, the only thing a leave can allow, unless said.
    pub fn allows(mut self, allows: impl Into<String>) -> LeaveTerms {
        self.allows = allows.into();
        self
    }
}

/// A leave asked for: what to show the person.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LeaveRequest {
    /// The code the person answers.
    pub code: String,
    /// The page they answer on, where there is a console.
    pub address: Option<String>,
    /// When the request lapses if nobody answers.
    pub open_until: Instant,
}

/// The person who gave a leave.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LeavePerson {
    /// Their subject: the one stable key for them.
    pub subject: String,
    /// Their name, for display.
    pub display: Option<String>,
}

/// What became of a request.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum LeaveOutcome {
    /// Nobody has answered yet.
    Open,
    /// A person gave it. A leave that has ended since still reads so; its token is refused.
    Given {
        /// The leave's id, which every other call names.
        leave: String,
        /// Who gave it.
        person: LeavePerson,
        /// When it ends by itself.
        bound: Instant,
    },
    /// A person declined it.
    Declined,
    /// Nobody answered in time.
    Lapsed,
}

/// A token under a leave, to send as a bearer credential.
#[derive(Clone, PartialEq, Eq)]
pub struct LeaveToken {
    /// The token.
    pub value: String,
    /// When it expires.
    pub expires_at: Instant,
}

impl std::fmt::Debug for LeaveToken {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "LeaveToken(<the token>, {})", self.expires_at)
    }
}

/// One thing read on the control plane under a leave, and how often.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LeaveReading {
    /// What was read: `GET /projects/shop`.
    pub reading: String,
    /// How often it was answered.
    pub answered: i64,
    /// How often it was refused.
    pub refused: i64,
}

/// Why a call about a leave has no answer.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum LeaveError {
    /// The control plane refused, in its words and with its code; or the runtime or this crate did
    /// before asking it.
    Refused(CommandError),
    /// No control plane is configured or it did not answer, or the runtime is too old to ask one.
    Unavailable(String),
}

impl std::fmt::Display for LeaveError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(match self {
            LeaveError::Refused(error) => &error.message,
            LeaveError::Unavailable(reason) => reason,
        })
    }
}

impl std::error::Error for LeaveError {}

impl From<CommandError> for LeaveError {
    fn from(error: CommandError) -> LeaveError {
        match error.code {
            ErrorCode::Unavailable => LeaveError::Unavailable(error.message),
            _ => LeaveError::Refused(error),
        }
    }
}

/// So that `?` works in a handler that answers a `CommandError`.
impl From<LeaveError> for CommandError {
    fn from(error: LeaveError) -> CommandError {
        match error {
            LeaveError::Refused(refused) => refused,
            LeaveError::Unavailable(reason) => CommandError::new(ErrorCode::Unavailable, reason),
        }
    }
}

/// So that `?` works in a route: the refusal's code as a status, and 503 where none answered.
impl From<LeaveError> for HttpProblem {
    fn from(error: LeaveError) -> HttpProblem {
        CommandError::from(error).into()
    }
}

fn refusal(error: proto::Error) -> LeaveError {
    CommandError::from_proto(&error).into()
}

fn nothing(what: &str) -> LeaveError {
    LeaveError::Refused(CommandError::new(
        ErrorCode::Internal,
        format!("the runtime answered {what} with nothing this library knows"),
    ))
}

/// Acting for a person, from a handler's [`Context`](crate::Context). Its calls carry the handler's
/// metadata.
#[derive(Debug, Clone, Default)]
pub struct Leaves {
    metadata: Metadata,
}

impl Leaves {
    /// Calls that carry `metadata`.
    pub fn with_metadata(metadata: Metadata) -> Leaves {
        Leaves { metadata }
    }

    fn metadata(&self) -> Option<proto::Metadata> {
        Some(self.metadata.to_proto())
    }

    /// Asks a person's leave, under a code that is open for ten minutes.
    pub async fn ask(&self, terms: LeaveTerms) -> Result<LeaveRequest, LeaveError> {
        use proto::ask_leave_reply::Reply;
        // None named is every organization on the wire, which naming an empty list does not ask for.
        if terms.organizations.as_ref().is_some_and(Vec::is_empty) {
            return Err(LeaveError::Refused(CommandError::new(
                ErrorCode::BadRequest,
                "name at least one organization, or none at all for every organization of the \
                 person",
            )));
        }
        let request = proto::AskLeaveRequest {
            allows: terms.allows,
            organizations: terms.organizations.unwrap_or_default(),
            reference: terms.reference,
            lasts_seconds: terms.lasts.map(|d| d.to_millis() / 1000),
            metadata: self.metadata(),
        };
        let reply: proto::AskLeaveReply = host::leave(Import::AskLeave, request).await?;
        match reply.reply {
            Some(Reply::Asked(asked)) => Ok(LeaveRequest {
                code: asked.code,
                address: asked.address,
                open_until: Instant::from_epoch_millis(asked.open_until_millis),
            }),
            Some(Reply::Error(error)) => Err(refusal(error)),
            None => Err(nothing("a leave asked for")),
        }
    }

    /// What became of the request this service made under `code`.
    pub async fn outcome(&self, code: &str) -> Result<LeaveOutcome, LeaveError> {
        use proto::LeaveState;
        use proto::leave_outcome_reply::Reply;
        let request = proto::LeaveOutcomeRequest {
            code: code.to_string(),
            metadata: self.metadata(),
        };
        let reply: proto::LeaveOutcomeReply = host::leave(Import::LeaveOutcome, request).await?;
        let standing = match reply.reply {
            Some(Reply::Standing(standing)) => standing,
            Some(Reply::Error(error)) => return Err(refusal(error)),
            None => return Err(nothing("a leave's outcome")),
        };
        match LeaveState::try_from(standing.state) {
            Ok(LeaveState::LeaveOpen) => Ok(LeaveOutcome::Open),
            Ok(LeaveState::LeaveDeclined) => Ok(LeaveOutcome::Declined),
            Ok(LeaveState::LeaveLapsed) => Ok(LeaveOutcome::Lapsed),
            Ok(LeaveState::LeaveGiven) => {
                match (standing.leave, standing.person, standing.bound_millis) {
                    (Some(leave), Some(person), Some(bound)) => Ok(LeaveOutcome::Given {
                        leave,
                        person: LeavePerson {
                            subject: person.subject,
                            display: person.display,
                        },
                        bound: Instant::from_epoch_millis(bound),
                    }),
                    _ => Err(nothing("a leave's outcome")),
                }
            }
            _ => Err(nothing("a leave's outcome")),
        }
    }

    /// A token under `leave`. It lives five minutes, and the runtime hands one out again until
    /// ten seconds before its life ends, so ask for it each time rather than keep it.
    /// [`acting`](Leaves::acting) takes and sends it for you.
    pub async fn token(&self, leave: &str) -> Result<LeaveToken, LeaveError> {
        use proto::leave_token_reply::Reply;
        let request = proto::LeaveTokenRequest {
            leave: leave.to_string(),
            metadata: self.metadata(),
        };
        let reply: proto::LeaveTokenReply = host::leave(Import::LeaveToken, request).await?;
        match reply.reply {
            Some(Reply::Token(token)) => Ok(LeaveToken {
                value: token.token,
                expires_at: Instant::from_epoch_millis(token.expires_at_millis),
            }),
            Some(Reply::Error(error)) => Err(refusal(error)),
            None => Err(nothing("a token under a leave")),
        }
    }

    /// Ends a leave this service was given. Ending one that has ended says nothing.
    pub async fn end(&self, leave: &str) -> Result<(), LeaveError> {
        let request = proto::EndLeaveRequest {
            leave: leave.to_string(),
            metadata: self.metadata(),
        };
        let reply: proto::EndLeaveReply = host::leave(Import::EndLeave, request).await?;
        reply.error.map_or(Ok(()), |e| Err(refusal(e)))
    }

    /// How often each thing was read on the control plane under `leave`, answered and refused.
    pub async fn reads(&self, leave: &str) -> Result<Vec<LeaveReading>, LeaveError> {
        let request = proto::LeaveReadsRequest {
            leave: leave.to_string(),
            metadata: self.metadata(),
        };
        let reply: proto::LeaveReadsReply = host::leave(Import::LeaveReads, request).await?;
        match reply.error {
            Some(error) => Err(refusal(error)),
            None => Ok(reply
                .readings
                .into_iter()
                .map(|r| LeaveReading {
                    reading: r.reading,
                    answered: r.answered,
                    refused: r.refused,
                })
                .collect()),
        }
    }

    /// Clients whose requests are made for the person who gave `leave`.
    pub fn acting(&self, leave: &str) -> ActingClients {
        ActingClients {
            leave: leave.to_string(),
            metadata: self.metadata.clone(),
        }
    }
}

/// Clients whose requests carry a token under one leave.
#[derive(Debug, Clone)]
pub struct ActingClients {
    leave: String,
    metadata: Metadata,
}

impl ActingClients {
    /// The service `name` of this service's own project. Each request takes a token under the leave
    /// and sends it as its `Authorization`, in place of any given beside it. A token refused is
    /// [`ServiceError::Refused`](crate::ServiceError::Refused), and nothing is sent.
    pub fn service(&self, name: &str) -> ServiceClient {
        ServiceClient::new(name, None, self.metadata.clone()).under(&self.leave)
    }

    /// The service `name` of `project`. It needs no grant: it admits the person.
    pub fn service_in(&self, project: &str, name: &str) -> ServiceClient {
        ServiceClient::new(name, Some(project), self.metadata.clone()).under(&self.leave)
    }

    /// The control plane, as the person may read it.
    pub fn control_plane(&self) -> ActingControlPlane {
        ActingControlPlane {
            acting: self.clone(),
        }
    }
}

/// The control plane, read for a person: any `GET` route of it they may read.
#[derive(Debug, Clone)]
pub struct ActingControlPlane {
    acting: ActingClients,
}

impl ActingControlPlane {
    /// `path` with its query, `/projects/shop`. Answers whatever the control plane does, a refusal
    /// included, whose status and body say why.
    pub async fn get(&self, path: &str) -> Result<ServiceResponse, LeaveError> {
        use proto::control_plane_read_reply::Reply;
        let request = proto::ControlPlaneReadRequest {
            leave: self.acting.leave.clone(),
            path: path.to_string(),
            metadata: Some(self.acting.metadata.to_proto()),
        };
        let reply: proto::ControlPlaneReadReply =
            host::leave(Import::ControlPlaneRead, request).await?;
        match reply.reply {
            Some(Reply::Response(response)) => Ok(ServiceResponse::from_proto(response)),
            Some(Reply::Error(error)) => Err(refusal(error)),
            None => Err(nothing("a read of the control plane")),
        }
    }
}
