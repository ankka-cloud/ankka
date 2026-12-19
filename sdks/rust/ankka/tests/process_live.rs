//! What only a process does: routes that answer as they go, sockets, and the client's calls that
//! answer more than once.
#![cfg(feature = "process")]

mod served;

use std::rc::Rc;
use std::sync::Arc;
use std::time::Duration;

use ankka::prelude::*;
use ankka::proto::{self, services, stream_frame::Frame};
use served::stand_in::{Script, StandIn, listener, run};
use served::{NOWHERE, ask, channel, platform, responded, serve};
use tokio::sync::{Notify, mpsc};
use tokio_stream::wrappers::UnboundedReceiverStream;
use tonic::transport::Channel;

#[derive(Serialize, Deserialize, Debug, Clone, PartialEq)]
struct Row {
    id: String,
}

struct Rows;

impl View for Rows {
    type Event = Row;
    type Row = Row;
    const COMPONENT_ID: &'static str = "rows";

    fn source() -> Source {
        Source::Component(proto::Kind::KeyValueEntity, "names")
    }

    fn on_event(_: Option<Row>, event: Row, _: &Context) -> ViewEffect<Row> {
        ankka::effects::view::update_row(event)
    }
}

struct Approver;

impl Agent for Approver {
    const COMPONENT_ID: &'static str = "approver";

    fn handlers() -> AgentHandlers<Approver> {
        let ask =
            async |_: String, _: &Context| ankka::effects::agent::user_message("?").then_reply();
        AgentHandlers::new()
            .command("ask", ask)
            .streaming("stream", ask)
    }

    fn tools() -> Tools<Approver> {
        let refund = async |_: serde_json::Value, _: &Context| Ok("refunded".to_string());
        let what = "Refunds an order.";
        Tools::new().tool_requiring_approval("refund", what, Schema::object(), None, refund)
    }

    fn mcp_servers() -> Vec<McpServer> {
        vec![McpServer::new("tickets").requiring_approval(None)]
    }
}

/// Told when a handler whose caller went away has ended.
struct Ended(Arc<Notify>);

impl Drop for Ended {
    fn drop(&mut self) {
        self.0.notify_one();
    }
}

thread_local! {
    static DROPPED: Rc<std::cell::RefCell<Option<Arc<Notify>>>> = Rc::default();
}

struct Api;

impl Endpoint for Api {
    const ENDPOINT_ID: &'static str = "Api";
    const PREFIX: &'static str = "/api";

    fn acl() -> Acl {
        Acl::AllowAll
    }

    fn routes() -> Routes<Api> {
        Routes::new()
            .stream("/words", async |r: &Request, out: &mut TextSink| {
                out.send("one").await;
                out.send(r.query("second").unwrap_or("two")).await;
                Ok(())
            })
            .stream("/breaks", async |_: &Request, out: &mut TextSink| {
                out.send("one").await;
                Err(HttpProblem::new(500, "no more words"))
            })
            .stream("/forever", async |_: &Request, out: &mut TextSink| {
                let _ended = Ended(DROPPED.with(|d| d.borrow().clone()).expect("the test's"));
                loop {
                    out.send("again").await;
                    tokio::time::sleep(Duration::from_millis(5)).await;
                }
            })
            .sse("/watched", async |r: &Request, out: &mut EventSink| {
                out.text("plain").await;
                out.watch(r.client().watch::<_, _, Row>(Rows, "all-rows", &[]))
                    .await
            })
            .stream("/ids", async |r: &Request, out: &mut TextSink| {
                let mut rows = r.client().query_stream::<_, _, Row>(Rows, "all", &[]);
                while let Some(row) = rows.next().await {
                    if let RowChange::Row { row, .. } = row? {
                        out.send(row.id).await;
                    }
                }
                Ok(())
            })
            .stream("/reply", async |r: &Request, out: &mut TextSink| {
                let mut reply = r
                    .client()
                    .invoke_stream(Approver, "s", "stream", "?".to_string());
                while let Some(token) = reply.next().await {
                    match token? {
                        Token::Text(text) => out.send(text).await,
                        Token::AwaitingApproval(asked) => out.send(&asked[0].id).await,
                    }
                }
                Ok(())
            })
            .get(
                "/whole",
                async |r: &Request| -> Result<Vec<String>, HttpProblem> {
                    let reply = r
                        .client()
                        .invoke_stream(Approver, "s", "whole", "?".to_string());
                    Ok(reply.await?)
                },
            )
            .get(
                "/decide",
                async |r: &Request| -> Result<String, HttpProblem> {
                    let refused =
                        r.client()
                            .invoke_stream(Approver, "s", "stream", "?".to_string());
                    let asked = refused.await.unwrap_err().awaited_approvals();
                    let decision = Decision::approve("ada").note("fine");
                    let client = r.client();
                    Ok(client
                        .decide(Approver, "s", "ask", &asked[0].id, decision)
                        .await?)
                },
            )
            .get(
                "/ended",
                async |r: &Request| -> Result<String, HttpProblem> {
                    let within = ankka::Duration::of_seconds(5);
                    Ok(r.client()
                        .await_end_by_name("checkout", "w", within)
                        .await?)
                },
            )
            .get("/blocked", async |_: &Request| {
                let ran = ankka::blocking(|| std::thread::current().name().map(str::to_string));
                Ok(ran.await.unwrap_or_default())
            })
            .get(
                "/blocked-badly",
                async |_: &Request| -> Result<String, HttpProblem> {
                    ankka::blocking(|| panic!("the library broke")).await
                },
            )
            .socket("/echo/{room}", async |r: &Request, socket: Socket| {
                while let Some(text) = socket.next().await {
                    socket.send(format!("{} {text}", r.path("room"))).await;
                }
                Ok(())
            })
            .socket("/once", async |_: &Request, socket: Socket| {
                socket.next().await;
                Ok(())
            })
            .socket("/push", async |_: &Request, socket: Socket| {
                loop {
                    tokio::time::sleep(std::time::Duration::from_millis(50)).await;
                    socket.send("tick").await;
                }
            })
            .socket("/late", async |_: &Request, socket: Socket| {
                tokio::time::sleep(std::time::Duration::from_millis(500)).await;
                let mut read = 0;
                while socket.next().await.is_some() {
                    read += 1;
                }
                let why = socket.close_reason().unwrap_or_default();
                socket.send(format!("read {read} {why}")).await;
                Ok(())
            })
            .socket("/slow", async |_: &Request, socket: Socket| {
                let mut read = 0;
                while socket.next().await.is_some() {
                    tokio::time::sleep(std::time::Duration::from_millis(50)).await;
                    read += 1;
                }
                socket.send(format!("read {read}")).await;
                Ok(())
            })
            .socket("/fails", async |_: &Request, socket: Socket| {
                socket.next().await;
                panic!("the socket handler broke")
            })
    }
}

fn build() -> Service {
    Service::new("ankka-rust")
        .register(Rows)
        .register(Approver)
        .endpoint(Api)
}

fn request(route: &str) -> proto::HttpRequest {
    proto::HttpRequest {
        endpoint_id: "Api".into(),
        route_id: format!("GET {route}"),
        ..Default::default()
    }
}

/// A stream route's frames: each text, each event as `name data`, and how it ended.
async fn frames(channel: &Channel, route: &str) -> Vec<String> {
    let mut client = services::http_client::HttpClient::new(channel.clone());
    let mut stream = client
        .handle_stream(request(route))
        .await
        .unwrap()
        .into_inner();
    let mut said = Vec::new();
    while let Some(frame) = stream.message().await.unwrap() {
        said.push(match frame.frame.unwrap() {
            Frame::Text(text) => text,
            Frame::Event(event) => format!("{} {}", event.name, event.data),
            Frame::Completed(_) => "completed".into(),
            Frame::Failed(error) => format!("failed: {}", error.message),
        });
    }
    said
}

async fn whole(channel: &Channel, route: &str) -> String {
    let response = responded(ask(channel.clone(), request(route)).await);
    String::from_utf8(response.body).unwrap()
}

/// A process beside a program that answers as `script` says.
fn beside(script: Script, test: impl AsyncFnOnce(Channel, Arc<Script>)) {
    let script = Arc::new(script);
    let (listener, address) = listener();
    let serving = serve(build, &address.to_string());
    platform().block_on(async {
        let program = StandIn {
            script: Some(script.clone()),
            ..Default::default()
        };
        run(program, listener);
        test(channel(serving.address()).await, script).await;
    });
}

#[test]
fn a_route_sends_what_it_makes_as_it_makes_it_and_says_how_it_ended() {
    let serving = serve(build, NOWHERE);
    platform().block_on(async {
        let channel = channel(serving.address()).await;
        assert_eq!(
            frames(&channel, "/words").await,
            ["one", "two", "completed"]
        );
        assert_eq!(
            frames(&channel, "/breaks").await,
            ["one", "failed: no more words"]
        );
    });
}

#[test]
fn a_route_whose_caller_goes_away_ends_where_it_waits() {
    let ended = Arc::new(Notify::new());
    let told = ended.clone();
    let build = move || {
        DROPPED.with(|d| *d.borrow_mut() = Some(told.clone()));
        build()
    };
    let serving = serve(build, NOWHERE);
    platform().block_on(async {
        let mut client = services::http_client::HttpClient::new(channel(serving.address()).await);
        let stream = client.handle_stream(request("/forever")).await.unwrap();
        let mut stream = stream.into_inner();
        assert!(stream.message().await.unwrap().is_some());
        drop(stream);
        tokio::time::timeout(Duration::from_secs(5), ended.notified())
            .await
            .expect("the handler ended");
    });
}

/// Opens a socket at `route`, sends it `texts`, closes it when `close`, and answers what came back.
async fn converse(channel: &Channel, route: &str, texts: &[&str], close: bool) -> Vec<String> {
    use proto::{socket_frame::Kind, socket_in, socket_out};
    let (to, sent) = mpsc::unbounded_channel();
    let send = |message| {
        to.send(proto::SocketIn {
            message: Some(message),
        })
        .unwrap()
    };
    let mut open = request(route);
    open.path_args = vec!["r1".into()];
    send(socket_in::Message::Open(open));
    let mut client = services::http_client::HttpClient::new(channel.clone());
    let sent = UnboundedReceiverStream::new(sent);
    let mut back = client.handle_socket(sent).await.unwrap().into_inner();
    for text in texts {
        let kind = Some(Kind::Text(text.to_string()));
        send(socket_in::Message::Frame(proto::SocketFrame { kind }));
    }
    if close {
        let reason = "client".to_string();
        send(socket_in::Message::Closed(proto::SocketClosed { reason }));
    }
    let mut said = Vec::new();
    while let Some(out) = back.message().await.unwrap() {
        said.push(match out.message.unwrap() {
            socket_out::Message::Frame(frame) => match frame.kind.unwrap() {
                Kind::Text(text) => text,
            },
            socket_out::Message::Completed(_) => "completed".into(),
            socket_out::Message::Failed(error) => format!("failed: {}", error.message),
        });
    }
    said
}

#[test]
fn a_socket_carries_frames_both_ways_and_closes_when_its_handler_returns() {
    let serving = serve(build, NOWHERE);
    platform().block_on(async {
        let channel = channel(serving.address()).await;
        let echoed = converse(&channel, "/echo/{room}", &["a", "b"], true).await;
        assert_eq!(echoed, ["r1 a", "r1 b", "completed"]);
        assert_eq!(
            converse(&channel, "/once", &["a"], false).await,
            ["completed"]
        );
        let failed = converse(&channel, "/fails", &["a"], false).await;
        assert_eq!(failed.len(), 1);
        assert!(failed[0].contains("the socket handler broke"), "{failed:?}");
    });
}

#[test]
fn a_closed_sockets_handler_has_ten_seconds() {
    let serving = serve(build, NOWHERE);
    platform().block_on(async {
        let channel = channel(serving.address()).await;
        let (began, unread) = (std::time::Instant::now(), vec!["x"; 200]);
        // One handler only sends; the other has more to read than it has time for.
        let (push, slow, flood) = tokio::join!(
            converse(&channel, "/push", &unread, true),
            converse(&channel, "/slow", &["x"; 900], true),
            converse(&channel, "/slow", &["x"; 5000], true),
        );
        assert!(began.elapsed() < std::time::Duration::from_secs(14));
        assert_eq!(push.last().unwrap(), "completed");
        assert_eq!(slow, ["completed"]);
        assert!(
            flood[0].starts_with("failed: the client sent more"),
            "{flood:?}"
        );
        // One that reads what waited and returns is still not told that all of it was read.
        let read = converse(&channel, "/late", &["x"; 3000], true).await;
        assert_eq!(read.len(), 2, "{read:?}");
        assert_eq!(read[0], "read 1024 unread");
        assert!(
            read[1].starts_with("failed: the client sent more"),
            "{read:?}"
        );
        // What a handler reads in time is all of it.
        let read = converse(&channel, "/slow", &["x"; 100], true).await;
        assert_eq!(read, ["read 100", "completed"]);
    });
}

fn row(id: &str) -> proto::RowFrame {
    let payload = Some(served::payload(&Row { id: id.into() }));
    proto::RowFrame {
        frame: Some(proto::row_frame::Frame::Row(proto::WatchedRow {
            key: id.into(),
            payload,
        })),
    }
}

fn token(token: proto::stream_token::Token) -> proto::StreamToken {
    proto::StreamToken { token: Some(token) }
}

#[test]
fn a_views_rows_are_read_as_they_come_and_a_watch_is_let_go_with_its_route() {
    use proto::row_frame::Frame as R;
    let frame = |frame| proto::RowFrame { frame: Some(frame) };
    let script = Script {
        rows: vec![row("a"), row("b")],
        changes: vec![
            row("a"),
            frame(R::CaughtUp(proto::Empty {})),
            frame(R::Removed(proto::Removed { key: "a".into() })),
        ],
        ..Default::default()
    };
    beside(script, async |channel, script| {
        assert_eq!(frames(&channel, "/ids").await, ["a", "b", "completed"]);
        // It goes on until its caller stops reading, and is then let go.
        let mut client = services::http_client::HttpClient::new(channel.clone());
        let stream = client.handle_stream(request("/watched")).await.unwrap();
        let mut stream = stream.into_inner();
        let mut said = Vec::new();
        for _ in 0..4 {
            said.push(
                match stream.message().await.unwrap().unwrap().frame.unwrap() {
                    Frame::Text(text) => text,
                    Frame::Event(event) => format!("{} {}", event.name, event.data),
                    other => panic!("{other:?}"),
                },
            );
        }
        let expected = [
            "plain",
            r#"row {"key":"a","row":{"id":"a"}}"#,
            "caught-up {}",
            r#"removed {"key":"a"}"#,
        ];
        assert_eq!(said, expected);
        drop(stream);
        let watch = script.watching.lock().unwrap().remove(0);
        tokio::time::timeout(Duration::from_secs(5), watch.closed())
            .await
            .expect("the watch is let go");
        // One the platform ends says why.
        let reading = tokio::spawn({
            let channel = channel.clone();
            async move { frames(&channel, "/watched").await }
        });
        let watch = loop {
            if let Some(watch) = script.watching.lock().unwrap().pop() {
                break watch;
            }
            tokio::time::sleep(Duration::from_millis(5)).await;
        };
        let reason = "rebuilt".to_string();
        watch
            .send(Ok(frame(R::Ended(proto::Ended { reason }))))
            .unwrap();
        let said = reading.await.unwrap();
        assert_eq!(said[4..], [r#"ended {"reason":"rebuilt"}"#, "completed"]);
    });
}

#[test]
fn a_reply_is_read_as_it_is_written_and_one_that_waits_for_a_person_says_what_it_asks() {
    use proto::stream_token::Token as T;
    let awaited = proto::ApprovalAwaited {
        requests: vec![proto::ApprovalRequest {
            id: "q1".into(),
            tool: "refund".into(),
            arguments_json: r#"{"id":"o1"}"#.into(),
            ..Default::default()
        }],
    };
    let text = |t: &str| token(T::Text(t.into()));
    let script = Script {
        tokens: [
            (
                "stream".to_string(),
                vec![text("so"), token(T::Approval(awaited))],
            ),
            (
                "whole".to_string(),
                vec![text("a"), text("b"), token(T::Completed(proto::Empty {}))],
            ),
        ]
        .into(),
        waits: vec![
            token(T::Heartbeat(proto::Empty {})),
            token(T::Ended(served::payload(&"shipped".to_string()))),
        ],
        ..Default::default()
    };
    beside(script, async |channel, script| {
        assert_eq!(frames(&channel, "/reply").await, ["so", "q1", "completed"]);
        assert_eq!(whole(&channel, "/whole").await, r#"["a","b"]"#);
        assert_eq!(whole(&channel, "/decide").await, "refunded");
        let decided = script.decided.lock().unwrap()[0].clone();
        assert_eq!(
            (
                decided.approval_id.as_str(),
                decided.by.as_str(),
                decided.approved
            ),
            ("q1", "ada", true)
        );
        assert_eq!(decided.note.as_deref(), Some("fine"));
        assert_eq!(whole(&channel, "/ended").await, "shipped");
    });
}

#[test]
fn work_that_blocks_runs_beside_the_handlers_and_its_panic_is_the_handlers() {
    let serving = serve(build, NOWHERE);
    platform().block_on(async {
        let channel = channel(serving.address()).await;
        assert!(!whole(&channel, "/blocked").await.contains("worker"));
        let failed = ask(channel, request("/blocked-badly")).await;
        let Some(proto::http_reply::Message::Failure(failure)) = failed.message else {
            panic!("a failure")
        };
        assert!(failure.error.unwrap().message.contains("the library broke"));
    });
}

#[test]
fn discovery_declares_them_and_refuses_a_runtime_too_old_for_them() {
    let serving = serve(build, NOWHERE);
    platform().block_on(async {
        let mut client =
            services::discovery_client::DiscoveryClient::new(channel(serving.address()).await);
        let of = |version: &str| proto::SidecarInfo {
            protocol_version: version.into(),
            runtime_version: "test".into(),
        };
        let spec = client.discover(of("1.24")).await.unwrap().into_inner();
        let api = spec.endpoints.iter().find(|e| e.id == "Api").unwrap();
        let how = |route: &str| {
            let route = api.routes.iter().find(|r| r.template == route).unwrap();
            (route.streaming, route.socket)
        };
        assert_eq!(how("/words"), (true, false));
        assert_eq!(how("/once"), (false, true));
        assert_eq!(how("/whole"), (false, false));
        let approver = spec.components.iter().find(|c| c.id == "approver").unwrap();
        let streaming: Vec<bool> = approver.handlers.iter().map(|h| h.streaming).collect();
        assert_eq!(streaming, [false, true]);
        let Some(proto::component::Detail::Agent(detail)) = &approver.detail else {
            panic!("an agent")
        };
        assert!(detail.tools[0].approval.is_some());
        assert_eq!(detail.mcp_servers[0].name, "tickets");
        for (version, names) in [("1.8", "1.9"), ("1.10", "1.11")] {
            let refused = client.discover(of(version)).await.unwrap_err();
            assert!(refused.message().contains(names), "{refused}");
        }
    });
}
