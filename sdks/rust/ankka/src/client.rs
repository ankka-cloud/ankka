//! Calling other components: an entity's command, a workflow's, an agent's; a view's query; a
//! timer. Every call is awaited. In a module it is answered before the await returns: the runtime
//! parks the thread it runs the module on, and nothing else waits. In a process a handler that
//! waits holds no thread.
//!
//! A component is named by its value, so its kind and id come from its declaration:
//!
//! ```ignore
//! let cart: Cart = ctx.client().invoke(ShoppingCart, "cart-1", "get-cart", ()).await?;
//! ```
//!
//! Autonomous agents and their tasks have calls of their own, in [`autonomous`]:
//! `ctx.client().tasks()`, `.task(id)` and `.autonomous_agent(Answerer)`.

pub mod autonomous;

use serde::Serialize;
use serde::de::DeserializeOwned;

use crate::abi::imports::Import;
use crate::codec::time::Duration;
use crate::codec::{EncodingError, decode_payload, encode_payload};
use crate::components::{ComponentOf, kinds};
use crate::context::Metadata;
use crate::effects::{CommandError, ErrorCode};
use crate::host;
use crate::personal::DataSubject;
use crate::proto::{self, Kind};
use crate::reads::{Lifecycle, ReplicationStatus};

pub use autonomous::{
    AgentState, Assignment, Attachment, AutonomousAgentCalls, InstanceCalls, NewTask, TaskCalls,
    TaskSnapshot, Tasks,
};

/// A client for calling other components. A handler gets one from its `Context`, carrying the
/// call's metadata on.
#[derive(Debug, Clone, Default)]
pub struct Client {
    pub(crate) metadata: Metadata,
    /// The data subject its calls to an agent's session name (feature 042).
    subject: Option<DataSubject>,
}

/// The metadata key a call to an agent names its data subject under (feature 042).
pub const DATA_SUBJECT_KEY: &str = "ankka-data-subject";

fn encoding(e: EncodingError) -> CommandError {
    CommandError::new(ErrorCode::BadRequest, e.0)
}

/// A call's reply as `R`.
pub(crate) fn answered<R: DeserializeOwned + 'static>(
    reply: proto::InvokeReply,
) -> Result<R, CommandError> {
    match reply.result {
        Some(proto::invoke_reply::Result::Reply(reply)) => {
            let payload = reply.payload.unwrap_or_default();
            decode_payload(&payload).map_err(|e| CommandError::new(ErrorCode::Internal, e.0))
        }
        Some(proto::invoke_reply::Result::Error(error)) => Err(CommandError::from_proto(&error)),
        Some(proto::invoke_reply::Result::Approval(awaited)) => Err(approval(awaited)),
        None => Err(CommandError::new(
            ErrorCode::Internal,
            "the runtime answered an invoke with nothing",
        )),
    }
}

/// Why a call to an agent whose turn waits for a person has no reply. A process is told what the
/// person is asked; a module, which cannot decide, only that they are.
pub(crate) fn approval(awaited: proto::ApprovalAwaited) -> CommandError {
    #[cfg(all(feature = "process", not(target_arch = "wasm32")))]
    {
        crate::live::approval_awaited(&crate::live::ApprovalRequest::all(awaited))
    }
    #[cfg(not(all(feature = "process", not(target_arch = "wasm32"))))]
    {
        let _ = awaited;
        CommandError::new(
            ErrorCode::Conflict,
            "the agent's turn is awaiting an approval decision, which a module cannot make",
        )
    }
}

/// The longest period a recurring timer may have, in days: a century.
const MAX_PERIOD_DAYS: i64 = 36_500;

/// Why `period` cannot be a recurring timer's period, in the runtime's words.
fn period_problem(timer_id: &str, period: Duration) -> Option<String> {
    let longest = Duration::of_hours(MAX_PERIOD_DAYS * 24);
    if period < Duration::of_millis(1) || period > longest {
        Some(format!(
            "timer '{timer_id}' has a period of {period}; a period is from 1 millisecond to \
             {MAX_PERIOD_DAYS} days"
        ))
    } else {
        None
    }
}

impl Client {
    /// A client that carries `metadata` on every call.
    pub fn with_metadata(metadata: Metadata) -> Client {
        Client {
            metadata,
            subject: None,
        }
    }

    /// This client, whose calls to an agent's session (`invoke`, `invoke_stream`, `send`) name
    /// `subject` under [`DATA_SUBJECT_KEY`] (feature 042): a session started with a data subject
    /// keeps its conversation sealed under that subject's key, and reads as erased once the subject
    /// is erased. The subject is fixed at the session's first call; a later call naming another is
    /// refused `Conflict`. Calls to anything but an agent are unchanged. A [`DataSubject`] is made
    /// only by [`DataSubject::new`], so an id that breaks the rule is refused before anything is
    /// sent.
    ///
    /// ```ignore
    /// let about = DataSubject::new("player/8c1f")?;
    /// let answer: String = ctx.client().with_data_subject(about).invoke(Support, session, "ask", q).await?;
    /// ```
    pub fn with_data_subject(&self, subject: DataSubject) -> Client {
        Client {
            metadata: self.metadata.clone(),
            subject: Some(subject),
        }
    }

    /// Calls handler `name` of `entity_id` of `component`, answering its reply as `R`.
    pub async fn invoke<C, M, R, P>(
        &self,
        component: C,
        entity_id: &str,
        name: &str,
        payload: P,
    ) -> Result<R, CommandError>
    where
        C: ComponentOf<M>,
        R: DeserializeOwned + 'static,
        P: Serialize + 'static,
    {
        let _ = component;
        self.invoke_by_name(C::kind(), C::component_id(), entity_id, name, payload)
            .await
    }

    /// Waits for the end of the workflow `workflow_id` of `component`, for at most `timeout`, and
    /// answers the state it ended with, as `S` — at once when it already has. A workflow that failed
    /// or was deleted is an `Err` whose code is `WorkflowFailed` and whose `details` hold `step`,
    /// `reason` and `deleted`; a wait not answered in time is `Timeout`, and the workflow runs on. A
    /// paused workflow has not ended. The instance waits for as long as the wait does: wait from a
    /// step, a route or a tool, not a command. Needs a runtime at protocol 1.18.
    pub async fn await_end<C, S>(
        &self,
        component: C,
        workflow_id: &str,
        timeout: Duration,
    ) -> Result<S, CommandError>
    where
        C: ComponentOf<kinds::Workflow>,
        S: DeserializeOwned + 'static,
    {
        let _ = component;
        self.await_end_by_name(C::component_id(), workflow_id, timeout)
            .await
    }

    /// Sends handler `name` of the workflow `workflow_id` its payload and then waits for the
    /// workflow's end, as one call, within `timeout` of the send. A refusal of the command is answered
    /// at once and no wait begins; the command's own reply is not kept.
    pub async fn invoke_then_await_end<C, S, P>(
        &self,
        component: C,
        workflow_id: &str,
        name: &str,
        payload: P,
        timeout: Duration,
    ) -> Result<S, CommandError>
    where
        C: ComponentOf<kinds::Workflow>,
        S: DeserializeOwned + 'static,
        P: Serialize + 'static,
    {
        let _ = component;
        let started = crate::abi::imports::now();
        let request = self.request(C::kind(), C::component_id(), workflow_id, name, &payload)?;
        let reply: proto::InvokeReply = host::call(Import::Invoke, request).await?;
        if let Some(proto::invoke_reply::Result::Error(error)) = reply.result {
            return Err(CommandError::from_proto(&error));
        }
        let spent = (crate::abi::imports::now() - started).max(0);
        let left = (timeout.to_millis() - spent).max(1);
        self.await_end_by_name(C::component_id(), workflow_id, Duration::of_millis(left))
            .await
    }

    /// The standing of the workflow `workflow_id` of `component`: the runtime's own read, which runs
    /// no handler and journals nothing. A workflow never started answers `NotStarted`. Needs a
    /// runtime at protocol 1.24: a module that calls it imports `lifecycle`, and an older runtime
    /// refuses to load it.
    pub async fn lifecycle<C>(
        &self,
        component: C,
        workflow_id: &str,
    ) -> Result<Lifecycle, CommandError>
    where
        C: ComponentOf<kinds::Workflow>,
    {
        let _ = component;
        self.lifecycle_by_name(C::component_id(), workflow_id).await
    }

    /// The standing of a workflow named by its component id.
    pub async fn lifecycle_by_name(
        &self,
        component_id: &str,
        workflow_id: &str,
    ) -> Result<Lifecycle, CommandError> {
        let request = proto::LifecycleRequest {
            component_id: component_id.to_string(),
            workflow_id: workflow_id.to_string(),
        };
        match host::lifecycle(request).await?.result {
            Some(proto::lifecycle_reply::Result::Lifecycle(l)) => Lifecycle::from_proto(&l),
            Some(proto::lifecycle_reply::Result::Error(e)) => Err(CommandError::from_proto(&e)),
            None => Err(CommandError::new(
                ErrorCode::Internal,
                "the runtime answered a standing with nothing",
            )),
        }
    }

    /// How the copy at this installation of the replicated entity `entity_id` of `component` stands:
    /// the runtime's own read. An entity that is not replicated is refused. Needs a runtime at
    /// protocol 1.24, as [`Client::lifecycle`] does.
    pub async fn replication<C>(
        &self,
        component: C,
        entity_id: &str,
    ) -> Result<ReplicationStatus, CommandError>
    where
        C: ComponentOf<kinds::EventSourced>,
    {
        let _ = component;
        self.replication_by_name(C::component_id(), entity_id).await
    }

    /// How a copy stands, of an entity named by its component id.
    pub async fn replication_by_name(
        &self,
        component_id: &str,
        entity_id: &str,
    ) -> Result<ReplicationStatus, CommandError> {
        let request = proto::ReplicationRequest {
            component_id: component_id.to_string(),
            entity_id: entity_id.to_string(),
        };
        match host::replication(request).await?.result {
            Some(proto::replication_reply::Result::Status(s)) => {
                Ok(ReplicationStatus::from_proto(&s))
            }
            Some(proto::replication_reply::Result::Error(e)) => Err(CommandError::from_proto(&e)),
            None => Err(CommandError::new(
                ErrorCode::Internal,
                "the runtime answered a copy's status with nothing",
            )),
        }
    }

    /// Waits for the end of a workflow named by its component id.
    pub async fn await_end_by_name<S: DeserializeOwned + 'static>(
        &self,
        component_id: &str,
        workflow_id: &str,
        timeout: Duration,
    ) -> Result<S, CommandError> {
        if timeout.to_millis() <= 0 {
            return Err(CommandError::new(
                ErrorCode::BadRequest,
                format!(
                    "a wait for a workflow's end needs a timeout of more than zero, not {timeout}"
                ),
            ));
        }
        let request = proto::AwaitEndRequest {
            component_id: component_id.to_string(),
            entity_id: workflow_id.to_string(),
            timeout_millis: timeout.to_millis(),
            metadata: Some(self.metadata.to_proto()),
        };
        match host::await_end(request).await?.result {
            Some(proto::invoke_reply::Result::Reply(reply)) => {
                let payload = reply.payload.unwrap_or_default();
                decode_payload(&payload).map_err(|e| CommandError::new(ErrorCode::Internal, e.0))
            }
            Some(proto::invoke_reply::Result::Error(error)) => {
                Err(CommandError::from_proto(&error))
            }
            _ => Err(CommandError::new(
                ErrorCode::Internal,
                "the runtime answered a wait with nothing",
            )),
        }
    }

    /// Sends handler `name` of `entity_id` of `component` its payload and carries on, without
    /// waiting for an answer: the way to call a handler that never replies. Nothing it answers,
    /// a refusal included, comes back; the `Err` is only for a payload that cannot be encoded.
    pub async fn send<C, M, P>(
        &self,
        component: C,
        entity_id: &str,
        name: &str,
        payload: P,
    ) -> Result<(), CommandError>
    where
        C: ComponentOf<M>,
        P: Serialize + 'static,
    {
        let _ = component;
        let request = self.request(C::kind(), C::component_id(), entity_id, name, &payload)?;
        let _: proto::Empty = host::call(Import::Send, request).await?;
        Ok(())
    }

    /// Calls a component named by its kind and id, for one this service does not declare.
    pub async fn invoke_by_name<R, P>(
        &self,
        kind: Kind,
        component_id: &str,
        entity_id: &str,
        name: &str,
        payload: P,
    ) -> Result<R, CommandError>
    where
        R: DeserializeOwned + 'static,
        P: Serialize + 'static,
    {
        let request = self.request(kind, component_id, entity_id, name, &payload)?;
        answered(host::call(Import::Invoke, request).await?)
    }

    #[cfg(not(all(feature = "process", not(target_arch = "wasm32"))))]
    /// Calls a streaming handler, answering its tokens once the stream has ended: a module is
    /// handed a streaming reply whole.
    pub async fn invoke_stream<C, M, P>(
        &self,
        component: C,
        entity_id: &str,
        name: &str,
        payload: P,
    ) -> Result<Vec<String>, CommandError>
    where
        C: ComponentOf<M>,
        P: Serialize + 'static,
    {
        let _ = component;
        let request = self.request(C::kind(), C::component_id(), entity_id, name, &payload)?;
        let reply: proto::StreamTokens = host::call(Import::InvokeStream, request).await?;
        let mut tokens = Vec::new();
        for token in reply.tokens {
            match token.token {
                Some(proto::stream_token::Token::Text(text)) => tokens.push(text),
                Some(proto::stream_token::Token::Completed(_)) | None => {}
                // A wait's tokens (protocol 1.18); a handler's stream never carries them.
                Some(proto::stream_token::Token::Heartbeat(_))
                | Some(proto::stream_token::Token::Ended(_)) => {}
                Some(proto::stream_token::Token::Failed(error)) => {
                    return Err(CommandError::from_proto(&error));
                }
                Some(proto::stream_token::Token::Approval(awaited)) => {
                    return Err(approval(awaited));
                }
            }
        }
        Ok(tokens)
    }

    /// Asks view `view` its query `name`, answering the rows as `R`.
    pub async fn query<V, M, R, P>(
        &self,
        view: V,
        name: &str,
        payload: P,
    ) -> Result<R, CommandError>
    where
        V: ComponentOf<M>,
        R: DeserializeOwned + 'static,
        P: Serialize + 'static,
    {
        let _ = view;
        self.query_by_name(V::component_id(), name, payload).await
    }

    /// Asks a view named by its id.
    pub async fn query_by_name<R, P>(
        &self,
        view_id: &str,
        name: &str,
        payload: P,
    ) -> Result<R, CommandError>
    where
        R: DeserializeOwned + 'static,
        P: Serialize + 'static,
    {
        let request = proto::QueryRequest {
            view_id: view_id.to_string(),
            name: name.to_string(),
            payload: Some(encode_payload(&payload).map_err(encoding)?),
            metadata: Some(self.metadata.to_proto()),
            values: Default::default(),
            limit: None,
        };
        Self::rows(host::call(Import::Query, request).await?)
    }

    /// Asks view `view` its declared query `name` with `values`, by name, answering the rows as `R`:
    /// at most the runtime's default number of them.
    pub async fn ask<V, M, R>(
        &self,
        view: V,
        name: &str,
        values: &[(&str, &str)],
    ) -> Result<R, CommandError>
    where
        V: ComponentOf<M>,
        R: DeserializeOwned + 'static,
    {
        let _ = view;
        self.ask_by_name(V::component_id(), name, values, None)
            .await
    }

    /// Asks a view named by its id its declared query `name`, reading at most `limit` rows when one
    /// is given.
    pub async fn ask_by_name<R>(
        &self,
        view_id: &str,
        name: &str,
        values: &[(&str, &str)],
        limit: Option<u32>,
    ) -> Result<R, CommandError>
    where
        R: DeserializeOwned + 'static,
    {
        let request = proto::QueryRequest {
            view_id: view_id.to_string(),
            name: name.to_string(),
            payload: None,
            metadata: Some(self.metadata.to_proto()),
            values: values
                .iter()
                .map(|(k, v)| (k.to_string(), v.to_string()))
                .collect(),
            limit,
        };
        Self::rows(host::call(Import::Query, request).await?)
    }

    fn rows<R: DeserializeOwned + 'static>(reply: proto::QueryReply) -> Result<R, CommandError> {
        match reply.result {
            Some(proto::query_reply::Result::Rows(rows)) => {
                decode_payload(&rows).map_err(|e| CommandError::new(ErrorCode::Internal, e.0))
            }
            Some(proto::query_reply::Result::Error(error)) => Err(CommandError::from_proto(&error)),
            None => Err(CommandError::new(
                ErrorCode::Internal,
                "the runtime answered a query with nothing",
            )),
        }
    }

    /// Schedules a call to handler `name` of `component` — of `entity_id` for a kind that has
    /// instances — after `delay`, under `timer_id`. Scheduling the same id again replaces the timer.
    #[allow(clippy::too_many_arguments)]
    pub async fn schedule<C, M, P>(
        &self,
        timer_id: &str,
        delay: Duration,
        component: C,
        entity_id: Option<&str>,
        name: &str,
        payload: P,
    ) -> Result<(), CommandError>
    where
        C: ComponentOf<M>,
        P: Serialize + 'static,
    {
        let _ = component;
        self.schedule_by_name(
            timer_id,
            delay,
            C::kind(),
            C::component_id(),
            entity_id,
            name,
            payload,
        )
        .await
    }

    /// Schedules a call to a component named by its kind and id.
    #[allow(clippy::too_many_arguments)]
    pub async fn schedule_by_name<P: Serialize + 'static>(
        &self,
        timer_id: &str,
        delay: Duration,
        kind: Kind,
        component_id: &str,
        entity_id: Option<&str>,
        name: &str,
        payload: P,
    ) -> Result<(), CommandError> {
        let request = proto::ScheduleRequest {
            timer_id: timer_id.to_string(),
            delay_millis: delay.to_millis(),
            kind: kind as i32,
            component_id: component_id.to_string(),
            entity_id: entity_id.map(str::to_string),
            name: name.to_string(),
            payload: Some(encode_payload(&payload).map_err(encoding)?),
        };
        let _: proto::Empty = host::call(Import::Schedule, request).await?;
        Ok(())
    }

    /// Schedules handler `name` of the timed action `component` to run after `delay` and then
    /// every `period` until it is cancelled, under `timer_id`. Setting the same recurring timer
    /// again, with the same handler and period, keeps its next due, so a service may set its
    /// recurring timers every time it starts; anything else under the id replaces it. A period
    /// from 1 millisecond to 36,500 days is accepted; any other is refused with `BadRequest`
    /// before anything is sent. A delay of zero or less is due at once.
    #[allow(clippy::too_many_arguments)]
    pub async fn schedule_recurring<C, P>(
        &self,
        timer_id: &str,
        delay: Duration,
        period: Duration,
        component: C,
        name: &str,
        payload: P,
    ) -> Result<(), CommandError>
    where
        C: ComponentOf<kinds::TimedAction>,
        P: Serialize + 'static,
    {
        let _ = component;
        self.schedule_recurring_by_name(timer_id, delay, period, C::component_id(), name, payload)
            .await
    }

    /// Schedules a recurring call to a timed action named by its id.
    pub async fn schedule_recurring_by_name<P: Serialize + 'static>(
        &self,
        timer_id: &str,
        delay: Duration,
        period: Duration,
        component_id: &str,
        name: &str,
        payload: P,
    ) -> Result<(), CommandError> {
        if let Some(problem) = period_problem(timer_id, period) {
            return Err(CommandError::new(ErrorCode::BadRequest, problem));
        }
        let request = proto::ScheduleRecurringRequest {
            timer_id: timer_id.to_string(),
            delay_millis: delay.to_millis(),
            period_millis: period.to_millis(),
            component_id: component_id.to_string(),
            name: name.to_string(),
            payload: Some(encode_payload(&payload).map_err(encoding)?),
        };
        match host::schedule_recurring(request).await?.error {
            Some(error) => Err(CommandError::from_proto(&error)),
            None => Ok(()),
        }
    }

    /// Cancels the timer `timer_id`, if it has not fired.
    pub async fn cancel(&self, timer_id: &str) -> Result<(), CommandError> {
        let _: proto::Empty = host::call(
            Import::Cancel,
            proto::CancelRequest {
                timer_id: timer_id.to_string(),
            },
        )
        .await?;
        Ok(())
    }

    /// Calls a handler with a payload already encoded, answering the reply's payload as it came:
    /// what a reference tool of an MCP endpoint does, which knows no types.
    pub(crate) async fn invoke_payload(
        &self,
        kind: Kind,
        component_id: &str,
        entity_id: &str,
        name: &str,
        payload: proto::Payload,
    ) -> Result<proto::Payload, CommandError> {
        let request = proto::InvokeRequest {
            kind: kind as i32,
            component_id: component_id.to_string(),
            entity_id: entity_id.to_string(),
            name: name.to_string(),
            payload: Some(payload),
            metadata: Some(self.metadata.to_proto()),
        };
        let reply: proto::InvokeReply = host::call(Import::Invoke, request).await?;
        match reply.result {
            Some(proto::invoke_reply::Result::Reply(reply)) => {
                Ok(reply.payload.unwrap_or_default())
            }
            Some(proto::invoke_reply::Result::Error(error)) => {
                Err(CommandError::from_proto(&error))
            }
            Some(proto::invoke_reply::Result::Approval(awaited)) => Err(approval(awaited)),
            None => Err(CommandError::new(
                ErrorCode::Internal,
                "the runtime answered an invoke with nothing",
            )),
        }
    }

    pub(crate) fn request<P: Serialize + 'static>(
        &self,
        kind: Kind,
        component_id: &str,
        entity_id: &str,
        name: &str,
        payload: &P,
    ) -> Result<proto::InvokeRequest, CommandError> {
        Ok(proto::InvokeRequest {
            kind: kind as i32,
            component_id: component_id.to_string(),
            entity_id: entity_id.to_string(),
            name: name.to_string(),
            payload: Some(encode_payload(payload).map_err(encoding)?),
            metadata: Some(self.metadata_for(kind).to_proto()),
        })
    }

    /// The metadata a call to a component of `kind` carries: the handler's, and to an agent the
    /// data subject this client names.
    pub(crate) fn metadata_for(&self, kind: Kind) -> Metadata {
        match (&self.subject, kind) {
            (Some(subject), Kind::Agent) => self
                .metadata
                .clone()
                .set(DATA_SUBJECT_KEY, subject.as_str()),
            _ => self.metadata.clone(),
        }
    }
}
