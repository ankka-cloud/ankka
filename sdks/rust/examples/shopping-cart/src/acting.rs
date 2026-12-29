//! Acting for a person: an assistant that reads a person's orders for them, and the routes of the reference's `/private` endpoint that read the service
//! acting for the principal, say what a leave opens, and ask for a leave and call under one.

use ankka::prelude::*;
use ankka::serde_json::{Value, json};

use crate::conformance::{Conformance, PrivateEndpoint};
use crate::orders::OrderEntity;

// docs:start acting-service
/// Who asks: the person, and the service acting for them under their leave. There is none when the
/// person sent their own token.
async fn who(request: &Request) -> Result<String, HttpProblem> {
    let person = request
        .principal()
        .ok_or_else(|| HttpProblem::new(401, "an authenticated route is handed its principal"))?;
    let acting = person.acting().map(|acting| {
        json!({
            "project": acting.project,
            "service": acting.service,
            "leave": acting.leave,
            "reference": acting.reference,
            "allows": acting.allows,
        })
    });
    Ok(json!({ "subject": person.subject, "acting": acting }).to_string())
}
// docs:end acting-service

/// Who asks, with what the leave allows of changes, and where.
async fn who_and_where(request: &Request) -> Result<String, HttpProblem> {
    let mut said: Value = ankka::serde_json::from_str(&who(request).await?)
        .map_err(|e| HttpProblem::new(500, e.to_string()))?;
    if let Some(acting) = request.principal().and_then(Principal::acting) {
        said["acting"]["allowsChanges"] = json!(acting.allows_changes());
        said["acting"]["services"] = json!(named(acting.services()));
    }
    Ok(said.to_string())
}

/// Services as `project/name`.
fn named(services: &[ServiceRef]) -> Vec<String> {
    services.iter().map(ServiceRef::to_string).collect()
}

async fn viewed(request: &Request, (): ()) -> Result<String, HttpProblem> {
    let recorded = request
        .client()
        .invoke(
            Conformance,
            request.path("id"),
            "record",
            "viewed".to_string(),
        )
        .await?;
    Ok(recorded)
}

// docs:start acting-marks
fn orders(routes: Routes<PrivateEndpoint>) -> Routes<PrivateEndpoint> {
    routes
        // Answered to the person and to nobody acting for them.
        .get("/mine", async |_: &Request| Ok("mine".to_string()))
        .refusing_acting()
        // A read-only leave opens a GET, and a route of another method only when it is marked.
        .post("/orders", async |_: &Request, (): ()| {
            Ok("placed".to_string())
        })
        .post("/orders/search", async |_: &Request, (): ()| {
            Ok("found".to_string())
        })
        .only_reads()
        // Marked by its author, though it records that the order was viewed.
        .post("/orders/{id}/viewed", viewed)
        .only_reads()
}
// docs:end acting-marks

// docs:start acting-change-route
/// A person's own orders.
pub struct CustomerOrdersEndpoint;

impl Endpoint for CustomerOrdersEndpoint {
    const ENDPOINT_ID: &'static str = "CustomerOrdersEndpoint";
    const PREFIX: &'static str = "/customer";

    fn acl() -> Acl {
        Acl::Authenticated
    }

    fn routes() -> Routes<CustomerOrdersEndpoint> {
        Routes::new()
            // Opened by a leave that allows changes at this service, because it is marked.
            .post("/orders", place)
            .changing_for_person()
    }
}

/// Places an order for the person, whoever asks for them.
async fn place(request: &Request, item: String) -> Result<String, HttpProblem> {
    let person = request
        .principal()
        .ok_or_else(|| HttpProblem::new(401, "sign in to order"))?;
    let order = format!("{}-{item}", person.subject);
    let placed: Result<Done, CommandError> = request
        .client()
        .invoke(OrderEntity, &order, "place", item)
        .await;
    placed?;
    Ok(order)
}
// docs:end acting-change-route

// docs:start acting-leaves
/// An assistant that reads a person's orders during a meeting, once they give it leave to.
pub struct MeetingsEndpoint;

impl Endpoint for MeetingsEndpoint {
    const ENDPOINT_ID: &'static str = "MeetingsEndpoint";
    const PREFIX: &'static str = "/meetings";

    fn acl() -> Acl {
        Acl::Authenticated
    }

    fn routes() -> Routes<MeetingsEndpoint> {
        Routes::new()
            .post("/{meeting}/leave", ask_for_meeting)
            .get("/leaves/{code}", what_became)
            .get("/orders/{code}", orders_of_caller)
            .post("/leaves/{code}/end", end_of_caller)
    }
}

/// Asks for a leave, and answers the code to show the person.
async fn ask_for_meeting(request: &Request, (): ()) -> Result<String, HttpProblem> {
    let terms = LeaveTerms::new(request.path("meeting"));
    let asked = leaves(request)?.ask(terms).await;
    Ok(asked.map_err(refused)?.code)
}

/// What became of it.
async fn what_became(request: &Request) -> Result<String, HttpProblem> {
    let outcome = leaves(request)?.outcome(request.path("code")).await;
    let said = match outcome.map_err(refused)? {
        LeaveOutcome::Open => "not answered yet",
        LeaveOutcome::Declined => "declined",
        LeaveOutcome::Lapsed => "nobody answered in time",
        LeaveOutcome::Given { .. } => "given",
    };
    Ok(said.to_string())
}

/// The leave given under a code, to the person who gave it and to nobody else.
async fn given_by_caller(request: &Request) -> Result<String, HttpProblem> {
    let outcome = leaves(request)?.outcome(request.path("code")).await;
    let caller = request.principal().map(|p| p.subject.as_str());
    match outcome.map_err(refused)? {
        LeaveOutcome::Given { leave, person, .. } if caller == Some(person.subject.as_str()) => {
            Ok(leave)
        }
        _ => Err(HttpProblem::new(403, "you gave no leave under this code")),
    }
}

/// Reads the person's orders from another service, as the person: the client takes a token under
/// the leave and sends it.
async fn orders_of_caller(request: &Request) -> Result<String, HttpProblem> {
    let leave = given_by_caller(request).await?;
    let acting = leaves(request)?.acting(&leave);
    match acting.service("orders").get_text("/orders/").await {
        Ok(answer) => Ok(answer),
        // The leave has ended: no token was given under it, and nothing was sent.
        Err(ServiceError::Refused(refusal)) => Err(refused(refusal.into())),
        Err(e) => Err(HttpProblem::new(502, e.to_string())),
    }
}

/// Ends the leave when the meeting is over.
async fn end_of_caller(request: &Request, (): ()) -> Result<String, HttpProblem> {
    let leave = given_by_caller(request).await?;
    let ended = leaves(request)?.end(&leave).await;
    ended.map(|()| "ended".to_string()).map_err(refused)
}

fn leaves(request: &Request) -> Result<Leaves, HttpProblem> {
    let leaves = request.context().leaves();
    leaves.ok_or_else(|| HttpProblem::new(500, "a route may act for a person"))
}

/// What the control plane refuses is a 409 in its words.
fn refused(error: LeaveError) -> HttpProblem {
    match error {
        LeaveError::Refused(refusal) => HttpProblem::new(409, refusal.message),
        LeaveError::Unavailable(reason) => HttpProblem::new(503, reason),
    }
}
// docs:end acting-leaves

/// An assistant that orders for a person during a meeting, once they give it leave to.
pub struct ShopperEndpoint;

impl Endpoint for ShopperEndpoint {
    const ENDPOINT_ID: &'static str = "ShopperEndpoint";
    const PREFIX: &'static str = "/shopper";

    fn acl() -> Acl {
        Acl::Authenticated
    }

    fn routes() -> Routes<ShopperEndpoint> {
        Routes::new()
            .post("/{meeting}/leave", ask_to_order)
            .post("/orders/{code}", order_for_caller)
            .get("/orders/{code}/counts", counts_of_caller)
    }
}

// docs:start acting-change-ask
/// Asks to change what the person may at the orders service of the shop, and nowhere else.
async fn ask_to_order(request: &Request, (): ()) -> Result<String, HttpProblem> {
    let terms = LeaveTerms::changing([("shop", "orders")], request.path("meeting"))
        .lasts(Duration::of_seconds(600));
    let asked = leaves(request)?.ask(terms).await;
    Ok(asked.map_err(refused)?.code)
}

/// Orders for the person who gave the leave, at the route the orders service marked.
async fn order_for_caller(request: &Request, item: String) -> Result<String, HttpProblem> {
    let leave = given_by_caller(request).await?;
    let orders = leaves(request)?.acting(&leave).service_in("shop", "orders");
    match orders.post("/customer/orders", &item).await {
        Ok(order) => Ok(order),
        // The leave has ended: no token was given under it, and nothing was sent.
        Err(ServiceError::Refused(refusal)) => Err(refused(refusal.into())),
        Err(e) => Err(HttpProblem::new(502, e.to_string())),
    }
}

/// How often each service the leave names did what was asked under it, and refused.
async fn counts_of_caller(request: &Request) -> Result<String, HttpProblem> {
    let leave = given_by_caller(request).await?;
    let counts = leaves(request)?.changes(&leave).await.map_err(refused)?;
    let said = counts
        .iter()
        .map(|c| format!("{}: {} done, {} refused", c.service, c.answered, c.refused));
    Ok(said.collect::<Vec<_>>().join("\n"))
}
// docs:end acting-change-ask

/// Asks for a leave. The person is shown the code, and answers it.
async fn ask(request: &Request, reference: String) -> Result<String, HttpProblem> {
    let asked = leaves(request)?.ask(LeaveTerms::new(reference)).await;
    Ok(json!({ "code": asked.map_err(refused)?.code }).to_string())
}

/// Asks to change what the person may at one service, and nowhere else.
async fn ask_to_change(request: &Request, reference: String) -> Result<String, HttpProblem> {
    let query = |name: &str| {
        let missing = || HttpProblem::new(400, format!("the query names no '{name}'"));
        request.query(name).ok_or_else(missing)
    };
    let at = ServiceRef::new(query("project")?, query("service")?);
    let terms = LeaveTerms::changing([at], reference);
    let asked = leaves(request)?.ask(terms).await;
    Ok(json!({ "code": asked.map_err(refused)?.code }).to_string())
}

/// What became of the request.
async fn outcome(request: &Request) -> Result<String, HttpProblem> {
    let outcome = leaves(request)?.outcome(request.path("code")).await;
    let ungiven = |state: &str| json!({ "state": state, "allows": null, "services": [] });
    let said = match outcome.map_err(refused)? {
        LeaveOutcome::Open => ungiven("open"),
        LeaveOutcome::Declined => ungiven("declined"),
        LeaveOutcome::Lapsed => ungiven("lapsed"),
        LeaveOutcome::Given {
            leave,
            person,
            bound,
            allows,
            services,
        } => json!({
            "state": "given",
            "leave": leave,
            "person": person.subject,
            "boundMillis": bound.epoch_millis(),
            "allows": allows,
            "services": named(&services),
        }),
    };
    Ok(said.to_string())
}

/// Calls another service as the person who gave the leave: the client takes a token under it and
/// sends it.
async fn call(request: &Request, (): ()) -> Result<String, HttpProblem> {
    let service = request.query("service").unwrap_or("orders");
    let path = request.query("path").unwrap_or("/orders");
    let acting = leaves(request)?.acting(request.path("leave"));
    match acting.service(service).get_text(path).await {
        Ok(answer) => Ok(answer),
        // No token was given under the leave, and nothing was sent.
        Err(ServiceError::Refused(refusal)) => Err(refused(refusal.into())),
        Err(e) => Err(HttpProblem::new(502, e.to_string())),
    }
}

/// Changes something at another service as the person who gave the leave.
async fn change(request: &Request, (): ()) -> Result<String, HttpProblem> {
    let service = request.query("service").unwrap_or("orders");
    let path = request.query("path").unwrap_or("/orders");
    let acting = leaves(request)?.acting(request.path("leave"));
    let sent = acting.service(service);
    match sent.request("POST", path, RequestOptions::default()).await {
        Ok(answer) => Ok(String::from_utf8_lossy(&answer.body).into_owned()),
        Err(ServiceError::Refused(refusal)) => Err(refused(refusal.into())),
        Err(e) => Err(HttpProblem::new(502, e.to_string())),
    }
}

/// How often each service the leave names answered and refused a change under it.
async fn changes(request: &Request) -> Result<String, HttpProblem> {
    let counts = leaves(request)?.changes(request.path("leave")).await;
    let said: Vec<Value> = counts
        .map_err(refused)?
        .iter()
        .map(|c| {
            json!({
                "service": c.service.to_string(),
                "answered": c.answered,
                "refused": c.refused,
            })
        })
        .collect();
    Ok(Value::from(said).to_string())
}

/// Ends the leave: no token is given under it from now on.
async fn end(request: &Request, (): ()) -> Result<String, HttpProblem> {
    let ended = leaves(request)?.end(request.path("leave")).await;
    ended.map(|()| "ended".to_string()).map_err(refused)
}

async fn token(request: &Request, (): ()) -> Result<String, HttpProblem> {
    let token = leaves(request)?.token(request.path("leave")).await;
    Ok(json!({ "token": token.map_err(refused)?.value }).to_string())
}

/// The routes, added to the endpoint's.
pub fn private(routes: Routes<PrivateEndpoint>) -> Routes<PrivateEndpoint> {
    orders(routes)
        .get("/acting", who_and_where)
        // Opened by a leave that allows changes here, because it is marked; the other is not.
        .post("/changes", async |_: &Request, (): ()| {
            Ok("changed".to_string())
        })
        .changing_for_person()
        .post("/settings", async |_: &Request, (): ()| {
            Ok("set".to_string())
        })
        .post("/leaves", ask)
        .post("/leaves/changing", ask_to_change)
        .get("/leaves/requests/{code}", outcome)
        .post("/leaves/{leave}/token", token)
        .post("/leaves/{leave}/call", call)
        .post("/leaves/{leave}/change", change)
        .get("/leaves/{leave}/changes", changes)
        .post("/leaves/{leave}/end", end)
}
