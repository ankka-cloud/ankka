//! What answers a handler's calls where no platform does: on a thread that serves no process, which
//! is a unit test's.
//!
//! The calls go to a [`NativeHost`] the test installs with [`with_native_host`]; with none, a
//! component call is refused as unavailable, a variable reads as unset, and the secret store, the buckets, the
//! keyring and the client keys are this thread's own, in memory. A call to another service, the
//! buckets, the keyring, an erasure request and a person's leave each have a stand-in of their own, which works beside whichever host a test kit installs.

use std::cell::{Cell, RefCell};
use std::rc::Rc;

use prost::Message;

use super::Import;
use crate::proto;

/// What answers a handler's calls when there is no runtime: a test's stand-in.
pub trait NativeHost {
    /// Answers a call's encoded request with its encoded reply.
    fn call(&self, import: Import, request: &[u8]) -> Vec<u8>;
}

thread_local! {
    static HOST: RefCell<Option<Rc<dyn NativeHost>>> = const { RefCell::new(None) };
}

/// Runs `f` with `host` answering the calls made on this thread, then puts back whatever answered
/// them before.
pub fn with_native_host<T>(host: impl NativeHost + 'static, f: impl FnOnce() -> T) -> T {
    let previous = HOST.with(|h| h.replace(Some(Rc::new(host))));
    struct Restore(Option<Rc<dyn NativeHost>>);
    impl Drop for Restore {
        fn drop(&mut self) {
            let previous = self.0.take();
            HOST.with(|h| *h.borrow_mut() = previous);
        }
    }
    let _restore = Restore(previous);
    f()
}

/// Whether a test has said, on this thread, what answers `import`.
pub(crate) fn stands_in(import: Import) -> bool {
    installed().is_some()
        || match import {
            Import::Request => SERVICES.with(|s| s.borrow().is_some()),
            Import::Storage => STORAGE.with(|s| s.borrow().is_some()),
            Import::KeyringSeal | Import::KeyringOpen => KEYRING.with(|k| k.borrow().is_some()),
            Import::ErasureAsk => ERASURES.with(|e| e.borrow().is_some()),
            Import::AskLeave
            | Import::LeaveOutcome
            | Import::LeaveToken
            | Import::EndLeave
            | Import::LeaveReads
            | Import::LeaveChanges
            | Import::ControlPlaneRead => LEAVES.with(|l| l.borrow().is_some()),
            _ => false,
        }
}

fn installed() -> Option<Rc<dyn NativeHost>> {
    HOST.with(|h| h.borrow().clone())
}

/// What answers a call to another service in a test: the request in, the reply out.
type Services = Rc<dyn Fn(proto::ServiceRequest) -> proto::ServiceReply>;

thread_local! {
    static SERVICES: RefCell<Option<Services>> = const { RefCell::new(None) };
    static CLOCK: Cell<Option<i64>> = const { Cell::new(None) };
    /// The bytes a test fixed, and how many of them have been handed out.
    static RANDOM: RefCell<Option<(Vec<u8>, usize)>> = const { RefCell::new(None) };
}

/// Puts a thread-local back as it was when the scope that changed it ends, however it ends.
struct Restore<F: FnMut()>(F);
impl<F: FnMut()> Drop for Restore<F> {
    fn drop(&mut self) {
        (self.0)()
    }
}

/// Runs `f` with `services` answering every call to another service made on this thread. It is
/// apart from the [`NativeHost`], so it works beside whichever host a testkit installs.
pub fn with_native_services<T>(
    services: impl Fn(proto::ServiceRequest) -> proto::ServiceReply + 'static,
    f: impl FnOnce() -> T,
) -> T {
    let mut previous = SERVICES.with(|s| s.replace(Some(Rc::new(services))));
    let _restore = Restore(|| SERVICES.with(|s| *s.borrow_mut() = previous.take()));
    f()
}

/// Runs `f` with the clock answering `millis` on this thread.
pub fn with_native_clock<T>(millis: i64, f: impl FnOnce() -> T) -> T {
    let previous = CLOCK.with(|c| c.replace(Some(millis)));
    let _restore = Restore(|| CLOCK.with(|c| c.set(previous)));
    f()
}

/// Runs `f` with the source of random bytes handing out `bytes` on this thread, in order and
/// from the start again when they run out.
pub fn with_native_random<T>(bytes: &[u8], f: impl FnOnce() -> T) -> T {
    assert!(
        !bytes.is_empty(),
        "a fixed source of random bytes needs at least one byte"
    );
    let mut previous = RANDOM.with(|r| r.replace(Some((bytes.to_vec(), 0))));
    let _restore = Restore(|| RANDOM.with(|r| *r.borrow_mut() = previous.take()));
    f()
}

/// Answers a call to another service as this thread's stand-in does: an encoded `ServiceRequest`
/// in, an encoded `ServiceReply` out.
pub fn call_request(request: &[u8]) -> Vec<u8> {
    if let Some(services) = SERVICES.with(|s| s.borrow().clone()) {
        let request = proto::ServiceRequest::decode(request).expect("a ServiceRequest");
        return services(request).encode_to_vec();
    }
    if let Some(host) = installed() {
        return host.call(Import::Request, request);
    }
    proto::ServiceReply {
        result: Some(proto::service_reply::Result::Error(proto::Error {
            message: NO_RUNTIME.into(),
            code: proto::ErrorCode::Unavailable as i32,
            ..Default::default()
        })),
    }
    .encode_to_vec()
}

thread_local! {
    /// What answers `storage` on this thread when a test said: apart from the [`NativeHost`],
    /// so a store works beside whichever host a testkit installs.
    static STORAGE: RefCell<Option<Rc<dyn NativeHost>>> = const { RefCell::new(None) };
    /// The store a unit test talks to when it gave none: the testkit's map, one per thread.
    static DEFAULT_STORAGE: crate::testkit::unit::InMemoryStorage =
        crate::testkit::unit::InMemoryStorage::new();
}

/// Runs `f` with `store` answering every `storage` call made on this thread, then puts back
/// whatever answered them before.
pub fn with_native_storage<T>(store: impl NativeHost + 'static, f: impl FnOnce() -> T) -> T {
    let mut previous = STORAGE.with(|s| s.replace(Some(Rc::new(store))));
    let _restore = Restore(|| STORAGE.with(|s| *s.borrow_mut() = previous.take()));
    f()
}

pub(crate) fn call_storage(request: &[u8]) -> Vec<u8> {
    if let Some(store) = STORAGE.with(|s| s.borrow().clone()) {
        return store.call(Import::Storage, request);
    }
    DEFAULT_STORAGE.with(|store| store.call(Import::Storage, request))
}

thread_local! {
    /// What answers the keyring on this thread when a test said.
    static KEYRING: RefCell<Option<Rc<dyn NativeHost>>> = const { RefCell::new(None) };
    /// The keyring a unit test reaches when it gave none: the testkit's, one per thread.
    static DEFAULT_KEYRING: crate::testkit::unit::InMemoryKeyring =
        crate::testkit::unit::InMemoryKeyring::new();
}

/// Runs `f` with `keyring` answering every `keyring_seal` and `keyring_open` made on this
/// thread, then puts back whatever answered them before.
pub fn with_native_keyring<T>(keyring: impl NativeHost + 'static, f: impl FnOnce() -> T) -> T {
    let mut previous = KEYRING.with(|k| k.replace(Some(Rc::new(keyring))));
    let _restore = Restore(|| KEYRING.with(|k| *k.borrow_mut() = previous.take()));
    f()
}

fn keyring(import: Import, request: &[u8]) -> Vec<u8> {
    if let Some(keyring) = KEYRING.with(|k| k.borrow().clone()) {
        return keyring.call(import, request);
    }
    DEFAULT_KEYRING.with(|keyring| keyring.call(import, request))
}

pub(crate) fn call_keyring_seal(request: &[u8]) -> Vec<u8> {
    keyring(Import::KeyringSeal, request)
}

pub(crate) fn call_keyring_open(request: &[u8]) -> Vec<u8> {
    keyring(Import::KeyringOpen, request)
}

thread_local! {
    /// What answers `erasure_ask` on this thread when a test said.
    static ERASURES: RefCell<Option<Rc<dyn NativeHost>>> = const { RefCell::new(None) };
}

/// Runs `f` with `erasures` answering every `erasure_ask` made on this thread, then puts back
/// whatever answered them before.
pub fn with_native_erasures<T>(erasures: impl NativeHost + 'static, f: impl FnOnce() -> T) -> T {
    let mut previous = ERASURES.with(|e| e.replace(Some(Rc::new(erasures))));
    let _restore = Restore(|| ERASURES.with(|e| *e.borrow_mut() = previous.take()));
    f()
}

pub(crate) fn call_erasure_ask(request: &[u8]) -> Vec<u8> {
    if let Some(erasures) = ERASURES.with(|e| e.borrow().clone()) {
        return erasures.call(Import::ErasureAsk, request);
    }
    proto::AskErasureReply {
        reply: Some(proto::ask_erasure_reply::Reply::Error(proto::Error {
            message: "asking for an erasure needs the control plane, and this test gave none: \
                      answer it with ankka::testkit::with_erasures"
                .into(),
            code: proto::ErrorCode::Unavailable as i32,
            ..Default::default()
        })),
    }
    .encode_to_vec()
}

thread_local! {
    /// What answers the calls about a person's leave on this thread when a test said.
    static LEAVES: RefCell<Option<Rc<dyn NativeHost>>> = const { RefCell::new(None) };
}

/// Runs `f` with `leaves` answering every call about a person's leave made on this thread, then
/// puts back whatever answered them before.
pub fn with_native_leaves<T>(leaves: impl NativeHost + 'static, f: impl FnOnce() -> T) -> T {
    let mut previous = LEAVES.with(|l| l.replace(Some(Rc::new(leaves))));
    let _restore = Restore(|| LEAVES.with(|l| *l.borrow_mut() = previous.take()));
    f()
}

pub(crate) fn call_leave(import: Import, request: &[u8]) -> Vec<u8> {
    if let Some(leaves) = LEAVES.with(|l| l.borrow().clone()) {
        return leaves.call(import, request);
    }
    let none = proto::Error {
        message: "acting for a person needs the control plane, and this test gave none: answer it \
                  with ankka::testkit::with_leaves"
            .into(),
        code: proto::ErrorCode::Unavailable as i32,
        ..Default::default()
    };
    leave_refusal(import, none)
}

/// The reply to `import`, one of the calls about a person's leave, that carries `error`.
pub(crate) fn leave_refusal(import: Import, error: proto::Error) -> Vec<u8> {
    match import {
        Import::AskLeave => proto::AskLeaveReply {
            reply: Some(proto::ask_leave_reply::Reply::Error(error)),
        }
        .encode_to_vec(),
        Import::LeaveOutcome => proto::LeaveOutcomeReply {
            reply: Some(proto::leave_outcome_reply::Reply::Error(error)),
        }
        .encode_to_vec(),
        Import::LeaveToken => proto::LeaveTokenReply {
            reply: Some(proto::leave_token_reply::Reply::Error(error)),
        }
        .encode_to_vec(),
        Import::EndLeave => proto::EndLeaveReply { error: Some(error) }.encode_to_vec(),
        Import::LeaveReads => proto::LeaveReadsReply {
            readings: Vec::new(),
            error: Some(error),
        }
        .encode_to_vec(),
        Import::LeaveChanges => proto::LeaveChangesReply {
            services: Vec::new(),
            error: Some(error),
        }
        .encode_to_vec(),
        Import::ControlPlaneRead => proto::ControlPlaneReadReply {
            reply: Some(proto::control_plane_read_reply::Reply::Error(error)),
        }
        .encode_to_vec(),
        other => panic!("{other:?} is not one of the calls about a person's leave"),
    }
}

pub(crate) fn now() -> i64 {
    CLOCK.with(|c| c.get()).unwrap_or_else(|| {
        let since = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .expect("the machine's clock is after 1970");
        since.as_millis() as i64
    })
}

pub(crate) fn random(buf: &mut [u8]) {
    let fixed = RANDOM.with(|r| {
        let mut source = r.borrow_mut();
        let Some((bytes, position)) = source.as_mut() else {
            return false;
        };
        for byte in buf.iter_mut() {
            *byte = bytes[*position % bytes.len()];
            *position += 1;
        }
        true
    });
    if !fixed {
        getrandom::fill(buf).expect("the system's source of random bytes answers");
    }
}

thread_local! {
    /// The secret store a unit test talks to when no host is installed: a map, with the
    /// runtime's rules.
    static SECRETS: RefCell<std::collections::HashMap<String, String>> = RefCell::new(Default::default());
}

pub(crate) fn call_secret(import: Import, request: &[u8]) -> Vec<u8> {
    if let Some(host) = installed() {
        return host.call(import, request);
    }
    let refused = |message: String| proto::Error {
        message,
        code: proto::ErrorCode::BadRequest as i32,
        ..Default::default()
    };
    match import {
        Import::PutSecret => {
            let r = proto::PutSecretRequest::decode(request).expect("a PutSecretRequest");
            let error = crate::secrets::name_problem(&r.name)
                .or_else(|| crate::secrets::value_problem(&r.value))
                .map(refused);
            if error.is_none() {
                SECRETS.with(|s| s.borrow_mut().insert(r.name, r.value));
            }
            proto::PutSecretReply { error }.encode_to_vec()
        }
        Import::GetSecret => {
            let r = proto::GetSecretRequest::decode(request).expect("a GetSecretRequest");
            let result = match crate::secrets::name_problem(&r.name) {
                Some(problem) => proto::get_secret_reply::Result::Error(refused(problem)),
                None => match SECRETS.with(|s| s.borrow().get(&r.name).cloned()) {
                    Some(value) => proto::get_secret_reply::Result::Value(value),
                    None => proto::get_secret_reply::Result::Absent(proto::Empty {}),
                },
            };
            proto::GetSecretReply {
                result: Some(result),
            }
            .encode_to_vec()
        }
        Import::DeleteSecret => {
            let r = proto::DeleteSecretRequest::decode(request).expect("a DeleteSecretRequest");
            let error = crate::secrets::name_problem(&r.name).map(refused);
            if error.is_none() {
                SECRETS.with(|s| s.borrow_mut().remove(&r.name));
            }
            proto::DeleteSecretReply { error }.encode_to_vec()
        }
        other => panic!("{other:?} is not one of the secret store's calls"),
    }
}

const NO_RUNTIME: &str =
    "there is no ankka runtime in a unit test; a test answers component calls with a NativeHost";

pub(crate) fn call(import: Import, request: &[u8]) -> Vec<u8> {
    if let Some(host) = installed() {
        return host.call(import, request);
    }
    let unavailable = proto::Error {
        message: NO_RUNTIME.into(),
        code: proto::ErrorCode::Unavailable as i32,
        ..Default::default()
    };
    match import {
        Import::Config => proto::ConfigReply { value: None }.encode_to_vec(),
        // Sent and not waited for: with no runtime, there is nobody to send it to, and nobody
        // is told.
        Import::Send => Vec::new(),
        Import::Invoke | Import::AwaitEnd => proto::InvokeReply {
            result: Some(proto::invoke_reply::Result::Error(unavailable)),
        }
        .encode_to_vec(),
        Import::Query => proto::QueryReply {
            result: Some(proto::query_reply::Result::Error(unavailable)),
        }
        .encode_to_vec(),
        Import::InvokeStream => {
            let failed = proto::StreamToken {
                token: Some(proto::stream_token::Token::Failed(unavailable)),
            };
            proto::StreamTokens {
                tokens: vec![failed],
            }
            .encode_to_vec()
        }
        Import::Schedule | Import::Cancel => {
            panic!("{NO_RUNTIME} (a timer was {import:?}d)")
        }
        Import::ScheduleRecurring => {
            panic!("{NO_RUNTIME} (a recurring timer was scheduled)")
        }
        Import::GetSecret | Import::PutSecret | Import::DeleteSecret => {
            call_secret(import, request)
        }
        Import::Request => call_request(request),
        Import::IssueClientKey | Import::ListClientKeys | Import::RevokeClientKey => {
            call_client_key(import, request)
        }
        Import::Storage => call_storage(request),
        Import::KeyringSeal | Import::KeyringOpen => keyring(import, request),
        Import::ErasureAsk => call_erasure_ask(request),
        Import::AskLeave
        | Import::LeaveOutcome
        | Import::LeaveToken
        | Import::EndLeave
        | Import::LeaveReads
        | Import::LeaveChanges
        | Import::ControlPlaneRead => call_leave(import, request),
        Import::Lifecycle => proto::LifecycleReply {
            result: Some(proto::lifecycle_reply::Result::Error(unavailable)),
        }
        .encode_to_vec(),
        Import::Replication => proto::ReplicationReply {
            result: Some(proto::replication_reply::Result::Error(unavailable)),
        }
        .encode_to_vec(),
    }
}

pub(crate) fn call_lifecycle(request: &[u8]) -> Vec<u8> {
    call(Import::Lifecycle, request)
}

pub(crate) fn call_replication(request: &[u8]) -> Vec<u8> {
    call(Import::Replication, request)
}

pub(crate) fn call_schedule_recurring(request: &[u8]) -> Vec<u8> {
    call(Import::ScheduleRecurring, request)
}

/// A client key a unit test issued with no host installed: the summary, and the key.
struct HeldKey {
    summary: proto::ClientKeySummary,
}

thread_local! {
    static CLIENT_KEYS: RefCell<Vec<HeldKey>> = const { RefCell::new(Vec::new()) };
}

pub(crate) fn call_client_key(import: Import, request: &[u8]) -> Vec<u8> {
    if let Some(host) = installed() {
        return host.call(import, request);
    }
    let refused = |message: &str| proto::Error {
        message: message.to_string(),
        code: proto::ErrorCode::BadRequest as i32,
        ..Default::default()
    };
    match import {
        Import::IssueClientKey => {
            let r =
                proto::IssueClientKeyRequest::decode(request).expect("an IssueClientKeyRequest");
            if r.subject.trim().is_empty() {
                return proto::IssueClientKeyReply {
                    reply: Some(proto::issue_client_key_reply::Reply::Error(refused(
                        "a client key needs a subject",
                    ))),
                }
                .encode_to_vec();
            }
            if r.expiry.is_none() {
                return proto::IssueClientKeyReply {
                    reply: Some(proto::issue_client_key_reply::Reply::Error(refused(
                        "a client key needs an expiry; say never if it has none",
                    ))),
                }
                .encode_to_vec();
            }
            let n = CLIENT_KEYS.with(|k| k.borrow().len()) + 1;
            let id = format!("ck_test_{n}");
            let summary = proto::ClientKeySummary {
                id: id.clone(),
                subject: r.subject,
                attributes: r.attributes,
                label: r.label,
                endpoint: r.endpoint.unwrap_or_default(),
                scope: r.scope,
                issued_at_millis: now(),
                ..Default::default()
            };
            CLIENT_KEYS.with(|k| k.borrow_mut().push(HeldKey { summary }));
            proto::IssueClientKeyReply {
                reply: Some(proto::issue_client_key_reply::Reply::Issued(
                    proto::issue_client_key_reply::Issued {
                        id,
                        client_key: format!("ak_test_{n}_not_a_real_key"),
                    },
                )),
            }
            .encode_to_vec()
        }
        Import::ListClientKeys => proto::ListClientKeysReply {
            keys: CLIENT_KEYS.with(|k| k.borrow().iter().map(|h| h.summary.clone()).collect()),
            error: None,
        }
        .encode_to_vec(),
        Import::RevokeClientKey => {
            let r =
                proto::RevokeClientKeyRequest::decode(request).expect("a RevokeClientKeyRequest");
            let at = now();
            let found = CLIENT_KEYS.with(|k| {
                let mut keys = k.borrow_mut();
                match keys.iter_mut().find(|h| h.summary.id == r.id) {
                    Some(held) => {
                        held.summary.revoked_at_millis.get_or_insert(at);
                        true
                    }
                    None => false,
                }
            });
            let error = (!found).then(|| proto::Error {
                message: format!("no client key '{}'", r.id),
                code: proto::ErrorCode::NotFound as i32,
                ..Default::default()
            });
            proto::RevokeClientKeyReply { error }.encode_to_vec()
        }
        other => panic!("{other:?} is not one of the client keys' calls"),
    }
}

pub(crate) fn call_await(request: &[u8]) -> Vec<u8> {
    call(Import::AwaitEnd, request)
}
