//! A stand-in for an object store that speaks S3, as far as the process's client does: path-style
//! requests, listings two to a page, and every version of an object when it keeps them.

use std::collections::BTreeMap;
use std::convert::Infallible;
use std::net::SocketAddr;
use std::sync::{Arc, Mutex};

use bytes::Bytes;
use http_body_util::{BodyExt, Full};
use hyper::body::Incoming;
use hyper::{Request, Response};

#[derive(Default)]
pub struct Kept {
    /// What is kept, by bucket and name as the path wrote them, decoded.
    pub objects: BTreeMap<String, (String, Vec<u8>)>,
    /// The versions a listing of them answers, as XML; with none, the store has no such listing.
    pub versions: Option<String>,
    /// Every request: its method, path and query as they came.
    pub asked: Vec<String>,
}

#[derive(Clone, Default)]
pub struct Store(pub Arc<Mutex<Kept>>);

fn decoded(text: &str) -> String {
    let mut out = Vec::new();
    let mut rest = text.as_bytes();
    while let Some((&first, tail)) = rest.split_first() {
        rest = tail;
        if first == b'%' {
            let hex = std::str::from_utf8(&rest[..2]).unwrap();
            out.push(u8::from_str_radix(hex, 16).unwrap());
            rest = &rest[2..];
        } else {
            out.push(first);
        }
    }
    String::from_utf8(out).unwrap()
}

impl Store {
    /// Serves this store on a port of its own.
    pub async fn serve(&self) -> SocketAddr {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let address = listener.local_addr().unwrap();
        let store = self.clone();
        tokio::spawn(async move {
            loop {
                let (stream, _) = listener.accept().await.unwrap();
                let store = store.clone();
                let service = hyper::service::service_fn(move |request| {
                    let store = store.clone();
                    async move { Ok::<_, Infallible>(store.answer(request).await) }
                });
                tokio::spawn(
                    hyper::server::conn::http1::Builder::new()
                        .serve_connection(hyper_util::rt::TokioIo::new(stream), service),
                );
            }
        });
        address
    }

    async fn answer(&self, request: Request<Incoming>) -> Response<Full<Bytes>> {
        let say = |status: u16, body: String| {
            Response::builder()
                .status(status)
                .body(Full::from(body))
                .unwrap()
        };
        let header = |name: &str| {
            let value = request.headers().get(name);
            value.map_or(String::new(), |v| v.to_str().unwrap().to_string())
        };
        let (method, uri) = (request.method().to_string(), request.uri().clone());
        self.0.lock().unwrap().asked.push(format!("{method} {uri}"));
        let signed = header("authorization");
        if !signed.starts_with("AWS4-HMAC-SHA256 Credential=the-key/") {
            return say(403, "<Error><Code>AccessDenied</Code></Error>".into());
        }
        let path = decoded(uri.path().trim_start_matches('/'));
        let content_type = header("content-type");
        if method == "PUT" {
            // One that ends short of its length is never whole here, and nothing is kept.
            let Ok(body) = request.into_body().collect().await else {
                return say(400, String::new());
            };
            let kept = (content_type, body.to_bytes().to_vec());
            self.0.lock().unwrap().objects.insert(path, kept);
            return say(200, String::new());
        }
        let mut kept = self.0.lock().unwrap();
        if !path.contains('/') {
            let query: BTreeMap<String, String> = uri
                .query()
                .unwrap_or_default()
                .split('&')
                .filter_map(|p| p.split_once('='))
                .map(|(k, v)| (decoded(k), decoded(v)))
                .collect();
            if query.contains_key("versions") {
                return match &kept.versions {
                    None => say(501, "<Error><Code>NotImplemented</Code></Error>".into()),
                    Some(xml) => say(200, xml.clone()),
                };
            }
            let prefix = format!("{path}/{}", query["prefix"]);
            let after = query.get("continuation-token").cloned();
            let mut found: Vec<&String> = kept
                .objects
                .keys()
                .filter(|k| k.starts_with(&prefix) && after.as_ref().is_none_or(|a| *k > a))
                .collect();
            let more = found.len() > 2;
            found.truncate(2);
            let next = found.last().filter(|_| more).map_or(String::new(), |last| {
                format!("<NextContinuationToken>{last}</NextContinuationToken>")
            });
            let entries: String = found
                .iter()
                .map(|k| {
                    let name = k[path.len() + 1..].replace('&', "&amp;");
                    let length = kept.objects[*k].1.len();
                    format!(
                        "<Contents><Key>{name}</Key><Size>{length}</Size>\
                         <LastModified>2026-10-21T07:28:00.000Z</LastModified></Contents>"
                    )
                })
                .collect();
            return say(
                200,
                format!(
                    "<ListBucketResult><IsTruncated>{more}</IsTruncated>{next}{entries}</ListBucketResult>"
                ),
            );
        }
        if method == "DELETE" {
            kept.objects.remove(&path);
            return say(204, String::new());
        }
        match kept.objects.get(&path) {
            None => say(404, "<Error><Code>NoSuchKey</Code></Error>".into()),
            Some((content_type, body)) => Response::builder()
                .header("content-type", content_type)
                .header("content-length", body.len())
                .header("last-modified", "Wed, 21 Oct 2026 07:28:00 GMT")
                .body(Full::from(if method == "HEAD" {
                    Vec::new()
                } else {
                    body.clone()
                }))
                .unwrap(),
        }
    }
}
