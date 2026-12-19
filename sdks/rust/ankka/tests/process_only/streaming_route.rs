//! A route that streams: a module answers a route whole.
use ankka::prelude::*;

struct Api;

impl Endpoint for Api {
    const ENDPOINT_ID: &'static str = "Api";
    const PREFIX: &'static str = "/api";

    fn acl() -> Acl {
        Acl::AllowAll
    }

    fn routes() -> Routes<Api> {
        Routes::new().stream("/words", async |_: &Request, out| {
            out.send("one").await;
            Ok(())
        })
    }
}

fn main() {}
