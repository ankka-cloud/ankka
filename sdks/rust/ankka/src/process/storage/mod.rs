//! A process's buckets. A module asks the runtime for an object and is handed it whole; a process
//! speaks to its store itself, so no object passes through the platform's own program and none is
//! too large.
//!
//! The store is chosen from the environment as the runtime chooses its own:
//! `ANKKA_STORAGE_BACKEND` when it is set (`s3`, `directory` or `memory`); otherwise S3 when the
//! platform has given the service a bucket, and a directory (`ANKKA_STORAGE_DIR`, by default
//! `.ankka/storage`) on a developer's machine. A directory's URLs are answered by the service itself,
//! at `/_ankka/storage`.

mod directory;
pub(crate) mod endpoint;
mod s3;
mod sigv4;

use std::collections::BTreeMap;
use std::path::Path;
use std::pin::Pin;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::task::{Context, Poll};

use bytes::Bytes;
use futures_core::Stream;

pub(crate) use directory::Directory;

use crate::effects::{CommandError, ErrorCode};
use crate::proto::storage_reply::Reply;
use crate::proto::storage_request::{Access, Op};
use crate::proto::{self};
use crate::storage::{
    BucketExposure, DEFAULT_SIGNED_URL_SECONDS, name_problem, prefix_problem, refusals,
    span_problem,
};
use crate::testkit::unit::InMemoryStorage;

/// An object's bytes as they come.
pub(crate) type Body = Pin<Box<dyn Stream<Item = std::io::Result<Bytes>> + Send>>;

/// Why a store did not do what it was asked.
pub(crate) type Refused = (ErrorCode, String);

fn bad(message: String) -> Refused {
    (ErrorCode::BadRequest, message)
}

/// How a bucket is reached, a bucket the project supplied among the ways: its own store, which the
/// service signs for with the credential it was given.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Reach {
    Declared(BucketExposure),
    Supplied,
}

impl Reach {
    fn word(self) -> &'static str {
        match self {
            Reach::Declared(exposure) => exposure.word(),
            Reach::Supplied => "supplied",
        }
    }

    fn read(word: &str) -> Option<Reach> {
        [
            BucketExposure::Private,
            BucketExposure::Signed,
            BucketExposure::Public,
        ]
        .into_iter()
        .find(|e| e.word() == word)
        .map(Reach::Declared)
    }

    fn is(self, exposure: BucketExposure) -> bool {
        self == Reach::Declared(exposure)
    }
}

/// An object as a store reads it.
pub(crate) struct Opened {
    pub(crate) content_type: String,
    pub(crate) length: u64,
    pub(crate) last_kept: String,
    pub(crate) body: Body,
}

/// What a store keeps under a name.
pub(crate) struct Kept {
    pub(crate) content_type: String,
    pub(crate) length: u64,
    pub(crate) last_kept: String,
}

/// How much of a body has passed, and whether it ended before its length. One left unread, by a store
/// that could not be reached, did not.
#[derive(Default)]
pub(crate) struct Passed {
    bytes: AtomicU64,
    short: AtomicBool,
}

impl Passed {
    pub(crate) fn ended_short(&self) -> bool {
        self.short.load(Ordering::Relaxed)
    }
}

/// One stream of exactly `length` bytes of another, counting what has passed.
struct Exactly {
    body: Body,
    left: u64,
    passed: Arc<Passed>,
}

impl Stream for Exactly {
    type Item = std::io::Result<Bytes>;

    fn poll_next(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Option<Self::Item>> {
        if self.left == 0 {
            return Poll::Ready(None);
        }
        match self.body.as_mut().poll_next(cx) {
            Poll::Ready(Some(Ok(mut part))) => {
                let most = usize::try_from(self.left).unwrap_or(usize::MAX);
                part.truncate(most);
                self.left -= part.len() as u64;
                self.passed
                    .bytes
                    .fetch_add(part.len() as u64, Ordering::Relaxed);
                Poll::Ready(Some(Ok(part)))
            }
            Poll::Ready(None) => {
                // An error, so that a store being sent it does not take what came for the whole.
                self.passed.short.store(true, Ordering::Relaxed);
                self.left = 0;
                Poll::Ready(Some(Err(std::io::ErrorKind::UnexpectedEof.into())))
            }
            other => other,
        }
    }
}

/// `body` cut at `length`, and how much of it has been read.
fn exactly(body: Body, length: u64) -> (Body, Arc<Passed>) {
    let passed = Arc::new(Passed::default());
    let cut = Exactly {
        body,
        left: length,
        passed: passed.clone(),
    };
    (Box::pin(cut), passed)
}

fn not_public(bucket: Option<&str>, reach: Reach) -> String {
    match reach {
        Reach::Declared(exposure) => refusals::not_public(bucket, exposure),
        Reach::Supplied => format!(
            "bucket '{}' is {}; an address with no signature is a public bucket's",
            bucket.unwrap_or_default(),
            reach.word()
        ),
    }
}

fn short(declared: u64, read: u64) -> Refused {
    bad(format!(
        "the stream ended after {read} of its declared {declared} bytes; nothing was kept"
    ))
}

/// Bytes already in hand, as a body.
pub(crate) fn whole(bytes: Vec<u8>) -> Body {
    Box::pin(tokio_stream::once(Ok(Bytes::from(bytes))))
}

/// Reads a body to its end.
pub(crate) async fn read(mut body: Body) -> std::io::Result<Vec<u8>> {
    let mut out = Vec::new();
    while let Some(part) = std::future::poll_fn(|cx| body.as_mut().poll_next(cx)).await {
        out.extend_from_slice(&part?);
    }
    Ok(out)
}

/// What `service.json` declares of buckets, so that the stores of a developer's machine refuse the
/// names a deployed service would.
pub(crate) struct Declared {
    unnamed: bool,
    named: BTreeMap<String, Reach>,
}

impl Declared {
    /// What the descriptor in `dir` declares; `None` when there is none.
    fn read(dir: &Path) -> Result<Option<Declared>, String> {
        let file = dir.join("service.json");
        let text = match std::fs::read(&file) {
            Ok(text) => text,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(None),
            Err(e) => return Err(format!("{} cannot be read: {e}", file.display())),
        };
        let parsed: serde_json::Value = serde_json::from_slice(&text)
            .map_err(|e| format!("{} cannot be read: {e}", file.display()))?;
        let service = &parsed["service"];
        let mut named = BTreeMap::new();
        for bucket in service["buckets"].as_array().into_iter().flatten() {
            let name = bucket["name"].as_str().unwrap_or_default().to_string();
            let reach = if bucket["supplied"].is_null() {
                let word = bucket["exposure"].as_str().unwrap_or("private");
                Reach::read(word).ok_or_else(|| {
                    format!(
                        "buckets: '{name}' has exposure '{word}'; it is one of private, signed or \
                         public"
                    )
                })?
            } else {
                Reach::Supplied
            };
            named.insert(name, reach);
        }
        Ok(Some(Declared {
            unnamed: service["provisionObjectStorage"] == true,
            named,
        }))
    }
}

/// What stands behind every bucket of the service.
pub(crate) enum Store {
    S3(Box<s3::S3>),
    Directory(Arc<Directory>),
    Memory(InMemoryStorage),
    /// The service asked for no bucket.
    None,
}

impl Store {
    /// The store `env` names for a service run in `dir`, or the variable that cannot be read: a
    /// service that cannot reach its buckets does not start.
    pub(crate) fn choose(env: &BTreeMap<String, String>, dir: &Path) -> Result<Store, String> {
        let settings = s3::Settings::read(env)?;
        let set = |name: &str| env.get(name).map(|v| v.trim()).filter(|v| !v.is_empty());
        let backend = match set("ANKKA_STORAGE_BACKEND") {
            Some("s3") if settings.is_empty() => {
                return Err(
                    "ANKKA_STORAGE_BACKEND is s3 and ANKKA_S3_ENDPOINT is not set: the s3 \
                            store needs an endpoint"
                        .to_string(),
                );
            }
            Some(word @ ("s3" | "directory" | "memory")) => word,
            Some(word) => {
                return Err(format!(
                    "ANKKA_STORAGE_BACKEND is '{word}'; it is one of s3, directory or memory"
                ));
            }
            None if !settings.is_empty() => "s3",
            None if !env.contains_key("KUBERNETES_SERVICE_HOST") => "directory",
            None => return Ok(Store::None),
        };
        match backend {
            "s3" => Ok(Store::S3(Box::new(s3::S3::new(settings)))),
            "memory" => {
                let declared = Declared::read(dir)?;
                let mut store =
                    InMemoryStorage::for_process(declared.as_ref().is_none_or(|d| d.unnamed));
                for (name, reach) in declared.into_iter().flat_map(|d| d.named) {
                    store = store.declare(
                        &name,
                        match reach {
                            Reach::Declared(exposure) => exposure,
                            Reach::Supplied => BucketExposure::Signed,
                        },
                    );
                }
                Ok(Store::Memory(store))
            }
            _ => {
                let root = dir.join(set("ANKKA_STORAGE_DIR").unwrap_or(".ankka/storage"));
                let host = match set("ANKKA_HTTP_INTERFACE") {
                    None | Some("0.0.0.0") => "127.0.0.1",
                    Some(host) => host,
                };
                let port = set("ANKKA_HTTP_PORT").unwrap_or("9000");
                Ok(Store::Directory(Arc::new(Directory::new(
                    root,
                    Declared::read(dir)?,
                    format!("http://{host}:{port}"),
                ))))
            }
        }
    }

    /// The directory store, when that is what this is.
    pub(crate) fn directory(&self) -> Option<&Arc<Directory>> {
        match self {
            Store::Directory(directory) => Some(directory),
            _ => None,
        }
    }

    /// Answers one request as the runtime's `storage` import does, with a body of any size.
    pub(crate) async fn answer(&self, request: proto::StorageRequest) -> proto::StorageReply {
        let reply = match self.respond(request).await {
            Ok(reply) => reply,
            Err((code, message)) => Reply::Error(CommandError::new(code, message).to_proto()),
        };
        proto::StorageReply { reply: Some(reply) }
    }

    async fn respond(&self, r: proto::StorageRequest) -> Result<Reply, Refused> {
        if let Store::Memory(store) = self {
            return Ok(store.answer(r).reply.expect("the memory store answers"));
        }
        let op = Op::try_from(r.op)
            .map_err(|_| bad(format!("storage operation {} is not known", r.op)))?;
        let bucket = r.bucket.as_deref();
        let done = || Reply::Done(proto::Empty {});
        let problem = match op {
            Op::List => prefix_problem(&r.name),
            Op::Erase => None,
            _ => name_problem(&r.name),
        };
        // A bucket the service has not is said before a name that breaks a rule, as the runtime does.
        self.reach(bucket)?;
        if let Some(problem) = problem {
            return Err(bad(problem));
        }
        Ok(match op {
            Op::Put => {
                let body = r.body.unwrap_or_default();
                let length = body.len() as u64;
                self.put(bucket, &r.name, whole(body), length, &r.content_type)
                    .await?;
                done()
            }
            Op::Get => match self.get(bucket, &r.name).await? {
                None => done(),
                Some(o) => Reply::Object(proto::StoredObject {
                    content_type: o.content_type,
                    last_kept: o.last_kept,
                    body: read(o.body).await.map_err(|e| {
                        (
                            ErrorCode::Unavailable,
                            format!("the object stopped coming: {e}"),
                        )
                    })?,
                    length: o.length,
                }),
            },
            Op::Stat => match self.stat(bucket, &r.name).await? {
                None => done(),
                Some(k) => Reply::Info(proto::ObjectInfo {
                    name: r.name,
                    content_type: k.content_type,
                    length: k.length,
                    last_kept: k.last_kept,
                }),
            },
            Op::Delete => {
                match self {
                    Store::S3(s) => s.bucket(bucket)?.delete(&r.name, None).await?,
                    Store::Directory(d) => d.delete(bucket, &r.name)?,
                    _ => unreachable!("answered above"),
                }
                done()
            }
            Op::List => Reply::Entries(match self {
                Store::S3(s) => {
                    s.bucket(bucket)?
                        .page(&r.name, r.continuation.as_deref())
                        .await?
                }
                Store::Directory(d) => d.list(bucket, &r.name)?,
                _ => unreachable!("answered above"),
            }),
            Op::SignedUrl => {
                let seconds = match i64::from(r.expires_seconds) {
                    0 => DEFAULT_SIGNED_URL_SECONDS,
                    s => s,
                };
                let keep = r.access == Access::Keep as i32;
                Reply::Url(self.signed_url(bucket, &r.name, keep, seconds)?)
            }
            Op::Url => Reply::Url(match self {
                Store::S3(s) => s.bucket(bucket)?.url(&r.name)?,
                Store::Directory(d) => d.url(bucket, &r.name)?,
                _ => unreachable!("answered above"),
            }),
            Op::Erase => {
                let subject = crate::personal::DataSubject::new(r.name).map_err(|e| bad(e.0))?;
                let prefix = crate::storage::subject_prefix(&subject);
                Reply::Erased(match self {
                    Store::S3(s) => s.bucket(bucket)?.erase(&prefix).await?,
                    Store::Directory(d) => d.erase(bucket, &prefix)?,
                    _ => unreachable!("answered above"),
                })
            }
        })
    }

    /// Refuses a bucket the service has not.
    fn reach(&self, bucket: Option<&str>) -> Result<(), Refused> {
        match self {
            Store::S3(s) => s.bucket(bucket).map(|_| ()),
            Store::Directory(d) => d.reach(bucket).map(|_| ()),
            Store::Memory(_) => Ok(()),
            Store::None => Err((
                ErrorCode::Unavailable,
                match bucket {
                    None => refusals::no_bucket(),
                    Some(name) => refusals::unknown(name, std::iter::empty()),
                },
            )),
        }
    }

    /// Keeps exactly `length` bytes of `body` under `name`. One that ends before them keeps
    /// nothing, and what was there stays.
    pub(crate) async fn put(
        &self,
        bucket: Option<&str>,
        name: &str,
        body: Body,
        length: u64,
        content_type: &str,
    ) -> Result<(), Refused> {
        self.reach(bucket)?;
        if let Some(problem) = name_problem(name) {
            return Err(bad(problem));
        }
        let (body, passed) = exactly(body, length);
        let kept = match self {
            Store::S3(s) => {
                s.bucket(bucket)?
                    .put(name, body, length, content_type)
                    .await
            }
            Store::Directory(d) => d.put(bucket, name, body, length, content_type).await,
            Store::Memory(m) => {
                let bytes = read(body)
                    .await
                    .map_err(|e| bad(format!("the body could not be read: {e}")))?;
                let answered = m.answer(proto::StorageRequest {
                    bucket: bucket.map(str::to_string),
                    op: Op::Put as i32,
                    name: name.to_string(),
                    content_type: content_type.to_string(),
                    body: Some(bytes),
                    ..Default::default()
                });
                match answered.reply {
                    Some(Reply::Error(e)) => Err((ErrorCode::from_proto(e.code), e.message)),
                    _ => Ok(()),
                }
            }
            Store::None => unreachable!("refused above"),
        };
        if passed.ended_short() {
            return Err(short(length, passed.bytes.load(Ordering::Relaxed)));
        }
        kept
    }

    /// The object under `name`, its bytes read as they are taken.
    pub(crate) async fn get(
        &self,
        bucket: Option<&str>,
        name: &str,
    ) -> Result<Option<Opened>, Refused> {
        self.reach(bucket)?;
        if let Some(problem) = name_problem(name) {
            return Err(bad(problem));
        }
        match self {
            Store::S3(s) => s.bucket(bucket)?.get(name).await,
            Store::Directory(d) => d.get(bucket, name).await,
            Store::Memory(m) => {
                let request = proto::StorageRequest {
                    bucket: bucket.map(str::to_string),
                    op: Op::Get as i32,
                    name: name.to_string(),
                    ..Default::default()
                };
                match m.answer(request).reply {
                    Some(Reply::Object(o)) => Ok(Some(Opened {
                        content_type: o.content_type,
                        length: o.length,
                        last_kept: o.last_kept,
                        body: whole(o.body),
                    })),
                    Some(Reply::Error(e)) => Err((ErrorCode::from_proto(e.code), e.message)),
                    _ => Ok(None),
                }
            }
            Store::None => unreachable!("refused above"),
        }
    }

    async fn stat(&self, bucket: Option<&str>, name: &str) -> Result<Option<Kept>, Refused> {
        match self {
            Store::S3(s) => s.bucket(bucket)?.stat(name).await,
            Store::Directory(d) => d.stat(bucket, name),
            _ => unreachable!("answered above"),
        }
    }

    fn signed_url(
        &self,
        bucket: Option<&str>,
        name: &str,
        keep: bool,
        seconds: i64,
    ) -> Result<String, Refused> {
        let sign = |sign: &dyn Fn() -> Result<String, Refused>| match span_problem(seconds) {
            Some(problem) => Err(bad(problem)),
            None => sign(),
        };
        match self {
            Store::S3(s) => {
                let bucket = s.bucket(bucket)?;
                let base = bucket.signs_at()?;
                sign(&|| bucket.signed_url(base, name, keep, seconds))
            }
            Store::Directory(d) => {
                d.signs(bucket)?;
                sign(&|| d.signed_url(bucket, name, keep, seconds))
            }
            _ => unreachable!("answered above"),
        }
    }
}
