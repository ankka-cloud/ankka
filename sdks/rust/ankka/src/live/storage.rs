//! Objects larger than memory.

use std::pin::Pin;
use std::task::{Context, Poll};

use bytes::Bytes;
use futures_core::Stream;

use crate::codec::time::Instant;
use crate::effects::{CommandError, ErrorCode};
use crate::process::storage::{Body, read, whole};
use crate::storage::{Bucket, StorageError, instant};

/// An object read as it comes.
pub struct ObjectStream {
    /// The content type it was kept with.
    pub content_type: String,
    /// Its length in bytes.
    pub length: u64,
    /// When it was kept.
    pub last_kept: Instant,
    body: Body,
}

impl ObjectStream {
    /// Its next bytes, or `None` at its end.
    pub async fn next(&mut self) -> Option<std::io::Result<Bytes>> {
        std::future::poll_fn(|cx| self.body.as_mut().poll_next(cx)).await
    }
}

impl Stream for ObjectStream {
    type Item = std::io::Result<Bytes>;

    fn poll_next(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Option<Self::Item>> {
        self.body.as_mut().poll_next(cx)
    }
}

/// A caller's body, its parts taken over without a copy.
struct Parts<S>(Pin<Box<S>>);

impl<S, B> Stream for Parts<S>
where
    S: Stream<Item = std::io::Result<B>>,
    B: AsRef<[u8]> + Send + 'static,
{
    type Item = std::io::Result<Bytes>;

    fn poll_next(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Option<Self::Item>> {
        let next = self.0.as_mut().poll_next(cx);
        next.map(|part| part.map(|p| p.map(Bytes::from_owner)))
    }
}

impl Bucket {
    /// Keeps exactly `length` bytes of `body` under `name` with `content_type`, replacing what was
    /// there and never holding the whole of it. A body that ends before its length, or fails, keeps
    /// nothing, and what was there stays.
    pub async fn put_stream<S, B>(
        &self,
        name: &str,
        body: S,
        length: u64,
        content_type: &str,
    ) -> Result<(), StorageError>
    where
        S: Stream<Item = std::io::Result<B>> + Send + 'static,
        B: AsRef<[u8]> + Send + 'static,
    {
        let body: Body = Box::pin(Parts(Box::pin(body)));
        let Some(process) = crate::host::process(crate::abi::imports::Import::Storage) else {
            // A unit test's store, which keeps what it is given whole.
            let bytes = read(body).await;
            let bytes = bytes.map_err(|e| StorageError::BadRequest(e.to_string()))?;
            return self.put(name, &bytes, content_type).await;
        };
        let (bucket, name) = (self.name().map(str::to_string), name.to_string());
        let (content_type, kept) = (content_type.to_string(), process.clone());
        let keep = async move {
            let store = &kept.store;
            store
                .put(bucket.as_deref(), &name, body, length, &content_type)
                .await
        };
        let kept = process.on_io(keep).await.map_err(StorageError::from)?;
        kept.map_err(refused)
    }

    /// The object kept under `name`, its bytes read as they are taken, or `None` when there is none.
    pub async fn get_stream(&self, name: &str) -> Result<Option<ObjectStream>, StorageError> {
        let Some(process) = crate::host::process(crate::abi::imports::Import::Storage) else {
            let object = self.get(name).await?;
            return Ok(object.map(|o| ObjectStream {
                content_type: o.content_type,
                length: o.length,
                last_kept: o.last_kept,
                body: whole(o.body),
            }));
        };
        let (bucket, name, from) = (
            self.name().map(str::to_string),
            name.to_string(),
            process.clone(),
        );
        let find = async move { from.store.get(bucket.as_deref(), &name).await };
        let found = process.on_io(find).await.map_err(StorageError::from)?;
        let Some(object) = found.map_err(refused)? else {
            return Ok(None);
        };
        Ok(Some(ObjectStream {
            last_kept: instant(&object.last_kept)?,
            content_type: object.content_type,
            length: object.length,
            body: object.body,
        }))
    }
}

fn refused((code, message): (ErrorCode, String)) -> StorageError {
    CommandError::new(code, message).into()
}
