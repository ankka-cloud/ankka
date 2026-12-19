//! The entity, the view and the API with nothing running: milliseconds. Inputs, events, state and
//! replies still round-trip through the codecs, so a shape the codec cannot express fails here
//! rather than on first deployment. `integration.rs` runs the service beside the real sidecar.

use ankka::prelude::*;
use ankka::testkit::{EndpointTestKit, EventSourcedTestKit, ViewTestKit};

use {{module_snake}}::api::ItemApi;
use {{module_snake}}::domain::{AddItem, Item, ItemEvent, RemoveItem};
use {{module_snake}}::item_entity::ItemEntity;
use {{module_snake}}::item_rows::ItemRows;

fn widget(count: i32) -> AddItem {
    AddItem {
        name: "Widget".into(),
        count,
    }
}

#[test]
fn adding_persists_an_event_and_updates_the_state() {
    let mut kit = EventSourcedTestKit::<ItemEntity>::new("i1");
    let added = kit.command("add-item", widget(2));
    assert_eq!(
        added.events,
        vec![ItemEvent::ItemAdded {
            name: "Widget".into(),
            count: 2
        }]
    );
    kit.command("add-item", widget(3));
    let got = kit.command("get-item", ()).reply::<Item>();
    assert_eq!(
        got,
        Ok(Item {
            id: "i1".into(),
            name: "Widget".into(),
            count: 5
        })
    );
}

#[test]
fn removing_more_than_there_is_is_refused_and_persists_nothing() {
    let mut kit = EventSourcedTestKit::<ItemEntity>::new("i1");
    kit.command("add-item", widget(2));
    let refused = kit.command("remove-item", RemoveItem { count: 3 });
    assert_eq!(refused.error().map(|e| e.code), Some(ErrorCode::Conflict));
    assert!(refused.events.is_empty());
    let removed = kit.command("remove-item", RemoveItem { count: 2 });
    assert_eq!(removed.events, vec![ItemEvent::ItemRemoved { count: 2 }]);
}

#[test]
fn a_count_below_one_is_a_bad_request() {
    let mut kit = EventSourcedTestKit::<ItemEntity>::new("i1");
    let refused = kit.command("add-item", widget(0));
    assert_eq!(refused.error().map(|e| e.code), Some(ErrorCode::BadRequest));
}

#[test]
fn the_view_keeps_one_row_per_item() {
    let mut kit = ViewTestKit::<ItemRows>::new();
    kit.on_event(
        "i1",
        ItemEvent::ItemAdded {
            name: "Widget".into(),
            count: 2,
        },
    );
    kit.on_event("i1", ItemEvent::ItemRemoved { count: 1 });
    let row = kit.row("i1").unwrap();
    assert_eq!((row.name.as_str(), row.count), ("Widget", 1));
}

#[test]
fn the_api_answers_from_the_entity_behind_it() {
    let kit = EndpointTestKit::<ItemApi>::with_service({{module_snake}}::build());
    assert_eq!(kit.post("/items/i1", &widget(2)).status, 204);
    let item: Item = kit.get("/items/i1").json().unwrap();
    assert_eq!(
        item,
        Item {
            id: "i1".into(),
            name: "Widget".into(),
            count: 2
        }
    );
    assert_eq!(
        kit.post(
            "/items/i2",
            &AddItem {
                name: String::new(),
                count: 1
            }
        )
        .status,
        400
    );
}
