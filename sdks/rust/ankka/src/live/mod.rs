//! What answers more than once or holds a connection: a route answered as a stream or with a
//! socket, an agent's reply read as it is written, an agent's instance or a view followed, a person
//! deciding whether a tool runs, and an object kept without holding it whole.

mod agents;
mod client;
mod routes;
mod storage;

use std::pin::Pin;
use std::task::{Context, Poll};

use futures_core::Stream;

use crate::effects::CommandError;

pub use agents::{ApprovalRequest, Decision, McpServer};
pub(crate) use agents::{approval_awaited, approval_within, mcp_problems, undecided};
pub use client::{Notification, RowChange, Token};
pub(crate) use routes::{Conversed, LiveRoute, socket_ended};
pub use routes::{EventSink, Socket, TextSink};
pub use storage::ObjectStream;

/// What the platform sends as it happens. Read it with [`next`](Live::next), or as a
/// [`Stream`]; dropped, it ends what is behind it.
pub struct Live<T> {
    from: Pin<Box<dyn Stream<Item = Result<T, CommandError>>>>,
    ended: bool,
}

impl<T> Live<T> {
    fn new(from: impl Stream<Item = Result<T, CommandError>> + 'static) -> Live<T> {
        Live {
            from: Box::pin(from),
            ended: false,
        }
    }

    /// One that failed before it began.
    fn failed(error: CommandError) -> Live<T>
    where
        T: 'static,
    {
        Live::new(tokio_stream::once(Err(error)))
    }

    /// The next, or `None` once there are no more. Nothing follows an error.
    pub async fn next(&mut self) -> Option<Result<T, CommandError>> {
        std::future::poll_fn(|cx| Pin::new(&mut *self).poll_next(cx)).await
    }
}

impl<T> Stream for Live<T> {
    type Item = Result<T, CommandError>;

    fn poll_next(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Option<Self::Item>> {
        if self.ended {
            return Poll::Ready(None);
        }
        let next = self.from.as_mut().poll_next(cx);
        if let Poll::Ready(None | Some(Err(_))) = next {
            self.ended = true;
        }
        next
    }
}
