//! A stand-in for the platform's own program: the calls a process makes back to it, as far as a test
//! needs them. Every other call is one it has never heard of.

use std::collections::{HashMap, HashSet};
use std::net::SocketAddr;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};

use ankka::proto::{self, services};
use tokio::sync::{Notify, mpsc};
use tokio_stream::wrappers::UnboundedReceiverStream;
use tonic::{Request as Asked, Response as Answered, Status};

/// The keyring of project `brand`, as the platform's program answers for it.
#[derive(Default)]
pub struct Keys {
    /// Every key, by project and subject. `create` adds one.
    pub keys: HashMap<(String, String), [u8; 32]>,
    pub erased: HashSet<(String, String)>,
    /// Every key asked for, in order.
    pub asked: Vec<proto::SubjectKeyRequest>,
    /// Refuses every key while set.
    pub away: bool,
    /// Where notices go, once the process listens for them.
    pub notices: Option<mpsc::UnboundedSender<Result<proto::SubjectNotice, Status>>>,
    pub acked: Vec<i64>,
}

#[derive(Clone, Default)]
pub struct StandIn {
    /// How many `Invoke`s have come.
    pub waiting: Arc<AtomicUsize>,
    /// When set, an `Invoke` is answered only once it is told.
    pub hold: Option<Arc<Notify>>,
    /// The keyring, when the program is new enough to have one.
    pub keys: Option<Arc<Mutex<Keys>>>,
    /// The answers of a program new enough to stream them.
    pub script: Option<Arc<Script>>,
    /// Whether the program is new enough to be asked for a leave: each is under `code-1`.
    pub leaves: bool,
}

/// What a streamed call answers, as a test sends it.
pub type Answering<T> = UnboundedReceiverStream<Result<T, Status>>;

/// What the program answers the calls that answer more than once, and a person's decision.
#[derive(Default)]
pub struct Script {
    /// What an `InvokeStream` answers, by the handler it names.
    pub tokens: HashMap<String, Vec<proto::StreamToken>>,
    pub rows: Vec<proto::RowFrame>,
    /// What a `Watch` answers; it stays open after them.
    pub changes: Vec<proto::RowFrame>,
    /// What a wait for a workflow's end answers.
    pub waits: Vec<proto::StreamToken>,
    /// The watches open now: each ends when its caller lets it go.
    pub watching: Mutex<Vec<mpsc::UnboundedSender<Result<proto::RowFrame, Status>>>>,
    pub decided: Mutex<Vec<proto::DecideRequest>>,
}

fn sent<T: Clone>(
    items: &[T],
) -> (
    mpsc::UnboundedSender<Result<T, Status>>,
    Answered<Answering<T>>,
) {
    let (to, from) = mpsc::unbounded_channel();
    for item in items {
        to.send(Ok(item.clone())).unwrap();
    }
    (to, Answered::new(UnboundedReceiverStream::new(from)))
}

impl Script {
    fn invoke_stream(&self, r: proto::InvokeRequest) -> Answered<Answering<proto::StreamToken>> {
        sent(&self.tokens[&r.name]).1
    }

    fn query_stream(&self, _: proto::QueryRequest) -> Answered<Answering<proto::RowFrame>> {
        sent(&self.rows).1
    }

    fn watch(&self, _: proto::WatchRequest) -> Answered<Answering<proto::RowFrame>> {
        let (open, answered) = sent(&self.changes);
        self.watching.lock().unwrap().push(open);
        answered
    }

    fn await_end_stream(
        &self,
        _: proto::AwaitEndRequest,
    ) -> Answered<Answering<proto::StreamToken>> {
        sent(&self.waits).1
    }
}

/// The whole of the stand-in, the calls it has never heard of among it: `async_trait` reads the
/// implementation after this has written it.
macro_rules! stand_in {
    ($($name:ident: $request:ident => $reply:ident;)*) => {
#[tonic::async_trait]
impl services::client_server::Client for StandIn {
    async fn invoke(
        &self,
        request: Asked<proto::InvokeRequest>,
    ) -> Result<Answered<proto::InvokeReply>, Status> {
        let request = request.into_inner();
        self.waiting.fetch_add(1, Ordering::SeqCst);
        if let Some(hold) = &self.hold {
            hold.notified().await;
        }
        let said = format!(
            "{}/{} {}",
            request.component_id, request.entity_id, request.name
        );
        Ok(Answered::new(proto::InvokeReply {
            result: Some(proto::invoke_reply::Result::Reply(proto::outcome::Reply {
                payload: Some(super::payload(&said)),
                metadata: None,
            })),
        }))
    }


    $(async fn $name(&self, _: Asked<proto::$request>) -> Result<Answered<proto::$reply>, Status> {
        Err(Status::unimplemented("not in this version"))
    })*

    async fn ask_leave(
        &self,
        _: Asked<proto::AskLeaveRequest>,
    ) -> Result<Answered<proto::AskLeaveReply>, Status> {
        if !self.leaves {
            return Err(Status::unimplemented("not in this version"));
        }
        let asked = proto::LeaveAsked {
            code: "code-1".into(),
            ..Default::default()
        };
        Ok(Answered::new(proto::AskLeaveReply {
            reply: Some(proto::ask_leave_reply::Reply::Asked(asked)),
        }))
    }

    type InvokeStreamStream = Answering<proto::StreamToken>;
    async fn invoke_stream(
        &self,
        request: Asked<proto::InvokeRequest>,
    ) -> Result<Answered<Self::InvokeStreamStream>, Status> {
        let script = self.script.as_ref();
        let script = script.ok_or_else(|| Status::unimplemented("not in this version"))?;
        Ok(script.invoke_stream(request.into_inner()))
    }

    type QueryStreamStream = Answering<proto::RowFrame>;
    async fn query_stream(
        &self,
        request: Asked<proto::QueryRequest>,
    ) -> Result<Answered<Self::QueryStreamStream>, Status> {
        let script = self.script.as_ref();
        let script = script.ok_or_else(|| Status::unimplemented("not in this version"))?;
        Ok(script.query_stream(request.into_inner()))
    }

    type WatchStream = Answering<proto::RowFrame>;
    async fn watch(
        &self,
        request: Asked<proto::WatchRequest>,
    ) -> Result<Answered<Self::WatchStream>, Status> {
        let script = self.script.as_ref();
        let script = script.ok_or_else(|| Status::unimplemented("not in this version"))?;
        Ok(script.watch(request.into_inner()))
    }

    type AwaitEndStreamStream = Answering<proto::StreamToken>;
    async fn await_end_stream(
        &self,
        request: Asked<proto::AwaitEndRequest>,
    ) -> Result<Answered<Self::AwaitEndStreamStream>, Status> {
        let script = self.script.as_ref();
        let script = script.ok_or_else(|| Status::unimplemented("not in this version"))?;
        Ok(script.await_end_stream(request.into_inner()))
    }

    type SubjectNoticesStream = UnboundedReceiverStream<Result<proto::SubjectNotice, Status>>;
    async fn subject_notices(
        &self,
        _: Asked<proto::SubjectNoticesRequest>,
    ) -> Result<Answered<Self::SubjectNoticesStream>, Status> {
        let (to, notices) = mpsc::unbounded_channel();
        self.keyring()?.lock().unwrap().notices = Some(to);
        Ok(Answered::new(UnboundedReceiverStream::new(notices)))
    }

    async fn decide(
        &self,
        request: Asked<proto::DecideRequest>,
    ) -> Result<Answered<proto::InvokeReply>, Status> {
        let script = self.script.as_ref();
        let script = script.ok_or_else(|| Status::unimplemented("not in this version"))?;
        script.decided.lock().unwrap().push(request.into_inner());
        Ok(Answered::new(proto::InvokeReply {
            result: Some(proto::invoke_reply::Result::Reply(proto::outcome::Reply {
                payload: Some(super::payload(&"refunded".to_string())),
                metadata: None,
            })),
        }))
    }

    async fn ack_subject_notice(
        &self,
        ack: Asked<proto::SubjectNoticeAck>,
    ) -> Result<Answered<proto::SubjectNoticeAckReply>, Status> {
        self.keyring()?.lock().unwrap().acked.push(ack.into_inner().seq);
        Ok(Answered::new(proto::SubjectNoticeAckReply::default()))
    }

    async fn get_subject_key(
        &self,
        asked: Asked<proto::SubjectKeyRequest>,
    ) -> Result<Answered<proto::SubjectKeyReply>, Status> {
        use proto::subject_key_reply::Reply;
        let asked = asked.into_inner();
        let mut keys = self.keyring()?.lock().unwrap();
        keys.asked.push(asked.clone());
        if keys.away {
            return Err(Status::unavailable("the keyring cannot be reached"));
        }
        let project = match asked.project.as_str() {
            "" => "brand".to_string(),
            named => named.to_string(),
        };
        let named = (project.clone(), asked.subject);
        if asked.create && !keys.erased.contains(&named) && !keys.keys.contains_key(&named) {
            let key = [keys.keys.len() as u8 + 1; 32];
            keys.keys.insert(named.clone(), key);
        }
        let reply = match keys.keys.get(&named) {
            Some(key) => Reply::Key(key.to_vec()),
            None => Reply::Erased(true),
        };
        Ok(Answered::new(proto::SubjectKeyReply { reply: Some(reply), project }))
    }
}
    };
}

stand_in! {
    query: QueryRequest => QueryReply;
    schedule: ScheduleRequest => Empty;
    cancel: CancelRequest => Empty;
    get_secret: GetSecretRequest => GetSecretReply;
    put_secret: PutSecretRequest => PutSecretReply;
    delete_secret: DeleteSecretRequest => DeleteSecretReply;
    request: ServiceRequest => ServiceReply;
    schedule_recurring: ScheduleRecurringRequest => ScheduleRecurringReply;
    await_end: AwaitEndRequest => InvokeReply;
    issue_client_key: IssueClientKeyRequest => IssueClientKeyReply;
    list_client_keys: ListClientKeysRequest => ListClientKeysReply;
    revoke_client_key: RevokeClientKeyRequest => RevokeClientKeyReply;
    ask_erasure: AskErasureRequest => AskErasureReply;
    lifecycle: LifecycleRequest => LifecycleReply;
    replication: ReplicationRequest => ReplicationReply;
    leave_outcome: LeaveOutcomeRequest => LeaveOutcomeReply;
    leave_token: LeaveTokenRequest => LeaveTokenReply;
    end_leave: EndLeaveRequest => EndLeaveReply;
    leave_reads: LeaveReadsRequest => LeaveReadsReply;
    leave_changes: LeaveChangesRequest => LeaveChangesReply;
    control_plane_read: ControlPlaneReadRequest => ControlPlaneReadReply;
}

impl StandIn {
    #[allow(clippy::result_large_err)]
    fn keyring(&self) -> Result<&Mutex<Keys>, Status> {
        self.keys
            .as_deref()
            .ok_or_else(|| Status::unimplemented("not in this version"))
    }
}

/// Runs `stand_in` at `listener`.
pub fn run(stand_in: StandIn, listener: std::net::TcpListener) -> tokio::task::JoinHandle<()> {
    listener.set_nonblocking(true).unwrap();
    let listener = tokio::net::TcpListener::from_std(listener).unwrap();
    let incoming = tonic::transport::server::TcpIncoming::from(listener);
    tokio::spawn(async move {
        tonic::transport::Server::builder()
            .add_service(services::client_server::ClientServer::new(stand_in))
            .serve_with_incoming(incoming)
            .await
            .unwrap();
    })
}

pub fn listener() -> (std::net::TcpListener, SocketAddr) {
    let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
    let address = listener.local_addr().unwrap();
    (listener, address)
}
