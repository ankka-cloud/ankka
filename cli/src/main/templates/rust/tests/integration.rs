//! The whole service beside the real sidecar: this process, Postgres and the sidecar in Docker, and an
//! HTTP client for the routes. Seconds, not milliseconds. The sidecar is the one published with the
//! crate's version, pulled on first use; `ANKKA_SIDECAR_IMAGE` names another.
#![cfg(feature = "slow")]

use ankka::testkit::{AnkkaTestKit, Process};

use {{module_snake}}::domain::{AddItem, Item};
use {{module_snake}}::item_rows::ItemRow;

#[test]
fn an_item_survives_a_restart_and_is_listed() {
    let mut kit = AnkkaTestKit::start(Process::of({{module_snake}}::build)).unwrap();
    let widget = AddItem {
        name: "Widget".into(),
        count: 2,
    };
    let added = kit.http().post("/items/i1").json(&widget).send().unwrap();
    assert!(added.status < 300, "{}", added.text());
    // A new sidecar, the same database: the state is durable, not cached.
    kit.restart().unwrap();
    let item: Item = kit.http().get("/items/i1").send().unwrap().json().unwrap();
    assert_eq!((item.name.as_str(), item.count), ("Widget", 2));

    // A view is eventually consistent: retry until the row is there.
    let expected = vec![ItemRow {
        id: "i1".into(),
        name: "Widget".into(),
        count: 2,
    }];
    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(20);
    loop {
        let rows: Vec<ItemRow> = kit.http().get("/items/").send().unwrap().json().unwrap();
        if rows == expected || std::time::Instant::now() > deadline {
            assert_eq!(rows, expected);
            break;
        }
        std::thread::sleep(std::time::Duration::from_millis(200));
    }
}
