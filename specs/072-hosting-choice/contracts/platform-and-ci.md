# Contract: the CLI, the operator's report, CI and the documentation's checks

## `ankka init`

```text
ankka init <service> --language <language> [--hosting <hosting>]
```

| Input | Result |
|---|---|
| `--language rust` | the template `rust`: a process. `service.json` has `"hosting": "process"`; `src/main.rs` runs it; the Dockerfile builds a static executable onto `distroless/static:nonroot`; `cargo test` and `cargo test --features slow` pass with none ignored |
| `--language rust --hosting wasm` | the template `rust-wasm`: today's project with the `module` feature line, `async` handlers and `cargo module` |
| `--language rust --hosting process` | as the first row |
| a hosting the language does not have (`python` with `wasm`, `rust` with `embedded`, `scala` with `process`) | exit non-zero, nothing written: `a <language> service is hosted as <list>; not as <hosting>` |
| `--hosting` with no `--language` | the default language's rule applies (Scala: embedded only) |

Next steps printed after a Rust process: `cargo test`, then `ankka local run`. `ankka init`'s help
lists `--hosting` and the hostings of each language. The MCP tool descriptions in `AnkkaTools`
stop saying a Rust service is a module.

## `ankka local run` and `ankka local up`

What is built and run for a Rust project follows the descriptor's hosting, not the presence of
`Cargo.toml`:

| Hosting | Build | Run |
|---|---|---|
| `wasm` | `cargo module` | the runtime with the module mounted, as today |
| `process` | none of its own | `cargo run --release` as the process beside the sidecar, as a Go project's `go run .` is |

## The report of a service whose image was built for the other hosting

| Applied | Report while it waits | Report at the progress deadline |
|---|---|---|
| a process's image, described `wasm` | from 60 seconds: reason `ModuleNotHandedOver`, detail "the image is still running and has handed over no module: it looks built as a process" | lifecycle `Failed`, the same detail |
| a module's image, described `process` | once the app container has ended: detail "the image tried to hand over a module: it looks built as a module" | lifecycle `Failed`, the same detail |
| either, then a descriptor and image that agree | ready, as any corrected deployment | |

Nothing the operator renders changes, so its upgrade replaces no instance. The second row is read
from the message the module's image leaves when it has nowhere to put its module, which the module
template's and the example's Dockerfiles write to `/dev/termination-log`. An image that writes
nothing (built before this release, or by hand) is reported by the symptom: "the process exited at
once and left no message", with how it ended.

## CI (`.github/workflows/ci.yml`, job `sdk-rust`)

Filter: as today plus `cli/src/main/templates/rust-wasm/**` and
`cli/src/test/scala/**/cli/RustWasmTemplateSuite.scala`.

Steps, in order, each failing the job:

1. toolchain 1.99.1 with `wasm32-unknown-unknown` and the host's musl target; the protocol copy diff.
2. `cargo fmt --check`; clippy over the workspace natively with default features and `testkit`, and
   for wasm32 with `module`.
3. `cargo test -p ankka` with default features, and again with `--no-default-features --features module`.
4. the wrong pairing is refused: a wasm32 build with default features fails with the message.
5. `cargo tree` for `--no-default-features --features module` equals the committed list
   (`sdks/rust/module-dependencies.txt`).
6. the example's module, and `wasm-objdump -j Import` held by `WasmHostSuite` as today.
7. `cargo test -p shopping-cart --features slow` (both kits).
8. `./conformance.sh`: stateless, stateful, process. `./conformance-broken.sh`: exactly the cases
   that read the broken refusal fail, for the module and for the process.
9. `cargo package`, and the package built alone both ways.
10. `-Dankka.template.tests=rust,rust-wasm 'cli/testOnly *RustTemplateSuite *RustWasmTemplateSuite'`.
11. the static image builds for `linux/amd64` and `linux/arm64` and holds one file besides the base's.

## Cluster (`SidecarClusterSuite`, nightly and on demand)

New cases named "… (Rust)" for the process: ready only when both programs are; says which SDK;
runs the platform's own program at the installation's version; the trace; not given the secret
key; scales into one cluster; restarted one instance at a time with no read refused; exposed, paused and
resumed; a process that stops is started again. Two cases for the report: a process's image as a module; a module's image as a process. The
existing "wasm:" cases are the "Rust WASM" rows and do not change.

## Release (`release.yml`, job `sdk-rust`)

As today, with the packaged crate built for wasm32 with the module features and natively with the
default ones before it is published. The release is a breaking one: the version's notes carry the
three steps of "What a module author changes" from the SDK contract.

## The documentation's own checks (`HostingDocumentationSuite`)

1. `docs/concepts/hosting.md` has a table of languages and hostings equal to `Language.hostings`.
2. `docs/reference/limitations.md`: no entry names Rust and a module together; every entry in the
   list of module limits (carried in the suite, from the hosting page's table) uses the word
   "module"; no entry lists "Python, TypeScript, Rust" as the languages of a limit whose cause is
   being a process or a module.
3. Each SDK reference page links the hosting page and does not carry the hosting page's table.
4. `docs/reference/rust-sdk.md` shows a tested sample of a process's `main` and of a module's
   `service!`, and says which a project is when it names neither.
5. The rendered `ankka-rust` skill says a process is written when no hosting is asked for, and no
   skill under `tools/docs/skill/` names Rust together with a module as the reason for a limit
   (check 2's rule).

Each fails on a page written the old way: the suite's own tests feed it a limitation that says "a
Rust service cannot hold a socket" and expect red.
