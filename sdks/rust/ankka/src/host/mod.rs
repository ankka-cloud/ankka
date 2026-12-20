//! The seam between the crate and what hosts it: every call a handler makes leaves through one
//! function here, as the protocol's own messages, and is awaited.
//!
//! In a module the answer is an `ankka1` import, ready when it returns. In a unit test it is a
//! stand-in the test installed on its thread, or the stand-in's default. In a process it is the
//! platform's own program, over the protocol's `Client` service.
//!
//! There is a function here for each link block in [`abi::imports`](crate::abi::imports), and for
//! the same reason: a module imports a function only if something it links calls it.

use prost::Message;

use crate::abi::imports::{self, Import};
use crate::effects::CommandError;

/// Asks `request` of whatever answers `import`, through `direct` when the answer is on this thread.
async fn ask<T: Message + Default>(
    import: Import,
    request: impl Message,
    direct: impl FnOnce(&[u8]) -> Vec<u8>,
) -> Result<T, CommandError> {
    let request = request.encode_to_vec();
    #[cfg(all(feature = "process", not(target_arch = "wasm32")))]
    if let Some(process) = process(import) {
        let reply = process.call(import, request).await?;
        return Ok(T::decode(reply.as_slice()).unwrap_or_else(|e| {
            panic!("the runtime's answer to {import:?} does not decode: {e}")
        }));
    }
    let reply = direct(&request);
    Ok(T::decode(reply.as_slice())
        .unwrap_or_else(|e| panic!("the runtime's answer to {import:?} does not decode: {e}")))
}

/// The process this thread runs handlers for, unless a test has said what answers `import` here.
#[cfg(all(feature = "process", not(target_arch = "wasm32")))]
pub(crate) fn process(import: Import) -> Option<std::sync::Arc<crate::process::Process>> {
    if imports::stands_in(import) {
        return None;
    }
    crate::process::current()
}

/// Whether an object passes through the runtime, which bounds it: everywhere but in a process, which
/// speaks to its store itself.
pub(crate) fn bounds_objects() -> bool {
    #[cfg(all(feature = "process", not(target_arch = "wasm32")))]
    if process(Import::Storage).is_some() {
        return false;
    }
    true
}

/// `keyring_seal`, which a codec asks and cannot wait for by awaiting.
pub(crate) fn keyring_seal(request: &crate::proto::KeyringSealRequest) -> Vec<u8> {
    #[cfg(all(feature = "process", not(target_arch = "wasm32")))]
    if let Some(process) = process(Import::KeyringSeal) {
        return process.keyring.seal(request).encode_to_vec();
    }
    imports::call_keyring_seal(&request.encode_to_vec())
}

/// `keyring_open`, as [`keyring_seal`] is.
pub(crate) fn keyring_open(request: &crate::proto::KeyringOpenRequest) -> Vec<u8> {
    #[cfg(all(feature = "process", not(target_arch = "wasm32")))]
    if let Some(process) = process(Import::KeyringOpen) {
        return process.keyring.open(request).encode_to_vec();
    }
    imports::call_keyring_open(&request.encode_to_vec())
}

/// `invoke`, `send`, `invoke_stream`, `query`, `schedule` and `cancel`.
pub(crate) async fn call<T: Message + Default>(
    import: Import,
    request: impl Message,
) -> Result<T, CommandError> {
    ask(import, request, |r| imports::call(import, r)).await
}

/// The secret store's three.
pub(crate) async fn secret<T: Message + Default>(
    import: Import,
    request: impl Message,
) -> Result<T, CommandError> {
    ask(import, request, |r| imports::call_secret(import, r)).await
}

/// The client keys' three.
pub(crate) async fn client_key<T: Message + Default>(
    import: Import,
    request: impl Message,
) -> Result<T, CommandError> {
    ask(import, request, |r| imports::call_client_key(import, r)).await
}

/// A person's decision, which no import carries: only a process makes one.
#[cfg(all(feature = "process", not(target_arch = "wasm32")))]
pub(crate) async fn decide(
    request: crate::proto::DecideRequest,
) -> Result<crate::proto::InvokeReply, CommandError> {
    use crate::effects::ErrorCode;
    let Some(process) = crate::process::current() else {
        return Err(CommandError::new(
            ErrorCode::Unavailable,
            "a decision is made in a service that is running as a process, which this is not",
        ));
    };
    process.decide(request).await
}

/// The calls that each have a link block of their own.
macro_rules! alone {
    ($($(#[$doc:meta])* $name:ident: $request:ident => $reply:ident, $import:ident, $direct:ident;)*) => {$(
        $(#[$doc])*
        pub(crate) async fn $name(
            request: crate::proto::$request,
        ) -> Result<crate::proto::$reply, CommandError> {
            ask(Import::$import, request, imports::$direct).await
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
