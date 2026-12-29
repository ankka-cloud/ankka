//! The process's side of the protocol: the server the platform's own program dials, and the
//! conversations it holds. Each call is handed to a worker, which runs the dispatch the unit test
//! kits run; a conversation holds its instance's state from its opening to its end.

use std::cell::{Cell, RefCell};
use std::future::Future;
use std::rc::Rc;
use std::sync::Arc;

use tokio::sync::mpsc;
use tokio_stream::wrappers::ReceiverStream;
use tonic::{Request, Response, Status, Streaming};

use super::workers::{Fault, Workers, guard, guarded};
use super::{Process, keyring, log, storage};
use crate::components::{HeldState, Registered, Running};
use crate::effects::{CommandError, ErrorCode, HttpProblem};
use crate::host::Level;
use crate::live::{Conversed, LiveRoute, socket_ended};
use crate::proto::{self, Kind, services};
use crate::service::Service;

/// How many answers a conversation may have made that the platform has not taken.
const UNSENT: usize = 16;

/// How long a socket's handler has to return once the socket is closed.
const AFTER_CLOSE: std::time::Duration = std::time::Duration::from_secs(10);

/// What every servicer shares.
#[derive(Clone)]
pub(crate) struct Served {
    workers: Arc<Workers>,
    process: Arc<Process>,
}

impl Served {
    pub(crate) fn new(workers: Workers, process: Arc<Process>) -> Served {
        Served {
            workers: Arc::new(workers),
            process,
        }
    }
}

/// Serves on `listener` until `stop`, then until every call under way has ended.
pub(crate) async fn serve(
    served: Served,
    listener: std::net::TcpListener,
    stop: impl Future<Output = ()> + Send,
) {
    let listener = tokio::net::TcpListener::from_std(listener).expect("it does not block");
    let incoming = tonic::transport::server::TcpIncoming::from(listener).with_nodelay(Some(true));
    // What the platform sends is its own to bound: a route's body may be larger than gRPC's default.
    macro_rules! service {
        ($module:ident, $server:ident) => {
            services::$module::$server::new(served.clone())
                .max_decoding_message_size(usize::MAX)
                .max_encoding_message_size(usize::MAX)
        };
    }
    let ended = tonic::transport::Server::builder()
        .initial_stream_window_size(1 << 20)
        .initial_connection_window_size(1 << 22)
        .add_service(service!(discovery_server, DiscoveryServer))
        .add_service(service!(event_sourced_server, EventSourcedServer))
        .add_service(service!(key_value_server, KeyValueServer))
        .add_service(service!(workflow_server, WorkflowServer))
        .add_service(service!(view_server, ViewServer))
        .add_service(service!(consumer_server, ConsumerServer))
        .add_service(service!(timed_action_server, TimedActionServer))
        .add_service(service!(agent_server, AgentServer))
        .add_service(service!(http_server, HttpServer))
        .add_service(service!(mcp_server, McpServer))
        .add_service(service!(erasure_server, ErasureServer))
        .serve_with_incoming_shutdown(incoming, stop)
        .await;
    if let Err(e) = ended {
        log(Level::Error, &format!("the process stopped serving: {e}"));
    }
}

fn internal(message: String) -> proto::Error {
    CommandError::new(ErrorCode::Internal, message).to_proto()
}

fn hosts_no(what: &str, id: &str) -> Status {
    Status::not_found(format!("this process hosts no {what} '{id}'"))
}

// ── discovery ────────────────────────────────────────────────────────────────

#[tonic::async_trait]
impl services::discovery_server::Discovery for Served {
    async fn discover(
        &self,
        request: Request<proto::SidecarInfo>,
    ) -> Result<Response<proto::Spec>, Status> {
        let info = request.into_inner();
        log(
            Level::Info,
            &format!(
                "discovered by a runtime {} speaking protocol {}",
                info.runtime_version, info.protocol_version
            ),
        );
        info.protocol_version
            .clone_into(&mut self.process.spoken.lock().expect("it is only replaced"));
        // Discovered, perhaps by a program that has just replaced another: one that stopped before it
        // handed a notice on hands it never again, so every key is asked for again.
        self.process.keyring.drop_all();
        let minor = info.protocol_version.split('.').nth(1);
        let minor: u32 = minor.and_then(|m| m.parse().ok()).unwrap_or_default();
        let spec = self
            .workers
            .run(move |service| Box::pin(async move { spec_for(&service, &info) }))
            .await
            .map_err(|fault| Status::internal(fault.to_string()))?;
        // A directory store's URLs are answered by the service itself. A runtime too old to admit
        // the endpoint is told nothing of it, and the rest of the store needs no runtime.
        let serves = self.process.store.directory().is_some() && minor >= storage::endpoint::SINCE;
        let spec = spec.map(|mut spec| {
            if serves {
                spec.endpoints.push(storage::endpoint::declared());
            }
            spec
        });
        spec.map(Response::new).map_err(|refusal| {
            log(Level::Error, &refusal);
            Status::failed_precondition(refusal)
        })
    }

    async fn report_error(
        &self,
        request: Request<proto::Problem>,
    ) -> Result<Response<proto::Empty>, Status> {
        let problem = request.into_inner().message;
        log(Level::Error, &format!("the runtime refused: {problem}"));
        let mut refused = self.process.refused.lock();
        refused
            .as_mut()
            .expect("a list is only added to")
            .push(problem);
        Ok(Response::new(proto::Empty {}))
    }
}

/// A runtime of another major version is answered with the spec: it refuses the service itself,
/// naming both versions.
fn spec_for(service: &Service, info: &proto::SidecarInfo) -> Result<proto::Spec, String> {
    let major = info.protocol_version.split('.').next().unwrap_or_default();
    if !major.is_empty() && major != "1" {
        let same = proto::SidecarInfo {
            protocol_version: crate::service::PROTOCOL_VERSION.to_string(),
            ..info.clone()
        };
        return service.spec(&same);
    }
    service.spec(info)
}

// ── the stateful conversations ───────────────────────────────────────────────

type Answers<T> = mpsc::Sender<Result<T, Status>>;

/// Opens a conversation on a worker, answering the stream it answers on.
fn converse<In, Out, F>(
    served: &Served,
    input: Streaming<In>,
    conversation: F,
) -> Response<ReceiverStream<Result<Out, Status>>>
where
    In: Send + 'static,
    Out: Send + 'static,
    F: FnOnce(Conversation, Streaming<In>, Answers<Out>) -> Running<'static, ()> + Send + 'static,
{
    let (answers, answered) = mpsc::channel(UNSENT);
    let process = served.process.clone();
    served
        .workers
        .converse(move |service| conversation(Conversation { service, process }, input, answers));
    Response::new(ReceiverStream::new(answered))
}

/// What a conversation runs in: its worker's service, and the process.
#[derive(Clone)]
struct Conversation {
    service: Rc<Service>,
    process: Arc<Process>,
}

impl Conversation {
    fn component(&self, kind: Kind, id: &str, what: &str) -> Result<&dyn Registered, Status> {
        self.service
            .component(id)
            .filter(|c| c.kind() == kind)
            .ok_or_else(|| hosts_no(what, id))
    }
}

/// The failure a command is answered with when its handler faulted or the component did. With the
/// state gone (an event that could not be applied took it), the code is the one that has the
/// platform open the instance again from what it has recorded.
fn failure(
    whose: &str,
    command_id: i64,
    answered: Result<proto::Failure, Fault>,
    kept: bool,
) -> proto::Failure {
    let mut error = match answered {
        Ok(failure) => failure.error.unwrap_or_default(),
        Err(fault) => internal(fault.to_string()),
    };
    log(
        Level::Warn,
        &format!("a command to {whose} failed: {}", error.message),
    );
    if !kept {
        error.code = proto::ErrorCode::Unavailable as i32;
    }
    proto::Failure {
        command_id,
        error: Some(error),
    }
}

/// An entity's conversation, of either kind.
struct Entity<'c> {
    component: &'c dyn Registered,
    component_id: String,
    entity_id: String,
    /// The state the platform opened the instance with, until it is decoded.
    opened_with: Option<proto::Payload>,
    held: HeldState,
    /// This installation and the entity's home as its records have named it so far, for a
    /// replicated entity: the home's keyring keeps the keys of its personal fields.
    installation: String,
    home: String,
}

impl Entity<'_> {
    fn keys_at(&self) -> String {
        if self.home == self.installation {
            String::new()
        } else {
            self.home.clone()
        }
    }

    fn whose(&self) -> String {
        format!("{}/{}", self.component_id, self.entity_id)
    }

    /// Runs one command, answering its reply or its failure.
    fn handle(
        &mut self,
        kind: Kind,
        command_id: i64,
        command: proto::handle_request::Command,
    ) -> Result<proto::handle_reply::Reply, proto::Failure> {
        let request = proto::HandleRequest {
            kind: kind as i32,
            component_id: self.component_id.clone(),
            entity_id: self.entity_id.clone(),
            state: self.opened_with.take(),
            command: Some(command),
        };
        let (component, held) = (self.component, &mut self.held);
        let home = if self.home == self.installation {
            String::new()
        } else {
            self.home.clone()
        };
        let answered = guarded(|| keyring::at_home(&home, || component.handle(request, held)));
        let failed = match answered {
            Ok(proto::HandleReply {
                failure: Some(failure),
                ..
            }) => Ok(failure),
            Ok(proto::HandleReply {
                reply: Some(reply), ..
            }) => return Ok(reply),
            Ok(_) => Err(Fault::Panicked("the component answered nothing".into())),
            Err(fault) => Err(fault),
        };
        Err(failure(
            &self.whose(),
            command_id,
            failed,
            self.held.holds(&self.entity_id),
        ))
    }
}

#[tonic::async_trait]
impl services::event_sourced_server::EventSourced for Served {
    type HandleStream = ReceiverStream<Result<proto::EventSourcedOut, Status>>;

    async fn handle(
        &self,
        request: Request<Streaming<proto::EventSourcedIn>>,
    ) -> Result<Response<Self::HandleStream>, Status> {
        Ok(converse(
            self,
            request.into_inner(),
            |of, input, answers| {
                Box::pin(async move {
                    if let Err(refused) = event_sourced(&of, input, &answers).await {
                        let _ = answers.send(Err(refused)).await;
                    }
                })
            },
        ))
    }
}

/// An event sourced entity's conversation. It ends when the platform closes it (passivation) or
/// goes away (a restart), and the state with it.
async fn event_sourced(
    of: &Conversation,
    mut input: Streaming<proto::EventSourcedIn>,
    answers: &Answers<proto::EventSourcedOut>,
) -> Result<(), Status> {
    use proto::event_sourced_in::Message as In;
    use proto::event_sourced_out::Message as Out;
    let Ok(Some(first)) = input.message().await else {
        return Ok(());
    };
    let Some(In::Init(init)) = first.message else {
        return Err(Status::invalid_argument(
            "an event sourced conversation starts with Init",
        ));
    };
    let component = of.component(
        Kind::EventSourcedEntity,
        &init.component_id,
        "event sourced entity",
    )?;
    let mut entity = Entity {
        component,
        component_id: init.component_id,
        entity_id: init.entity_id,
        opened_with: init.snapshot.and_then(|s| s.payload),
        held: HeldState::for_conversation(),
        installation: init.installation,
        home: init.home,
    };
    let keys = &of.process.keyring;
    keys.prepare(&[entity.opened_with.as_ref()], &entity.keys_at())
        .await;
    while let Ok(Some(next)) = input.message().await {
        match next.message {
            Some(In::Event(event)) => {
                // A record from before replication names no installation: it was written here.
                if !event.installation.is_empty() {
                    entity.home = event.installation.clone();
                }
                let home = entity.keys_at();
                keys.prepare(&[event.payload.as_ref()], &home).await;
                let sequence = event.sequence;
                let request = proto::FoldRequest {
                    component_id: entity.component_id.clone(),
                    entity_id: entity.entity_id.clone(),
                    state: entity.opened_with.take(),
                    event: event.payload,
                    sequence,
                    mirrored: !event.installation.is_empty()
                        && !entity.installation.is_empty()
                        && event.installation != entity.installation,
                    installation: event.installation,
                    attribution: event.attribution,
                    forwarded_from: event.forwarded_from,
                };
                let held = &mut entity.held;
                let folded = guarded(|| keyring::at_home(&home, || component.fold(request, held)));
                let problem = match folded {
                    Ok(reply) => reply.failure.map(|f| f.error.unwrap_or_default().message),
                    Err(fault) => Some(fault.to_string()),
                };
                if let Some(problem) = problem {
                    let said =
                        format!("applying event {sequence} of {}: {problem}", entity.whose());
                    log(Level::Error, &said);
                    return Err(Status::internal(said));
                }
            }
            Some(In::Command(command)) => {
                if !command.home.is_empty() {
                    entity.home = command.home.clone();
                }
                keys.prepare(&[command.payload.as_ref()], &entity.keys_at())
                    .await;
                let id = command.id;
                let command = proto::handle_request::Command::EventSourced(command);
                let message = match entity.handle(Kind::EventSourcedEntity, id, command) {
                    Ok(proto::handle_reply::Reply::EventSourced(reply)) => Out::Reply(reply),
                    Ok(_) => unreachable!("an event sourced entity answers as one"),
                    Err(failure) => Out::Failure(failure),
                };
                let out = proto::EventSourcedOut {
                    message: Some(message),
                };
                if answers.send(Ok(out)).await.is_err() {
                    return Ok(());
                }
            }
            Some(In::Init(_)) => {
                return Err(Status::invalid_argument(
                    "Init arrived twice on one conversation",
                ));
            }
            None => {}
        }
    }
    Ok(())
}

#[tonic::async_trait]
impl services::key_value_server::KeyValue for Served {
    type HandleStream = ReceiverStream<Result<proto::KeyValueOut, Status>>;

    async fn handle(
        &self,
        request: Request<Streaming<proto::KeyValueIn>>,
    ) -> Result<Response<Self::HandleStream>, Status> {
        Ok(converse(
            self,
            request.into_inner(),
            |of, input, answers| {
                Box::pin(async move {
                    if let Err(refused) = key_value(&of, input, &answers).await {
                        let _ = answers.send(Err(refused)).await;
                    }
                })
            },
        ))
    }
}

async fn key_value(
    of: &Conversation,
    mut input: Streaming<proto::KeyValueIn>,
    answers: &Answers<proto::KeyValueOut>,
) -> Result<(), Status> {
    use proto::key_value_in::Message as In;
    use proto::key_value_out::Message as Out;
    let Ok(Some(first)) = input.message().await else {
        return Ok(());
    };
    let Some(In::Init(init)) = first.message else {
        return Err(Status::invalid_argument(
            "a key value conversation starts with Init",
        ));
    };
    let component = of.component(Kind::KeyValueEntity, &init.component_id, "key value entity")?;
    let mut entity = Entity {
        component,
        component_id: init.component_id,
        entity_id: init.entity_id,
        opened_with: init.state,
        held: HeldState::for_conversation(),
        installation: String::new(),
        home: String::new(),
    };
    let keys = &of.process.keyring;
    keys.prepare(&[entity.opened_with.as_ref()], "").await;
    while let Ok(Some(next)) = input.message().await {
        match next.message {
            Some(In::Command(command)) => {
                keys.prepare(&[command.payload.as_ref()], "").await;
                let id = command.id;
                let command = proto::handle_request::Command::KeyValue(command);
                let message = match entity.handle(Kind::KeyValueEntity, id, command) {
                    Ok(proto::handle_reply::Reply::KeyValue(reply)) => Out::Reply(reply),
                    Ok(_) => unreachable!("a key value entity answers as one"),
                    Err(failure) => Out::Failure(failure),
                };
                let out = proto::KeyValueOut {
                    message: Some(message),
                };
                if answers.send(Ok(out)).await.is_err() {
                    return Ok(());
                }
            }
            Some(In::Init(_)) => {
                return Err(Status::invalid_argument(
                    "Init arrived twice on one conversation",
                ));
            }
            None => {}
        }
    }
    Ok(())
}

#[tonic::async_trait]
impl services::workflow_server::Workflow for Served {
    type HandleStream = ReceiverStream<Result<proto::WorkflowOut, Status>>;

    async fn handle(
        &self,
        request: Request<Streaming<proto::WorkflowIn>>,
    ) -> Result<Response<Self::HandleStream>, Status> {
        Ok(converse(
            self,
            request.into_inner(),
            |of, input, answers| {
                Box::pin(async move {
                    if let Err(refused) = workflow(&of, input, &answers).await {
                        let _ = answers.send(Err(refused)).await;
                    }
                })
            },
        ))
    }
}

/// A step that is running, ended with the conversation it belongs to.
#[derive(Default)]
struct Step(Option<tokio::task::JoinHandle<()>>);

impl Drop for Step {
    fn drop(&mut self) {
        if let Some(step) = &self.0 {
            step.abort();
        }
    }
}

/// A workflow's conversation. The platform goes on sending commands while a step runs, so a command
/// is answered at once, from the state as it was before the step, while the step runs beside it. The
/// state is held as it is recorded, since both read it and a step may hold it for as long as it
/// waits.
async fn workflow(
    of: &Conversation,
    mut input: Streaming<proto::WorkflowIn>,
    answers: &Answers<proto::WorkflowOut>,
) -> Result<(), Status> {
    use proto::workflow_in::Message as In;
    use proto::workflow_out::Message as Out;
    let Ok(Some(first)) = input.message().await else {
        return Ok(());
    };
    let Some(In::Init(init)) = first.message else {
        return Err(Status::invalid_argument(
            "a workflow conversation starts with Init",
        ));
    };
    let component = of.component(Kind::Workflow, &init.component_id, "workflow")?;
    let whose = format!("{}/{}", init.component_id, init.entity_id);
    let state = Rc::new(RefCell::new(init.state));
    let running = Rc::new(Cell::new(false));
    let mut step = Step::default();
    let keys = &of.process.keyring;
    while let Ok(Some(next)) = input.message().await {
        match next.message {
            Some(In::Command(command)) => {
                let before = state.borrow().clone();
                keys.prepare(&[before.as_ref(), command.payload.as_ref()], "")
                    .await;
                let id = command.id;
                let request = proto::HandleRequest {
                    kind: Kind::Workflow as i32,
                    component_id: init.component_id.clone(),
                    entity_id: init.entity_id.clone(),
                    state: before,
                    command: Some(proto::handle_request::Command::Workflow(command)),
                };
                let answered =
                    guarded(|| component.handle(request, &mut HeldState::for_conversation()));
                let message = match answered {
                    Ok(proto::HandleReply {
                        reply: Some(proto::handle_reply::Reply::Workflow(reply)),
                        failure: None,
                        ..
                    }) => {
                        if let Some(new) = &reply.new_state {
                            *state.borrow_mut() = Some(new.clone());
                        }
                        Out::Reply(reply)
                    }
                    Ok(answered) => Out::Failure(failure(
                        &whose,
                        id,
                        Ok(answered.failure.unwrap_or_default()),
                        true,
                    )),
                    Err(fault) => Out::Failure(failure(&whose, id, Err(fault), true)),
                };
                let out = proto::WorkflowOut {
                    message: Some(message),
                };
                if answers.send(Ok(out)).await.is_err() {
                    return Ok(());
                }
            }
            Some(In::RunStep(run)) => {
                if running.replace(true) {
                    let beside = proto::WorkflowOut {
                        message: Some(Out::Failure(proto::Failure {
                            command_id: run.id,
                            error: Some(internal(format!(
                                "a step is already running; {} arrived beside it",
                                run.step
                            ))),
                        })),
                    };
                    if answers.send(Ok(beside)).await.is_err() {
                        return Ok(());
                    }
                    continue;
                }
                let (of, answers) = (of.clone(), answers.clone());
                let (state, running) = (state.clone(), running.clone());
                let (component_id, entity_id) = (init.component_id.clone(), init.entity_id.clone());
                step = Step(Some(tokio::task::spawn_local(async move {
                    let message = run_step(&of, &component_id, &entity_id, run, &state).await;
                    running.set(false);
                    let out = proto::WorkflowOut {
                        message: Some(message),
                    };
                    let _ = answers.send(Ok(out)).await;
                })));
            }
            Some(In::Init(_)) => {
                return Err(Status::invalid_argument(
                    "Init arrived twice on one conversation",
                ));
            }
            None => {}
        }
    }
    drop(step);
    Ok(())
}

/// Runs one step. One that faults is a failure, which the platform recovers from as the workflow
/// declares; one that decides to fail says so in its answer.
async fn run_step(
    of: &Conversation,
    component_id: &str,
    entity_id: &str,
    run: proto::workflow_in::RunStep,
    state: &RefCell<Option<proto::Payload>>,
) -> proto::workflow_out::Message {
    use proto::workflow_out::Message as Out;
    let before = state.borrow().clone();
    of.process
        .keyring
        .prepare(&[before.as_ref(), run.input.as_ref()], "")
        .await;
    let (id, step) = (run.id, run.step.clone());
    let request = proto::StepRequest {
        component_id: component_id.to_string(),
        entity_id: entity_id.to_string(),
        state: before,
        run_step: Some(run),
    };
    let error = match guard(of.service.run_step(request)).await {
        Ok(proto::StepReply {
            reply: Some(reply),
            failure: None,
            ..
        }) => {
            if let Some(new) = &reply.new_state {
                *state.borrow_mut() = Some(new.clone());
            }
            return Out::StepReply(reply);
        }
        Ok(answered) => answered
            .failure
            .and_then(|f| f.error)
            .unwrap_or_else(|| internal("the step answered nothing".into())),
        Err(fault) => internal(fault.to_string()),
    };
    log(
        Level::Warn,
        &format!(
            "step '{step}' of {component_id}/{entity_id} failed: {}",
            error.message
        ),
    );
    Out::Failure(proto::Failure {
        command_id: id,
        error: Some(error),
    })
}

// ── one call each ────────────────────────────────────────────────────────────

impl Served {
    /// Runs `call` of component `id` on a worker. `Ok(None)`: this process hosts none of that kind.
    async fn ask<Q, A>(
        &self,
        id: String,
        payloads: &[Option<&proto::Payload>],
        request: Q,
        call: for<'s> fn(&'s dyn Registered, Q) -> Option<Running<'s, A>>,
    ) -> Result<Option<A>, Fault>
    where
        Q: Send + 'static,
        A: Send + 'static,
    {
        self.process.keyring.prepare(payloads, "").await;
        self.workers
            .run(move |service| {
                Box::pin(async move {
                    match service.component(&id).and_then(|c| call(c, request)) {
                        Some(running) => Some(running.await),
                        None => None,
                    }
                })
            })
            .await
    }
}

/// The entity a change is about, for the log.
fn subject(metadata: Option<&proto::Metadata>) -> String {
    metadata
        .and_then(|m| m.entries.iter().find(|e| e.key == "ce-subject"))
        .map(|e| e.value.clone())
        .unwrap_or_default()
}

#[tonic::async_trait]
impl services::view_server::View for Served {
    async fn handle(
        &self,
        request: Request<proto::ViewRequest>,
    ) -> Result<Response<proto::ViewEffect>, Status> {
        let request = request.into_inner();
        let (id, about) = (
            request.component_id.clone(),
            subject(request.metadata.as_ref()),
        );
        let payloads = [request.event.clone(), request.row.clone()];
        let payloads = [payloads[0].as_ref(), payloads[1].as_ref()];
        match self
            .ask(id.clone(), &payloads, request, |c, r| c.view(r))
            .await
        {
            Ok(Some(effect)) => Ok(Response::new(effect)),
            Ok(None) => Err(hosts_no("view", &id)),
            Err(fault) => {
                let said = format!("view '{id}', a change of '{about}': {fault}");
                log(Level::Warn, &said);
                Err(Status::internal(fault.to_string()))
            }
        }
    }
}

#[tonic::async_trait]
impl services::consumer_server::Consumer for Served {
    async fn handle(
        &self,
        request: Request<proto::ConsumerRequest>,
    ) -> Result<Response<proto::ConsumerEffect>, Status> {
        let request = request.into_inner();
        let (id, about) = (
            request.component_id.clone(),
            subject(request.metadata.as_ref()),
        );
        let message = request.message.clone();
        match self
            .ask(id.clone(), &[message.as_ref()], request, |c, r| {
                c.consumer(r)
            })
            .await
        {
            Ok(Some(effect)) => Ok(Response::new(effect)),
            Ok(None) => Err(hosts_no("consumer", &id)),
            Err(fault) => {
                let said = format!("consumer '{id}', a change of '{about}': {fault}");
                log(Level::Warn, &said);
                Err(Status::internal(fault.to_string()))
            }
        }
    }
}

#[tonic::async_trait]
impl services::timed_action_server::TimedAction for Served {
    /// Every failure is a failed effect, which the platform's timers try again.
    async fn invoke(
        &self,
        request: Request<proto::TimedActionRequest>,
    ) -> Result<Response<proto::TimedActionEffect>, Status> {
        use proto::timed_action_effect::Effect;
        let request = request.into_inner();
        let (id, action) = (request.component_id.clone(), request.name.clone());
        let payload = request.payload.clone();
        let effect = match self
            .ask(id.clone(), &[payload.as_ref()], request, |c, r| {
                c.timed_action(r)
            })
            .await
        {
            Ok(Some(effect)) => effect,
            Ok(None) => failed(CommandError::new(
                ErrorCode::NotFound,
                format!("this process hosts no timed action '{id}'"),
            )),
            Err(fault) => failed(CommandError::new(ErrorCode::Internal, fault.to_string())),
        };
        fn failed(error: CommandError) -> proto::TimedActionEffect {
            proto::TimedActionEffect {
                effect: Some(Effect::Fail(error.to_proto())),
            }
        }
        if let Some(Effect::Fail(error)) = &effect.effect {
            let said = format!("timed action '{id}', '{action}': {}", error.message);
            log(Level::Warn, &said);
        }
        Ok(Response::new(effect))
    }
}

#[tonic::async_trait]
impl services::agent_server::Agent for Served {
    async fn plan(
        &self,
        request: Request<proto::PlanRequest>,
    ) -> Result<Response<proto::PlanReply>, Status> {
        let request = request.into_inner();
        let (id, name) = (request.component_id.clone(), request.name.clone());
        let payload = request.payload.clone();
        let error = match self
            .ask(id.clone(), &[payload.as_ref()], request, |c, r| c.plan(r))
            .await
        {
            Ok(Some(reply)) => return Ok(Response::new(reply)),
            Ok(None) => CommandError::new(
                ErrorCode::NotFound,
                format!("this process hosts no agent '{id}'"),
            ),
            Err(fault) => CommandError::new(ErrorCode::Internal, fault.to_string()),
        };
        log(
            Level::Warn,
            &format!("agent '{id}', '{name}': {}", error.message),
        );
        Ok(Response::new(proto::PlanReply {
            message: Some(proto::plan_reply::Message::Failure(proto::Failure {
                command_id: 0,
                error: Some(error.to_proto()),
            })),
        }))
    }

    /// A tool that fails says so to the model, which often corrects itself.
    async fn invoke_tool(
        &self,
        request: Request<proto::ToolRequest>,
    ) -> Result<Response<proto::ToolResult>, Status> {
        use proto::tool_result::Result as R;
        let request = request.into_inner();
        let id = request.component_id.clone();
        let error = match self
            .ask(id.clone(), &[], request, |c, r| c.invoke_tool(r))
            .await
        {
            Ok(Some(result)) => return Ok(Response::new(result)),
            Ok(None) => format!("this process hosts no agent '{id}'"),
            Err(fault) => fault.to_string(),
        };
        Ok(Response::new(proto::ToolResult {
            result: Some(R::Error(error)),
        }))
    }

    /// A guardrail that fails blocks: it never passes what it did not check.
    async fn check_guardrail(
        &self,
        request: Request<proto::GuardrailRequest>,
    ) -> Result<Response<proto::GuardrailResult>, Status> {
        use proto::guardrail_result::Result as R;
        let request = request.into_inner();
        let (id, guardrail) = (request.component_id.clone(), request.guardrail.clone());
        let reason = match self
            .ask(id.clone(), &[], request, |c, r| c.check_guardrail(r))
            .await
        {
            Ok(Some(result)) => return Ok(Response::new(result)),
            Ok(None) => format!("this process hosts no agent '{id}'"),
            Err(fault) => format!("guardrail {guardrail} failed: {fault}"),
        };
        log(Level::Warn, &format!("agent '{id}': {reason}"));
        Ok(Response::new(proto::GuardrailResult {
            result: Some(R::Block(reason)),
        }))
    }

    /// A rule that fails has decided nothing: the call fails, and the platform asks again.
    async fn check_task_result(
        &self,
        request: Request<proto::TaskResultRequest>,
    ) -> Result<Response<proto::TaskResultVerdict>, Status> {
        let request = request.into_inner();
        let (id, task) = (request.component_id.clone(), request.task_id.clone());
        match self
            .ask(id.clone(), &[], request, |c, r| c.check_task_result(r))
            .await
        {
            Ok(Some(verdict)) => Ok(Response::new(verdict)),
            Ok(None) => Err(hosts_no("autonomous agent", &id)),
            Err(fault) => {
                log(
                    Level::Warn,
                    &format!("agent '{id}', task '{task}': {fault}"),
                );
                Err(Status::internal(fault.to_string()))
            }
        }
    }
}

type Streamed<T> = ReceiverStream<Result<T, Status>>;

#[tonic::async_trait]
impl services::http_server::Http for Served {
    type HandleStreamStream = Streamed<proto::StreamFrame>;
    type HandleSocketStream = Streamed<proto::SocketOut>;

    async fn handle(
        &self,
        request: Request<proto::HttpRequest>,
    ) -> Result<Response<proto::HttpReply>, Status> {
        let request = request.into_inner();
        if request.endpoint_id == storage::endpoint::ID
            && let Some(store) = self.process.store.directory()
        {
            return Ok(Response::new(
                storage::endpoint::answer(store, request).await,
            ));
        }
        let route = format!("{} {}", request.endpoint_id, request.route_id);
        let answered = self
            .workers
            .run(move |service| Box::pin(async move { service.http(request).await }))
            .await;
        let reply = answered.unwrap_or_else(|fault| {
            log(Level::Error, &format!("{route}: {fault}"));
            proto::HttpReply {
                message: Some(proto::http_reply::Message::Failure(proto::Failure {
                    command_id: 0,
                    error: Some(internal(fault.to_string())),
                })),
            }
        });
        Ok(Response::new(reply))
    }

    /// Sends what the route's handler does as it does it, and then whether it ended well. When the
    /// caller goes away, the handler ends where it waits.
    async fn handle_stream(
        &self,
        request: Request<proto::HttpRequest>,
    ) -> Result<Response<Self::HandleStreamStream>, Status> {
        use proto::stream_frame::Frame;
        let request = request.into_inner();
        let route = format!("{} {}", request.endpoint_id, request.route_id);
        let (frames, taken) = mpsc::channel(UNSENT);
        self.workers.converse(move |service| {
            Box::pin(async move {
                let Some((LiveRoute::Stream(handler), request)) = service.live_route(request)
                else {
                    let none = format!("this process declares no streaming route '{route}'");
                    let _ = frames.send(Err(Status::not_found(none))).await;
                    return;
                };
                let ended = tokio::select! {
                    ended = guard(handler(Rc::new(request), frames.clone())) => ended,
                    () = frames.closed() => return,
                };
                let frame = match handler_failed(ended) {
                    None => Frame::Completed(proto::Empty {}),
                    Some(error) => {
                        log(Level::Warn, &format!("{route}: {}", error.message));
                        Frame::Failed(error.to_proto())
                    }
                };
                let last = proto::StreamFrame { frame: Some(frame) };
                let _ = frames.send(Ok(last)).await;
            })
        });
        Ok(Response::new(ReceiverStream::new(taken)))
    }

    /// Runs the route's handler for as long as its socket is open, and closes the socket when it
    /// returns.
    async fn handle_socket(
        &self,
        request: Request<Streaming<proto::SocketIn>>,
    ) -> Result<Response<Self::HandleSocketStream>, Status> {
        Ok(converse(
            self,
            request.into_inner(),
            |of, input, answers| {
                Box::pin(async move {
                    tokio::select! {
                        refused = socket(&of.service, input, &answers) => if let Err(refused) = refused {
                            let _ = answers.send(Err(refused)).await;
                        },
                        () = answers.closed() => {}
                    }
                })
            },
        ))
    }
}

/// Why a route's handler failed, if it did.
fn handler_failed(ended: Result<Result<(), HttpProblem>, Fault>) -> Option<CommandError> {
    match ended {
        Ok(Ok(())) => None,
        Ok(Err(problem)) => Some(CommandError::new(ErrorCode::Internal, problem.message)),
        Err(fault) => Some(CommandError::new(ErrorCode::Internal, fault.to_string())),
    }
}

async fn socket(
    service: &Service,
    input: Streaming<proto::SocketIn>,
    answers: &Answers<proto::SocketOut>,
) -> Result<(), Status> {
    let conversed = Conversed::open(input, answers.clone()).await?;
    let opened = conversed.open.clone();
    let route = format!("{} {}", opened.endpoint_id, opened.route_id);
    let Some((LiveRoute::Socket(handler), request)) = service.live_route(opened) else {
        let none = format!("this process declares no socket route '{route}'");
        return Err(Status::not_found(none));
    };
    let (socket, relay, refusal) = conversed.socket();
    let closed = async {
        relay.await;
        tokio::time::sleep(AFTER_CLOSE).await;
    };
    let failed = tokio::select! {
        ended = guard(handler(Rc::new(request), socket)) => handler_failed(ended),
        () = closed => None,
    };
    let failed = failed.or_else(|| refusal.take());
    if let Some(error) = &failed {
        log(Level::Warn, &format!("{route}: {}", error.message));
    }
    let _ = answers.send(Ok(socket_ended(failed))).await;
    Ok(())
}

#[tonic::async_trait]
impl services::mcp_server::Mcp for Served {
    async fn invoke_tool(
        &self,
        request: Request<proto::McpToolRequest>,
    ) -> Result<Response<proto::McpToolReply>, Status> {
        let request = request.into_inner();
        let tool = format!("{} {}", request.endpoint_id, request.tool);
        let answered = self
            .workers
            .run(move |service| Box::pin(async move { service.mcp_tool(request).await }))
            .await;
        let reply = answered.unwrap_or_else(|fault| {
            log(Level::Warn, &format!("{tool}: {fault}"));
            proto::McpToolReply {
                reply: Some(proto::mcp_tool_reply::Reply::Error(fault.to_string())),
            }
        });
        Ok(Response::new(reply))
    }
}

#[tonic::async_trait]
impl services::erasure_server::Erasure for Served {
    async fn invoke(
        &self,
        request: Request<proto::ErasureCall>,
    ) -> Result<Response<proto::ErasureReply>, Status> {
        let request = request.into_inner();
        let answered = self
            .workers
            .run(move |service| Box::pin(async move { service.erase(request).await }))
            .await;
        let reply = answered.unwrap_or_else(|fault| proto::ErasureReply {
            error: Some(internal(fault.to_string())),
            ..Default::default()
        });
        if let Some(error) = &reply.error {
            let said = format!("the erasure handler failed: {}", error.message);
            log(Level::Warn, &said);
        }
        Ok(Response::new(reply))
    }
}
