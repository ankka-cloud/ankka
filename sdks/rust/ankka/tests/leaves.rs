//! Acting for a person with their leave (protocol 1.25), in a unit test: what each call answers,
//! the token a call to another service carries, and what is refused.

use ankka::components::{Acting, Caller, Principal};
use ankka::effects::ErrorCode;
use ankka::prelude::*;
use ankka::testkit::{EndpointTestKit, ScriptedLeaves, ScriptedServices, block_on, with_leaves};
use ankka::{Leaves, RequestOptions, ServiceError};

fn leaves() -> Leaves {
    Leaves::default()
}

fn refused(error: LeaveError) -> (ErrorCode, String) {
    match error {
        LeaveError::Refused(refusal) => (refusal.code, refusal.message),
        other => panic!("{other:?}"),
    }
}

#[test]
fn a_leave_is_asked_for_given_used_and_ended() {
    let people = ScriptedLeaves::new();
    with_leaves(&people, || {
        block_on(async {
            let terms = LeaveTerms::new("m-42")
                .organizations(["acme"])
                .lasts(Duration::of_seconds(60));
            let asked = leaves().ask(terms).await.unwrap();
            let sent = people.asked().remove(0);
            assert_eq!(
                (sent.reference.as_str(), sent.allows.as_str()),
                ("m-42", "read")
            );
            assert_eq!(sent.organizations, ["acme"]);
            assert_eq!(sent.lasts_seconds, Some(60));
            assert_eq!(leaves().outcome(&asked.code).await, Ok(LeaveOutcome::Open));

            let given = people.give(&asked.code, "ada");
            let Ok(LeaveOutcome::Given { leave, person, .. }) = leaves().outcome(&asked.code).await
            else {
                panic!("given")
            };
            assert_eq!((&leave, person.subject.as_str()), (&given, "ada"));

            let token = leaves().token(&leave).await.unwrap();
            assert_eq!(token.value, "token-under-leave-1");
            assert!(!format!("{token:?}").contains(&token.value), "{token:?}");

            leaves().end(&leave).await.unwrap();
            leaves().end(&leave).await.unwrap();
            assert!(!people.stands(&leave));
            assert_eq!(
                refused(leaves().token(&leave).await.unwrap_err()),
                (
                    ErrorCode::Conflict,
                    "the leave was ended by the service".to_string()
                )
            );
        })
    });
}

#[test]
fn a_leave_nobody_gives_is_declined_or_lapses() {
    let people = ScriptedLeaves::new();
    with_leaves(&people, || {
        block_on(async {
            let first = leaves().ask(LeaveTerms::new("m-1")).await.unwrap().code;
            let second = leaves().ask(LeaveTerms::new("m-2")).await.unwrap().code;
            people.decline(&first);
            people.lapse(&second);
            assert_eq!(leaves().outcome(&first).await, Ok(LeaveOutcome::Declined));
            assert_eq!(leaves().outcome(&second).await, Ok(LeaveOutcome::Lapsed));
            let (code, _) = refused(leaves().outcome("nothing").await.unwrap_err());
            assert_eq!(code, ErrorCode::NotFound);
        })
    });
}

#[test]
fn no_organization_named_is_not_every_organization() {
    let people = ScriptedLeaves::new();
    with_leaves(&people, || {
        let terms = LeaveTerms::new("m-42").organizations(Vec::<String>::new());
        let (code, _) = refused(block_on(leaves().ask(terms)).unwrap_err());
        assert_eq!(code, ErrorCode::BadRequest);
    });
    assert!(people.asked().is_empty(), "nothing was asked for");
}

#[test]
fn a_call_under_a_leave_carries_its_token_over_any_authorization_given() {
    let people = ScriptedLeaves::new();
    let leave = people.given("ada", "m-42");
    let services = ScriptedServices::new();
    services.answer("orders", |_| ScriptedServices::text("ada's"));
    services.answer("shop/orders", |_| ScriptedServices::text("ada's"));
    with_leaves(&people, || {
        services.run(|| {
            block_on(async {
                let acting = leaves().acting(&leave);
                assert_eq!(
                    acting.service("orders").get_text("/orders").await.unwrap(),
                    "ada's"
                );
                let options = RequestOptions {
                    headers: vec![
                        ("authorization".into(), "Bearer mine".into()),
                        ("X-Trace".into(), "t1".into()),
                    ],
                    ..Default::default()
                };
                let elsewhere = acting.service_in("shop", "orders");
                elsewhere.request("GET", "/orders", options).await.unwrap();

                people.end(&leave);
                let ended = acting.service("orders").get_text("/orders").await;
                let Err(ServiceError::Refused(refusal)) = ended else {
                    panic!("{ended:?}")
                };
                assert_eq!(
                    (refusal.code, refusal.message.as_str()),
                    (ErrorCode::Conflict, "the leave was ended by the person")
                );
            })
        })
    });
    let asked = services.requests();
    assert_eq!(asked.len(), 2, "nothing is sent without a token");
    let pair = |name: &str, value: &str| (name.to_string(), value.to_string());
    let bearer = pair("Authorization", "Bearer token-under-leave-1");
    assert_eq!(asked[1].headers, [pair("X-Trace", "t1"), bearer.clone()]);
    assert_eq!(asked[0].headers, [bearer]);
    assert_eq!(asked[1].project.as_deref(), Some("shop"));
}

#[test]
fn the_control_plane_is_read_under_a_leave_and_its_reads_are_counted() {
    let people = ScriptedLeaves::new();
    let leave = people.given("ada", "m-42");
    people
        .control_plane("/projects/shop", ScriptedServices::json(r#"{"id":"shop"}"#))
        .control_plane(
            "/projects/other?all=true",
            ScriptedServices::status(403, "text/plain", "not yours"),
        );
    with_leaves(&people, || {
        block_on(async {
            let plane = leaves().acting(&leave).control_plane();
            let shop = plane.get("/projects/shop").await.unwrap();
            assert_eq!((shop.status, shop.text()), (200, Ok(r#"{"id":"shop"}"#)));
            // The control plane's refusal of the person is its answer.
            let other = plane.get("/projects/other?all=true").await.unwrap();
            assert_eq!(other.status, 403);
            let reads: Vec<(String, i64, i64)> = leaves()
                .reads(&leave)
                .await
                .unwrap()
                .into_iter()
                .map(|r| (r.reading, r.answered, r.refused))
                .collect();
            assert_eq!(
                reads,
                [
                    ("GET /projects/other".to_string(), 0, 1),
                    ("GET /projects/shop".to_string(), 1, 0)
                ]
            );
        })
    });
}

#[test]
fn a_control_plane_that_does_not_answer_is_an_error_of_its_own() {
    let people = ScriptedLeaves::new();
    let leave = people.given("ada", "m-42");
    with_leaves(&people, || {
        people.refuse(ErrorCode::Unavailable, "no control plane");
        assert_eq!(
            block_on(leaves().token(&leave)),
            Err(LeaveError::Unavailable("no control plane".into()))
        );
        // Once refused, the next is answered.
        assert!(block_on(leaves().token(&leave)).is_ok());
    });
    // A test that gave no leaves is told how to.
    let Err(LeaveError::Unavailable(none)) = block_on(leaves().ask(LeaveTerms::new("m-42"))) else {
        panic!("unavailable")
    };
    assert!(none.contains("ankka::testkit::with_leaves"), "{none}");
}

struct Desk;

impl Endpoint for Desk {
    const ENDPOINT_ID: &'static str = "Desk";
    const PREFIX: &'static str = "/desk";

    fn acl() -> Acl {
        Acl::Authenticated
    }

    fn routes() -> Routes<Desk> {
        Routes::new().get("/who", async |r: &Request| {
            let person = r.principal();
            let acting = person.and_then(|p| p.acting());
            Ok(format!(
                "{:?} {:?} {:?}",
                person.map(|p| p.subject.as_str()),
                acting.map(|a| (a.service.as_str(), a.read_only())),
                r.caller()
            ))
        })
    }
}

#[test]
fn a_unit_test_says_who_a_request_is_from() {
    let kit = EndpointTestKit::<Desk>::new();
    let ada = Principal::new("ada").with_acting(Acting::reading("meetings", "smith", "m-42"));
    let smith = Caller::Service {
        project: "meetings".into(),
        name: "smith".into(),
    };
    let expected = format!("Some(\"ada\") Some((\"smith\", true)) {smith:?}");
    let answered = kit
        .request("GET", "/desk/who")
        .principal(ada)
        .caller(smith)
        .send();
    assert_eq!(answered.text(), expected);
    let nobody = kit.get("/desk/who").text();
    assert!(nobody.starts_with("None None"), "{nobody}");
}
