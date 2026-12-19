//! Routes answered by more than one response: text or events as they are made, and sockets.

use std::cell::{Cell, RefCell};
use std::collections::VecDeque;
use std::future::Future;
use std::rc::Rc;

use serde::Serialize;
use serde::de::DeserializeOwned;
use tokio::sync::mpsc;
use tonic::{Status, Streaming};

use super::client::ENDED;
use super::{Live, RowChange};
use crate::components::{Endpoint, Request, Routes, Running};
use crate::effects::{CommandError, ErrorCode, HttpProblem};
use crate::proto::{self, socket_in, socket_out, stream_frame};

/// Where a route's frames go.
pub type Frames = mpsc::Sender<Result<proto::StreamFrame, Status>>;
type Answers = mpsc::Sender<Result<proto::SocketOut, Status>>;

pub type StreamHandler =
    Box<dyn Fn(Rc<Request>, Frames) -> Running<'static, Result<(), HttpProblem>>>;
pub type SocketHandler =
    Box<dyn Fn(Rc<Request>, Socket) -> Running<'static, Result<(), HttpProblem>>>;

/// A route that does not answer whole.
#[doc(hidden)]
pub enum LiveRoute {
    Stream(StreamHandler),
    Socket(SocketHandler),
}

/// The text a [`Routes::stream`] route answers.
pub struct TextSink {
    frames: Frames,
}

impl TextSink {
    /// Sends `text` to the caller, waiting while they have not read what came before. When the
    /// caller goes away, the handler ends where it waits.
    pub async fn send(&mut self, text: impl Into<String>) {
        frame(&self.frames, stream_frame::Frame::Text(text.into())).await;
    }
}

async fn frame(frames: &Frames, frame: stream_frame::Frame) {
    // With the caller gone, the handler is about to be.
    let _ = frames
        .send(Ok(proto::StreamFrame { frame: Some(frame) }))
        .await;
}

/// The events a [`Routes::sse`] route answers.
pub struct EventSink {
    frames: Frames,
}

impl EventSink {
    /// Sends `text` as an event with no name, as a [`Routes::stream`] route does.
    pub async fn text(&mut self, text: impl Into<String>) {
        frame(&self.frames, stream_frame::Frame::Text(text.into())).await;
    }

    /// Sends an event named `name`, its data `data` as JSON: what a page listens for by name. A name
    /// is one line.
    pub async fn event<T: Serialize + ?Sized>(
        &mut self,
        name: &str,
        data: &T,
    ) -> Result<(), HttpProblem> {
        let wrong = |problem: String| HttpProblem::new(500, problem);
        if name.is_empty() || name.contains(['\r', '\n']) {
            return Err(wrong(format!("an event's name is one line, not '{name}'")));
        }
        let data = serde_json::to_string(data)
            .map_err(|e| wrong(format!("the event '{name}' cannot be written: {e}")))?;
        let event = proto::SseEvent {
            name: name.to_string(),
            data,
        };
        frame(&self.frames, stream_frame::Frame::Event(event)).await;
        Ok(())
    }

    /// Sends a watch on to the caller until it ends: each row as `row` with `{key, row}`, each gone
    /// as `removed` with `{key}`, `caught-up`, and a watch the platform ended as a last event `ended`
    /// with `{reason}`.
    pub async fn watch<R>(&mut self, mut changes: Live<RowChange<R>>) -> Result<(), HttpProblem>
    where
        R: Serialize + DeserializeOwned,
    {
        use serde_json::json;
        while let Some(change) = changes.next().await {
            match change {
                Ok(RowChange::Row { key, row }) => {
                    self.event("row", &json!({ "key": key, "row": row }))
                        .await?;
                }
                Ok(RowChange::Removed { key }) => {
                    self.event("removed", &json!({ "key": key })).await?;
                }
                Ok(RowChange::CaughtUp) => self.event("caught-up", &json!({})).await?,
                Err(error) => match error.details.get(ENDED) {
                    Some(reason) => return self.event("ended", &json!({ "reason": reason })).await,
                    None => return Err(error.into()),
                },
            }
        }
        Ok(())
    }
}

/// An open socket. It closes when its handler returns; closed by the client or the platform, it gives
/// the handler ten seconds to return before ending it where it waits. Both halves take `&self`, so
/// one handler may read and write at once, with [`join!`](crate::join!).
pub struct Socket {
    waiting: Rc<Waiting>,
    answers: Answers,
    reason: Rc<RefCell<Option<String>>>,
}

impl Socket {
    /// The next text frame the client sent, in order, or `None` once the socket is closed and every
    /// frame before the close has been read. The ten seconds a closed socket gives its handler are
    /// for those frames too.
    ///
    /// When 1,024 frames, or 4 MiB of them, are waiting, the socket is closed: the handler reads those
    /// and then `None`, [`close_reason`](Socket::close_reason) says `unread`, and the client is told the
    /// socket failed (`1011`), since what it sent after them was not read.
    pub async fn next(&self) -> Option<String> {
        self.waiting.next().await
    }

    /// Sends the client a text frame, waiting while it has not read what came before. Once the socket
    /// is closed, nothing reaches the client, and nothing is said of it here.
    pub async fn send(&self, text: impl Into<String>) {
        let kind = Some(proto::socket_frame::Kind::Text(text.into()));
        let frame = socket_out::Message::Frame(proto::SocketFrame { kind });
        let _ = self.answers.send(Ok(out(frame))).await;
    }

    /// Why the socket closed: `client` when the client closed it, or a word for why the platform did
    /// (`going away`, `too large`, `unread`, `not text`, `failed`). `None` while it is open.
    pub fn close_reason(&self) -> Option<String> {
        self.reason.borrow().clone()
    }
}

fn out(message: socket_out::Message) -> proto::SocketOut {
    proto::SocketOut {
        message: Some(message),
    }
}

impl Drop for Socket {
    fn drop(&mut self) {
        self.waiting.unwanted.set(true);
        self.waiting.take_all();
    }
}

/// How many frames a client may have sent that its handler has not read, and how many bytes of them.
const UNREAD_FRAMES: usize = 1024;
const UNREAD_BYTES: usize = 4 * 1024 * 1024;

/// The frames a client has sent that its handler has not read. They are taken from the platform as
/// they come, up to a bound.
#[derive(Default)]
struct Waiting {
    frames: RefCell<VecDeque<String>>,
    bytes: Cell<usize>,
    closed: Cell<bool>,
    /// Whether the handler has let go of its socket, and reads no more.
    unwanted: Cell<bool>,
    changed: tokio::sync::Notify,
}

impl Waiting {
    async fn next(&self) -> Option<String> {
        loop {
            // Asked for before looking, so what comes in between is told.
            let changed = self.changed.notified();
            if let Some(text) = self.frames.borrow_mut().pop_front() {
                self.bytes.set(self.bytes.get() - text.len());
                return Some(text);
            }
            if self.closed.get() {
                return None;
            }
            changed.await;
        }
    }

    /// Keeps `text` for the handler, or answers that too much waits for it already.
    fn keep(&self, text: String) -> bool {
        if self.unwanted.get() {
            return true;
        }
        let mut frames = self.frames.borrow_mut();
        let bytes = self.bytes.get() + text.len();
        if !frames.is_empty() && (frames.len() >= UNREAD_FRAMES || bytes > UNREAD_BYTES) {
            return false;
        }
        self.bytes.set(bytes);
        frames.push_back(text);
        self.changed.notify_waiters();
        true
    }

    fn close(&self) {
        self.closed.set(true);
        self.changed.notify_waiters();
    }

    fn take_all(&self) {
        self.frames.borrow_mut().clear();
        self.bytes.set(0);
    }
}

/// Why a socket was closed here, once it has been.
pub(crate) type Refusal = Rc<RefCell<Option<CommandError>>>;

/// A socket and what the platform says on it, for the process's server.
pub(crate) struct Conversed {
    pub(crate) open: proto::HttpRequest,
    input: Streaming<proto::SocketIn>,
    answers: Answers,
    reason: Rc<RefCell<Option<String>>>,
}

impl Conversed {
    /// Reads the request that opened the socket.
    pub(crate) async fn open(
        mut input: Streaming<proto::SocketIn>,
        answers: Answers,
    ) -> Result<Conversed, Status> {
        let first = input.message().await?.and_then(|m| m.message);
        let Some(socket_in::Message::Open(open)) = first else {
            return Err(Status::invalid_argument("a socket begins with its open"));
        };
        Ok(Conversed {
            open,
            input,
            answers,
            reason: Rc::default(),
        })
    }

    /// The socket its handler is given, the work that fills it until it closes, and why when that
    /// work closed it: told to the client however the handler ends, since it was not given the rest.
    pub(crate) fn socket(self) -> (Socket, impl Future<Output = ()>, Refusal) {
        let waiting = Rc::new(Waiting::default());
        let socket = Socket {
            waiting: waiting.clone(),
            answers: self.answers,
            reason: self.reason.clone(),
        };
        let (mut input, reason) = (self.input, self.reason);
        let refusal = Refusal::default();
        let refused = refusal.clone();
        let relay = async move {
            let why = loop {
                let message = match input.message().await {
                    Ok(Some(message)) => message.message,
                    Ok(None) | Err(_) => break "going away".to_string(),
                };
                match message {
                    Some(socket_in::Message::Frame(proto::SocketFrame {
                        kind: Some(proto::socket_frame::Kind::Text(text)),
                    })) => {
                        if !waiting.keep(text) {
                            let said = "the client sent more than the socket's handler reads";
                            let error = CommandError::new(ErrorCode::Unavailable, said);
                            *refused.borrow_mut() = Some(error);
                            break "unread".to_string();
                        }
                    }
                    Some(socket_in::Message::Closed(closed)) => break closed.reason,
                    _ => break "failed".to_string(),
                }
            };
            *reason.borrow_mut() = Some(why);
            waiting.close();
        };
        (socket, relay, refusal)
    }
}

/// What a handler that ended says on the socket.
pub(crate) fn socket_ended(failed: Option<CommandError>) -> proto::SocketOut {
    out(match failed {
        None => socket_out::Message::Completed(proto::Empty {}),
        Some(error) => socket_out::Message::Failed(error.to_proto()),
    })
}

impl<E: Endpoint> Routes<E> {
    /// `GET template`, answered as server-sent events, one for each text the handler sends. An `Err`
    /// ends the stream as failed.
    ///
    /// ```ignore
    /// .stream("/{session}/answer", async |request: &Request, out: &mut TextSink| {
    ///     out.send("thinking").await;
    ///     Ok(())
    /// })
    /// ```
    pub fn stream<F>(self, template: &str, handler: F) -> Routes<E>
    where
        F: AsyncFn(&Request, &mut TextSink) -> Result<(), HttpProblem> + 'static,
    {
        let handler = Rc::new(handler);
        let run: StreamHandler = Box::new(move |request, frames| {
            let handler = handler.clone();
            Box::pin(async move { handler(&request, &mut TextSink { frames }).await })
        });
        self.live(template, LiveRoute::Stream(run))
    }

    /// `GET template`, answered as server-sent events that may have names.
    pub fn sse<F>(self, template: &str, handler: F) -> Routes<E>
    where
        F: AsyncFn(&Request, &mut EventSink) -> Result<(), HttpProblem> + 'static,
    {
        let handler = Rc::new(handler);
        let run: StreamHandler = Box::new(move |request, frames| {
            let handler = handler.clone();
            Box::pin(async move { handler(&request, &mut EventSink { frames }).await })
        });
        self.live(template, LiveRoute::Stream(run))
    }

    /// `GET template`, answered by opening a socket: the handler runs for as long as it is open, and
    /// the socket closes when the handler returns. Needs a runtime speaking protocol 1.9.
    ///
    /// ```ignore
    /// .socket("/{room}", async |_: &Request, socket: Socket| {
    ///     while let Some(text) = socket.next().await {
    ///         socket.send(text).await;
    ///     }
    ///     Ok(())
    /// })
    /// ```
    pub fn socket<F>(self, template: &str, handler: F) -> Routes<E>
    where
        F: AsyncFn(&Request, Socket) -> Result<(), HttpProblem> + 'static,
    {
        let handler = Rc::new(handler);
        let run: SocketHandler = Box::new(move |request, socket| {
            let handler = handler.clone();
            Box::pin(async move { handler(&request, socket).await })
        });
        self.live(template, LiveRoute::Socket(run))
    }
}
