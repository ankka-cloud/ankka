//! What only a service hosted as a process does, through the real sidecar: the samples of
//! `src/process_samples.rs`, as a caller sees them. Needs Docker and the sidecar's image
//! (`--features slow`). Sockets and watches are the conformance suite's.
#![cfg(all(feature = "slow", feature = "process"))]

use ankka::serde_json::{Value, json};
use ankka::testkit::{AnkkaTestKit, Http, Process};
use shopping_cart::domain::LineItem;
use shopping_cart::process_samples;
use shopping_cart::transfer::QuoteRequest;

/// The names and the data of a server-sent event stream, read to its end.
fn events(http: &Http, path: &str) -> Vec<(String, Value)> {
    let answered = http.get(path).send().unwrap();
    assert_eq!(answered.status, 200, "{}", answered.text());
    let text = answered.text();
    let records = text.split("\n\n").filter_map(|record| {
        let field = |name: &str| record.lines().find_map(|l| l.strip_prefix(name));
        let data = ankka::serde_json::from_str(field("data:")?.trim()).expect("JSON");
        Some((field("event:").unwrap_or_default().trim().to_string(), data))
    });
    records.collect()
}

fn until<T>(what: &str, mut look: impl FnMut() -> Option<T>) -> T {
    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(30);
    loop {
        if let Some(found) = look() {
            return found;
        }
        assert!(std::time::Instant::now() < deadline, "{what}");
        std::thread::sleep(std::time::Duration::from_millis(200));
    }
}

#[test]
fn streams_waits_and_fans_out_through_the_sidecar() {
    let kit = AnkkaTestKit::start(Process::of(process_samples::build)).unwrap();
    let http = kit.http();
    let streamed = events(http, "/samples/stream?q=pen&count=3");
    let texts: Vec<&str> = streamed.iter().filter_map(|(_, d)| d.as_str()).collect();
    assert_eq!(texts, ["pen-1", "pen-2", "pen-3"]);

    for (cart, quantity) in [("a", 1), ("b", 2)] {
        let item = LineItem {
            product_id: "p1".into(),
            name: "Pen".into(),
            quantity,
        };
        let added = http.post(&format!("/carts/{cart}/items")).json(&item);
        assert_eq!(added.send().unwrap().status, 204);
    }
    let totals = http.post("/samples/totals").json(&["a", "b"]).send();
    assert_eq!(
        totals.unwrap().json::<Value>().unwrap(),
        json!({"a": 1, "b": 2})
    );

    let quoted = http.post("/quotes/q1").json(&QuoteRequest { amount: 100 });
    assert_eq!(quoted.send().unwrap().status, 200);
    let ended = events(http, "/samples/quotes/q1/events");
    let quote = json!({"amount": 100, "rate": 3, "total": 103});
    assert_eq!(ended, [("ended".to_string(), quote)]);

    // Larger than a module may keep, copied a part at a time.
    let film: Vec<u8> = (0..8_000_000u32).map(|n| (n % 251) as u8).collect();
    let storage = kit.storage();
    storage.put(None, "film.mp4", &film, "video/mp4").unwrap();
    let copied = http.post("/samples/copies").send().unwrap();
    assert_eq!((copied.status, copied.text()), (200, "8000000".into()));
    let (content_type, copy) = storage.get(None, "copies/film.mp4").unwrap();
    assert!(content_type == "video/mp4" && copy == film);
}

// docs:start scripted-sidecar
#[test]
fn an_approval_is_decided_through_the_sidecar() {
    // The sidecar's model, scripted: turns consumed in order, across every session.
    let script = json!([
        {"text": "Hello, how can I help?"},
        {"tool": "issue_refund", "arguments": {"order": "o-7", "amount": 12}},
        {"text": "Refunded 12 on o-7."},
        {"tool": "issue_refund", "arguments": {"order": "o-7", "amount": 12}},
        {"tool": "restart_service", "arguments": {"service": "checkout"}},
        {"tool": "complete_task", "arguments": {"result": "checkout restarted"}},
    ]);
    let env = vec![("ANKKA_MODEL_SCRIPT".to_string(), script.to_string())];
    let kit = AnkkaTestKit::start_with(Process::of(process_samples::build), env).unwrap();
    // docs:end scripted-sidecar
    let http = kit.http();
    let written = http.post("/samples/written/s-0").text("hello").send();
    assert_eq!(written.unwrap().text(), "Hello, how can I help?");
    let decided = http.post("/samples/ask-and-decide").send().unwrap();
    assert_eq!(
        decided.text(),
        "Refunded 12 on o-7.",
        "{}",
        kit.runtime_logs()
    );

    // A streamed turn that waits ends with the requests.
    let chat = events(http, "/samples/chat/s-1");
    let (name, requests) = chat.last().unwrap();
    assert_eq!(name, "approval", "{chat:?}");
    assert_eq!(requests[0]["tool"], "issue_refund");
    assert_eq!(requests[0]["arguments"]["amount"], 12);

    // An autonomous agent's restart waits, is approved, and its task goes on.
    let run = http
        .post("/samples/operator/ops-1/run")
        .text("Restart checkout");
    let task = run.send().unwrap().text();
    until("the restart is approved", || {
        let approved = http.post("/samples/operator/ops-1/approve").send().unwrap();
        (approved.status == 204).then_some(())
    });
    let record: Value = until("the task ends", || {
        let read = http.get(&format!("/samples/operator/tasks/{task}")).send();
        let record: Value = read.unwrap().json().ok()?;
        (!record["result"].is_null()).then_some(record)
    });
    assert!(
        record["result"].to_string().contains("checkout restarted"),
        "{record}"
    );
}
