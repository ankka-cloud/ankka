# ankka for Rust

The Rust SDK for ankka. A service written in Rust is a process the ankka sidecar runs beside, or a
WebAssembly module (`wasm32-unknown-unknown`) the runtime loads in-process; the components are the
same. `ankka/` is the crate published to crates.io as `ankka`; `examples/shopping-cart` is the
shopping cart every SDK carries, and the conformance reference.

```bash
cargo test --workspace                     # the library and the example, as a process
cargo test -p ankka --no-default-features --features module   # the library as a module's author has it
cargo run -p shopping-cart                 # the example as a process, beside a sidecar (docker compose --profile polyglot up -d)
cargo build -p shopping-cart --release --target wasm32-unknown-unknown --no-default-features --features module   # as a module
./scripts/proto.sh                         # refresh the copy of the protocol from ../../protocol
./conformance.sh                           # the conformance suite against the example: a module in both shapes, and a process
./conformance-broken.sh                    # the same suite against a broken refusal, which it must name
./scripts/pack-smoke.sh                    # the crate as published builds each hosting, and a module carries no gRPC
ANKKA_CONFORMANCE_SECRETS=secret-manager ./conformance.sh   # its secret cases on the Secret Manager backend
```

The guide is the documentation site's *Your first service in Rust* and *Rust SDK* reference pages
(`docs/get-started/first-service-rust.md`, `docs/reference/rust-sdk.md`); what each
hosting is and cannot do is `docs/concepts/hosting.md`. A process speaks `protocol/`, and a module
`protocol/WASM-ABI.md`.
