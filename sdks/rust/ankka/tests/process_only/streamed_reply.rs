//! An agent's reply read as it is written: a module is handed it whole.
use ankka::prelude::*;

struct Helper;

impl Agent for Helper {
    const COMPONENT_ID: &'static str = "helper";

    fn handlers() -> AgentHandlers<Helper> {
        AgentHandlers::new()
    }
}

async fn first(ctx: &Context) -> bool {
    let mut reply = ctx.client().invoke_stream(Helper, "s", "ask", "?".to_string());
    reply.next().await.is_some()
}

fn main() {
    let _ = first;
}
