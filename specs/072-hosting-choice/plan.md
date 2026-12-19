# Implementation Plan: Hosting is a choice

**Branch**: `072-hosting-choice` | **Date**: 2026-12-19 | **Spec**: [spec.md](./spec.md)

**Input**: Feature specification from `/specs/072-hosting-choice/spec.md`

## Summary

The Rust crate `ankka` builds a service as a native process as well as a WebAssembly module, from
one source. A process is the default: worker threads that each own a `Service`, behind a gRPC
server that speaks protocol 1.24 to the sidecar exactly as the Go, Python and TypeScript SDKs do,
with everything a process may do that a module may not (sockets, streamed replies, streamed agent
replies, notifications, view streams and watches, approvals, objects of any size, calls made at the
same time). Handlers that may call or wait become `async` in one form for both hostings; a module
runs each to its end where it is called, so the module ABI does not change. A module is built by
saying so (`default-features = false, features = ["module"]`), and a project that does not is told
by the build. `ankka init --language rust` starts a process and takes `--hosting wasm` for a
module; a hosting a language does not have is refused. The operator names an image built for the
other hosting in the service's report, which is the feature's one platform change. The
documentation, skills, glossary, limitations and living features state limits by hosting, with
"Rust" a process and "Rust WASM" a module. Modules for Go, TypeScript and Python are measured and
recorded, not built.

The decisions are in [research.md](./research.md); the SDK's surface in
[contracts/rust-sdk.md](./contracts/rust-sdk.md); the CLI, the operator's report, CI and release in
[contracts/platform-and-ci.md](./contracts/platform-and-ci.md); the proofs in
[quickstart.md](./quickstart.md); what is known of other module languages in
[module-languages.md](./module-languages.md).

## Technical Context

**Language/Version**: Rust, edition 2024, toolchain pinned at 1.99.1 (`rust-toolchain.toml`),
`rust-version` 1.88; targets `wasm32-unknown-unknown` and, new, `x86_64`/`aarch64-unknown-linux-musl`.
Platform side: Scala 3.9.0, JDK 21, sbt 1.13.1, protocol 1.24, unchanged except the operator (R12).

**Primary Dependencies**: as today `prost` 0.14, `serde`, `serde_json`, `serde_jcs`, `sha2`. New,
optional under `process` and target-gated off wasm32 (R1): a gRPC stack matching `prost` 0.14
(`tonic` and its build crate), `tokio`, an HTTP client with rustls for the object store, `aes-gcm`,
`hmac`, `base64`, `futures-util`. Exact versions are pinned by the first task that adds them, from
what resolves on the pinned toolchain. Build: `protox` as today, plus service generation only when
`process` is on.

**Storage**: none of the SDK's own. The sidecar owns the journal; the process speaks S3, a
directory or memory for objects (R8).

**Testing**: `cargo test -p ankka` (fixtures, codec, component kits, the server through an
in-process client, the client against a fake sidecar, compile-fail cases), natively with default
features and with `module`; `cargo test -p shopping-cart --features slow` through the real sidecar
both ways; `./conformance.sh` three runs; `RustTemplateSuite` and `RustWasmTemplateSuite`;
`WasmHostSuite` unchanged; operator rendering and `PodProblemSuite`; `SidecarClusterSuite` on k3s.

**Target Platform**: Linux containers (a static executable on `distroless/static`, loopback 9010
beside the sidecar; or the module in the runtime's JVM); macOS or Linux with Docker for the kits.

**Project Type**: library (an SDK) with an example application, two CLI templates, an operator
change and documentation.

**Languages reached**: Rust only, in both hostings. Python, TypeScript and Go are named where the
documentation and the features re-state limits by hosting, and gain no capability. Scala, Java and
Kotlin are untouched.

**Performance Goals**: the conformance suite's `bench` case within the bound it applies to every
process SDK; a thousand waiting handlers hold no thread (SC-010); a module's imports and size
unchanged (SC-003). Process against module is measured and stated, not targeted (R16).

**Constraints**: the protocol and the module ABI do not change (FR-003); a module project's
dependencies and imports are today's once it names its hosting; no `Send` bound on a handler (R3);
one reference source for three conformance runs (SC-002); nothing may assume a language has one
hosting (FR-032).

**Scale/Scope**: about 17,000 lines of crate reused; new, an estimated 5,000 to 7,000 lines of Rust
(server, client, object store, keyring, process-only API, kit) and the conversion of every calling
handler and client method to `async`; the reference's roughly 150 calling handlers gain `async`
and `.await`; two templates; about 12 Scala files in `cli`, 4 in `operator`, 8 test suites; 34
documentation pages carrying `rust`, one new concept page, 7 skills, 4 rule files; 127 changed and
17 added living scenarios (already written by the spec stage).

## Constitution Check

*GATE: Must pass before Phase 0 research. Re-check after Phase 1 design.*

`.specify/memory/constitution.md` is the unfilled template; `CLAUDE.md` governs.

| Principle | How this plan keeps it |
|---|---|
| Effects are inert data; the runtime interprets them | a handler, synchronous or `async`, still returns an effect value; the server translates it and the sidecar interprets. An `async` handler may await calls, as a step may block on them today; building the effect it returns performs nothing |
| One function reduces an effect, shared by runtime and testkit | the module's exports, the process's workers and the component kits all call the same `Registered` methods and `materialise` reducers; the kits drive `async` handlers with the function a module uses (R5) |
| Registration is explicit | unchanged: `Service::new(..).register(..)`, and `build()` is called once per module instance and once per process worker |
| Wire names are declared separately from method names | unchanged; the new process-only builders (`stream`, `socket`) take the route as the others do |
| `query` cannot persist, by construction | unchanged, and extended: a synchronous handler now cannot call out at all, since nothing on the client can be awaited there (R2) |
| Work handed to another thread cannot see a thread-local | a handler runs on the worker that owns its `Service` and stays there across awaits (R4); `ankka::blocking` is the one hand-off and the page says a closure given to it sees no context |
| Anything reading `$HOME` or fixed config must be overridable | the process reads only `ANKKA_*` variables; the kits read `ANKKA_SIDECAR_IMAGE` |
| Could this check pass while the thing it checks is false? | each new check has a red proof: the broken reference (R15), a module built with default features (R1), a limitation that names Rust with a module (R14), the two mismatched images (R12), a handler that waits on something the platform did not answer (R5) |
| No BSL on the path | every new dependency is MIT or Apache-2.0; the first task that adds them records the licences |
| Only a tag publishes | unchanged; the crate is still published by the release job, once |

Post-design re-check: no change. The one departure from "the platform does not change" is R12, which
the person chose.

## Model Check

*GATE: Answer before Phase 1 design is finished. The rules are `.claude/rules/models.md`.*

No model: the feature adds no protocol. The Rust process implements the answering side of
conversations the sidecar already drives, one command at a time on a stream; the operator's new
reasons are one actor reading a pod and writing its own report; the workers and the I/O runtime are
one process's own threads. Each is looked at in full at the end of [research.md](./research.md). No
marked region (`// model:start`) is touched.

## Project Structure

### Documentation (this feature)

```text
specs/072-hosting-choice/
├── plan.md
├── research.md              # R1 to R17, the model check in full
├── module-languages.md      # FR-030, FR-031: what is known of Go, TypeScript and Python modules
├── data-model.md
├── quickstart.md
├── contracts/
│   ├── rust-sdk.md          # features, async handlers, process API, env, kits
│   └── platform-and-ci.md   # ankka init, local run, the operator's report, CI, cluster, release, docs checks
├── checklists/requirements.md
└── tasks.md                 # /speckit-tasks
```

### Source Code (repository root)

```text
sdks/rust/
├── Cargo.toml                              # [profile.module]; release loses panic = "abort" (R10)
├── rust-toolchain.toml                     # + musl targets
├── .cargo/config.toml                      # alias `module`
├── conformance.sh, conformance-broken.sh   # three runs; the standing red proof (R15)
├── ankka/
│   ├── Cargo.toml                          # features process (default), module, testkit (R1)
│   ├── build.rs                            # services generated only with `process`
│   ├── src/
│   │   ├── lib.rs                          # the compile_error for a wrong pairing
│   │   ├── host/                           # was abi/imports' seam: mod.rs, wasm.rs, native.rs (kits), process.rs (R6)
│   │   ├── abi/                            # exports, memory, panic, block_on (R5); module only
│   │   ├── process/                        # run, workers, server/{discovery,event_sourced,key_value,
│   │   │                                   #   workflow,stateless,agent,http,mcp,erasure}.rs, client.rs,
│   │   │                                   #   keyring.rs, shutdown.rs (R4, R7, R8)
│   │   ├── storage.rs, storage/{s3,sigv4,directory,memory,endpoint}.rs   # process backends (R8)
│   │   ├── personal.rs                     # seal and open through the host; AES-GCM in a process
│   │   ├── components/*.rs                 # async handler forms (R2, R3); stream, sse, socket,
│   │   │                                   #   tool_requiring_approval behind `process` (R9)
│   │   ├── client.rs, client/autonomous.rs, services.rs, secrets.rs, client_keys.rs, erasures.rs,
│   │   │   context.rs                      # async calls; streams behind `process`
│   │   ├── service.rs                      # dispatch async where R2 says; `held` module only
│   │   ├── blocking.rs, join.rs            # ankka::blocking, ankka::join!
│   │   └── testkit/                        # unit kits drive async handlers; integration: Process and Module
│   └── tests/                              # + server conversations, client against a fake sidecar,
│                                           #   compile_fail: process-only API as a module, sync handler that awaits
└── examples/shopping-cart/
    ├── Cargo.toml                          # features module, process (default), conformance, conformance_broken, slow
    ├── src/lib.rs, src/main.rs             # build(); main runs the process
    ├── src/bin/conformance.rs              # the process launcher (R15)
    ├── src/**                              # async where R2 says; process-only components behind cfg
    ├── Dockerfile, Dockerfile.module       # the static executable; the module copier as today
    └── service.json, service.module.json

cli/src/main/templates/rust/                # a process (R11)
cli/src/main/templates/rust-wasm/           # a module: today's template, with the feature line and async handlers
cli/src/main/scala/ankka/cli/Init.scala, Scaffold.scala, Main.scala, Projects.scala
cli/src/main/scala/ankka/cli/local/SourceCommands.scala, LocalRun.scala, LocalPlan.scala
cli/src/main/scala/ankka/cli/mcp/AnkkaTools.scala
cli/src/test/scala/ankka/cli/{InitSuite,PolyglotTemplateSuite,RustTemplateSuite,RustWasmTemplateSuite,
                              SourceCommandsSuite,TemplateSwitch}.scala
cli/native-smoke.sh, build.sbt              # the template list gains rust-wasm

operator/src/main/scala/ankka/operator/{ClusterSnapshot,LifecycleRules,Rendering}.scala   # R12
operator/src/test/scala/ankka/operator/{PodProblemSuite,ProcessHostingRenderingSuite,WasmHostingRenderingSuite}.scala
sidecar/src/test/scala/ankka/sidecar/SidecarClusterSuite.scala                 # Rust process set; two mismatch cases
sidecar/src/test/resources/rust-released/   # Dockerfile for the suite's image
sidecar/src/test/scala/ankka/sidecar/wasm/WasmHostSpike.scala                  # US5 measurements

modules/testkit/src/test/.../replication/ReplicationSteps.scala, awaiting/AwaitSteps.scala
controlplane/src/test/.../{StorageClientClusterFeatures,ObjectStorageClusterFeatures}.scala
modules/**/{McpEndpointsDocumentationSuite,ModelProvidersDocumentationSuite,DocumentationSteps}.scala
modules/testkit/src/test/.../HostingDocumentationSuite.scala                   # new (R14)

docs/concepts/hosting.md                    # new: the one place
docs/get-started/first-service-rust.md      # a process
docs/reference/{rust-sdk,limitations,wasm-abi}.md, docs/concepts/polyglot.md, docs/deploy/images.md,
docs/get-started/install.md, docs/build/*.md                                   # Rust tabs async; process-only samples
mkdocs.yml
tools/docs/skill/{ankka,ankka-rust,ankka-agents,ankka-endpoints,ankka-entities,ankka-views-consumers,
                  ankka-workflows}/SKILL.md; marketplace/, ankka.g8/ regenerated by `just docs-sync`
.claude/rules/sdk-rust.md                   # new: the process, traps, the backing table
.claude/rules/{wasm,sdk-go,build-and-release}.md, CLAUDE.md
.github/workflows/{ci,release}.yml          # protected paths
```

**Structure Decision**: the process lives in the same crate, in `process/`, beside the module's
`abi/`, with the seam between the crate and whichever host it has in `host/`. One crate because one
source must build both ways and the component model, codec and kits are common; a directory each
for what is only one hosting's, so a reader can see what a module does not carry. The module's
template keeps its content under a new directory name, and the process's takes the language's own
name, because the default hosting is the language's plain id everywhere a template is named (R11).

## Order of work

The task list follows the spec's stories, with a foundation first:

1. **Spikes** S1 to S4 (R3, R5, R10, R12), each a small proof with its fallback already decided.
2. **Foundation**: features and the refusal (R1), the host seam (R6), `block_on` and the async
   handler forms across the crate, kits, example and module template (R2, R3, R5). At the end of
   this step the module builds, imports what it imported, and passes `WasmHostSuite` and both
   module conformance runs: the breaking change is complete and proven before any process exists.
3. **US1**: the process (R4, R7, R8), the kit's process variant, the third conformance run.
4. **US2**: the process-only API (R9) and the conformance cases a module is excused from.
5. **US3**: templates and `init`, local run, the image, the operator's report, CI, cluster, release.
6. **US4**: the hosting page, the Rust pages, limitations, skills, rule files, the docs suite.
7. **US5**: the measurements and `module-languages.md`.
8. **Polish**: the backing table, the bench numbers, release notes.

## Complexity Tracking

No constitution violations to justify. Additions that could look like scope and are not:

| Addition | Why it is in this feature |
|---|---|
| Worker threads that each build their own `Service` (R4) | it is what lets handlers stay free of `Send`, which keeps the breaking change for module authors to two things (SC-003) |
| Reading a payload's personal envelopes before decoding it (R8) | sealing and opening are inside `serde`; without it every first read of a subject blocks a worker |
| `FallbackToLogsOnError` on the app container (R12) | the operator cannot name a module's image run as a process without the message, and the person chose a report over documentation; it rolls process-hosted services once at upgrade, which S4 confirms is acceptable or falls back |
| A second template directory rather than a flag inside one (R11) | the two projects differ in crate type, targets, image and descriptor; a pair as the template's id is also what admits a later language with two hostings |
| A documentation suite for limitations (R14) | SC-006 is a claim about every page; a claim nothing checks goes false at the next edit |
