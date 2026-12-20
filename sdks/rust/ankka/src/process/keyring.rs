//! The keys personal fields are sealed and opened with, as a process holds them. A module asks the
//! runtime to seal a field; a process seals it itself, with a key the platform's own program gives
//! it (protocol 1.23), in the envelope every SDK writes (`protocol/ENCODING.md`).
//!
//! A key is held only as long as the platform allows: five minutes for this project's, thirty
//! seconds for another project's or another installation's, which no notice reaches. The program
//! beside the process says when a subject is erased, and its key is dropped before the notice is
//! acknowledged. Every key is dropped when the stream of notices opens or ends, since a notice sent while none was held is
//! never sent again, and at every discovery.

use std::cell::RefCell;
use std::collections::{BTreeMap, HashMap, HashSet};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

use aes_gcm::aead::{Aead, Payload as Sealed};
use aes_gcm::{Aes256Gcm, KeyInit, Nonce};
use prost::Message;
use serde_json::Value;
use tonic::{Code, Status};

use super::client::SidecarClient;
use crate::codec::base64;
use crate::personal::{CORRUPT, DataSubject, ENVELOPE_VERSION, ERROR_KEY};
use crate::proto;

/// The most keys held: the least recently used goes first.
const MOST_KEYS: usize = 10_000;
/// How long this project's key is believed before it is asked for again.
const TTL: Duration = Duration::from_secs(5 * 60);
/// How long a key no notice reaches is believed.
const FOREIGN_TTL: Duration = Duration::from_secs(30);
/// How long a key is waited for.
const FETCH_BOUND: Duration = Duration::from_secs(30);
/// How many times a fetch overtaken by a notice is made again.
const ATTEMPTS: usize = 3;
/// How long the first fetch waits for the notices to open.
const NOTICES_BOUND: Duration = Duration::from_secs(5);

const NONCE_BYTES: usize = 12;

/// A key's name: whose it is, the data subject, and the installation whose keyring keeps it, empty
/// for this one. An empty project, in a request, is the process's own.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
struct KeyRef {
    project: String,
    subject: String,
    home: String,
}

/// A key, or that the subject is erased, and the project the answer is for.
#[derive(Clone)]
struct Answer {
    key: Option<[u8; 32]>,
    project: String,
}

struct Held {
    key: [u8; 32],
    at: Instant,
    foreign: bool,
    used: u64,
}

#[derive(Default)]
struct State {
    held: HashMap<KeyRef, Held>,
    uses: u64,
    /// The project this process writes envelopes under, once an answer has said it.
    own: Option<String>,
    /// The fetches out, each with its subject and whether a notice has overtaken it.
    flights: HashMap<u64, (String, bool)>,
    flight: u64,
}

impl State {
    fn lookup(&mut self, named: &KeyRef, now: Instant) -> Option<[u8; 32]> {
        self.uses += 1;
        let uses = self.uses;
        let held = self.held.get_mut(named)?;
        let age = now.duration_since(held.at);
        let lifetime = if held.foreign { FOREIGN_TTL } else { TTL };
        if age < lifetime {
            held.used = uses;
            return Some(held.key);
        }
        self.held.remove(named);
        None
    }

    fn put(&mut self, named: KeyRef, key: [u8; 32], now: Instant) {
        self.uses += 1;
        let foreign = self.own.as_deref() != Some(named.project.as_str()) || !named.home.is_empty();
        let used = self.uses;
        self.held.insert(
            named,
            Held {
                key,
                at: now,
                foreign,
                used,
            },
        );
        if self.held.len() > MOST_KEYS {
            let eldest = self
                .held
                .iter()
                .min_by_key(|(_, h)| h.used)
                .map(|(named, _)| named.clone());
            if let Some(eldest) = eldest {
                self.held.remove(&eldest);
            }
        }
    }
}

thread_local! {
    /// The installation whose keyring keeps the keys of the record being encoded or decoded on this
    /// thread; empty for this one.
    static HOME: RefCell<String> = const { RefCell::new(String::new()) };
}

/// Runs `f` with the keys of `home`, the home of the replicated entity whose record it reads or
/// writes; empty for this installation.
pub(crate) fn at_home<T>(home: &str, f: impl FnOnce() -> T) -> T {
    struct Restore(String);
    impl Drop for Restore {
        fn drop(&mut self) {
            HOME.with(|h| *h.borrow_mut() = std::mem::take(&mut self.0));
        }
    }
    let _restore = Restore(HOME.with(|h| h.replace(home.to_string())));
    f()
}

fn refused(code: proto::ErrorCode, message: impl Into<String>) -> proto::Error {
    proto::Error {
        message: message.into(),
        code: code as i32,
        ..Default::default()
    }
}

fn unavailable(message: impl Into<String>) -> proto::Error {
    refused(proto::ErrorCode::Unavailable, message)
}

fn corrupt(subject: &str) -> proto::Error {
    proto::Error {
        message: format!("the personal envelope of '{subject}' failed authentication"),
        code: proto::ErrorCode::Internal as i32,
        details: [(ERROR_KEY.to_string(), CORRUPT.to_string())].into(),
    }
}

/// What an envelope is bound to: each part's length and its text, so no two triples read the same.
fn associated_data(subject: &str, project: &str, manifest: &str) -> Vec<u8> {
    let mut out = Vec::new();
    for part in [subject, project, manifest] {
        out.extend((part.len() as u32).to_be_bytes());
        out.extend(part.as_bytes());
    }
    out
}

fn seal_field(key: &[u8; 32], nonce: [u8; NONCE_BYTES], plain: &[u8], aad: &[u8]) -> Vec<u8> {
    let cipher = Aes256Gcm::new(key.into());
    let sealed = cipher
        .encrypt(&Nonce::from(nonce), Sealed { msg: plain, aad })
        .expect("a field is far below the cipher's bound");
    [nonce.as_slice(), &sealed].concat()
}

fn open_field(key: &[u8; 32], boxed: &[u8], aad: &[u8]) -> Option<Vec<u8>> {
    let (nonce, sealed) = boxed.split_first_chunk::<NONCE_BYTES>()?;
    Aes256Gcm::new(key.into())
        .decrypt(&Nonce::from(*nonce), Sealed { msg: sealed, aad })
        .ok()
}

/// How many keys are fetched before one payload is decoded. A key past the bound is fetched by the
/// codec, for the field it decodes.
const AHEAD: usize = 128;

/// The envelopes in `value`, as the key each needs, up to [`AHEAD`] of them.
fn envelopes(value: &Value, found: &mut HashSet<(String, String)>) {
    if found.len() >= AHEAD {
        return;
    }
    match value {
        Value::Array(items) => items.iter().for_each(|v| envelopes(v, found)),
        Value::Object(fields) => {
            if fields.contains_key("$personal")
                && fields.contains_key("c")
                && let (Some(Value::String(project)), Some(Value::String(subject))) =
                    (fields.get("project"), fields.get("subject"))
                && DataSubject::new(subject.as_str()).is_ok()
            {
                found.insert((project.clone(), subject.clone()));
            }
            fields.values().for_each(|v| envelopes(v, found));
        }
        _ => {}
    }
}

/// The process's keys.
pub(crate) struct Keyring {
    io: tokio::runtime::Handle,
    client: Arc<SidecarClient>,
    state: Mutex<State>,
    /// Whether the stream of notices has been opened, or never will be.
    notices: tokio::sync::OnceCell<tokio::sync::watch::Receiver<bool>>,
}

impl Keyring {
    pub(crate) fn new(io: tokio::runtime::Handle, client: Arc<SidecarClient>) -> Arc<Keyring> {
        Arc::new(Keyring {
            io,
            client,
            state: Mutex::default(),
            notices: tokio::sync::OnceCell::new(),
        })
    }

    fn state(&self) -> MutexGuard<'_, State> {
        self.state.lock().expect("no key is held by a panic")
    }

    /// Forgets every key.
    pub(crate) fn drop_all(&self) {
        let mut state = self.state();
        state.held.clear();
        state.flights.values_mut().for_each(|f| f.1 = true);
    }

    fn drop_subject(&self, project: &str, subject: &str) {
        let mut state = self.state();
        state
            .held
            .retain(|k, _| k.project != project || k.subject != subject);
        for flight in state.flights.values_mut().filter(|f| f.0 == subject) {
            flight.1 = true;
        }
    }

    /// The key `asked` names, if it is held and fresh.
    fn held(&self, asked: &KeyRef) -> Option<Answer> {
        let mut state = self.state();
        let project = match asked.project.as_str() {
            "" => state.own.clone()?,
            named => named.to_string(),
        };
        let named = KeyRef {
            project: project.clone(),
            ..asked.clone()
        };
        let key = state.lookup(&named, Instant::now())?;
        Some(Answer {
            key: Some(key),
            project,
        })
    }

    async fn ask(&self, asked: &KeyRef, create: bool) -> Result<Answer, proto::Error> {
        let request = proto::SubjectKeyRequest {
            subject: asked.subject.clone(),
            create,
            project: asked.project.clone(),
            metadata: None,
            home: asked.home.clone(),
        };
        let answered = self
            .client
            .unary(
                "/ankka.protocol.v1.Client/GetSubjectKey",
                request.encode_to_vec().into(),
            )
            .await
            .map_err(|status| match status.code() {
                Code::Unimplemented => unavailable(
                    "the runtime beside this process speaks a protocol before 1.23, which has no keys",
                ),
                _ => unavailable(status.message()),
            })?;
        let reply = proto::SubjectKeyReply::decode(answered)
            .map_err(|e| unavailable(format!("a key's answer does not decode: {e}")))?;
        let project = match reply.project.as_str() {
            "" => asked.project.clone(),
            named => named.to_string(),
        };
        match reply.reply {
            Some(proto::subject_key_reply::Reply::Key(key)) => {
                let key: [u8; 32] = key.as_slice().try_into().map_err(|_| {
                    unavailable(format!(
                        "the runtime answered a key of {} bytes for '{}', not 32",
                        key.len(),
                        asked.subject
                    ))
                })?;
                Ok(Answer {
                    key: Some(key),
                    project,
                })
            }
            Some(proto::subject_key_reply::Reply::Erased(_)) => Ok(Answer { key: None, project }),
            Some(proto::subject_key_reply::Reply::Error(error)) => Err(error),
            None => Err(unavailable(format!(
                "the runtime answered nothing for '{}'",
                asked.subject
            ))),
        }
    }

    /// Asks for a key, again when a notice overtook the answer, and holds it under the lock that
    /// saw it had not been.
    async fn fetch(self: &Arc<Self>, asked: &KeyRef, create: bool) -> Result<Answer, proto::Error> {
        self.follow_notices().await;
        for _ in 0..ATTEMPTS {
            let flight = {
                let mut state = self.state();
                state.flight += 1;
                let id = state.flight;
                state.flights.insert(id, (asked.subject.clone(), false));
                id
            };
            let answered = tokio::time::timeout(FETCH_BOUND, self.ask(asked, create))
                .await
                .unwrap_or_else(|_| Err(unavailable("no key came within 30 seconds")));
            let mut state = self.state();
            let overtaken = state.flights.remove(&flight).is_some_and(|f| f.1);
            let answer = match answered {
                Ok(answer) if overtaken => {
                    drop(answer);
                    continue;
                }
                other => other?,
            };
            if answer.project.is_empty() {
                return Ok(answer);
            }
            if asked.project.is_empty() && state.own.is_none() {
                state.own = Some(answer.project.clone());
            }
            let named = KeyRef {
                project: answer.project.clone(),
                ..asked.clone()
            };
            match answer.key {
                Some(key) => state.put(named, key, Instant::now()),
                None => {
                    state.held.remove(&named);
                }
            }
            return Ok(answer);
        }
        Err(unavailable(format!(
            "the key of '{}' was dropped by a notice each time it was fetched",
            asked.subject
        )))
    }

    /// A key, from those held or asked for.
    async fn answer(
        self: &Arc<Self>,
        asked: &KeyRef,
        create: bool,
    ) -> Result<Answer, proto::Error> {
        if let Some(held) = self.held(asked) {
            return Ok(held);
        }
        // Another installation's keyring is only read from here: a follower makes no key.
        let create = create && asked.home.is_empty();
        self.fetch(asked, create).await
    }

    /// The same, for a codec, which cannot wait any other way: on a miss this thread stands still
    /// while the key is fetched.
    fn answer_now(self: &Arc<Self>, asked: KeyRef, create: bool) -> Result<Answer, proto::Error> {
        if let Some(held) = self.held(&asked) {
            return Ok(held);
        }
        let (keyring, (answer, answered)) = (self.clone(), std::sync::mpsc::channel());
        self.io.spawn(async move {
            let _ = answer.send(keyring.answer(&asked, create).await);
        });
        answered
            .recv()
            .unwrap_or_else(|_| Err(unavailable("the process is ending")))
    }

    /// Fetches the keys of every envelope in `payloads` before they are decoded, so that decoding
    /// them stands still for none. A key that cannot be had is left for the codec to refuse, and so
    /// are those after it: a keyring that does not answer is not waited for once for each.
    pub(crate) async fn prepare(
        self: &Arc<Self>,
        payloads: &[Option<&proto::Payload>],
        home: &str,
    ) {
        let mut found = HashSet::new();
        for payload in payloads.iter().flatten() {
            let marked = payload
                .data
                .windows(b"\"$personal\"".len())
                .any(|w| w == b"\"$personal\"");
            if marked && let Ok(value) = serde_json::from_slice::<Value>(&payload.data) {
                envelopes(&value, &mut found);
            }
        }
        for (project, subject) in found {
            let asked = KeyRef {
                project,
                subject,
                home: home.to_string(),
            };
            let keyring = self.clone();
            let fetched = super::client::Awaited::new(
                self.io
                    .spawn(async move { keyring.answer(&asked, false).await.map(|_| ()) }),
            )
            .await;
            if !matches!(fetched, Ok(Ok(()))) {
                return;
            }
        }
    }

    /// `keyring_seal`, as the runtime answers it for a module.
    pub(crate) fn seal(
        self: &Arc<Self>,
        request: &proto::KeyringSealRequest,
    ) -> proto::KeyringSealReply {
        use proto::keyring_seal_reply::Reply;
        let reply = match self.envelope(request) {
            Ok(envelope) => Reply::Envelope(envelope),
            Err(error) => Reply::Error(error),
        };
        proto::KeyringSealReply { reply: Some(reply) }
    }

    fn envelope(
        self: &Arc<Self>,
        request: &proto::KeyringSealRequest,
    ) -> Result<Vec<u8>, proto::Error> {
        let home = HOME.with(|h| h.borrow().clone());
        let own = self.state().own.clone();
        // Read from another project's envelope: kept under that project's key, which this one never
        // makes, and written erased when it can no longer be had, as it would now be read.
        let foreign = !request.project.is_empty() && own.as_ref() != Some(&request.project);
        let asked = KeyRef {
            project: if foreign {
                request.project.clone()
            } else {
                String::new()
            },
            subject: request.subject.clone(),
            home,
        };
        let (project, boxed) = if request.erased {
            let project = match (foreign, own) {
                (true, _) => request.project.clone(),
                (false, Some(own)) => own,
                (false, None) => self.answer_now(asked, false)?.project,
            };
            (project, None)
        } else {
            let answer = self.answer_now(asked, !foreign)?;
            match answer.key {
                None if foreign => (request.project.clone(), None),
                None => {
                    return Err(refused(
                        proto::ErrorCode::Conflict,
                        format!("the data subject '{}' is erased", request.subject),
                    ));
                }
                Some(key) => {
                    let mut nonce = [0u8; NONCE_BYTES];
                    crate::abi::imports::random(&mut nonce);
                    let aad = associated_data(&request.subject, &answer.project, &request.manifest);
                    let boxed = seal_field(&key, nonce, &request.value, &aad);
                    (answer.project, Some(base64::encode(&boxed)))
                }
            }
        };
        if project.is_empty() {
            return Err(unavailable(
                "no key answer has told this process its project yet",
            ));
        }
        let text = |s: &str| Value::String(s.to_string()).to_string();
        let mut envelope = format!(
            r#"{{"$personal":{ENVELOPE_VERSION},"project":{},"subject":{}"#,
            text(&project),
            text(&request.subject)
        );
        if let Some(boxed) = boxed {
            envelope.push_str(&format!(r#","c":{}"#, text(&boxed)));
        }
        envelope.push('}');
        Ok(envelope.into_bytes())
    }

    /// `keyring_open`, as the runtime answers it for a module.
    pub(crate) fn open(
        self: &Arc<Self>,
        request: &proto::KeyringOpenRequest,
    ) -> proto::KeyringOpenReply {
        use proto::keyring_open_reply::Reply;
        let reply = match self.opened(request) {
            Ok(Some(value)) => Reply::Value(value),
            Ok(None) => Reply::Erased(true),
            Err(error) => Reply::Error(error),
        };
        proto::KeyringOpenReply { reply: Some(reply) }
    }

    fn opened(
        self: &Arc<Self>,
        request: &proto::KeyringOpenRequest,
    ) -> Result<Option<Vec<u8>>, proto::Error> {
        let fields: BTreeMap<String, Value> =
            serde_json::from_slice(&request.envelope).map_err(|e| {
                refused(
                    proto::ErrorCode::Internal,
                    format!("a personal envelope does not read: {e}"),
                )
            })?;
        let text = |name: &str| fields.get(name).and_then(Value::as_str).unwrap_or_default();
        let (project, subject) = (text("project"), text("subject"));
        let Some(boxed) = fields.get("c") else {
            return Ok(None);
        };
        let answer = self.answer_now(
            KeyRef {
                project: project.to_string(),
                subject: subject.to_string(),
                home: HOME.with(|h| h.borrow().clone()),
            },
            false,
        )?;
        let Some(key) = answer.key else {
            return Ok(None);
        };
        let aad = associated_data(subject, project, &request.manifest);
        boxed
            .as_str()
            .and_then(|b| base64::decode(b).ok())
            .and_then(|boxed| open_field(&key, &boxed, &aad))
            .map(Some)
            .ok_or_else(|| corrupt(subject))
    }

    /// Holds the stream of notices open from the first key the process asks for, and waits for it to
    /// have opened: a key fetched before it would be dropped at once.
    async fn follow_notices(self: &Arc<Self>) {
        let opened = self
            .notices
            .get_or_init(|| async {
                let (open, opened) = tokio::sync::watch::channel(false);
                let keyring = Arc::downgrade(self);
                self.io.spawn(async move {
                    let instance = instance_name();
                    let mut wait = Duration::from_millis(200);
                    while let Some(keyring) = keyring.upgrade() {
                        let ended = keyring.notices_once(&instance, &open).await;
                        keyring.drop_all();
                        let _ = open.send(true);
                        if matches!(ended, Err(status) if status.code() == Code::Unimplemented) {
                            return;
                        }
                        drop(keyring);
                        tokio::time::sleep(wait).await;
                        wait = (wait * 2).min(Duration::from_secs(5));
                    }
                });
                opened
            })
            .await;
        let mut opened = opened.clone();
        let _ = tokio::time::timeout(NOTICES_BOUND, opened.wait_for(|open| *open)).await;
    }

    async fn notices_once(
        &self,
        instance: &str,
        open: &tokio::sync::watch::Sender<bool>,
    ) -> Result<(), Status> {
        let request = proto::SubjectNoticesRequest {
            instance: instance.to_string(),
        };
        let mut notices = self
            .client
            .streaming::<proto::SubjectNotice>("/ankka.protocol.v1.Client/SubjectNotices", &request)
            .await?;
        self.drop_all();
        let _ = open.send(true);
        while let Some(notice) = notices.message().await? {
            self.drop_subject(&notice.project, &notice.subject);
            let ack = proto::SubjectNoticeAck {
                seq: notice.seq,
                instance: instance.to_string(),
            };
            self.client
                .unary(
                    "/ankka.protocol.v1.Client/AckSubjectNotice",
                    ack.encode_to_vec().into(),
                )
                .await?;
        }
        Ok(())
    }
}

/// What the platform knows this process by: its host and six random bytes, so two on one host are
/// two.
fn instance_name() -> String {
    let mut random = [0u8; 6];
    getrandom::fill(&mut random).expect("the system's source of random bytes answers");
    let host = std::env::var("HOSTNAME").unwrap_or_else(|_| "process".to_string());
    let suffix: String = random.iter().map(|b| format!("{b:02x}")).collect();
    format!("{host}-{suffix}")
}

#[cfg(test)]
mod tests {
    use super::*;

    fn fixture() -> Value {
        let path = concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/protocol/fixtures/personal/envelopes.json"
        );
        serde_json::from_slice(&std::fs::read(path).expect("the fixture")).expect("JSON")
    }

    fn bytes(text: &Value) -> Vec<u8> {
        base64::decode(text.as_str().unwrap()).unwrap()
    }

    fn str(of: &Value) -> &str {
        of.as_str().unwrap()
    }

    /// A keyring whose own project is `brand`, holding each `(project, subject)` given.
    fn holding(runtime: &tokio::runtime::Runtime, keys: &[(&str, &str, [u8; 32])]) -> Arc<Keyring> {
        let _entered = runtime.enter();
        let client = Arc::new(SidecarClient::new("127.0.0.1:1").unwrap());
        let keyring = Keyring::new(runtime.handle().clone(), client);
        let mut state = keyring.state();
        state.own = Some("brand".into());
        for (project, subject, key) in keys {
            state.put(named(project, subject), *key, Instant::now());
        }
        drop(state);
        keyring
    }

    fn named(project: &str, subject: &str) -> KeyRef {
        KeyRef {
            project: project.into(),
            subject: subject.into(),
            home: String::new(),
        }
    }

    #[test]
    fn every_envelope_of_the_fixture_is_written_exactly_and_read_back() {
        let fixture = fixture();
        let runtime = tokio::runtime::Runtime::new().unwrap();
        for case in fixture["cases"].as_array().unwrap() {
            let name = str(&case["name"]);
            let key: [u8; 32] = bytes(&case["key"]).try_into().unwrap();
            let nonce = bytes(&case["nonce"]).try_into().unwrap();
            let plain = str(&case["plaintext"]).as_bytes();
            let (project, subject) = (str(&case["project"]), str(&case["subject"]));
            let aad = associated_data(subject, project, str(&case["manifest"]));
            let boxed = base64::encode(&seal_field(&key, nonce, plain, &aad));
            assert_eq!(boxed, str(&case["envelope"]["c"]), "{name}");
            let keyring = holding(&runtime, &[(project, subject, key)]);
            let request = proto::KeyringOpenRequest {
                envelope: serde_json::to_vec(&case["envelope"]).unwrap(),
                manifest: str(&case["manifest"]).into(),
            };
            let opened = keyring.opened(&request).unwrap().expect("not erased");
            assert_eq!(opened, plain, "{name}");
        }
    }

    #[test]
    fn an_erased_envelope_reads_erased_and_a_changed_one_is_corrupt() {
        let fixture = fixture();
        let runtime = tokio::runtime::Runtime::new().unwrap();
        for case in fixture["erased"].as_array().unwrap() {
            let request = proto::KeyringOpenRequest {
                envelope: serde_json::to_vec(&case["envelope"]).unwrap(),
                manifest: String::new(),
            };
            assert_eq!(holding(&runtime, &[]).opened(&request), Ok(None));
        }
        let corrupted = fixture["corrupt"].as_array().unwrap();
        assert!(!corrupted.is_empty());
        for case in corrupted {
            let envelope = &case["envelope"];
            let key = bytes(&case["key"]).try_into().unwrap();
            let holder = (str(&envelope["project"]), str(&envelope["subject"]), key);
            let request = proto::KeyringOpenRequest {
                envelope: serde_json::to_vec(envelope).unwrap(),
                manifest: str(&case["manifest"]).into(),
            };
            let refused = holding(&runtime, &[holder]).opened(&request).unwrap_err();
            assert_eq!(refused.details[ERROR_KEY], CORRUPT, "{}", case["name"]);
        }
    }

    #[test]
    fn a_key_is_believed_for_five_minutes_and_one_no_notice_reaches_for_thirty_seconds() {
        let mut state = State {
            own: Some("brand".into()),
            ..Default::default()
        };
        let at = Instant::now();
        let after = |seconds| at + Duration::from_secs(seconds);
        let followed = KeyRef {
            home: "leeds".into(),
            ..named("brand", "p/2")
        };
        for (held, lasts) in [
            (named("brand", "p/1"), 300),
            (named("casino", "p/1"), 30),
            (followed, 30),
        ] {
            state.put(held.clone(), [1; 32], at);
            assert!(state.lookup(&held, after(lasts - 1)).is_some(), "{held:?}");
            assert!(state.lookup(&held, after(lasts)).is_none(), "{held:?}");
        }
    }

    #[test]
    fn the_key_used_longest_ago_makes_room() {
        let mut state = State::default();
        let at = Instant::now();
        for n in 0..MOST_KEYS {
            state.put(named("brand", &format!("p/{n}")), [0; 32], at);
        }
        state.lookup(&named("brand", "p/0"), at);
        state.put(named("brand", "one more"), [0; 32], at);
        assert_eq!(state.held.len(), MOST_KEYS);
        assert!(state.lookup(&named("brand", "p/0"), at).is_some());
        assert!(state.lookup(&named("brand", "p/1"), at).is_none());
    }
}
