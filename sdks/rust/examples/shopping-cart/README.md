# The shopping cart, in Rust

The cart every ankka SDK carries: an event sourced entity, a view, a workflow and the HTTP API in front
of them, as a process in a container beside the ankka sidecar. It stores exactly what the carts in other
languages store, the same manifests and the same JSON, so any two can share one journal.

Everything here runs from `sdks/rust`.

## Run it

```bash
cargo run -p shopping-cart                   # listens on 9010, where the sidecar finds it
docker build -f examples/shopping-cart/Dockerfile -t sample-shopping-cart-rust:latest .
```

The image holds one static executable. `service.json` is its descriptor. The repository's compose file
starts Postgres, and the sidecar beside a process on this machine.

## What streams and waits

`src/process_only.rs`: routes that stream, sockets, an agent whose tools wait for a person, and a view
that is watched.

## Test it

```bash
cargo test -p shopping-cart                  # the components and the API; no Docker
cargo test -p shopping-cart --features slow  # and beside the real sidecar, against Postgres (Docker)
```

The fast tests use the unit testkit (`EventSourcedTestKit`, `EndpointTestKit`). The slow ones serve the
service in the test and start the sidecar beside it: drive the API, restart the platform's program and
read the cart back from the journal, and hand one journal back and forth with the Scala cart's image
(`sample-shopping-cart:latest`, from `sbt shoppingCart/Docker/publishLocal`, or
`ANKKA_SCALA_CART_IMAGE`). The platform's image is `ANKKA_SIDECAR_IMAGE` when that is set, else
`ankka-sidecar:latest` for this unreleased checkout. The slow tests are compiled out without the feature
rather than skipped, so a plain `cargo test` reports nothing it did not run.

## Conformance

`sdks/rust/conformance.sh` runs the platform's conformance suite against the reference
(`src/conformance.rs`). `conformance-broken.sh` breaks one behaviour on purpose and requires the suite
to name it.
