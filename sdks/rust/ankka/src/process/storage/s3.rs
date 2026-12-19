//! The S3 store: path-style requests signed here, a body streamed once with its length declared, a
//! listing a page at a time.

use std::collections::{BTreeMap, BTreeSet, HashSet};
use std::time::Duration;

use bytes::Bytes;
use http_body_util::{BodyExt, StreamBody, combinators::UnsyncBoxBody};
use hyper::body::Frame;
use hyper::{Method, Response};
use hyper_rustls::HttpsConnector;
use hyper_util::client::legacy::Client;
use hyper_util::client::legacy::connect::HttpConnector;
use hyper_util::rt::TokioExecutor;

use super::sigv4::{Base, Credentials, Signing, UNSIGNED, sha256};
use super::{Body, Kept, Opened, Reach, Refused, bad};
use crate::codec::time::Instant;
use crate::effects::ErrorCode;
use crate::proto;
use crate::storage::{BucketExposure, percent_encode, refusals};

const PREFIX: &str = "ANKKA_S3_";
/// How long the store may take to begin its answer, beside a second for each MiB it is sent.
const PATIENCE: Duration = Duration::from_secs(30);

/// One bucket and how to reach it.
#[derive(Debug, Clone)]
struct Target {
    base: Base,
    region: String,
    bucket: String,
    credentials: Option<Credentials>,
    /// Where the internet reaches the store, when the service's bucket is exposed.
    public: Option<Base>,
}

#[derive(Debug, Clone)]
struct Named {
    reach: Reach,
    target: Target,
    /// Where a public bucket is read.
    url: String,
}

/// The store's settings, from the `ANKKA_S3_` variables as the runtime reads them.
#[derive(Debug, Default)]
pub(crate) struct Settings {
    unnamed: Option<Target>,
    named: BTreeMap<String, Named>,
    /// How many days the store keeps what is deleted.
    soft_delete_days: Option<u32>,
}

impl Settings {
    pub(super) fn is_empty(&self) -> bool {
        self.unnamed.is_none() && self.named.is_empty()
    }

    /// The unnamed family (`ANKKA_S3_ENDPOINT`, `_REGION`, `_BUCKET`, `_ACCESS_KEY`, `_SECRET_KEY`,
    /// `_PUBLIC_ENDPOINT`); each named bucket the platform made (`_BUCKET_<NAME>`,
    /// `_EXPOSURE_<NAME>`, `_PUBLIC_URL_<NAME>`), sharing its endpoint and key; and each one the
    /// project supplied, with five variables of its own. An error names the variable that cannot
    /// be read.
    pub(super) fn read(env: &BTreeMap<String, String>) -> Result<Settings, String> {
        let get = |name: &str| {
            env.get(&format!("{PREFIX}{name}"))
                .map(String::as_str)
                .filter(|v| !v.is_empty())
        };
        let required = |name: &str| get(name).ok_or_else(|| format!("{PREFIX}{name} is not set"));
        let at = |name: &str, text: &str| {
            Base::parse(text).ok_or_else(|| {
                format!("{PREFIX}{name} is not a URL with a scheme and a host: '{text}'")
            })
        };
        let soft_delete_days = match get("SOFT_DELETE_DAYS").map(str::trim) {
            None | Some("") => None,
            Some(text) => Some(
                text.parse::<u32>()
                    .ok()
                    .filter(|days| *days >= 1 && !text.starts_with('+'))
                    .ok_or_else(|| {
                        format!(
                            "{PREFIX}SOFT_DELETE_DAYS is '{text}'; it is a whole number of days \
                             from 1"
                        )
                    })?,
            ),
        };
        let unnamed = match get("ENDPOINT") {
            None => None,
            Some(endpoint) => Some(Target {
                base: at("ENDPOINT", endpoint)?,
                region: required("REGION")?.to_string(),
                bucket: get("BUCKET").unwrap_or_default().to_string(),
                credentials: get("ACCESS_KEY")
                    .zip(get("SECRET_KEY"))
                    .map(|(a, s)| Credentials {
                        access_key: a.to_string(),
                        secret_key: s.to_string(),
                    }),
                public: get("PUBLIC_ENDPOINT")
                    .map(|p| at("PUBLIC_ENDPOINT", p))
                    .transpose()?,
            }),
        };
        let suffixes: BTreeSet<&str> = env
            .keys()
            .filter_map(|k| k.strip_prefix(PREFIX))
            .filter_map(|k| {
                k.strip_prefix("BUCKET_")
                    .or_else(|| k.strip_prefix("ENDPOINT_"))
            })
            .filter(|s| !s.is_empty())
            .collect();
        let mut named = BTreeMap::new();
        for suffix in suffixes {
            let name = suffix.to_lowercase().replace('_', "-");
            let of = |part: &str| format!("{part}_{suffix}");
            let bucket = if let Some(endpoint) = get(&of("ENDPOINT")) {
                Named {
                    reach: Reach::Supplied,
                    target: Target {
                        base: at(&of("ENDPOINT"), endpoint)?,
                        region: required(&of("REGION"))?.to_string(),
                        bucket: required(&of("BUCKET"))?.to_string(),
                        credentials: Some(Credentials {
                            access_key: required(&of("ACCESS_KEY"))?.to_string(),
                            secret_key: required(&of("SECRET_KEY"))?.to_string(),
                        }),
                        public: None,
                    },
                    url: String::new(),
                }
            } else {
                let bucket = required(&of("BUCKET"))?.to_string();
                let shared = unnamed.as_ref().ok_or_else(|| {
                    format!(
                        "bucket '{name}' ({PREFIX}BUCKET_{suffix}) is made by the platform and \
                         {PREFIX}ENDPOINT is not set"
                    )
                })?;
                let word = get(&of("EXPOSURE")).unwrap_or("private");
                let reach = Reach::read(word).ok_or_else(|| {
                    format!(
                        "{PREFIX}EXPOSURE_{suffix} is '{word}'; it is one of private, signed or \
                         public"
                    )
                })?;
                let url = get(&of("PUBLIC_URL")).unwrap_or_default();
                if reach.is(BucketExposure::Public) && url.is_empty() {
                    return Err(format!(
                        "bucket '{name}' is public and {PREFIX}PUBLIC_URL_{suffix} is not set"
                    ));
                }
                Named {
                    reach,
                    target: Target {
                        bucket,
                        ..shared.clone()
                    },
                    url: url.trim_end_matches('/').to_string(),
                }
            };
            named.insert(name, bucket);
        }
        Ok(Settings {
            unnamed: unnamed.filter(|t| !t.bucket.is_empty()),
            named,
            soft_delete_days,
        })
    }
}

type Sent = UnsyncBoxBody<Bytes, std::io::Error>;
type Answer = Response<hyper::body::Incoming>;

/// The store's buckets, by name.
pub(crate) struct S3 {
    settings: Settings,
    client: Client<HttpsConnector<HttpConnector>, Sent>,
}

impl S3 {
    pub(super) fn new(settings: Settings) -> S3 {
        // Named, never rustls's implicit default, which panics in a program whose other crates
        // bring a second provider. It is ring's, which is deprecated for lacking post-quantum key
        // exchange: the other, aws-lc, takes a C toolchain the static image's build does not have.
        #[allow(deprecated)]
        let provider = rustls::crypto::ring::default_provider();
        let connector = hyper_rustls::HttpsConnectorBuilder::new()
            .with_provider_and_webpki_roots(provider)
            .expect("ring has every cipher suite TLS needs")
            .https_or_http()
            .enable_http1()
            .build();
        S3 {
            settings,
            client: Client::builder(TokioExecutor::new()).build(connector),
        }
    }

    pub(super) fn bucket<'a>(&'a self, name: Option<&'a str>) -> Result<Bucket<'a>, Refused> {
        let missing = |message| (ErrorCode::Unavailable, message);
        let (reach, target, url) = match name {
            None => {
                let target = self
                    .settings
                    .unnamed
                    .as_ref()
                    .ok_or_else(|| missing(refusals::no_bucket()))?;
                let exposure = if target.public.is_some() {
                    BucketExposure::Signed
                } else {
                    BucketExposure::Private
                };
                (Reach::Declared(exposure), target, "")
            }
            Some(name) => {
                let named =
                    self.settings.named.get(name).ok_or_else(|| {
                        missing(refusals::unknown(name, self.settings.named.keys()))
                    })?;
                (named.reach, &named.target, named.url.as_str())
            }
        };
        Ok(Bucket {
            store: self,
            name,
            reach,
            target,
            url,
        })
    }
}

/// One bucket.
pub(super) struct Bucket<'a> {
    store: &'a S3,
    name: Option<&'a str>,
    reach: Reach,
    target: &'a Target,
    url: &'a str,
}

/// The text between a tag's two halves, from the first of them.
fn tag<'x>(xml: &'x str, name: &str) -> Option<&'x str> {
    let open = format!("<{name}>");
    let start = xml.find(&open)? + open.len();
    let end = xml[start..].find(&format!("</{name}>"))? + start;
    Some(&xml[start..end])
}

/// Every element named one of `names`, in order, each with its name and what it holds.
fn elements<'x>(xml: &'x str, names: &[&'static str]) -> Vec<(&'static str, &'x str)> {
    let mut found = Vec::new();
    let mut rest = xml;
    while let Some((at, name)) = names
        .iter()
        .filter_map(|n| rest.find(&format!("<{n}>")).map(|at| (at, *n)))
        .min()
    {
        let Some(held) = tag(&rest[at..], name) else {
            break;
        };
        found.push((name, held));
        rest = &rest[at + held.len() + 2 * name.len() + 5..];
    }
    found
}

fn unescaped(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    let mut rest = text;
    while let Some(at) = rest.find('&') {
        out.push_str(&rest[..at]);
        let Some(end) = rest[at..].find(';').map(|e| at + e) else {
            break;
        };
        let entity = &rest[at + 1..end];
        let number = entity
            .strip_prefix('#')
            .and_then(|n| match n.strip_prefix('x') {
                Some(hex) => u32::from_str_radix(hex, 16).ok(),
                None => n.parse().ok(),
            });
        match (entity, number.and_then(char::from_u32)) {
            ("amp", _) => out.push('&'),
            ("lt", _) => out.push('<'),
            ("gt", _) => out.push('>'),
            ("quot", _) => out.push('"'),
            ("apos", _) => out.push('\''),
            (_, Some(c)) => out.push(c),
            _ => out.push_str(&rest[at..=end]),
        }
        rest = &rest[end + 1..];
    }
    out.push_str(rest);
    out
}

/// `Wed, 21 Oct 2026 07:28:00 GMT` as the encoding writes an instant; the epoch when it is not one.
fn http_date(text: Option<&str>) -> String {
    const MONTHS: [&str; 12] = [
        "Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec",
    ];
    let read = || {
        let parts: Vec<&str> = text?.split_whitespace().collect();
        let [_, day, month, year, clock, _] = parts.as_slice() else {
            return None;
        };
        let month = MONTHS.iter().position(|m| m == month)? + 1;
        Instant::parse(&format!("{year}-{month:02}-{day:0>2}T{clock}Z")).ok()
    };
    read().unwrap_or(Instant::EPOCH).to_string()
}

impl Bucket<'_> {
    fn unreachable(&self, cause: impl std::fmt::Display) -> Refused {
        (
            ErrorCode::Unavailable,
            format!(
                "the object store at {} cannot be reached: {cause}",
                self.target.base
            ),
        )
    }

    fn unreadable(&self, cause: &str) -> Refused {
        (
            ErrorCode::Internal,
            format!(
                "the object store at {} answered with something unreadable: {cause}",
                self.target.base
            ),
        )
    }

    fn credentials(&self) -> Result<&Credentials, Refused> {
        self.target.credentials.as_ref().ok_or_else(|| {
            (
                ErrorCode::Unavailable,
                "this service has a bucket and no storage credential to sign with: it sets \
                 objectStorageCredential to false, so it reaches its bucket as its workload \
                 identity, with its store's own client"
                    .to_string(),
            )
        })
    }

    fn path(&self, name: &str) -> String {
        format!("/{}/{name}", self.target.bucket)
    }

    async fn send(
        &self,
        method: Method,
        path: &str,
        query: Vec<(String, String)>,
        body: Option<(Body, u64, &str)>,
    ) -> Result<Answer, Refused> {
        let empty = sha256(b"");
        let payload = if body.is_some() { UNSIGNED } else { &empty };
        let signing = Signing {
            method: method.as_str(),
            base: &self.target.base,
            path,
            query,
        };
        let mut headers = vec![("x-amz-content-sha256", payload)];
        if let Some((_, _, content_type)) = &body {
            headers.push(("content-type", content_type));
        }
        let now = Instant::from_epoch_millis(crate::abi::imports::now());
        let (stamp, authorization) = signing.sign(
            &headers,
            payload,
            self.credentials()?,
            &self.target.region,
            now,
        );
        let mut request = hyper::Request::builder()
            .method(method.clone())
            .uri(signing.url())
            .header("x-amz-date", stamp)
            .header("authorization", authorization);
        for (name, value) in headers {
            request = request.header(name, value);
        }
        let length = body.as_ref().map_or(0, |(_, length, _)| *length);
        let sent: Sent = match body {
            None => http_body_util::Empty::new()
                .map_err(|never| match never {})
                .boxed_unsync(),
            Some((body, length, _)) => {
                request = request.header("content-length", length);
                StreamBody::new(Framed(body)).boxed_unsync()
            }
        };
        let request = request.body(sent).map_err(|e| self.unreachable(e))?;
        let patience = PATIENCE + Duration::from_secs(length >> 20);
        match tokio::time::timeout(patience, self.store.client.request(request)).await {
            Ok(Ok(answer)) => Ok(answer),
            Ok(Err(e)) => {
                let cause = std::error::Error::source(&e).map_or(e.to_string(), |s| s.to_string());
                Err(self.unreachable(cause))
            }
            Err(_) => {
                Err(self.unreachable(format!("no answer within {} seconds", patience.as_secs())))
            }
        }
    }

    async fn text(&self, answer: Answer) -> Result<String, Refused> {
        let bytes = answer
            .into_body()
            .collect()
            .await
            .map_err(|e| self.unreachable(e))?
            .to_bytes();
        Ok(String::from_utf8_lossy(&bytes).into_owned())
    }

    fn refused(&self, status: u16, said: &str) -> Refused {
        let detail = tag(said, "Code").map_or(String::new(), |code| format!(": {code}"));
        (
            ErrorCode::Unavailable,
            format!(
                "the object store at {} refused the request ({status}){detail}",
                self.target.base
            ),
        )
    }

    async fn refusal(&self, answer: Answer) -> Refused {
        let status = answer.status().as_u16();
        let said = self.text(answer).await.unwrap_or_default();
        self.refused(status, &said)
    }

    pub(super) async fn put(
        &self,
        name: &str,
        body: Body,
        length: u64,
        content_type: &str,
    ) -> Result<(), Refused> {
        let body = Some((body, length, content_type));
        let answer = self
            .send(Method::PUT, &self.path(name), Vec::new(), body)
            .await?;
        if answer.status() != 200 {
            return Err(self.refusal(answer).await);
        }
        self.text(answer).await.map(|_| ())
    }

    fn described(answer: &Answer) -> Kept {
        let header = |name: &str| answer.headers().get(name).and_then(|v| v.to_str().ok());
        Kept {
            content_type: header("content-type")
                .unwrap_or("application/octet-stream")
                .to_string(),
            length: header("content-length")
                .and_then(|l| l.parse().ok())
                .unwrap_or_default(),
            last_kept: http_date(header("last-modified")),
        }
    }

    pub(super) async fn get(&self, name: &str) -> Result<Option<Opened>, Refused> {
        let answer = self
            .send(Method::GET, &self.path(name), Vec::new(), None)
            .await?;
        match answer.status().as_u16() {
            200 => {
                let kept = Bucket::described(&answer);
                Ok(Some(Opened {
                    content_type: kept.content_type,
                    length: kept.length,
                    last_kept: kept.last_kept,
                    body: Box::pin(Arriving(answer.into_body())),
                }))
            }
            404 => Ok(None),
            _ => Err(self.refusal(answer).await),
        }
    }

    pub(super) async fn stat(&self, name: &str) -> Result<Option<Kept>, Refused> {
        let answer = self
            .send(Method::HEAD, &self.path(name), Vec::new(), None)
            .await?;
        match answer.status().as_u16() {
            200 => Ok(Some(Bucket::described(&answer))),
            404 => Ok(None),
            status => Err(self.refused(status, "")),
        }
    }

    /// Deletes the object under `name`, or the one `version` of it.
    pub(super) async fn delete(&self, name: &str, version: Option<&str>) -> Result<(), Refused> {
        let query = version
            .map(|v| ("versionId".to_string(), v.to_string()))
            .into_iter()
            .collect();
        let answer = self
            .send(Method::DELETE, &self.path(name), query, None)
            .await?;
        match answer.status().as_u16() {
            200 | 204 | 404 => self.text(answer).await.map(|_| ()),
            _ => Err(self.refusal(answer).await),
        }
    }

    async fn listing(&self, query: Vec<(String, String)>) -> Result<(u16, String), Refused> {
        let path = format!("/{}", self.target.bucket);
        let answer = self.send(Method::GET, &path, query, None).await?;
        let status = answer.status().as_u16();
        Ok((status, self.text(answer).await?))
    }

    /// One page of the objects whose names begin with `prefix`.
    pub(super) async fn page(
        &self,
        prefix: &str,
        after: Option<&str>,
    ) -> Result<proto::ObjectEntries, Refused> {
        let mut query = vec![
            ("list-type".to_string(), "2".to_string()),
            ("prefix".to_string(), prefix.to_string()),
        ];
        if let Some(token) = after.filter(|t| !t.is_empty()) {
            query.push(("continuation-token".to_string(), token.to_string()));
        }
        let (status, xml) = self.listing(query).await?;
        if status != 200 {
            return Err(self.refused(status, &xml));
        }
        let mut entries = Vec::new();
        for (_, held) in elements(&xml, &["Contents"]) {
            let name =
                tag(held, "Key").ok_or_else(|| self.unreadable("a listing's entry has no Key"))?;
            let length = match tag(held, "Size").map(str::trim) {
                None | Some("") => 0,
                Some(size) => size.parse().map_err(|_| {
                    self.unreadable(&format!("a listing's Size is not a number: {size}"))
                })?,
            };
            entries.push(proto::ObjectEntry {
                name: unescaped(name),
                length,
                last_kept: tag(held, "LastModified")
                    .and_then(|t| Instant::parse(t.trim()).ok())
                    .unwrap_or(Instant::EPOCH)
                    .to_string(),
            });
        }
        entries.sort_by(|a, b| a.name.cmp(&b.name));
        let more = tag(&xml, "IsTruncated").map(str::trim) == Some("true");
        Ok(proto::ObjectEntries {
            entries,
            next: tag(&xml, "NextContinuationToken")
                .filter(|_| more)
                .map(unescaped),
        })
    }

    /// Removes every object under `prefix` and, on a store that keeps them, every version of each
    /// and every mark of a deletion. A store that lists no versions is listed plainly.
    pub(super) async fn erase(&self, prefix: &str) -> Result<proto::ErasedObjects, Refused> {
        let finality = match self.store.settings.soft_delete_days {
            None => "immediate".to_string(),
            Some(days) => {
                crate::erasure::Finality::After(crate::Duration::of_hours(i64::from(days) * 24))
                    .to_wire()
            }
        };
        let count = match self.versions(prefix).await? {
            Some(versions) => {
                let mut objects = HashSet::new();
                for (name, version) in versions {
                    let id = (!version.is_empty()).then_some(version.as_str());
                    self.delete(&name, id).await?;
                    if id.is_some() {
                        objects.insert(name);
                    }
                }
                objects.len()
            }
            None => {
                let (mut names, mut after) = (Vec::new(), None);
                loop {
                    let page = self.page(prefix, after.as_deref()).await?;
                    names.extend(page.entries.into_iter().map(|e| e.name));
                    after = page.next;
                    if after.is_none() {
                        break;
                    }
                }
                for name in &names {
                    self.delete(name, None).await?;
                }
                names.len()
            }
        };
        Ok(proto::ErasedObjects {
            count: count as u64,
            finality,
        })
    }

    /// Every version, and every mark of a deletion, under `prefix`; `None` from a store that lists
    /// none. Google's names a version its generation, and its pages are asked for by it.
    async fn versions(&self, prefix: &str) -> Result<Option<Vec<(String, String)>>, Refused> {
        let mut found = Vec::new();
        let (mut key, mut version, mut marker) =
            (String::new(), String::new(), "version-id-marker");
        loop {
            let mut query = vec![
                ("prefix".to_string(), prefix.to_string()),
                ("versions".to_string(), String::new()),
            ];
            if !key.is_empty() {
                query.push(("key-marker".to_string(), key.clone()));
            }
            if !version.is_empty() {
                query.push((marker.to_string(), version.clone()));
            }
            let (status, xml) = self.listing(query).await?;
            if status == 501 || xml.contains("<Code>NotImplemented</Code>") {
                return Ok(None);
            }
            if status != 200 {
                return Err(self.refused(status, &xml));
            }
            for (what, held) in elements(&xml, &["Version", "DeleteMarker"]) {
                let name = tag(held, "Key").ok_or_else(|| {
                    self.unreadable(&format!("a version listing's {what} has no Key"))
                })?;
                let id = tag(held, "VersionId").or_else(|| {
                    let generation = tag(held, "Generation");
                    if generation.is_some() {
                        marker = "generation-marker";
                    }
                    generation
                });
                found.push((unescaped(name), id.unwrap_or_default().trim().to_string()));
            }
            if tag(&xml, "IsTruncated").map(str::trim) != Some("true") {
                return Ok(Some(found));
            }
            key = tag(&xml, "NextKeyMarker")
                .map(unescaped)
                .unwrap_or_default();
            version = match tag(&xml, "NextGenerationMarker") {
                Some(generation) => {
                    marker = "generation-marker";
                    generation.to_string()
                }
                None => tag(&xml, "NextVersionIdMarker")
                    .unwrap_or_default()
                    .to_string(),
            };
        }
    }

    /// Where this bucket's signed URLs point, or why it signs none.
    pub(super) fn signs_at(&self) -> Result<&Base, Refused> {
        match (self.reach, self.name) {
            (Reach::Supplied, _) => Ok(&self.target.base),
            (reach, name) if name.is_none() || reach.is(BucketExposure::Signed) => self
                .target
                .public
                .as_ref()
                .ok_or_else(|| bad(refusals::not_exposed())),
            (Reach::Declared(exposure), name) => Err(bad(refusals::not_signed(
                name.unwrap_or_default(),
                exposure,
            ))),
        }
    }

    pub(super) fn signed_url(
        &self,
        base: &Base,
        name: &str,
        keep: bool,
        seconds: i64,
    ) -> Result<String, Refused> {
        let signing = Signing {
            method: if keep { "PUT" } else { "GET" },
            base,
            path: &self.path(name),
            query: Vec::new(),
        };
        let now = Instant::from_epoch_millis(crate::abi::imports::now());
        Ok(signing.presign(self.credentials()?, &self.target.region, seconds, now))
    }

    pub(super) fn url(&self, name: &str) -> Result<String, Refused> {
        if self.reach.is(BucketExposure::Public) && !self.url.is_empty() {
            return Ok(format!("{}/{}", self.url, percent_encode(name, false)));
        }
        Err(bad(super::not_public(self.name, self.reach)))
    }
}

/// A body's bytes as the frames HTTP sends.
struct Framed(Body);

impl futures_core::Stream for Framed {
    type Item = std::io::Result<Frame<Bytes>>;

    fn poll_next(
        mut self: std::pin::Pin<&mut Self>,
        cx: &mut std::task::Context<'_>,
    ) -> std::task::Poll<Option<Self::Item>> {
        self.0
            .as_mut()
            .poll_next(cx)
            .map(|part| part.map(|p| p.map(Frame::data)))
    }
}

/// An answer's bytes as they arrive.
struct Arriving(hyper::body::Incoming);

impl futures_core::Stream for Arriving {
    type Item = std::io::Result<Bytes>;

    fn poll_next(
        mut self: std::pin::Pin<&mut Self>,
        cx: &mut std::task::Context<'_>,
    ) -> std::task::Poll<Option<Self::Item>> {
        use http_body::Body as _;
        loop {
            let polled = std::pin::Pin::new(&mut self.0).poll_frame(cx);
            return std::task::Poll::Ready(match std::task::ready!(polled) {
                None => None,
                Some(Err(e)) => Some(Err(std::io::Error::other(e))),
                Some(Ok(frame)) => match frame.into_data() {
                    Ok(bytes) => Some(Ok(bytes)),
                    Err(_) => continue,
                },
            });
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn env(pairs: &[(&str, &str)]) -> BTreeMap<String, String> {
        pairs
            .iter()
            .map(|(k, v)| (format!("{PREFIX}{k}"), v.to_string()))
            .collect()
    }

    #[test]
    fn the_settings_are_the_platforms_buckets_and_the_projects_own() {
        let shared = [
            ("ENDPOINT", "http://garage:3900"),
            ("REGION", "garage"),
            ("BUCKET", "carts"),
            ("ACCESS_KEY", "a"),
            ("SECRET_KEY", "s"),
            ("BUCKET_PHOTOS", "carts-photos"),
            ("EXPOSURE_PHOTOS", "public"),
            ("PUBLIC_URL_PHOTOS", "https://photos.example/"),
            ("ENDPOINT_OLD_FILES", "https://s3.example/base/"),
            ("REGION_OLD_FILES", "eu-west-2"),
            ("BUCKET_OLD_FILES", "files"),
            ("ACCESS_KEY_OLD_FILES", "b"),
            ("SECRET_KEY_OLD_FILES", "t"),
        ];
        let s3 = S3::new(Settings::read(&env(&shared)).unwrap());
        let photos = s3.bucket(Some("photos")).unwrap();
        assert_eq!(
            photos.url("front door.jpg").unwrap(),
            "https://photos.example/front%20door.jpg"
        );
        assert_eq!(photos.target.credentials.as_ref().unwrap().access_key, "a");
        let old = s3.bucket(Some("old-files")).unwrap();
        assert_eq!(old.signs_at().unwrap().path, "/base");
        assert!(old.url("x").unwrap_err().1.contains("is supplied"));
        let unnamed = s3.bucket(None).unwrap();
        assert!(
            unnamed
                .signs_at()
                .unwrap_err()
                .1
                .contains("exposeObjectStorage")
        );
        let unknown = s3.bucket(Some("nope")).err().unwrap();
        assert_eq!(unknown.0, ErrorCode::Unavailable);
        assert!(
            unknown.1.contains("names 'old-files', 'photos'"),
            "{}",
            unknown.1
        );
    }

    #[test]
    fn settings_that_cannot_be_read_name_their_variable() {
        for (pairs, named) in [
            (vec![("ENDPOINT", "http://g")], "ANKKA_S3_REGION"),
            (vec![("ENDPOINT", "garage")], "ANKKA_S3_ENDPOINT"),
            (vec![("BUCKET_PHOTOS", "p")], "ANKKA_S3_ENDPOINT"),
            (vec![("SOFT_DELETE_DAYS", "0")], "SOFT_DELETE_DAYS"),
        ] {
            let refused = Settings::read(&env(&pairs)).unwrap_err();
            assert!(refused.contains(named), "{refused}");
        }
    }

    #[test]
    fn a_listing_is_read_with_its_names_unescaped_and_in_order() {
        let xml = "<ListBucketResult><IsTruncated>false</IsTruncated>\
                   <Contents><Key>b/&amp;2.jpg</Key><Size>7</Size></Contents>\
                   <Contents><Key>a&#x2F;1.jpg</Key></Contents></ListBucketResult>";
        let names: Vec<String> = elements(xml, &["Contents"])
            .iter()
            .map(|(_, held)| unescaped(tag(held, "Key").unwrap()))
            .collect();
        assert_eq!(names, ["b/&2.jpg", "a/1.jpg"]);
        let both = "<Version><Key>x</Key></Version><DeleteMarker><Key>y</Key></DeleteMarker>";
        let kinds: Vec<&str> = elements(both, &["Version", "DeleteMarker"])
            .iter()
            .map(|(k, _)| *k)
            .collect();
        assert_eq!(kinds, ["Version", "DeleteMarker"]);
    }

    #[test]
    fn the_date_a_store_answers_is_read() {
        let read = http_date(Some("Wed, 21 Oct 2026 07:28:00 GMT"));
        assert_eq!(read, "2026-10-21T07:28:00Z");
        assert_eq!(http_date(Some("yesterday")), "1970-01-01T00:00:00Z");
    }
}
