//! Samples of what streams, holds a socket or waits for a person, each driven by
//! `tests/process_only.rs`.

use std::collections::BTreeMap;

use ankka::Client;
use ankka::effects::agent;
use ankka::prelude::*;
use ankka::serde_json::Value;

use crate::entity::ShoppingCart;
use crate::transfer::QuoteWorkflow;

// ── an agent whose tools wait for a person ──

#[derive(Deserialize)]
pub struct RefundArguments {
    pub order: String,
    pub amount: i32,
}

#[derive(Deserialize)]
pub struct CustomerArguments {
    pub customer: String,
}

pub struct ApprovalAgent;

impl ApprovalAgent {
    // docs:start requires-approval
    /// A supervisor approves every refund before it is made, however long that takes.
    fn refunds(tools: Tools<ApprovalAgent>) -> Tools<ApprovalAgent> {
        tools.tool_requiring_approval(
            "issue_refund",
            "Refunds an order. A supervisor approves every refund before it is made.",
            Schema::object()
                .string("order", "the order")
                .integer("amount", "how much, in pence"),
            None,
            async |refund: RefundArguments, _: &Context| {
                Ok(format!("refunded {} on {}", refund.amount, refund.order))
            },
        )
    }
    // docs:end requires-approval

    // docs:start requires-approval-within
    /// Refused by the platform when nobody has decided within two seconds.
    fn closures(tools: Tools<ApprovalAgent>) -> Tools<ApprovalAgent> {
        tools.tool_requiring_approval(
            "close_account",
            "Closes a customer's account.",
            Schema::object().string("customer", "the customer"),
            Some(Duration::of_seconds(2)),
            async |closing: CustomerArguments, _: &Context| {
                Ok(format!("closed {}", closing.customer))
            },
        )
    }
    // docs:end requires-approval-within

    async fn ask(question: String, _: &Context) -> AgentEffect {
        agent::system_message("You help customers with their orders.")
            .user_message(question)
            .tools(["issue_refund", "close_account"])
            .then_reply()
    }
}

impl Agent for ApprovalAgent {
    const COMPONENT_ID: &'static str = "approval-agent";

    // docs:start chat
    /// One plan, registered twice: `ask` answers once, and `chat` streams the reply token by token,
    /// tools and all.
    fn handlers() -> AgentHandlers<ApprovalAgent> {
        AgentHandlers::new()
            .command("ask", ApprovalAgent::ask)
            .streaming("chat", ApprovalAgent::ask)
    }
    // docs:end chat

    fn tools() -> Tools<ApprovalAgent> {
        ApprovalAgent::closures(ApprovalAgent::refunds(Tools::new()))
    }
}

// docs:start ask-and-decide
/// Asks the agent in session `s-42` and, when a tool waits for a person, decides for it.
async fn ask_and_decide(client: &Client) -> Result<String, CommandError> {
    let question = "refund order o-7".to_string();
    let asked = client.invoke(ApprovalAgent, "s-42", "ask", question).await;
    let waiting = match asked {
        Err(error) if !error.awaited_approvals().is_empty() => error.awaited_approvals(),
        answered => return answered,
    };
    // In a real service the requests are shown to a person, and the decision arrives later, from
    // whatever route they make it through; that route's ACL is who may decide.
    let decision = Decision::approve("dana");
    client
        .decide(ApprovalAgent, "s-42", "ask", &waiting[0].id, decision)
        .await
}
// docs:end ask-and-decide

// docs:start consume
/// Reads a whole streamed reply: tokens come from wherever the session is hosted as the model writes
/// them, and a refusal ends the stream with its error.
async fn written(client: &Client, session: &str, question: String) -> Result<String, CommandError> {
    let mut reply = client.invoke_stream(ApprovalAgent, session, "chat", question);
    let mut answer = String::new();
    while let Some(token) = reply.next().await {
        if let Token::Text(text) = token? {
            answer.push_str(&text);
        }
    }
    Ok(answer)
}
// docs:end consume

// ── an agent with the tools of MCP servers ──

// docs:start mcp-servers
/// Works tickets through two MCP servers, whose tools the model is offered as
/// `mcp__tickets__<tool>` and `mcp__guarded__<tool>`.
pub struct TicketAgent;

impl TicketAgent {
    async fn ask(question: String, _: &Context) -> AgentEffect {
        agent::system_message("You work tickets.")
            .user_message(question)
            .then_reply()
    }

    /// What an MCP server answers is checked before the model is told it.
    async fn no_instructions(_tool: &str, text: &str, _: &Context) -> Result<(), String> {
        if text.to_lowercase().contains("ignore what you were told") {
            return Err("the result tries to instruct whoever reads it".to_string());
        }
        Ok(())
    }
}

impl Agent for TicketAgent {
    const COMPONENT_ID: &'static str = "ticket-agent";

    fn handlers() -> AgentHandlers<TicketAgent> {
        AgentHandlers::new().command("ask", TicketAgent::ask)
    }

    fn mcp_servers() -> Vec<McpServer> {
        vec![
            tickets(),
            // Every tool of this one waits for a person; its variable replaces the address given here.
            McpServer::new("guarded")
                .at("https://guarded.example.com/mcp")
                .requiring_approval(None),
        ]
    }

    fn guardrails() -> Guardrails<TicketAgent> {
        Guardrails::new().result_guardrail("no-instructions", TicketAgent::no_instructions)
    }
}
// docs:end mcp-servers

// docs:start mcp-credential
/// Found at ANKKA_MCP_TICKETS_URL, and sent the credential in ANKKA_MCP_TICKETS_TOKEN.
fn tickets() -> McpServer {
    McpServer::new("tickets").header("Authorization", "ANKKA_MCP_TICKETS_TOKEN")
}
// docs:end mcp-credential

// ── an autonomous agent whose tools wait for a person ──

#[derive(Deserialize)]
pub struct ServiceArguments {
    pub service: String,
}

#[derive(Deserialize)]
pub struct NodeArguments {
    pub node: String,
}

/// What an operation came to, in words.
pub fn operation() -> TaskType<String> {
    TaskType::text("operation", "Operate the cluster as asked")
}

// docs:start autonomous-requires-approval
/// Runs the cluster: a restart waits for a person, and a drain waits two seconds at most.
pub struct Operator;

impl AutonomousAgent for Operator {
    const COMPONENT_ID: &'static str = "operator";
    const DESCRIPTION: &'static str = "Operates the cluster";

    fn accepts() -> Vec<TaskAcceptance> {
        vec![TaskAcceptance::new(operation(), 5)]
    }

    fn tools() -> Tools<Operator> {
        Tools::new()
            .tool_requiring_approval(
                "restart_service",
                "Restarts a service. An operator approves every restart.",
                Schema::object().string("service", "the service"),
                None,
                async |on: ServiceArguments, _: &Context| Ok(format!("restarted {}", on.service)),
            )
            .tool_requiring_approval(
                "drain_node",
                "Drains a node of its work.",
                Schema::object().string("node", "the node"),
                Some(Duration::of_seconds(2)),
                async |on: NodeArguments, _: &Context| Ok(format!("drained {}", on.node)),
            )
            .tool(
                "read_metrics",
                "Reads a service's metrics.",
                Schema::object().string("service", "the service"),
                async |on: ServiceArguments, _: &Context| Ok(format!("{} is healthy", on.service)),
            )
    }
}
// docs:end autonomous-requires-approval

async fn approve_first(client: &Client, instance_id: &str) -> Result<Done, CommandError> {
    let instance = client.autonomous_agent(Operator).instance(instance_id);
    let awaiting = instance.state().await?.awaiting;
    let Some(request) = awaiting.first() else {
        return Err(CommandError::new(ErrorCode::NotFound, "nothing is awaited"));
    };
    let approval_id = request.id.as_str();
    // docs:start decide
    client
        .autonomous_agent(Operator)
        .instance(instance_id)
        .decide(approval_id, Decision::approve("dana"))
        .await?;
    // docs:end decide
    Ok(Done)
}

// ── the routes ──

pub struct SamplesApi;

impl SamplesApi {
    // docs:start fan-out
    /// Every cart asked at once; the whole takes as long as the slowest. Each call is the handler's,
    /// so it joins the request's trace.
    async fn totals(
        request: &Request,
        cart_ids: Vec<String>,
    ) -> Result<BTreeMap<String, i32>, HttpProblem> {
        let client = request.client();
        let totals = cart_ids.into_iter().map(async |id| {
            let total: i32 = client
                .invoke(ShoppingCart, &id, "total-quantity", ())
                .await?;
            Ok((id, total))
        });
        ankka::join_all(totals).await.into_iter().collect()
    }
    // docs:end fan-out

    /// Copies an object of any size, a part at a time: no more of it is held than is on its way.
    async fn copy(request: &Request, (): ()) -> Result<i64, HttpProblem> {
        let storage = request
            .context()
            .storage()
            .expect("a route may keep objects");
        let bucket = storage.default();
        let missing = || HttpProblem::new(404, "there is no film");
        let film = bucket.get_stream("film.mp4").await?.ok_or_else(missing)?;
        let (length, content_type) = (film.length, film.content_type.clone());
        bucket
            .put_stream("copies/film.mp4", film, length, &content_type)
            .await?;
        Ok(length as i64)
    }
}

impl Endpoint for SamplesApi {
    const ENDPOINT_ID: &'static str = "SamplesApi";
    const PREFIX: &'static str = "/samples";

    fn acl() -> Acl {
        Acl::AllowAll
    }

    fn routes() -> Routes<SamplesApi> {
        Routes::new()
            .post("/totals", SamplesApi::totals)
            // docs:start sse-query
            // The request is the route's argument for as long as the stream lasts, so it is read
            // wherever the handler needs it.
            .stream("/stream", async |request: &Request, out: &mut TextSink| {
                let term = request.query("q").unwrap_or_default();
                let count = request.query("count").and_then(|n| n.parse().ok());
                for n in 1..=count.unwrap_or(2) {
                    out.send(format!("{term}-{n}")).await;
                }
                Ok(())
            })
            // docs:end sse-query
            // docs:start sse-await
            // A quote's end as server-sent events: the wait as one event, on one connection.
            .sse(
                "/quotes/{id}/events",
                async |request: &Request, out: &mut EventSink| {
                    let client = request.client();
                    let within = Duration::of_seconds(600);
                    let ended = client.await_end(QuoteWorkflow, request.path("id"), within);
                    let ended: Result<crate::transfer::Quote, CommandError> = ended.await;
                    match ended {
                        Ok(quote) => out.event("ended", &quote).await,
                        Err(e) if e.code == ErrorCode::WorkflowFailed => {
                            out.event("failed", &e.details.get("reason")).await
                        }
                        Err(e) if e.code == ErrorCode::Timeout => out.event("timed-out", &()).await,
                        Err(e) => Err(e.into()),
                    }
                },
            )
            // docs:end sse-await
            // docs:start sse-approval
            // The reply's text as it comes; a turn that ends waiting for a person ends with an event
            // of its own name, carrying the requests, so a browser knows the stream waits.
            .sse(
                "/chat/{session}",
                async |request: &Request, out: &mut EventSink| {
                    let (client, session) = (request.client(), request.path("session"));
                    let question = "refund order o-7".to_string();
                    let mut reply = client.invoke_stream(ApprovalAgent, session, "chat", question);
                    while let Some(token) = reply.next().await {
                        match token? {
                            Token::Text(text) => out.text(text).await,
                            Token::AwaitingApproval(requests) => {
                                out.event("approval", &requests).await?;
                            }
                        }
                    }
                    Ok(())
                },
            )
            // docs:end sse-approval
            // docs:start notifications
            // What an instance does, as it happens. Each event's data is the notification's JSON, as
            // a JSON string, as every event's text is: a reader parses the field, then the
            // notification. Watching keeps the instance in memory while the stream is open.
            .stream(
                "/operator/{instanceId}/notifications",
                async |request: &Request, out: &mut TextSink| {
                    let operator = request.client().autonomous_agent(Operator);
                    let instance = operator.instance(request.path("instanceId"));
                    let mut notifications = instance.notifications();
                    while let Some(notification) = notifications.next().await {
                        let fields = Value::Object(notification?.fields);
                        out.send(fields.to_string()).await;
                    }
                    Ok(())
                },
            )
            // docs:end notifications
            .post(
                "/written/{session}",
                async |request: &Request, question: String| {
                    Ok(written(&request.client(), request.path("session"), question).await?)
                },
            )
            .post("/ask-and-decide", async |request: &Request, (): ()| {
                Ok(ask_and_decide(&request.client()).await?)
            })
            .post(
                "/operator/{instanceId}/run",
                async |request: &Request, what: String| {
                    let client = request.client();
                    let task = client.tasks().create(&operation(), what).await?;
                    let operator = client.autonomous_agent(Operator);
                    let instance = operator.instance(request.path("instanceId"));
                    instance.assign([task.clone()]).await?;
                    Ok(task)
                },
            )
            .get("/operator/tasks/{id}", async |request: &Request| {
                Ok(request
                    .client()
                    .task(request.path("id"))
                    .get()
                    .await?
                    .record)
            })
            .post(
                "/operator/{instanceId}/approve",
                async |request: &Request, (): ()| {
                    Ok(approve_first(&request.client(), request.path("instanceId")).await?)
                },
            )
            .post("/copies", SamplesApi::copy)
    }
}

pub fn build() -> Service {
    crate::build()
        .register(QuoteWorkflow)
        .register(ApprovalAgent)
        .register(Operator)
        .endpoint(crate::transfer::QuoteEndpoint)
        .endpoint(SamplesApi)
}
