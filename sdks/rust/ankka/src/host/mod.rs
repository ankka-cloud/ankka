//! The seam between the crate and what answers it: every call a handler makes leaves through one
//! function here, as the protocol's own messages, and is awaited.
//!
//! On a thread that runs a process's handlers the answer is the platform's own program's, over the
//! protocol's `Client` service. In a unit test it is a stand-in the test installed on its thread
//! ([`NativeHost`], [`with_native_host`] and the others), or the stand-in's default.

mod block_on;
pub(crate) mod native;

use prost::Message;

pub use block_on::block_on;
pub(crate) use native::stands_in;
pub use native::{
    NativeHost, call_request, with_native_clock, with_native_erasures, with_native_host,
    with_native_keyring, with_native_leaves, with_native_random, with_native_services,
    with_native_storage,
};

use crate::effects::CommandError;

/// The calls a handler makes of the platform, each an encoded request answered with an encoded reply.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Import {
    /// `invoke`: `InvokeRequest` in, `InvokeReply` out.
    Invoke,
    /// `send`: `InvokeRequest` in, nothing out; the call is dispatched and not waited for.
    Send,
    /// `invoke_stream`: `InvokeRequest` in, `StreamTokens` out.
    InvokeStream,
    /// `query`: `QueryRequest` in, `QueryReply` out.
    Query,
    /// `schedule`: `ScheduleRequest` in, `Empty` out.
    Schedule,
    /// `cancel`: `CancelRequest` in, `Empty` out.
    Cancel,
    /// `schedule_recurring`: `ScheduleRecurringRequest` in, `ScheduleRecurringReply` out.
    ScheduleRecurring,
    /// `config`: `ConfigRequest` in, `ConfigReply` out.
    Config,
    /// `get_secret`: `GetSecretRequest` in, `GetSecretReply` out.
    GetSecret,
    /// `put_secret`: `PutSecretRequest` in, `PutSecretReply` out.
    PutSecret,
    /// `delete_secret`: `DeleteSecretRequest` in, `DeleteSecretReply` out.
    DeleteSecret,
    /// `request`: `ServiceRequest` in, `ServiceReply` out.
    Request,
    /// `await_end`: `AwaitEndRequest` in, `InvokeReply` out (protocol 1.18).
    AwaitEnd,
    /// `issue_client_key`: `IssueClientKeyRequest` in, `IssueClientKeyReply` out (protocol 1.20).
    IssueClientKey,
    /// `list_client_keys`: `ListClientKeysRequest` in, `ListClientKeysReply` out (protocol 1.20).
    ListClientKeys,
    /// `revoke_client_key`: `RevokeClientKeyRequest` in, `RevokeClientKeyReply` out (protocol
    /// 1.20).
    RevokeClientKey,
    /// `storage`: `StorageRequest` in, `StorageReply` out (protocol 1.21).
    Storage,
    /// `keyring_seal`: `KeyringSealRequest` in, `KeyringSealReply` out (protocol 1.23).
    KeyringSeal,
    /// `keyring_open`: `KeyringOpenRequest` in, `KeyringOpenReply` out (protocol 1.23).
    KeyringOpen,
    /// `erasure_ask`: `AskErasureRequest` in, `AskErasureReply` out (protocol 1.23).
    ErasureAsk,
    /// `lifecycle`: `LifecycleRequest` in, `LifecycleReply` out (protocol 1.24).
    Lifecycle,
    /// `replication`: `ReplicationRequest` in, `ReplicationReply` out (protocol 1.24).
    Replication,
    /// `ask_leave`: `AskLeaveRequest` in, `AskLeaveReply` out (protocol 1.25).
    AskLeave,
    /// `leave_outcome`: `LeaveOutcomeRequest` in, `LeaveOutcomeReply` out (protocol 1.25).
    LeaveOutcome,
    /// `leave_token`: `LeaveTokenRequest` in, `LeaveTokenReply` out (protocol 1.25).
    LeaveToken,
    /// `end_leave`: `EndLeaveRequest` in, `EndLeaveReply` out (protocol 1.25).
    EndLeave,
    /// `leave_reads`: `LeaveReadsRequest` in, `LeaveReadsReply` out (protocol 1.25).
    LeaveReads,
    /// `leave_changes`: `LeaveChangesRequest` in, `LeaveChangesReply` out (protocol 1.26).
    LeaveChanges,
    /// `control_plane_read`: `ControlPlaneReadRequest` in, `ControlPlaneReadReply` out (protocol
    /// 1.25).
    ControlPlaneRead,
}

/// The level of a log line, as the platform reads it: 0 trace, 1 debug, 2 info, 3 warn, 4 error.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, PartialOrd, Ord)]
pub enum Level {
    /// Detail nobody reads unless they ask for it.
    Trace = 0,
    /// Detail for whoever is debugging.
    Debug = 1,
    /// What happened.
    Info = 2,
    /// Something is wrong, and it was handled.
    Warn = 3,
    /// Something is wrong, and it was not.
    Error = 4,
}

/// The clock, as milliseconds since the Unix epoch: the machine's, or the time a test fixed.
pub fn now() -> i64 {
    native::now()
}

/// Fills `buf` with random bytes from the system's secure source, or with the bytes a test fixed.
pub fn random(buf: &mut [u8]) {
    native::random(buf)
}

/// Asks `request` of whatever answers `import`: the process this thread runs handlers for, or
/// `direct` when the answer is on this thread.
async fn ask<T: Message + Default>(
    import: Import,
    request: impl Message,
    direct: impl FnOnce(&[u8]) -> Vec<u8>,
) -> Result<T, CommandError> {
    let request = request.encode_to_vec();
    let reply = match process(import) {
        Some(process) => process.call(import, request).await?,
        None => direct(&request),
    };
    Ok(T::decode(reply.as_slice())
        .unwrap_or_else(|e| panic!("the runtime's answer to {import:?} does not decode: {e}")))
}

/// The process this thread runs handlers for, unless a test has said what answers `import` here.
pub(crate) fn process(import: Import) -> Option<std::sync::Arc<crate::process::Process>> {
    if stands_in(import) {
        return None;
    }
    crate::process::current()
}

/// Whether an object passes through a unit test's stand-in, which bounds it; a running service
/// speaks to its store itself.
pub(crate) fn bounds_objects() -> bool {
    process(Import::Storage).is_none()
}

/// `keyring_seal`, which a codec asks and cannot wait for by awaiting.
pub(crate) fn keyring_seal(request: &crate::proto::KeyringSealRequest) -> Vec<u8> {
    match process(Import::KeyringSeal) {
        Some(process) => process.keyring.seal(request).encode_to_vec(),
        None => native::call_keyring_seal(&request.encode_to_vec()),
    }
}

/// `keyring_open`, as [`keyring_seal`] is.
pub(crate) fn keyring_open(request: &crate::proto::KeyringOpenRequest) -> Vec<u8> {
    match process(Import::KeyringOpen) {
        Some(process) => process.keyring.open(request).encode_to_vec(),
        None => native::call_keyring_open(&request.encode_to_vec()),
    }
}

/// One of the descriptor's variables, as a test's stand-in answers it.
pub(crate) fn config(request: &crate::proto::ConfigRequest) -> Vec<u8> {
    native::call(Import::Config, &request.encode_to_vec())
}

/// `invoke`, `send`, `invoke_stream`, `query`, `schedule` and `cancel`.
pub(crate) async fn call<T: Message + Default>(
    import: Import,
    request: impl Message,
) -> Result<T, CommandError> {
    ask(import, request, |r| native::call(import, r)).await
}

/// The secret store's three.
pub(crate) async fn secret<T: Message + Default>(
    import: Import,
    request: impl Message,
) -> Result<T, CommandError> {
    ask(import, request, |r| native::call_secret(import, r)).await
}

/// The client keys' three.
pub(crate) async fn client_key<T: Message + Default>(
    import: Import,
    request: impl Message,
) -> Result<T, CommandError> {
    ask(import, request, |r| native::call_client_key(import, r)).await
}

/// The seven by which a service acts for a person.
pub(crate) async fn leave<T: Message + Default>(
    import: Import,
    request: impl Message,
) -> Result<T, CommandError> {
    ask(import, request, |r| native::call_leave(import, r)).await
}

/// A person's decision.
pub(crate) async fn decide(
    request: crate::proto::DecideRequest,
) -> Result<crate::proto::InvokeReply, CommandError> {
    use crate::effects::ErrorCode;
    let Some(process) = crate::process::current() else {
        return Err(CommandError::new(
            ErrorCode::Unavailable,
            "a decision is made in a service that is running, which a unit test is not",
        ));
    };
    process.decide(request).await
}

/// The calls that each have a stand-in of their own.
macro_rules! alone {
    ($($(#[$doc:meta])* $name:ident: $request:ident => $reply:ident, $import:ident, $direct:ident;)*) => {$(
        $(#[$doc])*
        pub(crate) async fn $name(
            request: crate::proto::$request,
        ) -> Result<crate::proto::$reply, CommandError> {
            ask(Import::$import, request, native::$direct).await
        }
    )*};
}

alone! {
    /// A call to another service.
    request: ServiceRequest => ServiceReply, Request, call_request;
    /// A recurring timer.
    schedule_recurring: ScheduleRecurringRequest => ScheduleRecurringReply, ScheduleRecurring, call_schedule_recurring;
    /// A wait for a workflow's end.
    await_end: AwaitEndRequest => InvokeReply, AwaitEnd, call_await;
    /// One operation on one of the service's buckets.
    storage: StorageRequest => StorageReply, Storage, call_storage;
    /// An erasure request asked of the control plane.
    erasure_ask: AskErasureRequest => AskErasureReply, ErasureAsk, call_erasure_ask;
    /// A workflow's standing.
    lifecycle: LifecycleRequest => LifecycleReply, Lifecycle, call_lifecycle;
    /// How a replicated entity's copy stands.
    replication: ReplicationRequest => ReplicationReply, Replication, call_replication;
}
