//! Acting for a person: the reference's routes with a scripted person, and, with the runtime image
//! (`--features slow`, Docker), the kit as a person and as an acting service: the Rust row of "the
//! test kit is a person and an acting service in every language" in features/leaves/local.feature.

use ankka::prelude::*;
use ankka::testkit::{EndpointTestKit, ScriptedLeaves, ScriptedServices, with_leaves};
use shopping_cart::acting::MeetingsEndpoint;
use shopping_cart::conformance::PrivateEndpoint;

#[test]
fn a_leave_is_asked_for_given_called_under_and_ended() {
    let people = ScriptedLeaves::new();
    let services = ScriptedServices::new();
    services.answer("orders", |_| ScriptedServices::text("ada's orders"));
    let kit = EndpointTestKit::<PrivateEndpoint>::new();
    let post = |path: &str| kit.request("POST", path).send();
    with_leaves(&people, || {
        services.run(|| {
            let asked = kit.request("POST", "/private/leaves").text("m-42").send();
            assert_eq!(asked.text(), r#"{"code":"code-1"}"#);
            let outcome = || kit.get("/private/leaves/requests/code-1").text();
            assert_eq!(outcome(), r#"{"state":"open"}"#);
            let leave = people.give("code-1", "ada");
            assert!(outcome().contains(r#""person":"ada""#), "{}", outcome());
            let call = format!("/private/leaves/{leave}/call");
            assert_eq!(post(&call).text(), "ada's orders");
            assert_eq!(
                post(&format!("/private/leaves/{leave}/end")).text(),
                "ended"
            );
            let refused = post(&call);
            assert_eq!(
                (refused.status, refused.text().as_str()),
                (409, "the leave was ended by the service")
            );
        })
    });
}

#[test]
fn an_assistant_reads_for_the_person_who_gave_the_leave_and_for_nobody_else() {
    let people = ScriptedLeaves::new();
    let services = ScriptedServices::new();
    services.answer("orders", |_| ScriptedServices::text("ada's orders"));
    let kit = EndpointTestKit::<MeetingsEndpoint>::new();
    with_leaves(&people, || {
        services.run(|| {
            let send = |who: &str, method: &str, path: &str| {
                let request = kit.request(method, path);
                let answer = request.principal(Principal::new(who)).send();
                (answer.status, answer.text())
            };
            let (_, code) = send("ada", "POST", "/meetings/meeting-42/leave");
            let became = format!("/meetings/leaves/{code}");
            assert_eq!(send("ada", "GET", &became).1, "not answered yet");
            people.give(&code, "ada");
            assert_eq!(send("ada", "GET", &became).1, "given");

            // Another person who learned the code reads nothing of hers, and ends nothing.
            let orders = format!("/meetings/orders/{code}");
            let end = format!("/meetings/leaves/{code}/end");
            assert_eq!(send("bob", "GET", &orders).0, 403);
            assert_eq!(send("bob", "POST", &end).0, 403);
            assert_eq!(send("ada", "GET", &orders).1, "ada's orders");
            assert_eq!(send("ada", "POST", &end).1, "ended");
            let refused = (409, "the leave was ended by the service".to_string());
            assert_eq!(send("ada", "GET", &orders), refused);
        })
    });
}

#[cfg(feature = "slow")]
mod slow {
    use ankka::serde_json::{Value, json};
    use ankka::testkit::{AnkkaTestKit, Process, TestResponse};
    use shopping_cart::conformance::{Conformance, PrivateEndpoint};

    fn json_of(response: TestResponse) -> Value {
        assert_eq!(response.status, 200, "{}", response.text());
        ankka::serde_json::from_str(&response.text()).unwrap()
    }

    fn build() -> ankka::Service {
        ankka::Service::new("acting")
            .register(Conformance)
            .endpoint(PrivateEndpoint)
    }

    // docs:start acting-kit
    #[test]
    fn the_test_kit_is_a_person_and_an_acting_service_in_every_language() {
        let kit = AnkkaTestKit::start(Process::of(build)).unwrap();
        let person = kit.person_header("ada");
        let acting = kit.acting_header("ada", "meetings", "smith", "meeting-42");
        let send = |method: &str, path: &str, header: &(String, String)| {
            let request = kit.http().request(method, path);
            request.header(&header.0, &header.1).send().unwrap()
        };

        // The person themselves.
        let who = json_of(send("GET", "/private/acting", &person));
        assert_eq!(who, json!({ "subject": "ada", "acting": null }));
        assert_eq!(send("GET", "/private/mine", &person).status, 200);

        // A service acting for them, under a read-only leave: what the marks say is applied.
        let who = json_of(send("GET", "/private/acting", &acting));
        assert_eq!(who["subject"], "ada");
        assert_eq!(who["acting"]["service"], "smith");
        assert_eq!(send("GET", "/private/mine", &acting).status, 403);
        assert_eq!(send("POST", "/private/orders", &acting).status, 403);
        assert_eq!(send("POST", "/private/orders/search", &acting).status, 200);

        // The service asks for a leave, and the test answers for the person asked.
        let ask = |reference: &str| {
            let request = kit.http().post("/private/leaves");
            let asked = request.header(&person.0, &person.1).text(reference).send();
            assert_eq!(asked.unwrap().status, 200);
            let asked = kit.leaves().next().unwrap();
            assert_eq!(asked.reference, reference);
            asked.code
        };
        let given = ask("meeting-42");
        let leave = kit.leaves().give(&given, "ada").unwrap();
        let outcome = |code: &str| {
            let path = format!("/private/leaves/requests/{code}");
            json_of(send("GET", &path, &person))
        };
        assert_eq!(outcome(&given)["leave"], leave.as_str());

        let declined = ask("meeting-43");
        kit.leaves().decline(&declined).unwrap();
        assert_eq!(outcome(&declined)["state"], "declined");

        // Ended by the person: no token is given under it. One taken before serves out its life.
        let token = format!("/private/leaves/{leave}/token");
        kit.leaves().end(&leave).unwrap();
        assert_eq!(send("POST", &token, &person).status, 409);
    }
    // docs:end acting-kit
}
