//! A process's calls back to the platform's own program, against a stand-in for it: what each call
//! carries, a program that is away when the call is made, one too old to know the call, and a
//! thousand handlers waiting at once.

mod served;

use std::sync::Arc;
use std::sync::atomic::Ordering;

use ankka::prelude::*;
use ankka::proto::{self, Kind};
use served::stand_in::{StandIn, listener, run};
use served::{NOWHERE, ask, channel, platform, serve};
use tokio::sync::Notify;

pub struct Api;

impl Endpoint for Api {
    const ENDPOINT_ID: &'static str = "Api";
    const PREFIX: &'static str = "/api";

    fn acl() -> Acl {
        Acl::AllowAll
    }

    fn routes() -> Routes<Api> {
        Routes::new()
            .get(
                "/{id}",
                async |r: &Request| -> Result<String, HttpProblem> {
                    Ok(r.client()
                        .invoke_by_name(Kind::EventSourcedEntity, "cart", r.path("id"), "get", ())
                        .await?)
                },
            )
            .get(
                "/recur",
                async |r: &Request| -> Result<String, HttpProblem> {
                    let period = Duration::of_seconds(1);
                    r.client()
                        .schedule_recurring_by_name("t", Duration::ZERO, period, "x", "y", ())
                        .await?;
                    Ok("set".into())
                },
            )
            .get(
                "/leave",
                async |r: &Request| -> Result<String, HttpProblem> {
                    let leaves = r.context().leaves().expect("a route may act for a person");
                    Ok(leaves.ask(LeaveTerms::new("m-42")).await?.code)
                },
            )
            .get(
                "/leave/changing",
                async |r: &Request| -> Result<String, HttpProblem> {
                    let leaves = r.context().leaves().expect("a route may act for a person");
                    let terms = LeaveTerms::changing([("shop", "orders")], "m-42");
                    Ok(leaves.ask(terms).await?.code)
                },
            )
            .get(
                "/leave/changes",
                async |r: &Request| -> Result<String, HttpProblem> {
                    let leaves = r.context().leaves().expect("a route may act for a person");
                    Ok(format!("{:?}", leaves.changes("leave-1").await?))
                },
            )
            .get(
                "/boom",
                async |_: &Request| -> Result<String, HttpProblem> {
                    tokio::task::yield_now().await;
                    panic!("the route broke")
                },
            )
            .get("/config", async |_: &Request| {
                Ok(ankka::config("ANKKA_TEST_GREETING").unwrap_or_default())
            })
    }
}

fn build() -> Service {
    Service::new("ankka-rust").endpoint(Api)
}

async fn get(channel: tonic::transport::Channel, route: &str, id: &str) -> proto::HttpReply {
    let request = proto::HttpRequest {
        endpoint_id: "Api".into(),
        route_id: format!("GET {route}"),
        path_args: vec![id.into()],
        ..Default::default()
    };
    ask(channel, request).await
}

fn response(reply: proto::HttpReply) -> (i32, String) {
    match reply.message.unwrap() {
        proto::http_reply::Message::Response(r) => (r.status, String::from_utf8(r.body).unwrap()),
        other => panic!("{other:?}"),
    }
}

#[test]
fn a_call_is_made_and_answered_and_one_made_while_the_program_is_away_waits_for_it() {
    let (first, address) = listener();
    let serving = serve(build, &address.to_string());
    platform().block_on(async {
        // On a runtime of its own, so that ending it ends its connections too.
        let program = platform();
        let entered = program.enter();
        run(StandIn::default(), first);
        drop(entered);
        let channel = channel(serving.address()).await;
        let answered = get(channel.clone(), "/{id}", "c1").await;
        assert_eq!(response(answered), (200, "cart/c1 get".into()));
        tokio::task::spawn_blocking(move || {
            program.shutdown_timeout(std::time::Duration::from_secs(5))
        })
        .await
        .unwrap();
        // Nobody listens now. The call waits rather than failing, and is answered by the next. One
        // sent before the client has seen its connection close may have reached the program, so it
        // is answered 503 and never sent twice: such a call is made again here.
        let mut answered_early = 0;
        let away = loop {
            let mut away = tokio::spawn(get(channel.clone(), "/{id}", "c2"));
            match tokio::time::timeout(std::time::Duration::from_millis(400), &mut away).await {
                Err(_) => break away,
                Ok(answered) => {
                    let (status, said) = response(answered.unwrap());
                    assert_eq!(status, 503, "{said}");
                    answered_early += 1;
                    assert!(answered_early < 5, "it waits, and was answered: {said}");
                }
            }
        };
        let again = std::net::TcpListener::bind(address).unwrap();
        run(StandIn::default(), again);
        let answered = tokio::time::timeout(std::time::Duration::from_secs(5), away)
            .await
            .expect("answered soon after the program is back")
            .unwrap();
        assert_eq!(response(answered), (200, "cart/c2 get".into()));
    });
}

#[test]
fn a_call_the_program_is_too_old_for_says_which_protocol_it_needs() {
    let (listener, address) = listener();
    let serving = serve(build, &address.to_string());
    platform().block_on(async {
        run(StandIn::default(), listener);
        let (status, said) = response(get(channel(serving.address()).await, "/recur", "").await);
        assert_eq!(status, 503, "{said}");
        assert!(said.contains("needs protocol 1.12"), "{said}");
    });
}

#[test]
fn asking_a_leave_of_a_program_too_old_for_it_says_which_protocol_it_needs() {
    let (listener, address) = listener();
    let serving = serve(build, &address.to_string());
    platform().block_on(async {
        run(StandIn::default(), listener);
        let (status, said) = response(get(channel(serving.address()).await, "/leave", "").await);
        assert_eq!(status, 503, "{said}");
        assert!(said.contains("needs protocol 1.25"), "{said}");
    });
}

#[test]
fn a_leave_that_allows_changes_is_asked_of_no_program_before_1_26() {
    let (listener, address) = listener();
    let serving = serve(build, &address.to_string());
    platform().block_on(async {
        let asks = StandIn {
            leaves: true,
            ..Default::default()
        };
        run(asks, listener);
        let channel = channel(serving.address()).await;
        let mut discovery =
            proto::services::discovery_client::DiscoveryClient::new(channel.clone());
        for (spoken, status, words) in [
            ("1.25", 503, "needs protocol 1.26"),
            // Asked, as a program that knows the services is.
            ("1.26", 200, "code-1"),
        ] {
            let info = proto::SidecarInfo {
                protocol_version: spoken.into(),
                ..Default::default()
            };
            discovery.discover(info).await.unwrap();
            let answered = response(get(channel.clone(), "/leave/changing", "").await);
            assert_eq!(answered.0, status, "{}", answered.1);
            assert!(answered.1.contains(words), "{}", answered.1);
            // A read-only leave is asked for of either.
            let read_only = response(get(channel.clone(), "/leave", "").await);
            assert_eq!(read_only, (200, "code-1".into()));
        }
    });
}

#[test]
fn change_counts_asked_of_a_program_too_old_for_them_say_which_protocol_they_need() {
    let (listener, address) = listener();
    let serving = serve(build, &address.to_string());
    platform().block_on(async {
        run(StandIn::default(), listener);
        let answered = get(channel(serving.address()).await, "/leave/changes", "").await;
        let (status, said) = response(answered);
        assert_eq!(status, 503, "{said}");
        assert!(said.contains("needs protocol 1.26"), "{said}");
    });
}

#[test]
fn a_route_that_panics_fails_its_request_with_its_words_and_the_next_is_answered() {
    let serving = serve(build, NOWHERE);
    platform().block_on(async {
        let channel = channel(serving.address()).await;
        let failed = get(channel.clone(), "/boom", "").await;
        let Some(proto::http_reply::Message::Failure(failure)) = failed.message else {
            panic!("a failure")
        };
        assert!(failure.error.unwrap().message.contains("the route broke"));
        // SAFETY: set before any other thread of this test reads it.
        unsafe { std::env::set_var("ANKKA_TEST_GREETING", "hello") };
        let answered = get(channel, "/config", "").await;
        assert_eq!(response(answered), (200, "hello".into()));
    });
}

/// How many threads this process has.
#[cfg(target_os = "linux")]
fn threads() -> usize {
    std::fs::read_dir("/proc/self/task").unwrap().count()
}

#[cfg(target_os = "macos")]
fn threads() -> usize {
    let listed = std::process::Command::new("ps")
        .args(["-M", "-p", &std::process::id().to_string()])
        .output()
        .unwrap();
    String::from_utf8_lossy(&listed.stdout).lines().count() - 1
}

#[test]
#[cfg(any(target_os = "linux", target_os = "macos"))]
fn a_thousand_handlers_that_wait_hold_no_thread() {
    const MANY: usize = 1000;
    let (listener, address) = listener();
    let serving = serve(build, &address.to_string());
    platform().block_on(async {
        let hold = Arc::new(Notify::new());
        let stand_in = StandIn {
            hold: Some(hold.clone()),
            ..Default::default()
        };
        run(stand_in.clone(), listener);
        let channel = channel(serving.address()).await;
        let mut calls = tokio::task::JoinSet::new();
        // One first, so every runtime has the threads it keeps.
        calls.spawn(get(channel.clone(), "/{id}", "c"));
        while stand_in.waiting.load(Ordering::SeqCst) < 1 {
            tokio::time::sleep(std::time::Duration::from_millis(5)).await;
        }
        let before = threads();
        for _ in 1..MANY {
            calls.spawn(get(channel.clone(), "/{id}", "c"));
        }
        let deadline = std::time::Instant::now() + std::time::Duration::from_secs(30);
        while stand_in.waiting.load(Ordering::SeqCst) < MANY {
            assert!(
                std::time::Instant::now() < deadline,
                "every handler waits at once"
            );
            tokio::time::sleep(std::time::Duration::from_millis(5)).await;
        }
        let during = threads();
        // The other tests of this file start and stop threads of their own beside this one.
        assert!(
            during < before + 60,
            "{before} threads before, {during} during"
        );
        while !calls.is_empty() {
            hold.notify_waiters();
            while calls.try_join_next().is_some() {}
            tokio::time::sleep(std::time::Duration::from_millis(5)).await;
        }
    });
}
