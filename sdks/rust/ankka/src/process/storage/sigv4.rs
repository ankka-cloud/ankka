//! AWS Signature Version 4, as S3 and every store that speaks it reads it: a request signed in its
//! headers, and a URL signed in its query. Paths are encoded once, segment by segment, as S3
//! expects, and a body is sent as `UNSIGNED-PAYLOAD`, so a stream is sent once and never hashed. AWS's
//! published vectors hold this and every other SDK's to the same words.

use hmac::{Hmac, KeyInit, Mac};
use sha2::{Digest, Sha256};

use crate::codec::time::Instant;
use crate::storage::percent_encode;

const ALGORITHM: &str = "AWS4-HMAC-SHA256";

/// The payload hash a streamed body is sent with.
pub(super) const UNSIGNED: &str = "UNSIGNED-PAYLOAD";

/// A key pair; its secret is never printed.
#[derive(Clone)]
pub(super) struct Credentials {
    pub(super) access_key: String,
    pub(super) secret_key: String,
}

impl std::fmt::Debug for Credentials {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "Credentials({}, ***)", self.access_key)
    }
}

/// Where a store is: its scheme, its host with any port, and the path it is under, if any.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(super) struct Base {
    pub(super) scheme: String,
    pub(super) host: String,
    pub(super) path: String,
}

impl Base {
    pub(super) fn parse(text: &str) -> Option<Base> {
        let (scheme, rest) = text.split_once("://")?;
        let (host, path) = match rest.find('/') {
            Some(at) => rest.split_at(at),
            None => (rest, ""),
        };
        (!scheme.is_empty() && !host.is_empty()).then(|| Base {
            scheme: scheme.to_string(),
            host: host.to_string(),
            path: path.trim_end_matches('/').to_string(),
        })
    }
}

impl std::fmt::Display for Base {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}://{}{}", self.scheme, self.host, self.path)
    }
}

pub(super) fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

pub(super) fn sha256(bytes: &[u8]) -> String {
    hex(&Sha256::digest(bytes))
}

pub(super) fn hmac(key: &[u8], text: &str) -> Vec<u8> {
    let mut mac = Hmac::<Sha256>::new_from_slice(key).expect("a key of any length");
    mac.update(text.as_bytes());
    mac.finalize().into_bytes().to_vec()
}

/// `20060102T150405Z`.
fn stamp(now: Instant) -> String {
    let whole = Instant::from_unix(now.unix_seconds(), 0).to_string();
    whole.chars().filter(|c| !matches!(c, '-' | ':')).collect()
}

/// One request to sign, its path and query decoded.
pub(super) struct Signing<'a> {
    pub(super) method: &'a str,
    pub(super) base: &'a Base,
    pub(super) path: &'a str,
    pub(super) query: Vec<(String, String)>,
}

impl Signing<'_> {
    fn canonical_path(&self) -> String {
        format!("{}{}", self.base.path, percent_encode(self.path, false))
    }

    fn canonical_query(&self) -> String {
        let mut pairs: Vec<(String, String)> = self
            .query
            .iter()
            .map(|(k, v)| (percent_encode(k, true), percent_encode(v, true)))
            .collect();
        pairs.sort();
        let pairs: Vec<String> = pairs.iter().map(|(k, v)| format!("{k}={v}")).collect();
        pairs.join("&")
    }

    /// Where the request is sent: encoded as it was signed.
    pub(super) fn url(&self) -> String {
        let query = self.canonical_query();
        let mark = if query.is_empty() { "" } else { "?" };
        format!(
            "{}://{}{}{mark}{query}",
            self.base.scheme,
            self.base.host,
            self.canonical_path()
        )
    }

    fn signature(
        &self,
        headers: &str,
        signed: &str,
        payload: &str,
        credentials: &Credentials,
        region: &str,
        stamp: &str,
    ) -> String {
        let canonical = [
            self.method,
            &self.canonical_path(),
            &self.canonical_query(),
            headers,
            signed,
            payload,
        ]
        .join("\n");
        let date = &stamp[..8];
        let scope = format!("{date}/{region}/s3/aws4_request");
        let secret = format!("AWS4{}", credentials.secret_key);
        let key = [date, region, "s3", "aws4_request"]
            .iter()
            .fold(secret.into_bytes(), |key, part| hmac(&key, part));
        let to_sign = format!(
            "{ALGORITHM}\n{stamp}\n{scope}\n{}",
            sha256(canonical.as_bytes())
        );
        hex(&hmac(&key, &to_sign))
    }

    /// `x-amz-date` and `Authorization` for this request sent with `headers`, which are signed too.
    pub(super) fn sign(
        &self,
        headers: &[(&str, &str)],
        payload: &str,
        credentials: &Credentials,
        region: &str,
        now: Instant,
    ) -> (String, String) {
        let stamp = stamp(now);
        let mut all: Vec<(String, String)> = headers
            .iter()
            .map(|(k, v)| {
                let value: Vec<&str> = v.split_whitespace().collect();
                (k.to_ascii_lowercase(), value.join(" "))
            })
            .collect();
        all.push(("host".into(), self.base.host.clone()));
        all.push(("x-amz-date".into(), stamp.clone()));
        all.sort();
        let names: Vec<&str> = all.iter().map(|(k, _)| k.as_str()).collect();
        let names = names.join(";");
        let lines: String = all.iter().map(|(k, v)| format!("{k}:{v}\n")).collect();
        let signature = self.signature(&lines, &names, payload, credentials, region, &stamp);
        let authorization = format!(
            "{ALGORITHM} Credential={}/{}/{region}/s3/aws4_request, SignedHeaders={names}, \
             Signature={signature}",
            credentials.access_key,
            &stamp[..8]
        );
        (stamp, authorization)
    }

    /// A URL anyone may use, until it expires, for this request: it signs the host alone.
    pub(super) fn presign(
        mut self,
        credentials: &Credentials,
        region: &str,
        seconds: i64,
        now: Instant,
    ) -> String {
        let stamp = stamp(now);
        let credential = format!(
            "{}/{}/{region}/s3/aws4_request",
            credentials.access_key,
            &stamp[..8]
        );
        for (name, value) in [
            ("X-Amz-Algorithm", ALGORITHM.to_string()),
            ("X-Amz-Credential", credential),
            ("X-Amz-Date", stamp.clone()),
            ("X-Amz-Expires", seconds.to_string()),
            ("X-Amz-SignedHeaders", "host".to_string()),
        ] {
            self.query.push((name.to_string(), value));
        }
        let host = format!("host:{}\n", self.base.host);
        let signature = self.signature(&host, "host", UNSIGNED, credentials, region, &stamp);
        self.query.push(("X-Amz-Signature".into(), signature));
        self.url()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// AWS's own examples for S3, `examplebucket` in us-east-1 on 24 May 2013.
    fn example() -> (Credentials, Base, Instant) {
        (
            Credentials {
                access_key: "AKIAIOSFODNN7EXAMPLE".into(),
                secret_key: "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY".into(),
            },
            Base::parse("https://examplebucket.s3.amazonaws.com").unwrap(),
            Instant::parse("2013-05-24T00:00:00Z").unwrap(),
        )
    }

    #[test]
    fn a_request_is_signed_as_aws_signs_it() {
        let (credentials, base, now) = example();
        let get = Signing {
            method: "GET",
            base: &base,
            path: "/test.txt",
            query: Vec::new(),
        };
        let empty = sha256(b"");
        let headers = [("Range", "bytes=0-9"), ("x-amz-content-sha256", &empty)];
        let (stamp, authorization) = get.sign(&headers, &empty, &credentials, "us-east-1", now);
        assert_eq!(stamp, "20130524T000000Z");
        assert!(
            authorization.ends_with(
                "Signature=f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41"
            ),
            "{authorization}"
        );
        let list = Signing {
            method: "GET",
            base: &base,
            path: "/",
            query: vec![
                ("max-keys".into(), "2".into()),
                ("prefix".into(), "J".into()),
            ],
        };
        let headers = [("x-amz-content-sha256", empty.as_str())];
        let (_, authorization) = list.sign(&headers, &empty, &credentials, "us-east-1", now);
        assert!(
            authorization.ends_with(
                "Signature=34b48302e7b5fa45bde8084f4b7868a86f0a534bc59db6670ed5711ef69dc6f7"
            ),
            "{authorization}"
        );
    }

    #[test]
    fn a_url_is_signed_as_aws_signs_it() {
        let (credentials, base, now) = example();
        let get = Signing {
            method: "GET",
            base: &base,
            path: "/test.txt",
            query: Vec::new(),
        };
        let url = get.presign(&credentials, "us-east-1", 86400, now);
        assert!(
            url.contains(
                "X-Amz-Signature=aeeed9bbccd4d02ee5c0109b86d86835f995330da4c265957d157751f604d404&"
            ),
            "{url}"
        );
        assert!(!format!("{credentials:?}").contains("EXAMPLEKEY"));
    }
}
