//! A command answers an effect and cannot call out: it is not asynchronous, so nothing its context
//! reaches can be awaited in it, and a call that is not awaited has no answer.

use ankka::prelude::*;

#[derive(Serialize, Deserialize, Default)]
struct Count {
    n: i32,
}

#[derive(Serialize, Deserialize)]
struct Added {
    by: i32,
}

fn add(_: &Count, id: String, ctx: &Context) -> Effect<Added, i32> {
    let by: i32 = ctx
        .client()
        .invoke_by_name(ankka::proto::Kind::EventSourcedEntity, "other", &id, "count", ())
        .await
        .unwrap();
    effects::persist(Added { by }).then_reply_value(by)
}

fn main() {}
