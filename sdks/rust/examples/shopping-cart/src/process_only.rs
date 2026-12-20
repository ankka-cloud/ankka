//! What the reference has only as a process: routes that stream, sockets, an agent whose tools wait
//! for a person, and the client's calls that answer more than once. None of it is in a module's
//! build, where none of it compiles.

use std::sync::Mutex;

use ankka::effects::agent;
use ankka::prelude::*;
use ankka::serde_json::{Value, json};

use crate::conformance::{
    AutonomousEndpoint, CallersEndpoint, Conformance, ConformanceAnswerer, ConformanceAssistant,
    ConformanceEndpoint, LookupArguments, PrivateEndpoint, TreeEndpoint, TreeRow, TreeRows,
    caller_word,
};

// ── /tree: its rows streamed and watched ──

// docs:start watched-query
/// Every row of the tree, in key order: a query that may be watched selects `row_key` too.
pub fn all_rows(table: &str) -> DeclaredQuery {
    let statement = format!("SELECT row_key, payload FROM {table} ORDER BY row_key");
    query("all-rows", statement).watched()
}
// docs:end watched-query

pub fn tree(routes: Routes<TreeEndpoint>) -> Routes<TreeEndpoint> {
    routes
        // docs:start stream
        // Every row's key, as the database gives the rows.
        .stream(
            "/streamed",
            async |request: &Request, out: &mut TextSink| {
                let client = request.client();
                let mut rows = client.query_stream::<_, _, TreeRow>(TreeRows, "all-rows", &[]);
                while let Some(change) = rows.next().await {
                    if let RowChange::Row { row, .. } = change? {
                        out.send(row.key).await;
                    }
                }
                Ok(())
            },
        )
        // docs:end stream
        // docs:start watch
        // The rows as they are, `caught-up`, and then each row as it is written, as named events.
        .sse(
            "/watched",
            async |request: &Request, out: &mut EventSink| {
                let client = request.client();
                out.watch(client.watch::<_, _, TreeRow>(TreeRows, "all-rows", &[]))
                    .await
            },
        )
    // docs:end watch
}

// ── /conformance: streams and sockets ──

/// What the sockets' handlers noticed: `closed:<room>` when one was told its socket had closed, and
/// `private:<subject>` when the authenticated one ran. A process's handlers run on several threads,
/// each with a service of its own, so what they share is the process's.
static SOCKET_LOG: Mutex<Vec<String>> = Mutex::new(Vec::new());

fn logged(line: String) {
    SOCKET_LOG
        .lock()
        .expect("a list is only added to")
        .push(line);
}

// docs:start socket
/// Sends back each frame. `context` is answered with the room and the opening request's `tag`, which
/// the handler may read after any number of frames.
async fn echo(request: &Request, socket: Socket) -> Result<(), HttpProblem> {
    let room = request.path("room");
    while let Some(text) = socket.next().await {
        let answer = match text.as_str() {
            "context" => format!("{room} {}", request.query("tag").unwrap_or_default()),
            _ => text,
        };
        socket.send(answer).await;
    }
    logged(format!("closed:{room}"));
    Ok(())
}
// docs:end socket

#[derive(Deserialize)]
struct Decided {
    approved: bool,
    by: String,
    #[serde(default)]
    note: String,
}

fn decision(body: &str) -> Result<Decision, HttpProblem> {
    let decided: Decided = ankka::serde_json::from_str(body)
        .map_err(|e| HttpProblem::new(400, format!("a decision cannot be read: {e}")))?;
    let decision = if decided.approved {
        Decision::approve(decided.by)
    } else {
        Decision::refuse(decided.by)
    };
    Ok(match decided.note.as_str() {
        "" => decision,
        note => decision.note(note),
    })
}

// docs:start approver-routes
/// What a turn came to: the model's answer, or what a person is asked.
fn outcome(answered: Result<String, CommandError>) -> Result<String, HttpProblem> {
    match answered {
        Ok(answer) => Ok(json!({ "answered": answer }).to_string()),
        Err(error) if !error.awaited_approvals().is_empty() => {
            Ok(json!({ "awaiting": error.awaited_approvals() }).to_string())
        }
        Err(error) => Err(error.into()),
    }
}

async fn ask_approver(request: &Request, question: String) -> Result<String, HttpProblem> {
    let client = request.client();
    let session = request.path("session");
    outcome(client.invoke(Approver, session, "ask", question).await)
}

/// A person's decision, answered as the turn's caller would have been once the turn goes on.
async fn decide(request: &Request, body: String) -> Result<String, HttpProblem> {
    let (session, id) = (request.path("session"), request.path("id"));
    let client = request.client();
    let decided = client.decide(Approver, session, "ask", id, decision(&body)?);
    outcome(decided.await)
}
// docs:end approver-routes

pub fn conformance(routes: Routes<ConformanceEndpoint>) -> Routes<ConformanceEndpoint> {
    routes
        .stream(
            "/stream/{session}",
            async |_: &Request, out: &mut TextSink| {
                for text in [" leading space", "two\nlines", "plain"] {
                    out.send(text).await;
                }
                Ok(())
            },
        )
        // docs:start stream-agent
        // An agent's reply, sent on as the model writes it.
        .stream(
            "/stream-ask/{session}",
            async |request: &Request, out: &mut TextSink| {
                let question = request.query("q").unwrap_or_default().to_string();
                let session = request.path("session");
                let client = request.client();
                let mut reply =
                    client.invoke_stream(ConformanceAssistant, session, "stream", question);
                while let Some(token) = reply.next().await {
                    if let Token::Text(text) = token? {
                        out.send(text).await;
                    }
                }
                Ok(())
            },
        )
        // docs:end stream-agent
        .socket("/socket/{room}", echo)
        .socket("/socket-once", async |_: &Request, socket: Socket| {
            socket.next().await;
            Ok(())
        })
        .socket("/socket-fail", async |_: &Request, socket: Socket| {
            socket.next().await;
            Err(HttpProblem::new(500, "the socket handler broke"))
        })
        .get("/socket-log", async |_: &Request| {
            Ok(SOCKET_LOG.lock().expect("a list is only added to").clone())
        })
        .post("/approver/{session}", ask_approver)
        .post("/approver/{session}/decide/{id}", decide)
}

pub fn callers(routes: Routes<CallersEndpoint>) -> Routes<CallersEndpoint> {
    routes
        .stream("/events", async |_: &Request, out: &mut TextSink| {
            out.send("tick").await;
            Ok(())
        })
        .with_acl(Acl::Callers(vec![CallerMatcher::SelfService]))
}

pub fn private(routes: Routes<PrivateEndpoint>) -> Routes<PrivateEndpoint> {
    // Who opened the socket, sent once when it opens.
    routes.socket("/socket", async |request: &Request, socket: Socket| {
        let principal = request
            .principal()
            .expect("an authenticated route is handed its principal");
        logged(format!("private:{}", principal.subject));
        let mut roles = principal.roles.clone();
        roles.sort();
        let who = json!({
            "subject": principal.subject,
            "roles": roles,
            "caller": caller_word(request.caller()),
        });
        socket.send(who.to_string()).await;
        while socket.next().await.is_some() {}
        Ok(())
    })
}

// ── /autonomous: an instance followed, and a person's decision ──

pub fn autonomous(routes: Routes<AutonomousEndpoint>) -> Routes<AutonomousEndpoint> {
    routes
        // docs:start notifications
        // What the instance does from now on, each as the platform sent it.
        .stream(
            "/instances/{instance}/notifications",
            async |request: &Request, out: &mut TextSink| {
                let client = request.client();
                let answerer = client.autonomous_agent(ConformanceAnswerer);
                let mut done = answerer.instance(request.path("instance")).notifications();
                while let Some(notification) = done.next().await {
                    out.send(Value::Object(notification?.fields).to_string())
                        .await;
                }
                Ok(())
            },
        )
        // docs:end notifications
        .post(
            "/instances/{instance}/decide/{id}",
            async |request: &Request, body: String| -> Result<Done, HttpProblem> {
                let client = request.client();
                let answerer = client.autonomous_agent(ConformanceAnswerer);
                let instance = answerer.instance(request.path("instance"));
                instance
                    .decide(request.path("id"), decision(&body)?)
                    .await?;
                Ok(Done)
            },
        )
}

/// A lookup a person approves every one of; what it records is counted as a run.
pub fn sensitive_lookup(tools: Tools<ConformanceAnswerer>) -> Tools<ConformanceAnswerer> {
    tools.tool_requiring_approval(
        "sensitive_lookup",
        "Looks up what was recorded under an id. A person approves every one.",
        Schema::object().string("id", "the id things were recorded under"),
        None,
        async |args: LookupArguments, ctx: &Context| {
            let client = ctx.client();
            let _: String = client
                .invoke(Conformance, &args.id, "record", "sensitive".to_string())
                .await
                .map_err(|e| e.message)?;
            let count: i32 = client
                .invoke(Conformance, &args.id, "count", ())
                .await
                .map_err(|e| e.message)?;
            Ok(format!("sensitive count for {} is {count}", args.id))
        },
    )
}

// ── approver: an agent whose tools wait for a person, with two MCP servers ──

#[derive(Debug, Deserialize)]
pub struct PathArguments {
    pub path: String,
}

// docs:start approver
/// An agent whose refund waits for a person, as does every tool of the MCP server `guarded`.
pub struct Approver;

impl Approver {
    async fn ask(question: String, _: &Context) -> AgentEffect {
        agent::system_message("You approve refunds.")
            .user_message(question)
            .tools(["refund", "ask_scripted"])
            .then_reply()
    }

    async fn refund(args: LookupArguments, ctx: &Context) -> Result<String, String> {
        let recorded = ctx
            .client()
            .invoke(Conformance, &args.id, "record", "refunded".to_string())
            .await;
        let _: String = recorded.map_err(|e| e.message)?;
        Ok(format!("refunded {}", args.id))
    }

    /// Calls another service as this service: its ACL can admit this one by name.
    async fn ask_scripted(args: PathArguments, ctx: &Context) -> Result<String, String> {
        let services = ctx.services().ok_or("a tool may call a service")?;
        let answered = services.service("scripted").get_text(&args.path).await;
        answered.map_err(|e| e.to_string())
    }

    /// Keeps what an MCP server's tool answered from the model when it tries to instruct it.
    async fn no_instructions(_tool: &str, text: &str, _: &Context) -> Result<(), String> {
        if text.to_lowercase().contains("ignore what you were told") {
            return Err("the result tries to instruct whoever reads it".to_string());
        }
        Ok(())
    }
}

impl Agent for Approver {
    const COMPONENT_ID: &'static str = "approver";

    fn handlers() -> AgentHandlers<Approver> {
        AgentHandlers::new().command("ask", Approver::ask)
    }

    fn tools() -> Tools<Approver> {
        Tools::new()
            .tool_requiring_approval(
                "refund",
                "Refunds what was recorded under an id. A person approves every refund.",
                Schema::object().string("id", "the id of what is refunded"),
                None,
                Approver::refund,
            )
            .tool(
                "ask_scripted",
                "Asks the scripted service for what is at a path.",
                Schema::object().string("path", "the path"),
                Approver::ask_scripted,
            )
    }

    fn guardrails() -> Guardrails<Approver> {
        Guardrails::new().result_guardrail("no-instructions", Approver::no_instructions)
    }

    /// Both are found at the runtime's `ANKKA_MCP_<NAME>_URL`.
    fn mcp_servers() -> Vec<McpServer> {
        vec![
            McpServer::new("tickets"),
            McpServer::new("guarded").requiring_approval(None),
        ]
    }
}
// docs:end approver
