# Research: Hosting is a choice

Decisions the plan rests on. Each says what was chosen, why, and what was set aside. Facts about the
tree were read on `072-hosting-choice` at `576b084` (2026-12-19); nothing here was built or run
unless it says so. Items marked **Verify first** are spikes the task list schedules before the work
that depends on them, each with the fallback the plan takes if the spike fails.

## R1 — One crate, two features, and a build that refuses the wrong pairing

**Decision**: the crate `ankka` stays one package. `default = ["process"]`; `module` is a feature
with no dependencies that says the project builds a module. What only a process needs (the gRPC
server and client, an async runtime, an HTTP client for the object store, AES-GCM) is optional,
under `process`, and declared under `[target.'cfg(not(target_arch = "wasm32"))'.dependencies]`, so
it is never compiled for `wasm32-unknown-unknown` whatever the features.

| Target | Features | Result |
|---|---|---|
| native | `process` (default) | a process: `ankka::process::run(build)` serves the protocol |
| native | `module` only | the library and the component test kit, as a module project's `cargo test` is today |
| wasm32 | `module` only | a module: `ankka::service!(build)` emits the `ankka1_` exports |
| wasm32 | `process` set, or neither | `compile_error!` naming the line to write in `Cargo.toml` and the page that says which handlers to mark `async` |

The last row is FR-016a: an existing module project that takes the new crate unchanged gets default
features on wasm32, and is told what to change by one error at the top of the build, not by a wall
of dependency failures (there are none, since the dependencies are target-gated) and not by a
deployment.

**Rationale**: the person decided the crate builds a process when asked for nothing. Target-gating
the dependencies is what lets the refusal be one readable message. A module project's dependency set
is then exactly today's (SC-003), which the CI job checks with `cargo tree`.

**Alternatives considered**: two crates (`ankka`, `ankka-module`), which would put the shared
component model in a third and triple the release; no `module` feature, inferring the hosting from
the target, which cannot tell a module project's native test build from a process and would hand it
the process's dependencies.

## R2 — Which handlers are asynchronous

**Decision**: a handler is `async` when its kind may call or wait, and stays a plain function when it
only returns an effect. Read from the crate as it is:

| Stays synchronous | Becomes asynchronous |
|---|---|
| entity `command`, `query`, `apply`, `apply_at` | workflow `step` |
| key value `command`, `query` | consumer `on_message`, `on_deleted` |
| workflow `command`, `query` | keyed view source handlers (they read rows through `ctx.rows()`) |
| view `on_event`, `on_deleted` | timed `action` |
| graph consumer `on_message` (its context can call nothing) | agent `tool`, `guardrail`; autonomous task `rule` |
| agent `command` (it returns a plan) | endpoint routes; MCP `tool`; socket and streaming route handlers |
| | the erasure handler |

Every method of `Client`, `ServiceClient`, `Bucket`, `Secrets`, `ClientKeys`, `Erasures`,
`ViewRows` and the autonomous client that performs a call becomes `async fn`. `config`, `now` and
`random` stay plain. A synchronous handler therefore cannot call out at all: `ctx.client()` in a
command compiles, and nothing on it can be awaited. That makes the rule the runtime enforces for a
module (`CallSite.Permitted`) a compile-time fact in both hostings. The reference's
`ask-in-command` case, which exists to prove the runtime's refusal, keeps doing so in the module
build by calling `abi::imports::call_request` directly; a process build does not register it.

Keyed view handlers are on the asynchronous side because of what they do, which is why the spec's
"a view's update stays synchronous" is read as the plain `View`, not the keyed one.

**Rationale**: the split is the one the person chose, applied to what each kind's context can
reach today (`with_services`, `with_storage`, `with_rows`).

**Alternatives considered**: everything `async`, which would make entity commands look as if they
may wait when the platform forbids it; `async` only where today's code calls, which changes when a
developer adds a call.

## R3 — The form of an asynchronous handler, and no `Send` bound

**Decision**: builders take `F: AsyncFn(&State, In, &Context) -> Effect + 'static` (and the
matching arities), so both `async fn step(state: &S, input: In, ctx: &Context) -> StepEffect<S>`
and an `async` closure register. Trait-method kinds (`Consumer`) use `async fn` in the trait. No
handler, effect or registration gains a `Send` or `Sync` bound: `Rc`, `RefCell` and the reply
closures in `effects/common.rs` stay as they are.

That is possible because of R4: a process runs each handler on the thread that owns the `Service`
it was registered in, exactly as a module instance owns its copy.

The erased form stored in a registration is
`Box<dyn for<'a> Fn(&'a S, Option<&'a Payload>, &'a Context) -> LocalBoxFuture<'a, Result<…>>>`.

**Verify first (S1)**: that `AsyncFn` with borrowed arguments erases to that box on the pinned
toolchain (1.99.1) for an `async fn` item and an `async` closure, with an error message a developer
can act on when a handler is not `async`. **Fallback**: handlers take owned arguments (`state:
S::Owned` by clone, `ctx: Context` by value) and return `impl Future + 'static`; the reference and
the docs are written after S1, so only the builder signatures differ.

**Rationale**: `Send` bounds would be a second breaking change for every existing module (closures
capturing `Rc`, the autonomous rules' `Rc<dyn Fn>`), buy nothing in a module, and force the personal
codec's thread-locals (`SCOPE`, `CHECKING`, `REFUSAL`) to become task-locals.

**Alternatives considered**: a work-stealing runtime with `Send` futures (the conventional tokio
shape), declined for the reasons above; a proc-macro that rewrites handlers, declined as 016 declined
one for wire names.

## R4 — The process: worker threads that each own a `Service`, an I/O runtime that owns the wire

**Decision**:

- **Workers.** `process::run(build)` starts N worker threads (`ANKKA_PROCESS_WORKERS`, default the
  available parallelism). Each calls `build()` once and runs a current-thread async runtime with a
  local task set. A handler runs as a local task on one worker; a handler that waits yields its
  worker to other tasks and holds no thread (SC-010).
- **The wire.** One multi-thread runtime runs the gRPC server and the client channel to the
  sidecar. Each served rpc is a thin, `Send` forwarder: it picks a worker and passes the request
  (or the stream's two halves) over a channel. A stateful conversation (`EventSourced`, `KeyValue`,
  `Workflow`) is pinned to one worker for its life and its state lives in that conversation's local
  task, not in `Service.held`, which stays the module's.
- **Dispatch is shared.** `Service`'s typed methods (`http`, `mcp_tool`, `erase`, and the
  `Registered` methods for view, consumer, timed action, plan, tool, guardrail, result check) take
  and return the protocol's own messages already; they become `async` where R2 says and are called
  by the module's exports through `abi::block_on` (R5) and by the workers directly. Only
  `HandleRequest`, `FoldRequest`, `StepRequest`, `Passivate` and `WasmSpec` are the module's
  envelopes; the process has `Init`, `Event`, `Command`, `RunStep` over the stream and calls the
  same `Registered::handle`, `fold` and `run_step` underneath with the state it holds.
- **Workflow.** Commands are answered on the conversation's loop from the state before the step; a
  `RunStep` is a second local task; the two write through one sender. A second concurrent step is a
  `Failure`. A step that faults is a `Failure`, never `StepOutcome.fail` (sidecar.md).
- **Blocking work.** `ankka::blocking(|| …).await` runs a closure on the I/O runtime's blocking
  pool in a process and inline in a module. The reference page says a long computation or a
  blocking library goes there.
- **Calls at the same time.** `ankka::join!` (and `join_all`) await several calls; in a process they
  are in flight together, in a module they are answered one after another.
- **Panics.** Every handler call is wrapped (`catch_unwind` for the synchronous ones, the future's
  equivalent for the others). A panic becomes that request's `Failure` carrying the panic's text;
  the process logs it and goes on. The process is built with `panic = "unwind"` (R10).
- **Shutdown.** SIGTERM and SIGINT stop accepting, let conversations end for 25 seconds (inside the
  platform's 30, as Go), then stop.
- **Listening.** `ANKKA_PROCESS_PORT` (9010) on loopback; `0.0.0.0` only when the test kit asks.
  The receive bound is lifted as Go and Python lift theirs.

**Rationale**: it keeps `Service` single-threaded, which is what the crate was written as, and
makes "a module instance" and "a process worker" the same idea. The channel hop is small beside the
loopback hop it sits behind.

**Alternatives considered**: one current-thread runtime for everything, which would leave cores
idle and let a blocking handler stall the process; `Send + Sync` everywhere (R3).

## R5 — A module runs an asynchronous handler to its end where it is called

**Decision**: `abi::block_on(future)` polls with a waker that does nothing. Every future the crate
makes in a module is ready on its first poll, because each import answers before it returns. A
future that returns `Pending` is one the developer brought from elsewhere: the module traps with
"a handler in a module waited on something the platform did not answer". The component test kits
use the same function, so they need no async runtime and a test of one component still needs only
the crate (spec, Assumptions).

**Rationale**: no executor, no allocation beyond the future, no new import. The exports'
signatures and the ABI do not change (FR-003).

**Verify first (S2)**: that the plain example built with `--no-default-features --features module`
imports exactly what it imports today (`wasm-objdump -j Import -x`, the check `WasmHostSuite`
already makes), and its size is within a few percent.

## R6 — The seam between the crate and its host

**Decision**: today `abi::imports` is the seam: `extern` blocks on wasm32, thread-local
`NativeHost` stand-ins natively. It becomes three backends behind one internal `host` module whose
functions are `async`:

| Build | Backend |
|---|---|
| wasm32 | the imports, each returning a ready future; one link block per import as now, so a module still imports only what it uses |
| native, a process running | the gRPC client (R7), reached through a process-wide handle the worker set at start |
| native, otherwise | the test kits' thread-local stand-ins, unchanged in behaviour |

A native call looks for a stand-in on its thread first, then the process's client, so a component
test inside a process project still runs with no sidecar.

Two things a process does for itself and never asks the host for: configuration (`std::env`, with
the platform's own variables never present because the operator does not give them to the app
container) and the time and random bytes (the system's).

## R7 — The client: wait for ready, and say when the runtime is too old

**Decision**: one lazily connected channel to `ANKKA_SIDECAR_ADDRESS` (`127.0.0.1:9011`), every
call retried on `UNAVAILABLE` with a back-off bounded at one second until the call's own deadline,
which is the behaviour `waitForReady` gives Go and Python (sidecar.md, 2026-11-04). `UNIMPLEMENTED`
from `ScheduleRecurring`, `AwaitEnd`, client keys, the personal data calls, `Lifecycle` and
`Replication` is reported naming the protocol version each needs. Discovery applies the same gates
as Go's `refusal()`, oldest unmet first, and answers a sidecar of another major with the spec so
the sidecar refuses.

## R8 — What a process does for itself: objects, personal values

**Decision (objects)**: the process speaks S3 itself with hand-signed SigV4 (`sha2`, which the
crate has, plus `hmac`) over an HTTP client with rustls, streaming bodies so no size bound applies;
the directory store and its `/_ankka/storage` endpoint for a developer's machine; a memory store
for the conformance run. Variables, layout, token and rules are Go's (`storage*.go`,
`protocol/fixtures/storage/rules.json`). `Bucket`'s API is the one a module has; only its bound
differs.

**Decision (personal values)**: AES-256-GCM over the envelope `ENCODING.md` defines, with the key
from `GetSubjectKey`. A process-wide cache keyed by project, subject and home, with Go's bounds
(10,000 keys; five minutes for its own, thirty seconds for a foreign one; nothing foreign served
through an outage or asked for with `create`), a notices stream per process instance with acks,
and `drop_all` when a stream opens, ends, and after each discovery. The home is tracked from
`Init.home`, `Event.installation` and `Command.home` and passed to the codec as the module is
passed it.

Sealing and opening happen inside `serde`, which is synchronous. A cache hit is memory. On a miss
the worker thread waits on the I/O runtime for the key. To keep that rare the server reads the
subjects named in a payload's envelopes before it decodes it and awaits their keys first, so only
the first write for a new subject can block a worker, and only for one loopback call.

**Rationale**: these are the two places the survey found where "the same code in both hostings"
has to be made true by the SDK rather than being true already.

**Alternatives considered**: sending objects through the sidecar as a module does, which keeps the
4,000,000 byte bound the spec removes; making `Personal<T>` asynchronous to read, which would
change every type that holds one.

## R9 — What only a process can do, and how a module build refuses it

**Decision**: the API for each is present only when the crate is built with `process` for a native
target, so code that names it does not compile as a module (FR-013):

| Capability | Where it appears |
|---|---|
| a route that streams text or events | `Routes::stream`, `Routes::sse`, handler given a sink |
| a socket route | `Routes::socket`, handler given the socket's two halves |
| an agent's reply as a stream | `Client::invoke_stream` returning a stream of tokens (in a module it stays "collect every token") |
| an agent instance's notifications | the autonomous client's `notifications()` |
| a view as a stream, and a watch | `Client::query_stream`, `Client::watch` |
| a tool that waits for a person | `Tools::tool_requiring_approval`, `Client::decide` |
| a wait for a workflow from any handler | `await_end` uses the streamed wait in a process, so it holds nothing |

A project that builds both ways (the reference) puts those components behind its own
`#[cfg(feature = "process")]`. The module-side refusals at start (`a module cannot hold a socket`)
stay for a module built by other means.

## R10 — Profiles, toolchain, image

**Decision**: the workspace's `[profile.release]` loses `panic = "abort"` and a `[profile.module]`
inheriting from it carries it, with the `cargo module` alias building with `--profile module
--no-default-features --features module --target wasm32-unknown-unknown`. `rust-toolchain.toml`
gains the two `*-unknown-linux-musl` targets. A process's image is a two-stage build: the pinned
Rust image compiling a static executable for the build's own architecture, onto
`gcr.io/distroless/static:nonroot` with `ENV ANKKA_PROCESS_PORT=9010`, as the Go template's is.

**Verify first (S2)** covers the module half. **Verify first (S3)**: that the reference builds
statically for `x86_64` and `aarch64` musl with the chosen TLS stack (rustls with a pure-Rust
provider, so no C toolchain is needed in the image build). **Fallback**: `gcr.io/distroless/cc`
and a glibc build.

## R11 — The choice in the CLI

**Decision**: `Language` gains `hostings`, an ordered list whose first member is the default:
Rust is `process, wasm`; Python, TypeScript and Go are `process`; Scala, Java and Kotlin are
`embedded`; web is `web`. `ankka init` gains `--hosting`, refuses a hosting not in the list naming
the list, and selects the template directory by pair: `templates/rust` for the default and
`templates/rust-wasm` for the other. The pair is the template's id everywhere a language id is one
today (`build.sbt`'s resource generator, `TemplateSwitch`, the template suites), so a later
`go-wasm` is a directory and a list entry (FR-032).

`SourceCommands` and `LocalRun` stop deriving what to run from `Cargo.toml` alone and read the
descriptor's hosting: `cargo module` for `wasm`, `cargo run --release` for `process` (today a Rust
process would be started with `cargo module`).

## R12 — The operator names an image built for the other hosting

**Decision**: two additions to what the operator already reads from a pod.

- **A process's image described as a module.** The module's init container never exits. Today that
  is `PodInitializing`, which is not actionable, and the report is silent for ten minutes.
  `PodProblem` gains: an init container named `<service>-module` that has been running longer than
  `ModuleHandoverSeconds` (60) is the problem `ModuleNotHandedOver`, with the detail "the image is
  still running and has handed over no module: it looks built as a process".
- **A module's image described as a process.** The app container runs the image's copy command,
  which fails because `/ankka/module` is not there. Today the message is lost. The app container
  gains `terminationMessagePolicy: FallbackToLogsOnError`, as the platform's own containers have,
  and `LifecycleRules` rewrites a problem of `<service>-app` whose message names `/ankka/module` to
  "the image tried to hand over a module: it looks built as a module".

Both are read from what the image does when run; a developer declares nothing new.

**Consequence to state in the release notes**: the app container's new field changes the pod
template of every process-hosted service, so the operator's upgrade rolls each once. **Verify
first (S4)**: read `.claude/rules/kubernetes.md` for how earlier rendering changes were released
and whether the suite that holds "an upgrade replaces no instance it need not" names an exception
list. **Fallback**: if a roll on upgrade is not acceptable, leave the field off and report the
second case as "the process exited at once and never declared its components", which names the
symptom without the cause. (The words are now "left no message": see `## Found during implementation`.)

## R13 — Rows, backing, and the tests that read a language

**Decision**: "Rust" is a Rust process and "Rust WASM" a Rust module wherever a row names a
language; rows about the SDK itself (the encoding, the component test kit, a query that cannot
record, releasing, the skill) stay "Rust" and are backed once. A new rule file
`.claude/rules/sdk-rust.md` carries the table of what backs each "Rust" row, as `sdk-go.md` does;
`wasm.md` keeps the module host and gains what backs each "Rust WASM" row that is not already
named in a suite.

Test code that reads a row value and must learn the new one: `ReplicationSteps.LanguagesFeatures.
commands` (a `"Rust WASM"` key, and the `"Go"` one sdk-go.md notes is missing),
`AwaitSteps.languageRow` (it builds a path from the lowercased name),
`StorageClientClusterFeatures.ranElsewhere`, `ObjectStorageClusterFeatures`, the three
documentation suites that match language names literally, and `PolyglotTemplateSuite`'s hosting
assertion.

## R14 — Saying it once

**Decision**: a new page `docs/concepts/hosting.md` is the one place: what a process and a module
are, a table of what each cannot do, a table of languages against hostings. `polyglot.md`,
`rust-sdk.md`, `wasm-abi.md` and the getting-started pages link to it and do not restate it.
`first-service-rust.md` becomes the process; the module's first service moves to a section of the
Rust reference page with its own tested sample. `limitations.md` is re-stated by hosting.

SC-006 is held by a documentation suite, not by reading: in `limitations.md` no entry names Rust
together with a module, every entry whose cause is the module says "module", and the lists of
"Python, TypeScript, Rust or Go" that mean "a process or a module" say that. The same suite checks
the hosting page's two tables against `Language.hostings`, so a language that gains a hosting fails
the docs until the page says so.

Skills: `ankka-rust` covers both hostings and says a process is written when none is asked for; the
five `## Rust differences` sections separate the language's from the module's; `ankka`'s map loses
"Rust as WebAssembly modules".

## R15 — Conformance, CI, cluster, release

**Decision**:

- `sdks/rust/conformance.sh` runs the reference three ways from one source: the module stateless,
  the module stateful, and the process through a launcher binary that does what Go's
  `cmd/conformance` does (memory store, listen on loopback, run sbt with
  `-Dankka.conformance.target=127.0.0.1:<port>`). A standing broken build
  (`--features conformance_broken`) proves a broken refusal fails the cases that read it and no
  other, for the process and for the module (FR-014).
- CI's `sdk-rust` job adds the native build and tests with default features, `cargo tree` held
  against a committed list for the module feature set, the process conformance run, both template
  suites and the static image build; its filter gains `cli/src/main/templates/rust-wasm/**` and the
  new suite. `ci-coverage.py` needs no entry of its own.
- `SidecarClusterSuite` gains a Rust process set modelled on Go's (ready only when both are, says
  which SDK, the installation's version, the trace, no secret key, scaling, rolling restart, a
  process that stops is started again), the image built inside Docker from the workspace with the
  crate's version rewritten to a released-looking one, and the two mismatch cases of R12.
- `release.yml`'s `sdk-rust` job checks the packaged crate builds both ways. The release is marked
  breaking and its notes carry the two-line change for a module project.

`.github/**` is a protected path under the gated merge policy, so the pull request is held for a
person whatever the sign-off.

## R16 — Measuring, not claiming

**Decision**: the conformance suite's `bench` case (`ANKKA_BENCHMARKS`) is run against the Rust
reference as a module and as a process on the same machine, and the numbers go in this file under
"Measured" and, as a sentence each, on the hosting page. No comparative claim is published before
that.

## R17 — Other module languages

Desk research as of 2026-12-19; the measurements FR-030 asks for are tasks (US5) and are recorded
in `module-languages.md` beside this file.

**Decision**: no second module language is built, and nothing built here assumes Rust is the only
one (FR-032, R11, R14). What was found today:

- **TinyGo's `wasm-unknown` target fits the ABI as it stands**: no imports, exported functions,
  `encoding/json` compiles. It is a second compiler with a partial standard library, and with a
  collector that frees memory its codec measured 45 times Rust's under Chicory.
- **Standard Go now builds a module with exports, but only with WASI**: ten to sixteen
  `wasi_snapshot_preview1` imports, which `ModuleLoader` refuses. Admitting a stubbed list is the
  one change to how modules are loaded that any route would need (FR-031), and it is small.
- **Go's gap to Rust is 10 to 76 times under Chicory and 4 to 10 times under V8**, so the host is
  part of the cost. Chicory's last release is March 2026; its successor, Endive, is unmeasured.
- **TypeScript and Python have no route that fits**: an engine in a module needs a plugin the
  platform would own (Javy) or a component runtime the JVM does not have.

Provisional recommendations: Go, wait; TypeScript, wait and spike a plugin; Python, decline for now.
The reasons, the sources and the table are in [module-languages.md](./module-languages.md), with the
six measurements still to make.

## Model check, in full

Three places looked at, none needing a model by `.claude/rules/models.md`:

- **The process side of a conversation.** Two parties (host, process) and the host already has
  marked code (`RemoteEventSourcedHost`), but this feature changes neither the protocol nor the
  host: it writes a fourth implementation of the side that answers one command at a time on one
  stream. The one concurrency in it, a workflow's command during a step, is held by the conformance
  case and a server test.
- **The operator's new reasons.** One actor reading a pod's state and writing its own report.
- **Workers and the I/O runtime.** One process's own threads; no state two parties hold copies of.

## Verified

2026-12-19, on one Apple silicon machine.

- **S1 (R3), T001: holds.** `F: AsyncFn(&S, In, &Context) -> Out + 'static` takes an `async fn` item
  and an `async` closure, both with borrowed arguments, and erases to
  `Box<dyn for<'a> Fn(&'a S, Option<&'a Payload>, &'a Context) -> Pin<Box<dyn Future<Output = …> + 'a>>>`
  when the handler is held in an `Rc` the future clones (borrowing it from the box's own `&self` does
  not compile: the future would outlive the borrow). A plain `fn` is refused with
  "`StepEffect<…>` is not a future", at the call that registers it. No `Send` bound anywhere.
- **S2 (R5, R10), T002: no module profile is needed.** `wasm32-unknown-unknown`'s own panic strategy is
  `abort` (its target specification), so the module without `panic = "abort"` in `[profile.release]`
  has the same imports and is 4 bytes smaller. `cargo module` keeps `--release`; the profile loses
  the line for the process's sake. Baselines: the example 912,196 bytes and 10 imports; the
  conformance reference 1,985,464 bytes and 24 imports.
- **S3 (R10), T003: holds, by another base.** tonic 0.14.11, tonic-prost 0.14.11, tokio 1.54.2, hyper
  1.13.1, hyper-rustls 0.27.11 (rustls 0.23.49 with ring 0.17.14), aes-gcm 0.10.3, hmac 0.13.0 build
  statically in `rust:1.99.1-alpine`, whose own target is musl and which carries a C compiler (ring
  needs one); the result ran on `gcr.io/distroless/static:nonroot` as `linux/arm64` and
  `linux/amd64`, 10 MB each. So the image names no `--target`, and `rust-toolchain.toml` gains no
  musl target. Licences beyond MIT and Apache-2.0: ISC (ring, rustls-webpki, untrusted), BSD-3-Clause
  (subtle), Unicode-3.0 (unicode-ident, already there), CDLA-Permissive-2.0 (webpki-roots). The
  person accepted them.
- **S4 (R12), T004: the field may not ship.** `.claude/rules/kubernetes.md`: "a repin that changes an
  object is a service rolling on upgrade, and is never accepted" (`RenderingUnchangedSuite`). See below.

- **Phase 2, T024: a module is what it was, and larger.** The crate's tests pass under `module`; a wasm32
  build with the default features is refused with the line to write in `Cargo.toml`;
  `WasmHostSuite` passes; `conformance.sh` passes in both guest shapes (160 cases pass and 34 are
  skipped in each, as on `main`). The example and the conformance reference import exactly what they
  did (10 and 24), and `module-dependencies.txt` lists what `main`'s module depends on. The size grew,
  by more than the plan's "a few percent": the example from 912,196 to 962,822 bytes (5.5%), the
  reference from 1,985,464 to 2,177,608 (9.7%), which is the state machines of its 160 asynchronous
  handlers.

## Found during implementation

- **2026-12-19, T004: the module's image says why it ended.** The person chose this over a roll or a
  report of the symptom only. The module Dockerfiles' copy step, when `/ankka/module` is not there,
  writes "this image holds an ankka module and was given nowhere to put it" to
  `/dev/termination-log` and exits 1. The operator reads a container's termination message today, so
  no pod template changes. `LifecycleRules` rewrites the problem of `<service>-app` on that message.
  For an image that says nothing, the report is the symptom. R12's `terminationMessagePolicy` is
  withdrawn, and with it the note about services rolling on upgrade.

- **2026-12-19, T018: an agent's request handler is asynchronous.** R2 listed it as synchronous
  because it returns a plan, but it may call a component while planning (`CallSite.Permitted` holds
  a plan, and the planner sample reads preferences there). The person decided it follows the rule
  for every handler that may call.
- **2026-12-19, T018: so is a graph consumer.** R2 said its context can call nothing; it has the
  client, and the carts' contents graph reads a cart through it. FR-004a already names a consumer.
- **2026-12-19, T007: the seam is one file.** `host/mod.rs` calls what `abi/imports.rs` already
  holds (the wasm imports and the test kits' stand-ins) rather than moving both; the process's
  client joins it there. The public `ankka::abi::imports` paths a test uses do not move.

- **2026-12-19, T024: one function can cost a module its compiler.** With the asynchronous handlers
  inlined into it, `Service::call` passed the JVM's bound on a method's size, and Chicory ran it in its
  interpreter, in silence: every case passed, slower. Each export's work is now a function of its own,
  and `WasmHostSuite` compiles both Rust modules with the fallback refused.
- **2026-12-19, T026 to T029: the tests of a process are in two files, not four.** What a panic does is
  in `process_conversations.rs` and `process_client.rs` beside the conversation it happens in, and the
  thousand waiting handlers are in `process_client.rs`.
- **2026-12-19, T030: what can only be seen from inside is tested there.** Writing an envelope exactly
  needs its nonce, so the fixtures are held by unit tests of `process/keyring.rs`; what a conversation
  does with them is in `process_personal.rs`.

- **2026-12-19, T063: the published crate is tried by a script.** `scripts/pack-smoke.sh` packs the crate
  and builds each hosting from the package, with the module's dependencies listed, in place of a
  `tests/installing.rs`: a test of the workspace would build the workspace's crate.
- **2026-12-19, T045: a process's reads are proven through part of the reference.** The whole reference as
  a process names an MCP server the sidecar must reach at start, which the kit does not run.
- **2026-12-19, T055: the samples are the test.** What only a process does was to be shown from
  `process_only.rs`, the conformance reference. The pages needed the examples the other languages show,
  so `src/process_samples.rs` holds them, and `tests/process_only.rs` drives them through the sidecar:
  streams, a workflow's end, calls made together, an object of 8,000,000 bytes, and an approval of each
  kind of agent. Sockets and watches are the conformance run's.
- **2026-12-19, T070: the documentation's suite is in `cli`.** The table of languages and hostings is held to
  `Language.hostings`, which `testkit` cannot see.
- **2026-12-19, T070: every reference page links the hosting page.** Only `rust-sdk.md` did.
- **2026-12-19, T089: the release notes are the pull request's title and the upgrade page.** A release's
  notes are generated from titles, so the steps are in `docs/deploy/upgrading.md` and the crate's page.
- **2026-12-19, at the review: a process can be told to listen on every interface.** On Linux a sidecar in a
  container cannot reach the machine's loopback, so the documented local run could not work there. The
  person chose a function, `process::run_on`, over a variable only Rust would read.
- **2026-12-19, at the review: a process that ends at once "left no message".** The operator's words said it
  never declared its components, which it cannot know; the person chose to say what is seen.
- **2026-12-19, T081 to T084: the measurements are a script, not a suite.** `WasmHostSpike.scala` would
  have put WASI and Endive, a fork with the same classes under another package, on the sidecar's test
  classpath. `spike-guests/measure.sh` fetches both by coordinates and runs one Java file against each,
  compiling modules with the compiler `ModuleLoader` uses. No suite runs it. TinyGo stayed at 0.43, and
  Javy has no build without pre-initialisation; `module-languages.md` says both.

- **2026-12-20: the template's image is compiled across, not emulated.** R10 had the build stage run on
  the image's own architecture. On CI's amd64 runner that took 24 minutes for arm64, and a project's own
  deploy workflow would have spent the same. The stage now runs on the machine that builds, with `clang`
  for `ring`'s C and `rust-lld` for the other architecture: about 80 seconds each on an arm64 laptop.
  The contract (a static executable, built for both) is unchanged. The example's Dockerfile stays
  native, as the cluster suites build it on a runner of each architecture.

- **2026-12-20: a module's workflow could lose a step's state.** Not this feature's doing: it is
  thinkmorestupidless/ankka#156, which failed this pull request's `build (sidecar)` twice. A command
  that wrote nothing put back the state it was handed, over what a step had written meanwhile. Fixed
  here in `WasmConversation`, because the check could not be shown to fail on `main` and the cause was
  found. A process is not affected: its state is written only when a handler wrote some.

## Measured

2026-12-19, `ANKKA_BENCHMARKS=on ./conformance.sh`, the case `bench.request-latency` (300 requests after 100)
on an Apple M5 with other work running (load average 4 to 8), three rounds, JDK 21. Microseconds at the
median, round by round:

| Run | `GET /carts/{id}` | a write through a route |
|---|---|---|
| module, stateless | 1539, 1655, 1756 | 4577, 3152, 2788 |
| module, stateful | 1971, 1612, 1533 | 2961, 3294, 3343 |
| process | 1420, 1370, 1764 | 3200, 3085, 2106 |

One run's rounds differ by more than the runs do, so this does not say either hosting is faster for a small
request: HTTP, sharding and the database are most of it. The hosting page says that and no more. The
suite's module runs did not read `ANKKA_BENCHMARKS` before this; `conformance.sh` now passes it on.

## Design finished

2026-12-19: analyze reported nothing above LOW.
