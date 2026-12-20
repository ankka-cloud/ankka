//! The directory store: a service's buckets on a developer's machine, in the runtime's own layout,
//! so a service in any language reads what another kept. A directory per bucket (`_default` for the
//! unnamed one), an object's name encoded into one file name under `objects/`, and beside it under
//! `meta/` its name, content type, length and when it was kept. A put writes a file elsewhere and
//! moves it into place, so one that ends short leaves what was there.

use std::collections::BTreeMap;
use std::path::PathBuf;
use std::sync::{OnceLock, RwLock};

use serde::{Deserialize, Serialize};
use tokio::io::{AsyncReadExt, AsyncWriteExt};

use super::sigv4::{hex, hmac, sha256};
use super::{Body, Declared, Kept, Opened, Reach, Refused, bad};
use crate::codec::time::Instant;
use crate::effects::ErrorCode;
use crate::proto;
use crate::storage::{BucketExposure, bucket_name_problem, percent_encode, refusals};

/// Where a service answers its directory store's URLs.
pub(super) const PATH: &str = "/_ankka/storage";
/// The unnamed bucket's directory: no bucket's name begins with `_`.
pub(super) const UNNAMED: &str = "_default";
/// The deepest name whose address keeps its slashes: the platform matches a route by whole
/// segments, so one is declared for each depth up to this, and a deeper name travels as one.
pub(super) const DEEPEST: usize = 16;

/// An object's record under `meta/`.
#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct Meta {
    name: String,
    content_type: String,
    length: u64,
    last_kept: String,
}

pub(crate) struct Directory {
    root: PathBuf,
    declared: Option<Declared>,
    /// The service's own HTTP address, which its URLs are at.
    address: RwLock<String>,
    key: OnceLock<Vec<u8>>,
}

fn file_of(name: &str) -> String {
    let encoded = percent_encode(name, true);
    if encoded.len() <= 200 {
        encoded
    } else {
        format!("h-{}", sha256(name.as_bytes()))
    }
}

fn random_name() -> String {
    let mut bytes = [0u8; 16];
    getrandom::fill(&mut bytes).expect("the system's source of random bytes answers");
    hex(&bytes)
}

impl Directory {
    pub(super) fn new(root: PathBuf, declared: Option<Declared>, address: String) -> Directory {
        Directory {
            root,
            declared,
            address: RwLock::new(address),
            key: OnceLock::new(),
        }
    }

    pub(crate) fn reached_at(&self, address: &str) {
        *self.address.write().expect("nothing panics holding it") = address.to_string();
    }

    fn failed(&self, e: impl std::fmt::Display) -> Refused {
        (
            ErrorCode::Unavailable,
            format!(
                "the directory store at {} cannot be used: {e}",
                self.root.display()
            ),
        )
    }

    /// How `bucket` is reached. With no descriptor beside the service, any name is a private
    /// bucket and the unnamed one is signed.
    pub(super) fn reach(&self, bucket: Option<&str>) -> Result<Reach, Refused> {
        let missing = |message| (ErrorCode::Unavailable, message);
        match (bucket, &self.declared) {
            (None, Some(d)) if !d.unnamed => Err(missing(refusals::no_bucket())),
            (None, _) => Ok(Reach::Declared(BucketExposure::Signed)),
            (Some(name), Some(d)) => d
                .named
                .get(name)
                .copied()
                .ok_or_else(|| missing(refusals::unknown(name, d.named.keys()))),
            (Some(name), None) => match bucket_name_problem(name) {
                Some(problem) => Err(bad(problem)),
                None => Ok(Reach::Declared(BucketExposure::Private)),
            },
        }
    }

    fn dir(&self, bucket: Option<&str>, part: &str) -> PathBuf {
        self.root.join(bucket.unwrap_or(UNNAMED)).join(part)
    }

    fn meta_file(&self, bucket: Option<&str>, name: &str) -> PathBuf {
        self.dir(bucket, "meta")
            .join(format!("{}.json", file_of(name)))
    }

    pub(super) async fn put(
        &self,
        bucket: Option<&str>,
        name: &str,
        mut body: Body,
        length: u64,
        content_type: &str,
    ) -> Result<(), Refused> {
        let scratch = self.root.join(".tmp");
        let objects = self.dir(bucket, "objects");
        for dir in [&objects, &self.dir(bucket, "meta"), &scratch] {
            std::fs::create_dir_all(dir).map_err(|e| self.failed(e))?;
        }
        let part = Scratch(scratch.join(format!("{}.part", random_name())));
        let mut file = tokio::fs::File::create(&part.0)
            .await
            .map_err(|e| self.failed(e))?;
        while let Some(bytes) = std::future::poll_fn(|cx| body.as_mut().poll_next(cx)).await {
            let bytes = bytes.map_err(|e| bad(format!("the body could not be read: {e}")))?;
            file.write_all(&bytes).await.map_err(|e| self.failed(e))?;
        }
        file.flush().await.map_err(|e| self.failed(e))?;
        drop(file);
        let meta = Meta {
            name: name.to_string(),
            content_type: content_type.to_string(),
            length,
            last_kept: Instant::from_epoch_millis(crate::abi::imports::now()).to_string(),
        };
        let written = Scratch(scratch.join(format!("{}.meta", random_name())));
        let meta = serde_json::to_vec(&meta).map_err(|e| self.failed(e))?;
        std::fs::write(&written.0, meta)
            .and_then(|()| std::fs::rename(&part.0, objects.join(file_of(name))))
            .and_then(|()| std::fs::rename(&written.0, self.meta_file(bucket, name)))
            .map_err(|e| self.failed(e))
    }

    fn meta(&self, bucket: Option<&str>, name: &str) -> Result<Option<Meta>, Refused> {
        match std::fs::read(self.meta_file(bucket, name)) {
            Ok(bytes) => serde_json::from_slice(&bytes)
                .map(Some)
                .map_err(|e| self.failed(e)),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(None),
            Err(e) => Err(self.failed(e)),
        }
    }

    pub(super) fn stat(&self, bucket: Option<&str>, name: &str) -> Result<Option<Kept>, Refused> {
        Ok(self.meta(bucket, name)?.map(|m| Kept {
            content_type: m.content_type,
            length: m.length,
            last_kept: m.last_kept,
        }))
    }

    pub(super) async fn get(
        &self,
        bucket: Option<&str>,
        name: &str,
    ) -> Result<Option<Opened>, Refused> {
        let Some(kept) = self.stat(bucket, name)? else {
            return Ok(None);
        };
        let file = self.dir(bucket, "objects").join(file_of(name));
        let mut file = match tokio::fs::File::open(file).await {
            Ok(file) => file,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(None),
            Err(e) => return Err(self.failed(e)),
        };
        // Read ahead by a part or two, as fast as whoever reads takes them.
        let (parts, body) = tokio::sync::mpsc::channel(2);
        tokio::spawn(async move {
            loop {
                let mut part = bytes::BytesMut::with_capacity(64 * 1024);
                let read = match file.read_buf(&mut part).await {
                    Ok(0) => return,
                    Ok(_) => Ok(part.freeze()),
                    Err(e) => Err(e),
                };
                let ended = read.is_err();
                if parts.send(read).await.is_err() || ended {
                    return;
                }
            }
        });
        Ok(Some(Opened {
            content_type: kept.content_type,
            length: kept.length,
            last_kept: kept.last_kept,
            body: Box::pin(tokio_stream::wrappers::ReceiverStream::new(body)),
        }))
    }

    pub(super) fn delete(&self, bucket: Option<&str>, name: &str) -> Result<(), Refused> {
        let object = self.dir(bucket, "objects").join(file_of(name));
        for file in [self.meta_file(bucket, name), object] {
            match std::fs::remove_file(file) {
                Err(e) if e.kind() != std::io::ErrorKind::NotFound => return Err(self.failed(e)),
                _ => {}
            }
        }
        Ok(())
    }

    /// Every object whose name begins with `prefix`, whole: there is no more than a laptop's worth.
    pub(super) fn list(
        &self,
        bucket: Option<&str>,
        prefix: &str,
    ) -> Result<proto::ObjectEntries, Refused> {
        let found = match std::fs::read_dir(self.dir(bucket, "meta")) {
            Ok(found) => found,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
                return Ok(proto::ObjectEntries::default());
            }
            Err(e) => return Err(self.failed(e)),
        };
        // One being written, or that is not a record at all, is passed over.
        let entries: BTreeMap<String, Meta> = found
            .filter_map(Result::ok)
            .filter_map(|f| std::fs::read(f.path()).ok())
            .filter_map(|bytes| serde_json::from_slice::<Meta>(&bytes).ok())
            .filter(|m| m.name.starts_with(prefix))
            .map(|m| (m.name.clone(), m))
            .collect();
        Ok(proto::ObjectEntries {
            entries: entries
                .into_values()
                .map(|m| proto::ObjectEntry {
                    name: m.name,
                    length: m.length,
                    last_kept: m.last_kept,
                })
                .collect(),
            next: None,
        })
    }

    pub(super) fn erase(
        &self,
        bucket: Option<&str>,
        prefix: &str,
    ) -> Result<proto::ErasedObjects, Refused> {
        let found = self.list(bucket, prefix)?.entries;
        for object in &found {
            self.delete(bucket, &object.name)?;
        }
        Ok(proto::ErasedObjects {
            count: found.len() as u64,
            finality: "immediate".to_string(),
        })
    }

    fn at(&self, bucket: Option<&str>, name: &str) -> String {
        let deep = name.split('/').count() > DEEPEST;
        format!(
            "{}{PATH}/{}/{}",
            self.address.read().expect("nothing panics holding it"),
            bucket.unwrap_or(UNNAMED),
            percent_encode(name, deep)
        )
    }

    /// Refuses a bucket that signs no URL.
    pub(super) fn signs(&self, bucket: Option<&str>) -> Result<(), Refused> {
        match (self.reach(bucket)?, bucket) {
            (Reach::Supplied | Reach::Declared(BucketExposure::Signed), _) => Ok(()),
            (_, None) => Err(bad(refusals::not_exposed())),
            (Reach::Declared(exposure), Some(name)) => {
                Err(bad(refusals::not_signed(name, exposure)))
            }
        }
    }

    pub(super) fn signed_url(
        &self,
        bucket: Option<&str>,
        name: &str,
        keep: bool,
        seconds: i64,
    ) -> Result<String, Refused> {
        let access = if keep { "keep" } else { "read" };
        let expires = crate::abi::imports::now() / 1000 + seconds;
        let token = self.token(bucket.unwrap_or(UNNAMED), name, access, expires)?;
        Ok(format!(
            "{}?access={access}&expires={expires}&token={token}",
            self.at(bucket, name)
        ))
    }

    pub(super) fn url(&self, bucket: Option<&str>, name: &str) -> Result<String, Refused> {
        let reach = self.reach(bucket)?;
        if bucket.is_some() && reach.is(BucketExposure::Public) {
            return Ok(self.at(bucket, name));
        }
        Err(bad(super::not_public(bucket, reach)))
    }

    fn token(
        &self,
        segment: &str,
        name: &str,
        access: &str,
        expires: i64,
    ) -> Result<String, Refused> {
        let signed = format!("{segment}/{name}|{access}|{expires}");
        Ok(hex(&hmac(self.signing_key()?, &signed)))
    }

    /// Whether `token` signs this access until `expires`, and that is still to come.
    pub(super) fn admits(
        &self,
        segment: &str,
        name: &str,
        access: &str,
        expires: i64,
        token: &str,
    ) -> bool {
        let Ok(want) = self.token(segment, name, access, expires) else {
            return false;
        };
        // Every byte is compared whatever the others are, so how long it takes says nothing.
        let same = want.len() == token.len()
            && want
                .bytes()
                .zip(token.bytes())
                .fold(0, |differs, (a, b)| differs | (a ^ b))
                == 0;
        same && expires >= crate::abi::imports::now() / 1000
    }

    /// The key URLs are signed with, made once and kept in the root, so a restart honours them.
    fn signing_key(&self) -> Result<&[u8], Refused> {
        if let Some(key) = self.key.get() {
            return Ok(key);
        }
        let file = self.root.join(".key");
        if !file.exists() {
            std::fs::create_dir_all(&self.root).map_err(|e| self.failed(e))?;
            let mut key = [0u8; 32];
            getrandom::fill(&mut key).map_err(|e| self.failed(e))?;
            let part = Scratch(self.root.join(format!(".key-{}", random_name())));
            std::fs::write(&part.0, key).map_err(|e| self.failed(e))?;
            #[cfg(unix)]
            {
                use std::os::unix::fs::PermissionsExt;
                std::fs::set_permissions(&part.0, std::fs::Permissions::from_mode(0o600))
                    .map_err(|e| self.failed(e))?;
            }
            // Another process may have made one first; its key is the one that stays.
            match std::fs::hard_link(&part.0, &file) {
                Err(e) if e.kind() != std::io::ErrorKind::AlreadyExists => {
                    return Err(self.failed(e));
                }
                _ => {}
            }
        }
        let key = std::fs::read(&file).map_err(|e| self.failed(e))?;
        Ok(self.key.get_or_init(|| key))
    }
}

/// A file that is gone when this is, unless it was moved.
struct Scratch(PathBuf);

impl Drop for Scratch {
    fn drop(&mut self) {
        let _ = std::fs::remove_file(&self.0);
    }
}
