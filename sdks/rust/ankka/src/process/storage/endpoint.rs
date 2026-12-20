//! What a service on a developer's machine answers at `/_ankka/storage/<bucket>/<name>` while its
//! store is a directory: the URLs that store makes, so a browser reads and keeps through them as it
//! would through an object store's. The token is the whole of the authority, as a signature is: a GET
//! reads with one for `read`, or with none from a public bucket; a PUT keeps with one for `keep`.

use super::directory::{DEEPEST, PATH, UNNAMED};
use super::{Directory, read, whole};
use crate::effects::{CommandError, HttpProblem};
use crate::proto;
use crate::storage::BucketExposure;

/// The endpoint's id, as every SDK names it.
pub(crate) const ID: &str = "ankka-storage";
/// The first protocol whose runtimes admit a process's endpoint there.
pub(crate) const SINCE: u32 = 21;

/// The endpoint as discovery describes it.
pub(crate) fn declared() -> proto::Endpoint {
    let mut routes = Vec::new();
    for depth in 1..=DEEPEST {
        let names: String = (1..=depth).map(|n| format!("/{{n{n}}}")).collect();
        for method in ["GET", "PUT"] {
            let template = format!("/{{bucket}}{names}");
            routes.push(proto::Route {
                id: format!("{method} {template}"),
                method: method.to_string(),
                template,
                has_body: method == "PUT",
                ..Default::default()
            });
        }
    }
    routes.sort_by(|a, b| a.id.cmp(&b.id));
    proto::Endpoint {
        id: ID.to_string(),
        prefix: PATH.to_string(),
        acl: proto::endpoint::Acl::AllowAll as i32,
        routes,
        allow_callers: Vec::new(),
    }
}

/// A segment as the platform forwards it, encoded; one that is not valid encoding is itself.
fn decoded(segment: &str) -> String {
    let bytes = segment.as_bytes();
    let (mut out, mut i) = (Vec::with_capacity(bytes.len()), 0);
    while i < bytes.len() {
        if bytes[i] == b'%' {
            let byte = segment
                .get(i + 1..i + 3)
                .and_then(|hex| u8::from_str_radix(hex, 16).ok());
            let Some(byte) = byte else {
                return segment.to_string();
            };
            out.push(byte);
            i += 3;
        } else {
            out.push(bytes[i]);
            i += 1;
        }
    }
    String::from_utf8(out).unwrap_or_else(|_| segment.to_string())
}

/// Answers one request.
pub(crate) async fn answer(store: &Directory, request: proto::HttpRequest) -> proto::HttpReply {
    let response = match respond(store, request).await {
        Ok(response) => response,
        Err(problem) => proto::HttpResponse {
            status: i32::from(problem.status),
            content_type: "text/plain".to_string(),
            body: problem.message.into_bytes(),
            headers: Vec::new(),
        },
    };
    proto::HttpReply {
        message: Some(proto::http_reply::Message::Response(response)),
    }
}

async fn respond(
    store: &Directory,
    request: proto::HttpRequest,
) -> Result<proto::HttpResponse, HttpProblem> {
    let refused =
        |(code, message): super::Refused| HttpProblem::from(CommandError::new(code, message));
    let mut parts = request.path_args.iter().map(|s| decoded(s));
    let segment = parts.next().unwrap_or_default();
    let name = parts.collect::<Vec<_>>().join("/");
    let bucket = (segment != UNNAMED).then_some(segment.as_str());
    let reach = store
        .reach(bucket)
        .map_err(|_| HttpProblem::new(404, "no object at this address"))?;
    let asked = |name: &str| {
        request
            .query
            .iter()
            .find(|p| p.name == name)
            .map(|p| p.value.as_str())
            .unwrap_or_default()
    };
    let signed_for = |access: &str| {
        asked("access") == access
            && asked("expires")
                .parse()
                .is_ok_and(|expires| store.admits(&segment, &name, access, expires, asked("token")))
    };
    let unsigned = || {
        HttpProblem::new(
            403,
            "this address is not signed for that, or its signature has expired",
        )
    };
    if request.route_id.starts_with("PUT ") {
        if !signed_for("keep") {
            return Err(unsigned());
        }
        let content_type = match request.content_type.as_str() {
            "" => "application/octet-stream",
            given => given,
        };
        let length = request.body.len() as u64;
        if let Some(problem) = crate::storage::name_problem(&name) {
            return Err(HttpProblem::new(400, problem));
        }
        store
            .put(bucket, &name, whole(request.body), length, content_type)
            .await
            .map_err(refused)?;
        return Ok(proto::HttpResponse {
            status: 200,
            content_type: "text/plain".to_string(),
            ..Default::default()
        });
    }
    let open = bucket.is_some() && reach.is(BucketExposure::Public);
    if !open && !signed_for("read") {
        return Err(unsigned());
    }
    let object = store
        .get(bucket, &name)
        .await
        .map_err(refused)?
        .ok_or_else(|| HttpProblem::new(404, format!("no object '{name}'")))?;
    Ok(proto::HttpResponse {
        status: 200,
        content_type: object.content_type,
        body: read(object.body)
            .await
            .map_err(|e| HttpProblem::new(500, format!("the object stopped coming: {e}")))?,
        headers: Vec::new(),
    })
}
