use ankka::prelude::*;

struct Open;

// An endpoint says who may call it: one that does not is not an endpoint.
impl Endpoint for Open {
    const ENDPOINT_ID: &'static str = "Open";
    const PREFIX: &'static str = "/open";

    fn routes() -> Routes<Open> {
        Routes::new().get("/", async |_: &Request| Ok("hello".to_string()))
    }
}

fn main() {}
