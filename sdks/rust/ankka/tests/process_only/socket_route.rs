//! A socket route: a module cannot hold a socket.
use ankka::prelude::*;

struct Api;

impl Endpoint for Api {
    const ENDPOINT_ID: &'static str = "Api";
    const PREFIX: &'static str = "/api";

    fn acl() -> Acl {
        Acl::AllowAll
    }

    fn routes() -> Routes<Api> {
        Routes::new().socket("/echo", async |_: &Request, socket| {
            while let Some(text) = socket.next().await {
                socket.send(text).await;
            }
            Ok(())
        })
    }
}

fn main() {}
