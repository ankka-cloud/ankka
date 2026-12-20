# ankka for Rust

The Rust SDK for ankka. A service written in Rust is a process the ankka sidecar runs beside.
`ankka/` is the crate published to crates.io as `ankka`; `examples/shopping-cart` is the shopping
cart every SDK carries, and the conformance reference.

```bash
cargo test --workspace                     # the library and the example
cargo run -p shopping-cart                 # the example, beside a sidecar (docker compose --profile polyglot up -d)
./scripts/proto.sh                         # refresh the copy of the protocol from ../../protocol
./conformance.sh                           # the conformance suite against the example's reference
./conformance-broken.sh                    # the same suite against a broken refusal, which it must name
./scripts/pack-smoke.sh                    # the crate as published builds a service, which starts
ANKKA_CONFORMANCE_SECRETS=secret-manager ./conformance.sh   # its secret cases on the Secret Manager backend
```

The guide is the documentation site's *Your first service in Rust* and *Rust SDK* reference pages
(`docs/get-started/first-service-rust.md`, `docs/reference/rust-sdk.md`); how a service is hosted
is `docs/concepts/hosting.md`. The service speaks `protocol/` with the sidecar.
