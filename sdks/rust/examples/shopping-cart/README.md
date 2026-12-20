# The shopping cart, in Rust

The cart every ankka SDK carries: an event sourced entity, a view, a workflow and the HTTP API in front
of them. One source, hosted either way: as a process in a container beside the ankka sidecar, or as a
WebAssembly module the ankka runtime loads. It stores exactly what the carts in other languages store,
the same manifests and the same JSON, so any two can share one journal.

Everything here runs from `sdks/rust`.

## As a process

```bash
cargo run -p shopping-cart                   # listens on 9010, where the sidecar finds it
docker build -f examples/shopping-cart/Dockerfile -t sample-shopping-cart-rust:latest .
```

The image holds one static executable. `service.json` is its descriptor. The repository's compose file
starts Postgres, and the sidecar beside a process on this machine.

## As a module

```bash
cargo module -p shopping-cart
# target/wasm32-unknown-unknown/release/shopping_cart.wasm
docker build -f examples/shopping-cart/Dockerfile.module -t sample-shopping-cart-rust-module:latest .
```

`service.module.json` is its descriptor. The repository's compose file has a `wasm` profile: Postgres,
and the runtime image with this module bind-mounted where it loads it from. The runtime image is built
from this checkout once (`sbt sidecar/Docker/publishLocal` at the repository root).

```bash
docker compose --profile wasm up -d          # from the repository root
curl -XPOST localhost:9000/carts/c1/items -H 'content-type: application/json' \
  -d '{"productId":"p1","name":"Pen","quantity":2}'
curl localhost:9000/carts/c1
```

`ANKKA_WASM_MODULE_PATH` points the profile at another build of a module.

## What only the process has

`src/process_only.rs`: routes that stream, sockets, an agent whose tools wait for a person, and a view
that is watched. Its `cfg` keeps it out of a module's build, where none of it compiles.

## Test it

```bash
cargo test -p shopping-cart                  # the components and the API; no Docker
cargo test -p shopping-cart --features slow  # and both hostings, against Postgres (Docker)
```

The fast tests use the unit testkit (`EventSourcedTestKit`, `EndpointTestKit`). The slow ones run each
test twice, once serving the process in the test and once building the module for the runtime to load:
drive the API, restart the platform's program and read the cart back from the journal, and hand one
journal back and forth with the Scala cart's image (`sample-shopping-cart:latest`, from
`sbt shoppingCart/Docker/publishLocal`, or `ANKKA_SCALA_CART_IMAGE`). The platform's image is
`ANKKA_SIDECAR_IMAGE` when that is set, else `ankka-sidecar:latest` for this unreleased checkout. The
slow tests are compiled out without the feature rather than skipped, so a plain `cargo test` reports
nothing it did not run.

## Conformance

`sdks/rust/conformance.sh` runs the platform's conformance suite against the reference
(`src/conformance.rs`) three ways: the module in both guest shapes, and the process.
`conformance-broken.sh` breaks one behaviour on purpose and requires the suite to name it.
