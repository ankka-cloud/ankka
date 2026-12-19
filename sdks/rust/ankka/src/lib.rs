//! Build ankka services in Rust. A service's entities, workflows, views, consumers, timed actions,
//! agents and endpoints are declared here and handled in its own code, and the platform does
//! everything else: the journal, sharding, HTTP, the model.
//!
//! A service is hosted one of two ways, and the project's `Cargo.toml` says which:
//!
//! ```toml
//! # a process, in a container of its own beside the platform's
//! ankka = "X.Y.Z"
//!
//! # a WebAssembly module the platform's own program loads
//! ankka = { version = "X.Y.Z", default-features = false, features = ["module"] }
//! ```
//!
//! The components are the same either way. A module declares them, registers them, and emits its
//! exports once:
//!
//! ```ignore
//! use ankka::prelude::*;
//!
//! fn build() -> Service {
//!     Service::new("ankka-rust").register(ShoppingCart)
//! }
//! ankka::service!(build);
//! ```
//!
//! It is built for `wasm32-unknown-unknown`. Natively the same code builds without the exports,
//! which is how its unit tests run.
//!
//! A handler that may call or wait is an `async fn`; one that only answers an effect is a plain
//! function. <https://docs.ankka.cloud/reference/rust-sdk/> has both lists.

#[cfg(all(
    target_arch = "wasm32",
    any(feature = "process", not(feature = "module"))
))]
compile_error!(
    "the crate `ankka` builds a service hosted as a process unless the project says it builds a \
     module. To build a WebAssembly module, write this in Cargo.toml:\n\n    \
     ankka = { version = \"…\", default-features = false, features = [\"module\"] }\n\n\
     and mark `async` the handlers that call or wait: workflow steps, consumers, keyed view \
     sources, timed actions, agents' request handlers, tools, guardrails, task rules, routes, MCP tools and the erasure \
     handler. See https://docs.ankka.cloud/reference/rust-sdk/#choosing-the-hosting"
);

pub mod abi;
pub mod client;
pub mod client_keys;
pub mod codec;
pub mod components;
pub mod config;
pub mod context;
pub mod contract;
pub mod effects;
pub mod erasure;
pub mod erasures;
pub mod graph;
mod host;
pub mod join;
#[cfg(all(feature = "process", not(target_arch = "wasm32")))]
pub mod live;
pub mod personal;
pub mod prelude;
#[cfg(all(feature = "process", not(target_arch = "wasm32")))]
pub mod process;
pub mod proto;
pub mod reads;
pub mod secrets;
pub mod service;
pub mod services;
pub mod standing;
pub mod start_from;
pub mod storage;
pub mod testkit;

pub use client::Client;
pub use client_keys::{ClientKeySummary, ClientKeys, Expiry, IssueClientKey, IssuedClientKey};
pub use codec::time::{Duration, Instant, LocalDate, LocalDateTime};
pub use codec::{Bytes, Done};
pub use components::Publication;
pub use config::config;
pub use context::{Context, EventContext, Metadata};
pub use contract::Contract;
pub use erasure::{ErasureReport, Finality};
pub use erasures::{AskErasure, ErasureAsked, Erasures};
pub use join::{blocking, join_all};
pub use personal::{DataSubject, InvalidSubject, Personal};
pub use reads::{Lifecycle, ReplicationStatus, WorkflowStatus};
pub use secrets::Secrets;
pub use service::{Problem, Service};
pub use services::{RequestOptions, ServiceClient, ServiceError, ServiceResponse, Services};
pub use standing::Standing;
pub use start_from::StartFrom;
pub use storage::{
    Bucket, BucketExposure, ObjectEntry, ObjectInfo, SignedAccess, Storage, StorageError,
    StoredObject,
};

/// serde, as this library uses it: the derives a service's types need.
pub use serde;
/// serde_json, as this library uses it: the JSON a task's record is read as.
pub use serde_json;
