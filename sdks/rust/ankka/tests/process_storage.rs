//! A process's buckets: one contract, run by a handler over each store a process may have, with
//! objects larger than a module may carry; what an S3 store is asked; and the URLs of the directory
//! store, answered by the service itself.
#![cfg(feature = "process")]

mod served;

use std::collections::BTreeMap;
use std::path::PathBuf;

use ankka::prelude::*;
use ankka::proto::{self, services};
use ankka::storage::{BucketExposure, Storage, StorageError, subject_prefix};
use ankka::testkit::InMemoryStorage;
use served::s3::Store;
use served::{NOWHERE, ask, channel, platform, responded, serve_in};

/// Above what one storage call of a module carries.
const LARGE: usize = 6_000_000;

struct Api;

impl Endpoint for Api {
    const ENDPOINT_ID: &'static str = "Api";
    const PREFIX: &'static str = "/api";

    fn acl() -> Acl {
        Acl::AllowAll
    }

    fn routes() -> Routes<Api> {
        Routes::new()
            .get("/contract", async |r: &Request| {
                contract(r.context().storage().expect("a route may reach a bucket")).await;
                Ok("kept".to_string())
            })
            .get(
                "/erase",
                async |r: &Request| -> Result<String, HttpProblem> {
                    let storage = r.context().storage().expect("a route may reach a bucket");
                    let gone = storage.default().erase(&player()).await?;
                    Ok(format!(
                        "{} {}",
                        gone.objects_erased,
                        gone.finality.to_wire()
                    ))
                },
            )
            .get(
                "/keep",
                async |r: &Request| -> Result<String, HttpProblem> {
                    let storage = r.context().storage().expect("a route may reach a bucket");
                    storage.default().put("a", b"a", "text/plain").await?;
                    Ok("kept".into())
                },
            )
    }
}

fn player() -> DataSubject {
    DataSubject::new("player").unwrap()
}

/// What every store does, in the words every SDK's does. Its panics are the test's.
async fn contract(storage: Storage) {
    let bucket = storage.default();
    // One object, through its life.
    let name = "listings/42/front photo.jpg";
    bucket.put(name, b"hello", "image/jpeg").await.unwrap();
    let read = bucket.get(name).await.unwrap().unwrap();
    assert_eq!((read.body.as_slice(), read.length), (&b"hello"[..], 5));
    assert_eq!(read.content_type, "image/jpeg");
    let info = bucket.stat(name).await.unwrap().unwrap();
    assert_eq!((info.name.as_str(), info.length), (name, 5));
    bucket.put(name, b"two!", "text/markdown").await.unwrap();
    let read = bucket.get(name).await.unwrap().unwrap();
    assert_eq!(
        (read.body.as_slice(), read.content_type.as_str()),
        (&b"two!"[..], "text/markdown")
    );
    bucket.delete(name).await.unwrap();
    bucket.delete(name).await.unwrap();
    assert!(bucket.get(name).await.unwrap().is_none());
    assert!(bucket.stat(name).await.unwrap().is_none());
    // One larger than a module may carry.
    let large: Vec<u8> = (0..LARGE).map(|i| (i % 251) as u8).collect();
    bucket.put("large", &large, "x/y").await.unwrap();
    assert!(bucket.get("large").await.unwrap().unwrap().body == large);
    // The same a part at a time, and refused where the whole is.
    let part = async || bucket.get_stream("large").await.unwrap().unwrap();
    let length = LARGE as u64;
    let copied = bucket.put_stream("copy", part().await, length, "x/y");
    copied.await.unwrap();
    assert!(bucket.get("copy").await.unwrap().unwrap().body == large);
    let undeclared = storage.bucket("nope");
    let refused = undeclared.put_stream("a", part().await, length, "x/y");
    let refused = refused.await.unwrap_err();
    assert!(matches!(refused, StorageError::Unavailable(_)), "{refused}");
    bucket.delete("copy").await.unwrap();
    bucket.delete("large").await.unwrap();
    // A listing, by prefix and in order, over more than one page.
    for name in ["paged/c", "paged/a", "paged/e&f", "paged/b", "other/x"] {
        bucket.put(name, b"x", "text/plain").await.unwrap();
    }
    let names = async |prefix: &str| -> Vec<String> {
        let listed = bucket.list(prefix).await.unwrap();
        listed.into_iter().map(|e| e.name).collect()
    };
    assert_eq!(
        names("paged/").await,
        ["paged/a", "paged/b", "paged/c", "paged/e&f"]
    );
    assert_eq!(names("").await.len(), 5);
    // Erasing a subject takes its own objects and no other's.
    let other = DataSubject::new("player/x").unwrap();
    let kept = format!("{}note.txt", subject_prefix(&other));
    for name in [
        format!("{}kyc.pdf", subject_prefix(&player())),
        format!("{}scans/front.jpg", subject_prefix(&player())),
        kept.clone(),
    ] {
        bucket.put(&name, b"x", "text/plain").await.unwrap();
    }
    assert_eq!(bucket.erase(&player()).await.unwrap().objects_erased, 2);
    assert_eq!(names("subjects/").await, [kept]);
    assert_eq!(bucket.erase(&player()).await.unwrap().objects_erased, 0);
    // The rules, and the addresses.
    let refused = bucket.put("a//b", b"", "text/plain").await.unwrap_err();
    assert!(refused.message().contains("empty segment"), "{refused}");
    let photos = storage.bucket("photos");
    let address = photos.url("42/front door.jpg").await.unwrap();
    assert!(address.ends_with("/42/front%20door.jpg"), "{address}");
    let span = Duration::of_hours(1);
    let signed = photos.signed_url("a", ankka::storage::SignedAccess::Read, span);
    let refused = signed.await.unwrap_err();
    assert!(
        refused.message().contains("bucket 'photos' is public"),
        "{refused}"
    );
    assert!(bucket.url("a").await.is_err());
    let signed = bucket
        .signed_url("a b.jpg", ankka::storage::SignedAccess::Keep, span)
        .await
        .unwrap();
    assert!(signed.contains("a%20b.jpg?"), "{signed}");
    let unknown = storage.bucket("nope").get("a").await.unwrap_err();
    assert!(matches!(unknown, StorageError::Unavailable(_)), "{unknown}");
    assert!(unknown.message().contains("'photos'"), "{unknown}");
}

/// A directory of its own, gone when the test is done.
struct Here(PathBuf);

impl Here {
    fn new(name: &str, descriptor: Option<&str>) -> Here {
        let here = std::env::temp_dir().join(format!("ankka-{}-{name}", std::process::id()));
        let _ = std::fs::remove_dir_all(&here);
        std::fs::create_dir_all(&here).unwrap();
        if let Some(text) = descriptor {
            std::fs::write(here.join("service.json"), text).unwrap();
        }
        Here(here)
    }
}

impl Drop for Here {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

const BUCKETS: &str = r#"{"name": "carts", "service": {"provisionObjectStorage": true,
    "buckets": [{"name": "photos", "exposure": "public"}]}}"#;

fn env(pairs: &[(&str, &str)]) -> BTreeMap<String, String> {
    let pairs = pairs.iter().map(|(k, v)| (k.to_string(), v.to_string()));
    pairs.collect()
}

async fn get(serving: &ankka::process::Serving, route: &str) -> (i32, String) {
    let request = proto::HttpRequest {
        endpoint_id: "Api".into(),
        route_id: format!("GET {route}"),
        ..Default::default()
    };
    let response = responded(ask(channel(serving.address()).await, request).await);
    (response.status, String::from_utf8(response.body).unwrap())
}

fn build() -> Service {
    Service::new("ankka-rust").endpoint(Api)
}

#[test]
fn every_store_of_a_process_keeps_the_contract() {
    platform().block_on(async {
        let here = Here::new("contract", Some(BUCKETS));
        let store = Store::default();
        let endpoint = format!("http://{}", store.serve().await);
        let s3 = env(&[
            ("ANKKA_S3_ENDPOINT", &endpoint),
            ("ANKKA_S3_REGION", "garage"),
            ("ANKKA_S3_BUCKET", "carts"),
            ("ANKKA_S3_ACCESS_KEY", "the-key"),
            ("ANKKA_S3_SECRET_KEY", "the-secret"),
            ("ANKKA_S3_PUBLIC_ENDPOINT", "https://objects.example"),
            ("ANKKA_S3_BUCKET_PHOTOS", "carts-photos"),
            ("ANKKA_S3_EXPOSURE_PHOTOS", "public"),
            ("ANKKA_S3_PUBLIC_URL_PHOTOS", "https://photos.example"),
        ]);
        for (which, environment) in [
            ("directory", env(&[])),
            ("memory", env(&[("ANKKA_STORAGE_BACKEND", "memory")])),
            ("s3", s3),
        ] {
            let serving = serve_in(build, NOWHERE, environment, here.0.clone());
            assert_eq!(
                get(&serving, "/contract").await,
                (200, "kept".into()),
                "{which}"
            );
        }
        let asked = &store.0.lock().unwrap().asked;
        assert!(
            asked.iter().any(|a| a.contains("continuation-token=")),
            "{asked:?}"
        );
        assert!(
            asked.contains(&"PUT /carts/listings/42/front%20photo.jpg".into()),
            "{asked:?}"
        );
    });
}

#[test]
fn an_erasure_removes_every_version_by_its_id_and_says_when_the_store_forgets_them() {
    platform().block_on(async {
        let store = Store::default();
        store.0.lock().unwrap().versions = Some(
            "<ListVersionsResult><IsTruncated>false</IsTruncated>\
             <Version><Key>subjects/player/a</Key><VersionId>v2</VersionId></Version>\
             <DeleteMarker><Key>subjects/player/b</Key><VersionId>m1</VersionId></DeleteMarker>\
             <Version><Key>subjects/player/a</Key><VersionId>v1</VersionId></Version>\
             </ListVersionsResult>"
                .into(),
        );
        let endpoint = format!("http://{}", store.serve().await);
        let environment = env(&[
            ("ANKKA_S3_ENDPOINT", &endpoint),
            ("ANKKA_S3_REGION", "garage"),
            ("ANKKA_S3_BUCKET", "carts"),
            ("ANKKA_S3_ACCESS_KEY", "the-key"),
            ("ANKKA_S3_SECRET_KEY", "the-secret"),
            ("ANKKA_S3_SOFT_DELETE_DAYS", "7"),
        ]);
        let serving = serve_in(build, NOWHERE, environment, std::env::temp_dir());
        let (status, said) = get(&serving, "/erase").await;
        assert_eq!((status, said.as_str()), (200, "2 after:PT168H"));
        let asked = store.0.lock().unwrap().asked.split_off(1);
        assert_eq!(
            asked,
            [
                "DELETE /carts/subjects/player/a?versionId=v2",
                "DELETE /carts/subjects/player/b?versionId=m1",
                "DELETE /carts/subjects/player/a?versionId=v1",
            ]
        );
    });
}

#[test]
fn a_store_that_cannot_be_reached_is_unavailable_and_so_is_a_bucket_never_asked_for() {
    platform().block_on(async {
        let away = env(&[
            ("ANKKA_S3_ENDPOINT", "http://127.0.0.1:1"),
            ("ANKKA_S3_REGION", "garage"),
            ("ANKKA_S3_BUCKET", "carts"),
            ("ANKKA_S3_ACCESS_KEY", "the-key"),
            ("ANKKA_S3_SECRET_KEY", "the-secret"),
        ]);
        let in_a_cluster = env(&[("KUBERNETES_SERVICE_HOST", "10.0.0.1")]);
        for (environment, says) in [
            (away, "cannot be reached"),
            (in_a_cluster, "provisionObjectStorage"),
        ] {
            let serving = serve_in(build, NOWHERE, environment, std::env::temp_dir());
            let (status, said) = get(&serving, "/keep").await;
            assert_eq!(status, 503, "{said}");
            assert!(said.contains(says), "{said}");
        }
    });
}

#[test]
fn a_process_whose_store_cannot_be_read_does_not_start() {
    let settings = |environment| ankka::process::Settings {
        listen: "127.0.0.1:0".parse().unwrap(),
        sidecar: NOWHERE.into(),
        workers: 1,
        environment,
        directory: std::env::temp_dir(),
    };
    for (pairs, says) in [
        (
            env(&[("ANKKA_STORAGE_BACKEND", "tape")]),
            "one of s3, directory or memory",
        ),
        (env(&[("ANKKA_STORAGE_BACKEND", "s3")]), "ANKKA_S3_ENDPOINT"),
        (env(&[("ANKKA_S3_ENDPOINT", "http://g")]), "ANKKA_S3_REGION"),
    ] {
        let refused = ankka::process::start(build, settings(pairs)).err().unwrap();
        assert!(refused[0].contains(says), "{refused:?}");
    }
}

/// What a browser asks for at `url`, as the platform forwards it to the service.
fn browsing(method: &str, url: &str, body: &[u8]) -> proto::HttpRequest {
    let (_, path) = url
        .split_once("/_ankka/storage/")
        .expect("the service's own");
    let (path, query) = path.split_once('?').unwrap_or((path, ""));
    let segments: Vec<String> = path.split('/').map(str::to_string).collect();
    let names: String = (1..segments.len()).map(|n| format!("/{{n{n}}}")).collect();
    proto::HttpRequest {
        endpoint_id: "ankka-storage".into(),
        route_id: format!("{method} /{{bucket}}{names}"),
        path_args: segments,
        query: query
            .split('&')
            .filter_map(|p| p.split_once('='))
            .map(|(name, value)| proto::http_request::Pair {
                name: name.into(),
                value: value.into(),
            })
            .collect(),
        content_type: "text/plain".into(),
        body: body.to_vec(),
        ..Default::default()
    }
}

struct Urls;

impl Endpoint for Urls {
    const ENDPOINT_ID: &'static str = "Api";
    const PREFIX: &'static str = "/api";

    fn acl() -> Acl {
        Acl::AllowAll
    }

    fn routes() -> Routes<Urls> {
        Routes::new().get(
            "/urls",
            async |r: &Request| -> Result<Vec<String>, HttpProblem> {
                use ankka::storage::SignedAccess::{Keep, Read};
                let storage = r.context().storage().expect("a route may reach a bucket");
                let photos = storage.bucket("photos");
                photos.put("42/front.txt", b"front", "text/plain").await?;
                let (bucket, hour) = (storage.default(), Duration::of_hours(1));
                Ok(vec![
                    bucket.signed_url("a b/c", Keep, hour).await?,
                    bucket.signed_url("a b/c", Read, hour).await?,
                    photos.url("42/front.txt").await?,
                ])
            },
        )
    }
}

#[test]
fn a_directory_stores_urls_are_answered_by_the_service_and_open_only_what_they_sign() {
    let here = Here::new("urls", Some(BUCKETS));
    let serving = serve_in(
        || Service::new("ankka-rust").endpoint(Urls),
        NOWHERE,
        env(&[]),
        here.0.clone(),
    );
    platform().block_on(async {
        let (_, said) = get(&serving, "/urls").await;
        let urls: Vec<String> = serde_json::from_str(&said).unwrap();
        let [keep, read, public] = urls.as_slice() else {
            panic!("{urls:?}")
        };
        let channel = channel(serving.address()).await;
        let browse = async |method: &str, url: &str, body: &[u8]| {
            let r = responded(ask(channel.clone(), browsing(method, url, body)).await);
            (r.status, String::from_utf8(r.body).unwrap())
        };
        assert_eq!(browse("GET", read, b"").await.0, 404);
        assert_eq!(browse("PUT", keep, b"kept by a browser").await.0, 200);
        assert_eq!(
            browse("GET", read, b"").await,
            (200, "kept by a browser".into())
        );
        assert_eq!(browse("GET", public, b"").await, (200, "front".into()));
        // A URL opens one object, one way, with its own signature.
        assert_eq!(browse("PUT", read, b"x").await.0, 403);
        assert_eq!(browse("GET", keep, b"").await.0, 403);
        assert_eq!(browse("GET", &read.replace("/c?", "/d?"), b"").await.0, 403);
        assert_eq!(
            browse("GET", &read.replace("expires=", "expires=9"), b"")
                .await
                .0,
            403
        );
        assert_eq!(browse("PUT", public, b"x").await.0, 403);
        assert_eq!(browse("GET", read, b"").await.1, "kept by a browser");

        // The platform is told of the endpoint when it is new enough to admit it.
        let mut client = services::discovery_client::DiscoveryClient::new(channel.clone());
        for (version, told) in [("1.24", true), ("1.20", false)] {
            let info = proto::SidecarInfo {
                protocol_version: version.into(),
                ..Default::default()
            };
            let spec = client.discover(info).await.unwrap().into_inner();
            let declared = spec.endpoints.iter().any(|e| e.prefix == "/_ankka/storage");
            assert_eq!(declared, told, "{version}");
        }
    });
}

/// The store of a unit test refuses what a module's runtime refuses, whatever hosts the service.
#[test]
fn a_unit_tests_store_keeps_the_bound_of_a_module() {
    let store = InMemoryStorage::new().declare("photos", BucketExposure::Public);
    let put = proto::StorageRequest {
        op: proto::storage_request::Op::Put as i32,
        name: "large".into(),
        body: Some(vec![0; LARGE]),
        ..Default::default()
    };
    let answered = store.answer(put).reply.unwrap();
    assert!(matches!(answered, proto::storage_reply::Reply::Error(_)));
}
