//! A tool that waits for a person: a module cannot decide, or wait for who does.
use ankka::prelude::*;

struct Refunds;

impl Agent for Refunds {
    const COMPONENT_ID: &'static str = "refunds";

    fn handlers() -> AgentHandlers<Refunds> {
        AgentHandlers::new()
    }

    fn tools() -> Tools<Refunds> {
        Tools::new().tool_requiring_approval(
            "refund",
            "Refunds an order.",
            Schema::object(),
            None,
            async |_: ankka::serde_json::Value, _: &Context| Ok("refunded".to_string()),
        )
    }
}

fn main() {}
