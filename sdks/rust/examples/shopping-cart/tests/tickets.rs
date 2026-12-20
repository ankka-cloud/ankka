//! The agent with MCP servers, with no server: what it declares is whole and it answers. The
//! conformance suite runs one against real servers, its result guardrail among what it checks.
#![cfg(feature = "process")]

use ankka::testkit::{AgentTestKit, ScriptedModel};
use shopping_cart::process_samples::TicketAgent;

#[test]
fn it_is_registered_with_its_servers_and_answers_with_its_model() {
    let service = ankka::Service::new("tickets").register(TicketAgent);
    assert!(service.problems().is_empty(), "{:?}", service.problems());
    let model = ScriptedModel::new().expect_text("There are two.");
    let mut kit = AgentTestKit::<TicketAgent>::new("s1", model);
    let answer = kit.call("ask", "How many are open?".to_string());
    assert_eq!(answer.reply.as_deref(), Some("There are two."));
}
