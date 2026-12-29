//! Acting for a person: the reference's routes with a scripted person, and, with the runtime image
//! (`--features slow`, Docker), the kit as a person and as an acting service: the Rust row of "the
//! test kit is a person and an acting service in every language" in features/leaves/local.feature.

use ankka::prelude::*;
use ankka::testkit::{EndpointTestKit, ScriptedLeaves, ScriptedServices, with_leaves};
use shopping_cart::acting::{MeetingsEndpoint, ShopperEndpoint};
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
            assert_eq!(outcome(), r#"{"allows":null,"services":[],"state":"open"}"#);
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

#[test]
fn a_leave_that_allows_changes_is_asked_for_called_under_and_counted() {
    let people = ScriptedLeaves::new();
    let services = ScriptedServices::new();
    services.answer("orders", |_| ScriptedServices::text("done"));
    let kit = EndpointTestKit::<PrivateEndpoint>::new();
    with_leaves(&people, || {
        services.run(|| {
            let ask = kit.request("POST", "/private/leaves/changing");
            let ask = ask.query("project", "shop").query("service", "orders");
            let asked = ask.text("m-42").send();
            assert_eq!(asked.text(), r#"{"code":"code-1"}"#);
            let leave = people.give("code-1", "ada");
            let outcome = kit.get("/private/leaves/requests/code-1").text();
            assert!(
                outcome.contains(r#""allows":"change""#)
                    && outcome.contains(r#""services":["shop/orders"]"#),
                "{outcome}"
            );
            let change = kit.request("POST", &format!("/private/leaves/{leave}/change"));
            let change = change.query("service", "orders").query("path", "/changes");
            assert_eq!(change.send().text(), "done");
            people.changes(&leave, ("shop", "orders"), 1, 0);
            assert_eq!(
                kit.get(&format!("/private/leaves/{leave}/changes")).text(),
                r#"[{"answered":1,"refused":0,"service":"shop/orders"}]"#
            );
            let read_only = people.given("ada", "m-43");
            let refused = kit.get(&format!("/private/leaves/{read_only}/changes"));
            assert_eq!(
                (refused.status, refused.text().as_str()),
                (409, "no such leave")
            );
        })
    });
    let sent = services.requests().remove(0);
    assert_eq!(
        (sent.method.as_str(), sent.path.as_str(), sent.body),
        ("POST", "/changes", Vec::new())
    );
}

#[test]
fn an_assistant_orders_for_the_person_who_gave_the_leave_and_for_nobody_else() {
    let people = ScriptedLeaves::new();
    let services = ScriptedServices::new();
    services.answer("shop/orders", |_| ScriptedServices::text("ada-book"));
    let kit = EndpointTestKit::<ShopperEndpoint>::new();
    with_leaves(&people, || {
        services.run(|| {
            let send = |who: &str, method: &str, path: &str, body: &str| {
                let request = kit.request(method, path).text(body);
                let answer = request.principal(Principal::new(who)).send();
                (answer.status, answer.text())
            };
            let (_, code) = send("ada", "POST", "/shopper/meeting-42/leave", "");
            let leave = people.give(&code, "ada");
            let order = format!("/shopper/orders/{code}");
            assert_eq!(send("bob", "POST", &order, "book").0, 403);
            assert_eq!(
                send("ada", "POST", &order, "book"),
                (200, "ada-book".to_string())
            );
            people.changes(&leave, ("shop", "orders"), 1, 0);
            assert_eq!(
                send("ada", "GET", &format!("{order}/counts"), "").1,
                "shop/orders: 1 done, 0 refused"
            );
            people.end(&leave);
            let refused = (409, "the leave was ended by the person".to_string());
            assert_eq!(send("ada", "POST", &order, "pen"), refused);
        })
    });
    assert_eq!(services.requests().len(), 1);
}

#[cfg(feature = "slow")]
mod slow {
    use ankka::serde_json::{Value, json};
    use ankka::testkit::{AnkkaTestKit, Process, TestResponse};
    use shopping_cart::acting::CustomerOrdersEndpoint;
    use shopping_cart::conformance::{Conformance, PrivateEndpoint};
    use shopping_cart::orders::OrderEntity;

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

    fn orders() -> ankka::Service {
        ankka::Service::new("orders")
            .register(OrderEntity)
            .endpoint(CustomerOrdersEndpoint)
    }

    // docs:start acting-change-test
    #[test]
    fn a_service_orders_for_a_person_where_their_leave_names_this_service() {
        let kit = AnkkaTestKit::start(Process::of(orders)).unwrap();
        let assistant = || kit.acting_header("ada", "support", "assistant", "meeting-42");
        let order = |header: &(String, String)| {
            let request = kit.http().post("/customer/orders").text("book");
            request.header(&header.0, &header.1).send().unwrap()
        };

        // Another service is named, so nothing of this one is opened.
        let elsewhere = assistant().changes_at([("shop", "stock")]);
        let refused = order(&elsewhere);
        assert_eq!(refused.status, 403);
        assert!(
            refused
                .text()
                .contains("the leave does not name this service")
        );

        // This one is, and its route is marked.
        let here = assistant().changes_at([kit.service_ref()]);
        assert_eq!(order(&here).text(), "ada-book");
    }
    // docs:end acting-change-test

    #[test]
    fn a_leave_that_allows_changes_opens_what_is_marked_and_is_given_declined_and_ended() {
        let kit = AnkkaTestKit::start(Process::of(build)).unwrap();
        let person = kit.person_header("ada");
        let reading = kit.acting_header("ada", "meetings", "smith", "meeting-42");
        let here = reading.clone().changes_at([kit.service_ref()]);
        let send = |method: &str, path: &str, header: &(String, String)| {
            let request = kit.http().request(method, path);
            request.header(&header.0, &header.1).send().unwrap()
        };
        let refused = |answer: TestResponse, why: &str| {
            assert_eq!(answer.status, 403, "{}", answer.text());
            assert!(answer.text().contains(why), "{}", answer.text());
        };

        assert_eq!(send("POST", "/private/changes", &here).text(), "changed");
        assert_eq!(send("POST", "/private/changes", &person).text(), "changed");
        refused(
            send("POST", "/private/settings", &here),
            "this route is not marked as changing for a person",
        );
        refused(
            send("POST", "/private/changes", &reading),
            "the leave is read only",
        );
        let who = json_of(send("GET", "/private/acting", &here));
        assert_eq!(who["acting"]["allowsChanges"], true);
        assert_eq!(who["acting"]["services"], json!(["local/ankka-test"]));
        let who = json_of(send("GET", "/private/acting", &reading));
        assert_eq!(who["acting"]["allowsChanges"], false);
        assert_eq!(who["acting"]["services"], json!([]));

        // Asked for by the service, answered by the test.
        let ask = |reference: &str| {
            let path = "/private/leaves/changing?project=local&service=ankka-test";
            let request = kit.http().post(path).header(&person.0, &person.1);
            assert_eq!(request.text(reference).send().unwrap().status, 200);
            let asked = kit.leaves().next().unwrap();
            assert_eq!(
                (asked.reference.as_str(), asked.allows.as_str()),
                (reference, "change")
            );
            assert_eq!(asked.services, [kit.service_ref()]);
            asked.code
        };
        let given = ask("meeting-42");
        let leave = kit.leaves().give(&given, "ada").unwrap();
        let outcome = |code: &str| {
            let path = format!("/private/leaves/requests/{code}");
            json_of(send("GET", &path, &person))
        };
        let said = outcome(&given);
        assert_eq!(said["leave"], leave.as_str());
        assert_eq!(said["allows"], "change");
        assert_eq!(said["services"], json!(["local/ankka-test"]));
        let counts = json_of(send(
            "GET",
            &format!("/private/leaves/{leave}/changes"),
            &person,
        ));
        assert_eq!(
            counts,
            json!([{ "service": "local/ankka-test", "answered": 0, "refused": 0 }])
        );

        let declined = ask("meeting-43");
        kit.leaves().decline(&declined).unwrap();
        assert_eq!(outcome(&declined)["state"], "declined");

        let token = format!("/private/leaves/{leave}/token");
        kit.leaves().end(&leave).unwrap();
        assert_eq!(send("POST", &token, &person).status, 409);
    }

    #[test]
    fn a_kit_told_its_name_is_the_service_a_leave_names_by_it() {
        let env = [
            ("ANKKA_SERVICE_PROJECT", "shop"),
            ("ANKKA_SERVICE_NAME", "orders"),
        ];
        let env = env.map(|(k, v)| (k.to_string(), v.to_string())).to_vec();
        let kit = AnkkaTestKit::start_with(Process::of(orders), env).unwrap();
        assert_eq!(kit.service_ref(), ("shop", "orders").into());
        let named = kit
            .acting_header("ada", "support", "assistant", "meeting-42")
            .changes_at([("shop", "orders")]);
        let request = kit.http().post("/customer/orders").text("book");
        let answered = request.header(&named.0, &named.1).send().unwrap();
        assert_eq!(answered.text(), "ada-book");
    }
}
