//! The client back to the platform's own program, over the protocol's `Client` service. A handler's
//! call arrives here as the message an import would carry and leaves as the same message over gRPC.

use std::future::Future;
use std::pin::Pin;
use std::sync::RwLock;
use std::task::{Context, Poll};
use std::time::Duration;

use bytes::{Buf, BufMut, Bytes};
use prost::Message;
use tonic::client::Grpc;
use tonic::codec::{Codec, DecodeBuf, Decoder, EncodeBuf, Encoder, Streaming};
use tonic::codegen::http::uri::PathAndQuery;
use tonic::transport::{Channel, Endpoint};
use tonic::{Code, Request, Status};

use crate::effects::{CommandError, ErrorCode};
use crate::host::{Import, Level};
use crate::proto;

/// The longest the client leaves between two tries to connect.
const LONGEST_WAIT: Duration = Duration::from_secs(1);

/// How long a call waits for a connection before the log says so: longer than a restart takes.
const SILENT_WAIT: Duration = Duration::from_secs(10);

/// The channel to the platform's own program. It is opened when it is first used and again
/// whenever it is lost, and a call made while there is none waits for it: that program starts after
/// the process, and may restart under it.
pub(crate) struct SidecarClient {
    channel: RwLock<Channel>,
}

fn channel_to(address: &str) -> Result<Channel, Vec<String>> {
    let endpoint = Endpoint::from_shared(format!("http://{address}"))
        .map_err(|e| vec![format!("ANKKA_SIDECAR_ADDRESS is '{address}': {e}")])?;
    Ok(endpoint
        .connect_timeout(LONGEST_WAIT)
        .initial_stream_window_size(1 << 20)
        .initial_connection_window_size(1 << 22)
        .connect_lazy())
}

/// Whether `status` says the connection could not be made, so nothing was sent and the call may be
/// made again. Any other failure may have reached the platform, and is answered.
fn never_sent(status: &Status) -> bool {
    let mut cause = std::error::Error::source(status);
    while let Some(e) = cause {
        if e.is::<tonic::ConnectError>() {
            return true;
        }
        cause = e.source();
    }
    false
}

/// Messages as the bytes they already are.
#[derive(Debug, Clone, Copy, Default)]
struct Raw;

impl Codec for Raw {
    type Encode = Bytes;
    type Decode = Bytes;
    type Encoder = Raw;
    type Decoder = Raw;

    fn encoder(&mut self) -> Raw {
        Raw
    }

    fn decoder(&mut self) -> Raw {
        Raw
    }
}

impl Encoder for Raw {
    type Item = Bytes;
    type Error = Status;

    fn encode(&mut self, item: Bytes, dst: &mut EncodeBuf<'_>) -> Result<(), Status> {
        dst.reserve(item.len());
        dst.put(item);
        Ok(())
    }
}

impl Decoder for Raw {
    type Item = Bytes;
    type Error = Status;

    fn decode(&mut self, src: &mut DecodeBuf<'_>) -> Result<Option<Bytes>, Status> {
        Ok(Some(src.copy_to_bytes(src.remaining())))
    }
}

/// A task that ends when nobody waits for it any more.
pub(crate) struct Awaited<T>(tokio::task::JoinHandle<T>);

impl<T> Awaited<T> {
    pub(crate) fn new(task: tokio::task::JoinHandle<T>) -> Awaited<T> {
        Awaited(task)
    }
}

impl<T> Future for Awaited<T> {
    type Output = Result<T, tokio::task::JoinError>;

    fn poll(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Self::Output> {
        Pin::new(&mut self.0).poll(cx)
    }
}

impl<T> Drop for Awaited<T> {
    fn drop(&mut self) {
        self.0.abort();
    }
}

impl SidecarClient {
    /// A client of the program at `address`. Nothing is dialled yet. Call it inside a runtime.
    pub(crate) fn new(address: &str) -> Result<SidecarClient, Vec<String>> {
        Ok(SidecarClient {
            channel: RwLock::new(channel_to(address)?),
        })
    }

    pub(crate) fn redirect(&self, address: &str) -> Result<(), Vec<String>> {
        let channel = channel_to(address)?;
        *self.channel.write().expect("the channel is replaced whole") = channel;
        Ok(())
    }

    fn grpc(&self) -> Grpc<Channel> {
        let channel = self
            .channel
            .read()
            .expect("the channel is replaced whole")
            .clone();
        Grpc::new(channel)
            .max_decoding_message_size(usize::MAX)
            .max_encoding_message_size(usize::MAX)
    }

    /// Makes the call `once`, again for as long as there is no connection to make it on.
    async fn connected<T, F>(&self, mut once: impl FnMut(Grpc<Channel>) -> F) -> Result<T, Status>
    where
        F: Future<Output = Result<T, Status>>,
    {
        let mut wait = Duration::from_millis(50);
        let since = std::time::Instant::now();
        let mut said = false;
        loop {
            match once(self.grpc()).await {
                Err(status) if never_sent(&status) => {
                    if !said && since.elapsed() > SILENT_WAIT {
                        said = true;
                        super::log(
                            Level::Warn,
                            &format!(
                                "a call has waited {SILENT_WAIT:?} for the platform's own program, \
                                 which does not answer at ANKKA_SIDECAR_ADDRESS; it waits on: {}",
                                status.message()
                            ),
                        );
                    }
                    tokio::time::sleep(wait).await;
                    wait = (wait * 2).min(LONGEST_WAIT);
                }
                answered => return answered,
            }
        }
    }

    /// One request, one answer.
    pub(crate) async fn unary(
        &self,
        method: &'static str,
        request: Bytes,
    ) -> Result<Bytes, Status> {
        let path = PathAndQuery::from_static(method);
        self.connected(|mut grpc| {
            let (path, request) = (path.clone(), request.clone());
            async move {
                grpc.ready()
                    .await
                    .map_err(|e| Status::from_error(e.into()))?;
                let answered = grpc.unary(Request::new(request), path, Raw).await?;
                Ok(answered.into_inner())
            }
        })
        .await
    }

    /// One request, answers as they come.
    pub(crate) async fn streaming<T: Message + Default + 'static>(
        &self,
        method: &'static str,
        request: &impl Message,
    ) -> Result<Streaming<T>, Status> {
        let (path, request) = (
            PathAndQuery::from_static(method),
            Bytes::from(request.encode_to_vec()),
        );
        self.connected(|mut grpc| {
            let (path, request) = (path.clone(), request.clone());
            async move {
                grpc.ready()
                    .await
                    .map_err(|e| Status::from_error(e.into()))?;
                let answered = grpc
                    .server_streaming(Request::new(request), path, Answers::<T>::default())
                    .await?;
                Ok(answered.into_inner())
            }
        })
        .await
    }
}

/// Requests as bytes, answers as messages.
struct Answers<T>(std::marker::PhantomData<fn() -> T>);

impl<T> Default for Answers<T> {
    fn default() -> Answers<T> {
        Answers(std::marker::PhantomData)
    }
}

impl<T: Message + Default + 'static> Codec for Answers<T> {
    type Encode = Bytes;
    type Decode = T;
    type Encoder = Raw;
    type Decoder = Answers<T>;

    fn encoder(&mut self) -> Raw {
        Raw
    }

    fn decoder(&mut self) -> Answers<T> {
        Answers::default()
    }
}

impl<T: Message + Default + 'static> Decoder for Answers<T> {
    type Item = T;
    type Error = Status;

    fn decode(&mut self, src: &mut DecodeBuf<'_>) -> Result<Option<T>, Status> {
        T::decode(src)
            .map(Some)
            .map_err(|e| Status::internal(format!("an answer does not decode: {e}")))
    }
}

/// The method a call goes to, and the first protocol that has it.
pub(crate) fn method_of(import: Import) -> (&'static str, &'static str) {
    match import {
        Import::Invoke | Import::Send => ("/ankka.protocol.v1.Client/Invoke", "1.0"),
        Import::Query => ("/ankka.protocol.v1.Client/Query", "1.0"),
        Import::Schedule => ("/ankka.protocol.v1.Client/Schedule", "1.0"),
        Import::Cancel => ("/ankka.protocol.v1.Client/Cancel", "1.0"),
        Import::ScheduleRecurring => ("/ankka.protocol.v1.Client/ScheduleRecurring", "1.12"),
        Import::GetSecret => ("/ankka.protocol.v1.Client/GetSecret", "1.6"),
        Import::PutSecret => ("/ankka.protocol.v1.Client/PutSecret", "1.6"),
        Import::DeleteSecret => ("/ankka.protocol.v1.Client/DeleteSecret", "1.6"),
        Import::Request => ("/ankka.protocol.v1.Client/Request", "1.8"),
        Import::AwaitEnd => ("/ankka.protocol.v1.Client/AwaitEndStream", "1.18"),
        Import::IssueClientKey => ("/ankka.protocol.v1.Client/IssueClientKey", "1.20"),
        Import::ListClientKeys => ("/ankka.protocol.v1.Client/ListClientKeys", "1.20"),
        Import::RevokeClientKey => ("/ankka.protocol.v1.Client/RevokeClientKey", "1.20"),
        Import::ErasureAsk => ("/ankka.protocol.v1.Client/AskErasure", "1.23"),
        Import::Lifecycle => ("/ankka.protocol.v1.Client/Lifecycle", "1.24"),
        Import::Replication => ("/ankka.protocol.v1.Client/Replication", "1.24"),
        Import::AskLeave => ("/ankka.protocol.v1.Client/AskLeave", "1.25"),
        Import::LeaveOutcome => ("/ankka.protocol.v1.Client/LeaveOutcome", "1.25"),
        Import::LeaveToken => ("/ankka.protocol.v1.Client/LeaveToken", "1.25"),
        Import::EndLeave => ("/ankka.protocol.v1.Client/EndLeave", "1.25"),
        Import::LeaveReads => ("/ankka.protocol.v1.Client/LeaveReads", "1.25"),
        Import::LeaveChanges => ("/ankka.protocol.v1.Client/LeaveChanges", "1.26"),
        Import::ControlPlaneRead => ("/ankka.protocol.v1.Client/ControlPlaneRead", "1.25"),
        // A process reads its own environment, speaks to its own store, seals its own fields and
        // reads a streamed reply as it comes (`live`).
        Import::Config
        | Import::Storage
        | Import::KeyringSeal
        | Import::KeyringOpen
        | Import::InvokeStream => {
            unreachable!("{import:?} is a process's own")
        }
    }
}

/// What a handler is told of a call the runtime is too old for.
pub(crate) fn too_old(what: &str, since: &str) -> CommandError {
    CommandError::new(
        ErrorCode::Unavailable,
        format!(
            "{what} needs protocol {since}, and the runtime beside this process speaks an \
             earlier one; run a runtime speaking {since} or later"
        ),
    )
}

/// A failed call as a handler sees it. `what` was asked, and `since` is the first protocol that has
/// it.
pub(crate) fn refusal(what: &str, since: &str, status: &Status) -> CommandError {
    match status.code() {
        Code::Unimplemented => too_old(what, since),
        Code::DeadlineExceeded => CommandError::new(ErrorCode::Timeout, status.message()),
        Code::Unavailable => CommandError::new(ErrorCode::Unavailable, status.message()),
        _ => CommandError::new(ErrorCode::Internal, status.message()),
    }
}

impl super::Process {
    /// Runs `work` where the process's input and output run, for a handler to await.
    pub(crate) async fn on_io<T: Send + 'static>(
        &self,
        work: impl Future<Output = T> + Send + 'static,
    ) -> Result<T, CommandError> {
        Awaited::new(self.io.spawn(work))
            .await
            .map_err(|_| CommandError::new(ErrorCode::Unavailable, "the process is ending"))
    }

    /// A person's decision of an approval request.
    pub(crate) async fn decide(
        &self,
        request: proto::DecideRequest,
    ) -> Result<proto::InvokeReply, CommandError> {
        let client = self.client.clone();
        let answered = self.on_io(async move {
            let method = "/ankka.protocol.v1.Client/Decide";
            client.unary(method, request.encode_to_vec().into()).await
        });
        let answered = answered
            .await?
            .map_err(|status| refusal("a decision", "1.11", &status))?;
        proto::InvokeReply::decode(answered).map_err(|e| {
            CommandError::new(
                ErrorCode::Internal,
                format!("a decision's answer does not decode: {e}"),
            )
        })
    }

    /// A handler's call: the message an import would carry, and its answer's.
    pub(crate) async fn call(
        &self,
        import: Import,
        request: Vec<u8>,
    ) -> Result<Vec<u8>, CommandError> {
        if import == Import::Storage {
            let request =
                proto::StorageRequest::decode(request.as_slice()).expect("the client encoded it");
            let process = super::current().expect("a handler runs on a worker");
            let answered = self.on_io(async move { process.store.answer(request).await });
            return Ok(answered.await?.encode_to_vec());
        }
        let (method, since) = method_of(import);
        let client = self.client.clone();
        let refused = move |status: Status| refusal(&format!("{import:?}"), since, &status);
        match import {
            // Sent and not waited for: nothing it answers comes back.
            Import::Send => {
                let to = proto::InvokeRequest::decode(request.as_slice())
                    .expect("the client encoded it");
                self.io.spawn(async move {
                    use proto::invoke_reply::Result as Answer;
                    let refused = match client.unary(method, request.into()).await {
                        Err(status) => Some(status.message().to_string()),
                        Ok(reply) => match proto::InvokeReply::decode(reply).map(|r| r.result) {
                            Ok(Some(Answer::Error(error))) => Some(error.message),
                            _ => None,
                        },
                    };
                    if let Some(why) = refused {
                        let (component, handler) = (&to.component_id, &to.name);
                        let said =
                            format!("'{handler}' sent to '{component}' was not taken: {why}");
                        super::log(Level::Warn, &said);
                    }
                });
                Ok(Vec::new())
            }
            // Asked as a stream, whose heartbeats say the wait goes on: a program that went away in
            // the middle of it is an error then, not a silence for as long as the wait is long.
            Import::AwaitEnd => {
                let request = proto::AwaitEndRequest::decode(request.as_slice())
                    .expect("the client encoded it");
                self.on_io(async move {
                    let mut stream = client
                        .streaming::<proto::StreamToken>(method, &request)
                        .await
                        .map_err(refused)?;
                    use proto::invoke_reply::Result as Answer;
                    use proto::stream_token::Token;
                    let mut answer = None;
                    while let Some(token) = stream.message().await.map_err(refused)? {
                        answer = match token.token {
                            Some(Token::Ended(state)) => {
                                Some(Answer::Reply(proto::outcome::Reply {
                                    payload: Some(state),
                                    metadata: None,
                                }))
                            }
                            Some(Token::Failed(error)) => Some(Answer::Error(error)),
                            _ => continue,
                        };
                        break;
                    }
                    Ok(proto::InvokeReply { result: answer }.encode_to_vec())
                })
                .await?
            }
            _ => self
                .on_io(async move { client.unary(method, request.into()).await })
                .await?
                .map(Vec::from)
                .map_err(refused),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_call_an_older_runtime_lacks_names_the_protocol_that_has_it() {
        for (import, since) in [
            (Import::ScheduleRecurring, "1.12"),
            (Import::AwaitEnd, "1.18"),
            (Import::IssueClientKey, "1.20"),
            (Import::ErasureAsk, "1.23"),
            (Import::Lifecycle, "1.24"),
            (Import::Replication, "1.24"),
            (Import::AskLeave, "1.25"),
            (Import::LeaveOutcome, "1.25"),
            (Import::LeaveToken, "1.25"),
            (Import::EndLeave, "1.25"),
            (Import::LeaveReads, "1.25"),
            (Import::ControlPlaneRead, "1.25"),
            (Import::LeaveChanges, "1.26"),
        ] {
            let (_, first) = method_of(import);
            let lacking = Status::unimplemented("unknown method");
            let refused = refusal("the call", first, &lacking);
            assert_eq!(refused.code, ErrorCode::Unavailable, "{import:?}");
            assert!(
                refused
                    .message
                    .contains(&format!("needs protocol {since},")),
                "{import:?}: {}",
                refused.message
            );
        }
    }
}
