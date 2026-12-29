//! Build ankka services in Rust. A service's entities, workflows, views, consumers, timed actions,
//! agents and endpoints are declared here and handled in its own code, and the platform does
//! everything else: the journal, sharding, HTTP, the model.
//!
//! A service is a process, in a container of its own beside the platform's. It declares its
//! components, registers them, and serves them from `main`:
//!
//! ```ignore
//! use ankka::prelude::*;
//!
//! fn build() -> Service {
//!     Service::new("ankka-rust").register(ShoppingCart)
//! }
//!
//! fn main() {
//!     ankka::process::run(build)
//! }
//! ```
//!
//! A handler that may call or wait is an `async fn`; one that only answers an effect is a plain
//! function. <https://docs.ankka.cloud/reference/rust-sdk/> lists which is which.

#[cfg(target_arch = "wasm32")]
compile_error!(
    "ankka services are not built for WebAssembly: a service is a native process, which the \
     platform runs beside its own program. Build for the machine's own target."
);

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
pub mod host;
pub mod join;
pub mod leaves;
pub mod live;
pub mod personal;
pub mod prelude;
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
pub use leaves::{
    ActingClients, ActingControlPlane, LeaveError, LeaveOutcome, LeavePerson, LeaveReading,
    LeaveRequest, LeaveTerms, LeaveToken, Leaves, ServiceChanges,
};
pub use personal::{DataSubject, InvalidSubject, Personal};
pub use reads::{Lifecycle, ReplicationStatus, WorkflowStatus};
pub use secrets::Secrets;
pub use service::{Problem, Service};
pub use services::{
    RequestOptions, ServiceClient, ServiceError, ServiceRef, ServiceResponse, Services,
};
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
