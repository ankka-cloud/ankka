//! Acting for a person: the routes of the reference's `/private` endpoint that read the service
//! acting for the principal, say what a leave opens, and ask for a leave and call under one.

use ankka::prelude::*;
use ankka::serde_json::json;

use crate::conformance::{Conformance, PrivateEndpoint};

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

// docs:start acting-leaves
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

/// Asks for a leave. The person is shown the code, and answers it.
async fn ask(request: &Request, reference: String) -> Result<String, HttpProblem> {
    let asked = leaves(request)?.ask(LeaveTerms::new(reference)).await;
    Ok(json!({ "code": asked.map_err(refused)?.code }).to_string())
}

/// What became of the request.
async fn outcome(request: &Request) -> Result<String, HttpProblem> {
    let outcome = leaves(request)?.outcome(request.path("code")).await;
    let said = match outcome.map_err(refused)? {
        LeaveOutcome::Open => json!({ "state": "open" }),
        LeaveOutcome::Declined => json!({ "state": "declined" }),
        LeaveOutcome::Lapsed => json!({ "state": "lapsed" }),
        LeaveOutcome::Given {
            leave,
            person,
            bound,
        } => json!({
            "state": "given",
            "leave": leave,
            "person": person.subject,
            "boundMillis": bound.epoch_millis(),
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

/// Ends the leave: no token is given under it from now on.
async fn end(request: &Request, (): ()) -> Result<String, HttpProblem> {
    let ended = leaves(request)?.end(request.path("leave")).await;
    ended.map(|()| "ended".to_string()).map_err(refused)
}
// docs:end acting-leaves

async fn token(request: &Request, (): ()) -> Result<String, HttpProblem> {
    let token = leaves(request)?.token(request.path("leave")).await;
    Ok(json!({ "token": token.map_err(refused)?.value }).to_string())
}

/// The routes, added to the endpoint's.
pub fn private(routes: Routes<PrivateEndpoint>) -> Routes<PrivateEndpoint> {
    orders(routes)
        .get("/acting", who)
        .post("/leaves", ask)
        .get("/leaves/requests/{code}", outcome)
        .post("/leaves/{leave}/token", token)
        .post("/leaves/{leave}/call", call)
        .post("/leaves/{leave}/end", end)
}
