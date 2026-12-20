//! A service served as a process for a test, and the platform's side of its conversations: what the
//! `process_*` suites share.
#![allow(dead_code)]

pub mod s3;
pub mod stand_in;

use std::collections::BTreeMap;
use std::net::SocketAddr;
use std::time::Duration;

use ankka::Service;
use ankka::process::{Serving, Settings, start};
use ankka::proto::{self, Payload, services};
use tokio::sync::mpsc;
use tokio_stream::wrappers::UnboundedReceiverStream;
use tonic::Streaming;
use tonic::transport::Channel;

/// A runtime for the platform's side of a test.
pub fn platform() -> tokio::runtime::Runtime {
    tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .enable_all()
        .build()
        .unwrap()
}

/// Serves `build` on a port of its own with two workers, calling the program at `sidecar`.
pub fn serve(build: impl Fn() -> Service + Send + Sync + 'static, sidecar: &str) -> Serving {
    serve_in(build, sidecar, BTreeMap::new(), std::env::temp_dir())
}

/// Serves `build` as [`serve`] does, run in `directory` with `environment` for its object store.
pub fn serve_in(
    build: impl Fn() -> Service + Send + Sync + 'static,
    sidecar: &str,
    environment: BTreeMap<String, String>,
    directory: std::path::PathBuf,
) -> Serving {
    let settings = Settings {
        listen: "127.0.0.1:0".parse().unwrap(),
        sidecar: sidecar.to_string(),
        workers: 2,
        environment,
        directory,
    };
    start(build, settings).unwrap_or_else(|problems| panic!("{problems:?}"))
}

/// An address nothing listens on.
pub const NOWHERE: &str = "127.0.0.1:1";

pub async fn channel(address: SocketAddr) -> Channel {
    Channel::from_shared(format!("http://{address}"))
        .unwrap()
        .connect()
        .await
        .unwrap()
}

pub fn payload<T: serde::Serialize + 'static>(value: &T) -> Payload {
    ankka::codec::encode_payload(value).unwrap()
}

pub fn text(payload: &Payload) -> String {
    String::from_utf8_lossy(&payload.data).into_owned()
}

/// One event sourced conversation, as the platform holds it.
pub struct Entity {
    to: mpsc::UnboundedSender<proto::EventSourcedIn>,
    from: Streaming<proto::EventSourcedOut>,
    id: i64,
}

impl Entity {
    pub async fn open(
        channel: Channel,
        component: &str,
        entity: &str,
        snapshot: Option<Payload>,
    ) -> Entity {
        let (to, sent) = mpsc::unbounded_channel();
        let mut client = services::event_sourced_client::EventSourcedClient::new(channel);
        let opened = Entity::message(proto::event_sourced_in::Message::Init(
            proto::event_sourced_in::Init {
                component_id: component.into(),
                entity_id: entity.into(),
                snapshot: snapshot.map(|payload| proto::event_sourced_in::Snapshot {
                    sequence: 1,
                    payload: Some(payload),
                }),
                ..Default::default()
            },
        ));
        to.send(opened).unwrap();
        let from = client
            .handle(UnboundedReceiverStream::new(sent))
            .await
            .unwrap()
            .into_inner();
        Entity { to, from, id: 0 }
    }

    fn message(message: proto::event_sourced_in::Message) -> proto::EventSourcedIn {
        proto::EventSourcedIn {
            message: Some(message),
        }
    }

    pub fn event(&self, sequence: i64, payload: Payload) {
        let event = proto::event_sourced_in::Message::Event(proto::event_sourced_in::Event {
            sequence,
            payload: Some(payload),
            ..Default::default()
        });
        self.to.send(Entity::message(event)).unwrap();
    }

    pub async fn command(&mut self, name: &str, payload: Payload) -> Answer {
        self.send(name, payload);
        self.answered().await
    }

    /// Sends a command to a conversation that ends in place of an answer, and says why it did.
    pub async fn ended(&mut self, name: &str, payload: Payload) -> tonic::Status {
        self.send(name, payload);
        tokio::time::timeout(Duration::from_secs(10), self.from.message())
            .await
            .expect("the conversation ends")
            .expect_err("it ends with a reason")
    }

    fn send(&mut self, name: &str, payload: Payload) {
        self.id += 1;
        let command = proto::event_sourced_in::Message::Command(proto::event_sourced_in::Command {
            id: self.id,
            name: name.into(),
            payload: Some(payload),
            ..Default::default()
        });
        self.to.send(Entity::message(command)).unwrap();
    }

    async fn answered(&mut self) -> Answer {
        let answered = tokio::time::timeout(Duration::from_secs(10), self.from.message())
            .await
            .expect("the process answers")
            .expect("the conversation goes on")
            .expect("the conversation goes on");
        match answered.message.unwrap() {
            proto::event_sourced_out::Message::Reply(reply) => {
                assert_eq!(reply.command_id, self.id);
                Answer::of(reply.events, reply.outcome)
            }
            proto::event_sourced_out::Message::Failure(failure) => {
                assert_eq!(failure.command_id, self.id);
                Answer::Failed(failure.error.unwrap())
            }
        }
    }
}

#[derive(Debug, Clone, PartialEq)]
pub enum Answer {
    Replied { events: Vec<String>, reply: String },
    Refused(proto::Error),
    Failed(proto::Error),
}

impl Answer {
    fn of(events: Vec<Payload>, outcome: Option<proto::Outcome>) -> Answer {
        let events = events.iter().map(text).collect();
        match outcome.and_then(|o| o.outcome) {
            Some(proto::outcome::Outcome::Reply(r)) => Answer::Replied {
                events,
                reply: r.payload.as_ref().map(text).unwrap_or_default(),
            },
            Some(proto::outcome::Outcome::Error(e)) => Answer::Refused(e),
            other => panic!("{other:?}"),
        }
    }

    pub fn reply(&self) -> &str {
        match self {
            Answer::Replied { reply, .. } => reply,
            other => panic!("{other:?}"),
        }
    }
}

/// Asks an endpoint's route.
pub async fn ask(channel: Channel, request: proto::HttpRequest) -> proto::HttpReply {
    services::http_client::HttpClient::new(channel)
        .max_decoding_message_size(usize::MAX)
        .max_encoding_message_size(usize::MAX)
        .handle(request)
        .await
        .unwrap()
        .into_inner()
}

/// The response in a reply, or the words of the failure it holds in place of one.
pub fn responded(reply: proto::HttpReply) -> proto::HttpResponse {
    match reply.message.unwrap() {
        proto::http_reply::Message::Response(r) => r,
        proto::http_reply::Message::Failure(f) => panic!("{}", f.error.unwrap().message),
    }
}
