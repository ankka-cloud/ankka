//! A watch on a view: a module is handed a query's rows whole, and is told of no change.
use ankka::prelude::*;

#[derive(Serialize, Deserialize)]
struct Row {
    id: String,
}

struct Rows;

impl View for Rows {
    type Event = Row;
    type Row = Row;
    const COMPONENT_ID: &'static str = "rows";

    fn source() -> Source {
        Source::topic("rows")
    }

    fn on_event(_: Option<Row>, event: Row, _: &Context) -> ViewEffect<Row> {
        ankka::effects::view::update_row(event)
    }
}

async fn follow(ctx: &Context) {
    let mut changes = ctx.client().watch::<_, _, Row>(Rows, "all-rows", &[]);
    while changes.next().await.is_some() {}
}

fn main() {
    let _ = follow;
}
