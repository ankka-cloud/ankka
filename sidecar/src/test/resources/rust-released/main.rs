//! The shopping cart as the cluster suite deploys it: the example's service, and what the suite
//! drives to see it call another service as itself.

use shopping_cart::service_calls::{ServiceAsks, ServiceCallsEndpoint, ServiceRelay};

fn main() {
    ankka::process::run(|| {
        shopping_cart::build()
            .register(ServiceAsks)
            .register(ServiceRelay)
            .endpoint(ServiceCallsEndpoint)
    })
}
