//! Testing a service at two levels, as every ankka SDK does.
//!
//! The unit kits run asynchronous handlers themselves, so a test needs no async runtime. A test that
//! awaits something of its own, a client's call say, runs it with [`block_on()`].
//!
//! [`unit`](mod@unit) runs one component in memory — no runtime, no Docker — driving it through the
//! same dispatch a process uses, so every input, event, state and reply crosses its codec as it
//! would on the wire. `integration` (feature `testkit`) runs the whole service, served by the test,
//! with the real runtime image and a throwaway Postgres.

#[cfg(feature = "testkit")]
pub mod integration;
pub mod kinds;
pub mod leaves;
pub mod services;
pub mod unit;

#[cfg(feature = "testkit")]
pub use integration::{
    ActingHeader, AnkkaTestKit, AskedLeave, DirectoryStore, Http, Process, TestLeaves, TestkitError,
};
pub use kinds::{
    AgentReply, AgentTestKit, Answered, AutonomousAgentTestKit, ConsumerTestKit,
    GraphConsumerTestKit, KeyValueEntityTestKit, KeyValueOutcome, KeyedViewTestKit, Published,
    ScriptedModel, StepNext, TimedActionTestKit, ViewTestKit, WorkflowTestKit,
};
pub use leaves::{ScriptedLeaves, with_leaves};
pub use services::{ScriptedRequest, ScriptedServices, with_clock, with_random};
pub use unit::{
    CommandOutcome, EndpointTestKit, EventSourcedTestKit, InMemoryKeyring, InMemoryStorage,
    ReplicationMode, ScriptedErasures, with_config, with_erasures, with_keyring, with_storage,
};

/// Runs a future whose every answer is ready, as the unit kits run a handler.
pub use crate::host::block_on;

use serde::de::DeserializeOwned;

/// What an HTTP request to a service answered, from either testkit.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TestResponse {
    /// The status code.
    pub status: u16,
    /// The content type, empty when there is no body.
    pub content_type: String,
    /// The body's bytes.
    pub body: Vec<u8>,
}

impl TestResponse {
    /// The body as text.
    pub fn text(&self) -> String {
        String::from_utf8_lossy(&self.body).into_owned()
    }

    /// The body read as JSON into `T`.
    pub fn json<T: DeserializeOwned>(&self) -> Result<T, serde_json::Error> {
        serde_json::from_slice(&self.body)
    }
}
