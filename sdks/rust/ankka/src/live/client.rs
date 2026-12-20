//! The client's calls that answer more than once.

use std::collections::BTreeMap;
use std::future::{Future, IntoFuture};
use std::pin::Pin;
use std::task::{Context, Poll};

use futures_core::Stream;
use prost::Message;
use serde::Serialize;
use serde::de::DeserializeOwned;
use serde_json::Value;

use super::{ApprovalRequest, Live, approval_awaited};
use crate::abi::imports::{self, Import};
use crate::client::{Client, InstanceCalls};
use crate::codec::decode_payload;
use crate::codec::time::Instant;
use crate::components::ComponentOf;
use crate::effects::{CommandError, ErrorCode};
use crate::process::Process;
use crate::proto::stream_token::Token as Sent;
use crate::proto::{self, Kind};

/// Part of an agent's reply, as it is written.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Token {
    /// Text.
    Text(String),
    /// The turn stopped, for a person to decide whether a tool runs: what they are asked. Nothing
    /// follows; [`Client::decide`] goes on.
    AwaitingApproval(Vec<ApprovalRequest>),
}

/// A row of a view, as a stream or a watch gives it.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum RowChange<R> {
    /// The row under `key` matches, as it is now.
    Row {
        /// The row's key.
        key: String,
        /// The row.
        row: R,
    },
    /// The row under `key`, given earlier, no longer matches or was deleted.
    Removed {
        /// The row's key.
        key: String,
    },
    /// Every row there was when the watch began has been given: what follows is a change.
    CaughtUp,
}

/// One thing an autonomous agent's instance did.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Notification {
    /// What it was: `task-started`, `tool-called` and the rest.
    pub kind: String,
    /// When.
    pub at: Instant,
    /// The task it was about, when it was about one.
    pub task_id: Option<String>,
    /// Everything it said, as the platform sent it.
    pub fields: serde_json::Map<String, Value>,
}

impl Notification {
    fn read(text: &str) -> Result<Notification, CommandError> {
        let fields: serde_json::Map<String, Value> = serde_json::from_str(text).map_err(|e| {
            CommandError::new(
                ErrorCode::Internal,
                format!("a notification cannot be read: {e}"),
            )
        })?;
        let text = |name: &str| fields.get(name).and_then(Value::as_str).map(str::to_string);
        Ok(Notification {
            kind: text("type").unwrap_or_default(),
            at: Instant::from_epoch_millis(
                fields.get("at").and_then(Value::as_i64).unwrap_or_default(),
            ),
            task_id: text("taskId"),
            fields,
        })
    }
}

/// What a message is to whoever reads the stream.
enum Read<T> {
    Item(T),
    Nothing,
    Last(T),
    End,
}

/// Messages from the platform's program, read on the thread that asked for them.
struct Arriving<M, T> {
    messages: tokio::sync::mpsc::Receiver<Result<M, CommandError>>,
    read: fn(M) -> Result<Read<T>, CommandError>,
    ended: bool,
}

impl<M, T> Stream for Arriving<M, T> {
    type Item = Result<T, CommandError>;

    fn poll_next(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Option<Self::Item>> {
        while !self.ended {
            let message = match std::task::ready!(self.messages.poll_recv(cx)) {
                None => break,
                Some(Err(error)) => return Poll::Ready(Some(Err(error))),
                Some(Ok(message)) => message,
            };
            match (self.read)(message) {
                Err(error) => return Poll::Ready(Some(Err(error))),
                Ok(Read::Item(item)) => return Poll::Ready(Some(Ok(item))),
                Ok(Read::Nothing) => {}
                Ok(Read::Last(item)) => {
                    self.ended = true;
                    return Poll::Ready(Some(Ok(item)));
                }
                Ok(Read::End) => self.ended = true,
            }
        }
        Poll::Ready(None)
    }
}

/// How many messages may wait for a handler to read them; the platform waits past it.
const UNREAD: usize = 16;

/// Opens `method` for this worker, answering what it sends.
fn open<M, T>(
    process: &Process,
    (what, method, since): (&'static str, &'static str, &'static str),
    request: impl Message + 'static,
    read: fn(M) -> Result<Read<T>, CommandError>,
) -> Live<T>
where
    M: Message + Default + 'static,
    T: 'static,
{
    let (sender, messages) = tokio::sync::mpsc::channel(UNREAD);
    let client = process.client.clone();
    process.io.spawn(async move {
        let refused = |status| crate::process::client::refusal(what, since, &status);
        let arriving = async {
            let mut stream = match client.streaming::<M>(method, &request).await {
                Ok(stream) => stream,
                Err(status) => return Some(refused(status)),
            };
            loop {
                match stream.message().await {
                    Ok(None) => return None,
                    Err(status) => return Some(refused(status)),
                    Ok(Some(message)) => {
                        if sender.send(Ok(message)).await.is_err() {
                            return None;
                        }
                    }
                }
            }
        };
        // Whoever reads it may stop while the platform has nothing to send.
        let failed = tokio::select! {
            failed = arriving => failed,
            () = sender.closed() => None,
        };
        if let Some(error) = failed {
            let _ = sender.send(Err(error)).await;
        }
    });
    Live::new(Arriving {
        messages,
        read,
        ended: false,
    })
}

fn no_process(what: &str) -> CommandError {
    CommandError::new(
        ErrorCode::Unavailable,
        format!("{what} is read in a service that is running as a process, which this is not"),
    )
}

fn read_token(token: proto::StreamToken) -> Result<Read<Token>, CommandError> {
    match token.token {
        Some(Sent::Text(text)) => Ok(Read::Item(Token::Text(text))),
        Some(Sent::Approval(awaited)) => Ok(Read::Last(Token::AwaitingApproval(
            ApprovalRequest::all(awaited),
        ))),
        Some(Sent::Failed(error)) => Err(CommandError::from_proto(&error)),
        Some(Sent::Completed(_) | Sent::Ended(_)) => Ok(Read::End),
        Some(Sent::Heartbeat(_)) | None => Ok(Read::Nothing),
    }
}

fn read_notification(token: proto::StreamToken) -> Result<Read<Notification>, CommandError> {
    match token.token {
        Some(Sent::Text(text)) => Notification::read(&text).map(Read::Item),
        Some(Sent::Failed(error)) => Err(CommandError::from_proto(&error)),
        Some(Sent::Heartbeat(_)) | None => Ok(Read::Nothing),
        Some(_) => Ok(Read::End),
    }
}

/// The detail of an ended watch's error that says why it ended.
pub(super) const ENDED: &str = "ended";

fn read_row<R: DeserializeOwned + 'static>(
    frame: proto::RowFrame,
) -> Result<Read<RowChange<R>>, CommandError> {
    use proto::row_frame::Frame;
    match frame.frame {
        Some(Frame::Row(row)) => {
            let payload = row.payload.unwrap_or_default();
            let read = decode_payload(&payload);
            let read = read.map_err(|e| CommandError::new(ErrorCode::Internal, e.0))?;
            Ok(Read::Item(RowChange::Row {
                key: row.key,
                row: read,
            }))
        }
        Some(Frame::Removed(gone)) => Ok(Read::Item(RowChange::Removed { key: gone.key })),
        Some(Frame::CaughtUp(_)) => Ok(Read::Item(RowChange::CaughtUp)),
        Some(Frame::Ended(ended)) => {
            let mut error = CommandError::new(
                ErrorCode::Unavailable,
                format!("the watch ended: {}", ended.reason),
            );
            error.details = BTreeMap::from([(ENDED.to_string(), ended.reason)]);
            Err(error)
        }
        Some(Frame::Failed(error)) => Err(CommandError::from_proto(&error)),
        None => Ok(Read::Nothing),
    }
}

impl Client {
    /// Calls the agent's handler `name`, answering its reply as the model writes it.
    ///
    /// ```ignore
    /// let mut reply = request.client().invoke_stream(Assistant, session, "ask", question);
    /// while let Some(token) = reply.next().await {
    ///     if let Token::Text(text) = token? {
    ///         out.send(text).await;
    ///     }
    /// }
    /// ```
    ///
    /// Awaited, it is the whole reply's tokens, as it is in a module.
    pub fn invoke_stream<C, M, P>(
        &self,
        component: C,
        entity_id: &str,
        name: &str,
        payload: P,
    ) -> Live<Token>
    where
        C: ComponentOf<M>,
        P: Serialize + 'static,
    {
        let _ = component;
        let request = match self.request(C::kind(), C::component_id(), entity_id, name, &payload) {
            Ok(request) => request,
            Err(error) => return Live::failed(error),
        };
        let call = (
            "a streamed call",
            "/ankka.protocol.v1.Client/InvokeStream",
            "1.0",
        );
        match crate::host::process(Import::InvokeStream) {
            Some(process) => open(&process, call, request, read_token),
            // A unit test's stand-in answers whole, as the import it stands in for does.
            None => {
                let whole = imports::call(Import::InvokeStream, &request.encode_to_vec());
                let whole = proto::StreamTokens::decode(whole.as_slice())
                    .expect("the stand-in answers as the import does");
                let read = whole.tokens.into_iter().map(read_token);
                let items: Vec<_> = read
                    .take_while(|r| !matches!(r, Ok(Read::End)))
                    .filter_map(|r| match r {
                        Ok(Read::Item(token) | Read::Last(token)) => Some(Ok(token)),
                        Ok(_) => None,
                        Err(error) => Some(Err(error)),
                    })
                    .collect();
                Live::new(tokio_stream::iter(items))
            }
        }
    }

    /// Asks view `view` its query `name` with `values`, answering the rows as the database gives
    /// them, however many there are. Needs a runtime speaking protocol 1.17.
    pub fn query_stream<V, M, R>(
        &self,
        view: V,
        name: &str,
        values: &[(&str, &str)],
    ) -> Live<RowChange<R>>
    where
        V: ComponentOf<M>,
        R: DeserializeOwned + 'static,
    {
        let _ = view;
        let request = proto::QueryRequest {
            view_id: V::component_id().to_string(),
            name: name.to_string(),
            metadata: Some(self.metadata.to_proto()),
            values: owned(values),
            ..Default::default()
        };
        self.changes(
            (
                "a query read as a stream",
                "/ankka.protocol.v1.Client/QueryStream",
                "1.17",
            ),
            request,
        )
    }

    /// Follows view `view`'s query `name`, declared watched, with `values`: the rows that match now,
    /// [`RowChange::CaughtUp`], and then each change, until it is dropped. A watch the platform ends,
    /// because the view was rebuilt or its instance stopped, is an error that says so: watch again
    /// for the rows as they are. Needs a runtime speaking protocol 1.17.
    pub fn watch<V, M, R>(&self, view: V, name: &str, values: &[(&str, &str)]) -> Live<RowChange<R>>
    where
        V: ComponentOf<M>,
        R: DeserializeOwned + 'static,
    {
        let _ = view;
        self.watch_target(
            V::component_id(),
            proto::watch_request::Target::Named(proto::Named {
                name: name.to_string(),
                values: owned(values),
            }),
        )
    }

    /// Follows the one row of view `view` under `key`, as [`watch`](Client::watch) follows a query.
    pub fn watch_row<V, M, R>(&self, view: V, key: &str) -> Live<RowChange<R>>
    where
        V: ComponentOf<M>,
        R: DeserializeOwned + 'static,
    {
        let _ = view;
        let target = proto::watch_request::Target::Key(key.to_string());
        self.watch_target(V::component_id(), target)
    }

    fn watch_target<R: DeserializeOwned + 'static>(
        &self,
        view_id: &str,
        target: proto::watch_request::Target,
    ) -> Live<RowChange<R>> {
        let request = proto::WatchRequest {
            view_id: view_id.to_string(),
            metadata: Some(self.metadata.to_proto()),
            target: Some(target),
            ..Default::default()
        };
        self.changes(
            ("a watch", "/ankka.protocol.v1.Client/Watch", "1.17"),
            request,
        )
    }

    fn changes<R: DeserializeOwned + 'static>(
        &self,
        call: (&'static str, &'static str, &'static str),
        request: impl Message + 'static,
    ) -> Live<RowChange<R>> {
        match crate::process::current() {
            Some(process) => open(&process, call, request, read_row::<R>),
            None => Live::failed(no_process(call.0)),
        }
    }
}

fn owned(values: &[(&str, &str)]) -> std::collections::HashMap<String, String> {
    let owned = values.iter().map(|(k, v)| (k.to_string(), v.to_string()));
    owned.collect()
}

impl InstanceCalls {
    /// What the instance does from now on, as it happens, until it is dropped; nothing is replayed.
    pub fn notifications(&self) -> Live<Notification> {
        let call = (
            "notifications",
            "/ankka.protocol.v1.Client/InvokeStream",
            "1.2",
        );
        let Some(process) = crate::process::current() else {
            return Live::failed(no_process(call.0));
        };
        let request = proto::InvokeRequest {
            kind: Kind::AutonomousAgent as i32,
            component_id: self.component_id.clone(),
            entity_id: self.instance_id.clone(),
            name: "notifications".to_string(),
            payload: Some(proto::Payload {
                content_type: "application/json".to_string(),
                ..Default::default()
            }),
            metadata: Some(self.client.metadata.to_proto()),
        };
        open(&process, call, request, read_notification)
    }
}

impl IntoFuture for Live<Token> {
    type Output = Result<Vec<String>, CommandError>;
    type IntoFuture = Pin<Box<dyn Future<Output = Self::Output>>>;

    /// Every token of the reply, once it has ended.
    fn into_future(mut self) -> Self::IntoFuture {
        Box::pin(async move {
            let mut tokens = Vec::new();
            while let Some(token) = self.next().await {
                match token? {
                    Token::Text(text) => tokens.push(text),
                    Token::AwaitingApproval(requests) => return Err(approval_awaited(&requests)),
                }
            }
            Ok(tokens)
        })
    }
}
