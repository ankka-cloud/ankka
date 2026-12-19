//! The process's side of the protocol, driven as the platform drives it: each kind's conversation,
//! what a handler that panics does to it, and a workflow's command answered while its step runs.
#![cfg(feature = "process")]

mod served;

use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;

use ankka::effects::workflow;
use ankka::prelude::*;
use ankka::proto::{self, services};
use served::{Answer, Entity, NOWHERE, channel, payload, platform, serve, text};
use tokio::sync::mpsc;
use tokio_stream::wrappers::UnboundedReceiverStream;

#[derive(Serialize, Deserialize, Default)]
struct Count {
    n: i32,
}

#[derive(Serialize, Deserialize)]
#[serde(tag = "type")]
enum Counted {
    Added { by: i32 },
}

struct Counter;

impl Counter {
    fn add(_: &Count, by: i32, _: &Context) -> Effect<Counted, i32> {
        if by < 0 {
            return effects::error(ErrorCode::BadRequest, "only up").into();
        }
        effects::persist(Counted::Added { by }).then_reply(|c: &Count| c.n)
    }

    fn get(count: &Count, (): (), _: &Context) -> ReadOnlyEffect<i32> {
        effects::reply(count.n)
    }

    fn boom(_: &Count, (): (), _: &Context) -> Effect<Counted, i32> {
        panic!("the counter broke")
    }
}

impl EventSourcedEntity for Counter {
    type State = Count;
    type Event = Counted;
    const COMPONENT_ID: &'static str = "counter";

    fn empty_state(_: &str) -> Count {
        Count::default()
    }

    fn apply(count: Count, event: &Counted) -> Count {
        match event {
            Counted::Added { by: 13 } => panic!("thirteen cannot be applied"),
            Counted::Added { by } => Count { n: count.n + by },
        }
    }

    fn handlers() -> Handlers<Counter> {
        Handlers::new()
            .command("add", Counter::add)
            .query("get", Counter::get)
            .command("boom", Counter::boom)
    }
}

struct Name;

impl KeyValueEntity for Name {
    type State = Count;
    const COMPONENT_ID: &'static str = "name";

    fn empty_state(_: &str) -> Count {
        Count::default()
    }

    fn handlers() -> KeyValueHandlers<Name> {
        KeyValueHandlers::new()
            .command("set", |_: &Count, n: i32, _: &Context| {
                effects::update_state(Count { n }).then_reply_value(n)
            })
            .query("get", |c: &Count, (): (), _: &Context| effects::reply(c.n))
            .command(
                "boom",
                |_: &Count, (): (), _: &Context| -> KeyValueEffect<Count, i32> {
                    panic!("no name")
                },
            )
    }
}

/// What holds a `held` step open until the test lets it go.
static RELEASED: AtomicBool = AtomicBool::new(false);

struct Job;

impl Job {
    async fn held(count: &Count, (): (), _: &Context) -> StepEffect<Count> {
        while !RELEASED.load(Ordering::SeqCst) {
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
        step_effects::update_state(Count { n: count.n + 10 }).then_end()
    }

    async fn broken(_: &Count, (): (), _: &Context) -> StepEffect<Count> {
        tokio::task::yield_now().await;
        panic!("the step broke")
    }
}

impl Workflow for Job {
    type State = Count;
    const COMPONENT_ID: &'static str = "job";

    fn empty_state(_: &str) -> Count {
        Count::default()
    }

    fn handlers() -> WorkflowHandlers<Job> {
        WorkflowHandlers::new()
            .command("start", |_: &Count, n: i32, _: &Context| {
                workflow::update_state(Count { n })
                    .transition_to("held")
                    .then_reply_value(Done)
            })
            .query("status", |c: &Count, (): (), _: &Context| {
                effects::reply(c.n)
            })
    }

    fn steps() -> Steps<Job> {
        Steps::new()
            .step("held", Job::held)
            .step("broken", Job::broken)
    }
}

fn build() -> Service {
    Service::new("ankka-rust")
        .register(Counter)
        .register(Name)
        .register(Job)
}

#[test]
fn an_entity_recovers_folds_answers_refuses_and_holds_its_state() {
    let serving = serve(build, NOWHERE);
    platform().block_on(async {
        let channel = channel(serving.address()).await;
        let snapshot = payload(&Count { n: 5 });
        let mut counter = Entity::open(channel.clone(), "counter", "c1", Some(snapshot)).await;
        counter.event(2, payload(&Counted::Added { by: 2 }));
        counter.event(3, payload(&Counted::Added { by: 3 }));
        let added = counter.command("add", payload(&4)).await;
        assert_eq!(
            added,
            Answer::Replied {
                events: vec![r#"{"type":"Added","by":4}"#.into()],
                reply: "14".into()
            }
        );
        let refused = counter.command("add", payload(&-1)).await;
        assert!(matches!(refused, Answer::Refused(e) if e.message == "only up"));
        assert_eq!(counter.command("get", payload(&())).await.reply(), "14");
        // Another instance is another conversation, with a state of its own.
        let mut other = Entity::open(channel, "counter", "c2", None).await;
        assert_eq!(other.command("get", payload(&())).await.reply(), "0");
    });
}

#[test]
fn a_handler_that_panics_fails_its_command_with_its_words_and_nothing_else() {
    let serving = serve(build, NOWHERE);
    platform().block_on(async {
        let channel = channel(serving.address()).await;
        let mut counter = Entity::open(channel.clone(), "counter", "c1", None).await;
        counter.command("add", payload(&7)).await;
        let Answer::Failed(error) = counter.command("boom", payload(&())).await else {
            panic!("a failure")
        };
        assert!(error.message.contains("the counter broke"), "{error:?}");
        assert_eq!(error.code, proto::ErrorCode::Internal as i32);
        // The same instance, on the same conversation, answers from the state it had.
        assert_eq!(counter.command("get", payload(&())).await.reply(), "7");
    });
}

#[test]
fn a_command_whose_event_cannot_be_applied_has_the_platform_open_the_instance_again() {
    let serving = serve(build, NOWHERE);
    platform().block_on(async {
        let channel = channel(serving.address()).await;
        let mut counter = Entity::open(channel, "counter", "c1", None).await;
        counter.command("add", payload(&7)).await;
        let Answer::Failed(error) = counter.command("add", payload(&13)).await else {
            panic!("a failure")
        };
        assert!(error.message.contains("thirteen"), "{error:?}");
        // The state went into the fold that failed. Unavailable is the code the platform drops the
        // conversation for, so the next command finds the instance replayed, not empty.
        assert_eq!(error.code, proto::ErrorCode::Unavailable as i32);
    });
}

#[test]
fn a_conversation_with_a_component_that_is_not_there_is_refused_naming_it() {
    let serving = serve(build, NOWHERE);
    platform().block_on(async {
        let channel = channel(serving.address()).await;
        let mut client = services::event_sourced_client::EventSourcedClient::new(channel);
        let (to, sent) = mpsc::unbounded_channel();
        let init = proto::event_sourced_in::Init {
            component_id: "nobody".into(),
            ..Default::default()
        };
        to.send(proto::EventSourcedIn {
            message: Some(proto::event_sourced_in::Message::Init(init)),
        })
        .unwrap();
        let mut answers = client
            .handle(UnboundedReceiverStream::new(sent))
            .await
            .unwrap()
            .into_inner();
        let refused = answers.message().await.unwrap_err();
        assert_eq!(refused.code(), tonic::Code::NotFound);
        assert!(refused.message().contains("nobody"), "{refused}");
    });
}

#[test]
fn a_key_value_entity_answers_what_it_wrote_and_survives_a_panic() {
    let serving = serve(build, NOWHERE);
    platform().block_on(async {
        use proto::key_value_in::{Command, Init, Message};
        use proto::key_value_out::Message as Out;
        let mut client =
            services::key_value_client::KeyValueClient::new(channel(serving.address()).await);
        let (to, sent) = mpsc::unbounded_channel();
        let send = |message| {
            to.send(proto::KeyValueIn {
                message: Some(message),
            })
            .unwrap()
        };
        let command = |id, name: &str, input| {
            send(Message::Command(Command {
                id,
                name: name.into(),
                payload: Some(input),
                metadata: None,
            }))
        };
        send(Message::Init(Init {
            component_id: "name".into(),
            entity_id: "n1".into(),
            state: Some(payload(&Count { n: 3 })),
        }));
        let mut answers = client
            .handle(UnboundedReceiverStream::new(sent))
            .await
            .unwrap()
            .into_inner();
        command(1, "set", payload(&9));
        let Some(Out::Reply(set)) = answers.message().await.unwrap().unwrap().message else {
            panic!("a reply")
        };
        assert_eq!(text(&set.new_state.unwrap()), r#"{"n":9}"#);
        command(2, "boom", payload(&()));
        let Some(Out::Failure(failed)) = answers.message().await.unwrap().unwrap().message else {
            panic!("a failure")
        };
        assert!(failed.error.unwrap().message.contains("no name"));
        command(3, "get", payload(&()));
        let Some(Out::Reply(got)) = answers.message().await.unwrap().unwrap().message else {
            panic!("a reply")
        };
        assert!(got.new_state.is_none(), "a query writes nothing");
        let Some(proto::outcome::Outcome::Reply(reply)) = got.outcome.unwrap().outcome else {
            panic!("a reply")
        };
        assert_eq!(text(&reply.payload.unwrap()), "9");
    });
}

#[test]
fn a_workflow_answers_a_command_while_its_step_runs_and_runs_one_step_at_a_time() {
    let serving = serve(build, NOWHERE);
    platform().block_on(async {
        use proto::workflow_in::{Command, Init, Message, RunStep};
        use proto::workflow_out::Message as Out;
        let mut client =
            services::workflow_client::WorkflowClient::new(channel(serving.address()).await);
        let (to, sent) = mpsc::unbounded_channel();
        let send = |message| {
            to.send(proto::WorkflowIn {
                message: Some(message),
            })
            .unwrap()
        };
        let command = |id, name: &str, input| {
            send(Message::Command(Command {
                id,
                name: name.into(),
                payload: Some(input),
                metadata: None,
            }))
        };
        let step = |id, step: &str| {
            send(Message::RunStep(RunStep {
                id,
                step: step.into(),
                input: None,
                metadata: None,
            }))
        };
        send(Message::Init(Init {
            component_id: "job".into(),
            entity_id: "j1".into(),
            state: None,
        }));
        let mut answers = client
            .handle(UnboundedReceiverStream::new(sent))
            .await
            .unwrap()
            .into_inner();
        let mut next = async || answers.message().await.unwrap().unwrap().message.unwrap();
        let status = |out| match out {
            Out::Reply(r) => match r.outcome.unwrap().outcome {
                Some(proto::outcome::Outcome::Reply(r)) => text(&r.payload.unwrap()),
                other => panic!("{other:?}"),
            },
            other => panic!("{other:?}"),
        };
        command(1, "start", payload(&5));
        assert!(matches!(next().await, Out::Reply(r) if r.transition.is_some()));
        step(2, "held");
        // Answered while the step runs, from the state before it.
        command(3, "status", payload(&()));
        assert_eq!(status(next().await), "5");
        // A second step beside it is refused, and the first goes on.
        step(4, "broken");
        assert!(matches!(next().await, Out::Failure(f) if f.command_id == 4));
        RELEASED.store(true, Ordering::SeqCst);
        let Out::StepReply(ended) = next().await else {
            panic!("the step's reply")
        };
        assert_eq!(ended.command_id, 2);
        assert_eq!(text(&ended.new_state.unwrap()), r#"{"n":15}"#);
        command(5, "status", payload(&()));
        assert_eq!(status(next().await), "15");
        // A step that panics is a failure the platform retries, never a decision to fail.
        step(6, "broken");
        let Out::Failure(failed) = next().await else {
            panic!("a failure")
        };
        assert!(failed.error.unwrap().message.contains("the step broke"));
    });
}

#[test]
fn discovery_says_which_sdk_and_refuses_a_runtime_too_old_for_the_service() {
    struct Copied;
    impl EventSourcedEntity for Copied {
        type State = Count;
        type Event = Counted;
        const COMPONENT_ID: &'static str = "copied";
        const REPLICATED: bool = true;
        fn empty_state(_: &str) -> Count {
            Count::default()
        }
        fn apply(count: Count, _: &Counted) -> Count {
            count
        }
        fn handlers() -> Handlers<Copied> {
            Handlers::new().query("get", |c: &Count, (): (), _: &Context| effects::reply(c.n))
        }
    }
    let serving = serve(|| build().register(Copied), NOWHERE);
    platform().block_on(async {
        let mut client =
            services::discovery_client::DiscoveryClient::new(channel(serving.address()).await);
        let of = |version: &str| proto::SidecarInfo {
            protocol_version: version.into(),
            runtime_version: "test".into(),
        };
        let spec = client.discover(of("1.24")).await.unwrap().into_inner();
        assert_eq!(spec.sdk.unwrap().name, "ankka-rust");
        assert_eq!(spec.components.len(), 4);
        let refused = client.discover(of("1.18")).await.unwrap_err();
        assert_eq!(refused.code(), tonic::Code::FailedPrecondition);
        assert!(refused.message().contains("1.19"), "{refused}");
        // Another major version is the runtime's to refuse: it is told what this service is.
        assert!(client.discover(of("2.0")).await.is_ok());
    });
}

#[test]
fn a_service_with_problems_is_not_served() {
    let settings = ankka::process::Settings {
        listen: "127.0.0.1:0".parse().unwrap(),
        sidecar: NOWHERE.into(),
        workers: 1,
        environment: Default::default(),
        directory: std::env::temp_dir(),
    };
    let refused = ankka::process::start(|| build().register(Counter), settings);
    let problems = refused.err().expect("refused");
    assert!(problems[0].contains("registered twice"), "{problems:?}");
}
