# Tasks: Hosting is a choice

**Input**: Design documents from `/specs/072-hosting-choice/`

**Prerequisites**: [plan.md](./plan.md), [spec.md](./spec.md), [research.md](./research.md),
[data-model.md](./data-model.md), [contracts/](./contracts/), [quickstart.md](./quickstart.md),
[module-languages.md](./module-languages.md)

**Tests**: included. This repository's suites are the proof for every feature, the conformance
suite already exists, and every living scenario the spec names must end as a test that fails
without the behaviour. Most of this feature's tests exist before its code; the work is making them
pass for a new pair of language and hosting.

## Format: `[ID] [P?] [Story] Description`

- **[P]**: can run in parallel: different files, no dependency on an incomplete task
- **[Story]**: US1 (a Rust process behaves as every other service), US2 (a Rust process does what a
  module cannot), US3 (the developer chooses when they start, build and deploy), US4 (what each
  hosting cannot do is said once), US5 (other module languages, measured and written down)

Paths are repository-relative. Abbreviations: `RS` = `sdks/rust`; `CR` = `sdks/rust/ankka`; `SRC` =
`sdks/rust/ankka/src`; `EX` = `sdks/rust/examples/shopping-cart`; `GO` = `sdks/go` (the working
process SDK every process-side task mirrors: read the named Go file first, then write the Rust that
says the same thing); `TPL` = `cli/src/main/templates`; `CLI` = `cli/src/main/scala/ankka/cli`;
`OP` = `operator/src/main/scala/ankka/operator`; `SK` = `tools/docs/skill`. "R*n*" is a decision in
research.md; "the contract" is `contracts/rust-sdk.md` unless `contracts/platform-and-ci.md` is
named. Read `.claude/rules/wasm.md`, `sidecar.md` and `sdk-go.md` before Phase 2, and
`kubernetes.md` before T064.

The living features and the glossary were written by the spec stage (commits `8b4b1cd`, `54e7750`):
no task writes a scenario, and a task that finds one wrong stops and says so instead of editing it.

---

## Phase 1: Setup: verify first (research S1 to S4)

**Purpose**: settle the four assumptions the design rests on. Each spike's *answer* is the
deliverable, appended to research.md under a heading `## Verified` with the date; its code is
throwaway unless a later task names it. Where a spike fails, the plan's stated fallback is taken
and research.md says so.

- [X] T001 Spike S1 (R3) in `CR/tests/spike_async.rs` (throwaway): on the pinned toolchain, a builder method taking `F: AsyncFn(&S, In, &Context) -> Out + 'static` that erases `F` into `Box<dyn for<'a> Fn(&'a S, Option<&'a Payload>, &'a Context) -> Pin<Box<dyn Future<Output = Result<Out, String>> + 'a>>>`; register an `async fn` item and an `async` closure with borrowed arguments, call both, and record the compiler's message when a plain `fn` is passed. Record in research.md which form compiles and the exact bounds; if neither item nor closure erases, record the fallback form (owned arguments, `impl Future + 'static`) as taken
- [X] T002 Spike S2 (R5, R10) from `RS`: on `main`'s tree, record the baseline (`cargo build -p shopping-cart --release --target wasm32-unknown-unknown`; `wasm-objdump -j Import -x` output and the module's size, saved to the scratchpad). Then, on a throwaway change that only moves `panic = "abort"` from `[profile.release]` to a new `[profile.module]` in `RS/Cargo.toml`, build with `--profile module` and with plain `--release`, and record whether imports and size differ in either. The answer decides whether the module needs its own profile or the target's default already aborts
- [X] T003 [P] Spike S3 (R10) in the scratchpad: a ten-line binary depending on the gRPC and HTTP-with-rustls crates T008 will add, built for `x86_64-unknown-linux-musl` and `aarch64-unknown-linux-musl` inside the pinned `rust` Docker image with no C toolchain added; confirm each is static (`file`, `ldd`) and starts on `gcr.io/distroless/static:nonroot`. Record the crate versions that resolved, their licences (every one MIT or Apache-2.0, else stop), and the TLS provider used; on failure record the glibc and `distroless/cc` fallback as taken
- [X] T004 [P] Spike S4 (R12): read `.claude/rules/kubernetes.md` and the operator's suites for how a change to the rendered pod template has been released before and whether any suite holds "an upgrade of the operator replaces no instance it need not" with an exception list. Record in research.md whether adding `terminationMessagePolicy: FallbackToLogsOnError` to the app container ships (and which suite's expectation changes) or the fallback detail is taken. If the rule file forbids an unannounced roll and names no mechanism, ask the person through the build's own question step before T064

**Checkpoint**: research.md has a `## Verified` section with four dated answers.

---

## Phase 2: Foundational: one async API, and a module that still builds what it built

**Purpose**: the breaking change, complete and proven, before any process exists. At the end of
this phase a module built from the reference imports what it imported, passes `WasmHostSuite` and
both module conformance runs, and a wasm32 build with default features is refused.

**⚠️ CRITICAL**: no user story work begins until T024 is green.

- [X] T005 `CR/Cargo.toml` and `SRC/lib.rs` (R1): add features `default = ["process"]`, `process = []` (dependencies arrive in T025), `module = []`; in `lib.rs` add `#[cfg(all(target_arch = "wasm32", any(feature = "process", not(feature = "module"))))] compile_error!(…)` whose text gives the `Cargo.toml` line of the contract and the docs path `reference/rust-sdk/#choosing-the-hosting`; rewrite the crate's doc comment and `description`/`keywords` so the crate is no longer "hosted as WebAssembly modules" only
- [X] T006 `RS/Cargo.toml`, `RS/.cargo/config.toml`, `EX/.cargo/config.toml`, `EX/Cargo.toml` (R10, per T002's answer): the `module` profile; the alias `module = "build --profile module --no-default-features --features module --target wasm32-unknown-unknown"`; remove the example's `[build] target` so a plain build is native; give the example features `process` (default, `ankka/process`) and `module` (`ankka/module`), keep `slow` and `conformance`, add `conformance_broken`; add the two musl targets to `RS/rust-toolchain.toml`
- [X] T007 `SRC/host/mod.rs`, `SRC/host/wasm.rs`, `SRC/host/native.rs` (R6): move the seam out of `SRC/abi/imports.rs`. `host::` exposes one `async fn` per call the crate makes (`invoke`, `send`, `invoke_stream`, `query`, `schedule`, `cancel`, `schedule_recurring`, `secret`, `request`, `await_end`, `client_key`, `storage`, `keyring_seal`, `keyring_open`, `erasure_ask`, `lifecycle`, `replication`) and plain `config`, `now`, `random`, `log`. `wasm.rs` keeps today's `extern` blocks, one link block per import exactly as now, each wrapped in a ready future; `native.rs` keeps the thread-local stand-ins and `with_native_*` functions with their behaviour unchanged. `abi/imports.rs` keeps only `enum Import` and re-exports for the kits
- [X] T008 `SRC/abi/block_on.rs` (R5): `pub fn block_on<F: Future>(f: F) -> F::Output` polling once with a no-op waker and panicking with "a handler in a module waited on something the platform did not answer" on `Pending`; unit tests for a ready future, a chain of awaits over ready futures, and the panic
- [X] T009 `SRC/client.rs`, `SRC/client/autonomous.rs`, `SRC/services.rs`, `SRC/secrets.rs`, `SRC/client_keys.rs`, `SRC/erasures.rs`, `SRC/storage.rs`, `SRC/context.rs` (R2): every method that performs a call becomes `async fn` over `host::`; `ViewRows::get` and `ask` too. `Client::invoke_stream` keeps returning every token at once here (the stream form is T041). `TaskCalls::wait` loops with awaits. Update each file's unit tests to drive calls with `abi::block_on`
- [X] T010 [P] `SRC/components/workflow.rs` (R2, R3, form from T001): `Steps::step` takes an async handler; `StepRun` is the erased async box; `Registered::run_step` becomes `async`. Commands and queries unchanged
- [X] T011 [P] `SRC/components/consumer.rs`, `SRC/components/keyed_view.rs`: `Consumer::on_message` and `on_deleted` become `async fn` in the trait; `Sources::on` and `on_deleted` take async handlers; `Registered::consumer` and the keyed view path of `Registered::view` become `async`. `View` and `GraphConsumer` (`SRC/graph.rs`) stay synchronous
- [X] T012 [P] `SRC/components/timed_action.rs`, `SRC/components/agent.rs`, `SRC/components/autonomous.rs`: `Actions::action`, `Tools::tool`, `Guardrails::guardrail` and `TaskType::rule` take async handlers; `timed_action`, `invoke_tool`, `check_guardrail`, `check_task_result` become `async` on `Registered`. Agent `command` (the plan) stays synchronous
- [X] T013 [P] `SRC/components/endpoint.rs`, `SRC/components/mcp_endpoint.rs`, `SRC/erasure.rs`: route builders (`get`, `post`, `put`, `patch`, `delete`), `McpTools::tool` and `Service::erasure_handler` take async handlers; `RouteCall::call_route` becomes `async`
- [X] T014 `SRC/components/mod.rs`, `SRC/service.rs`, `SRC/abi/exports.rs` (R4, R5): `Registered`'s calling methods are `async` (T010 to T013); `Service::http`, `mcp_tool`, `run_step`, `erase` and `answer()`'s calling arms are `async`; `handle` and `fold` stay synchronous. `Service::call(export, bytes)` wraps each async arm in `abi::block_on`, so the exports and `service!` are unchanged. Gate `Service.held`, `discover`'s `WasmSpec` wrapping, `close` and `call` behind what a module build needs so they compile natively for the kits and are simply unused by a process
- [X] T015 `SRC/testkit/unit.rs`, `SRC/testkit/kinds.rs`, `SRC/testkit/services.rs`: the component kits drive async handlers with `abi::block_on` inside `hosted(…)`; their public methods stay synchronous so a test reads as it does today; `InMemory::invoke` re-enters through `block_on`
- [X] T016 `CR/tests/*.rs` (all 20 files): update every test for the async forms; `CR/tests/compile_fail/`: add `sync_handler_awaits.rs` (a command that tries to await the client does not compile) and regenerate every `.stderr` with `TRYBUILD=overwrite cargo test -p ankka --test compile_fail` on the pinned toolchain
- [X] T017 [P] `EX/src/checkout_workflow.rs`, `EX/src/transfer.rs`, `EX/src/planner.rs`, `EX/src/credentials.rs`, `EX/src/service_calls.rs`: mark the 19 steps `async` and await their calls
- [X] T018 [P] `EX/src/endpoint.rs`, `EX/src/listing.rs`, `EX/src/pages.rs`, `EX/src/weather.rs`, `EX/src/assistant.rs`, `EX/src/orders.rs`, `EX/src/stock.rs`, `EX/src/cart_rows.rs`: routes, tools, guardrails, consumers, timed actions and keyed view handlers `async`
- [X] T019 `EX/src/conformance.rs`: the same for its 56 routes, 16 consumers, tools, rules, MCP tools and the erasure handler; `ask-in-command` keeps proving the runtime's refusal by calling the `request` import directly through `ankka::abi`, compiled only for wasm32 (R2), and is not registered natively; add the `conformance_broken` feature that breaks the `refuse` handler as `GO/examples/shopping-cart`'s `conformance_broken` tag does
- [X] T020 `EX/tests/*.rs`: update for the async forms; the integration tests name `Module::build()` explicitly (T021)
- [X] T021 `SRC/testkit/integration.rs`: `Module::build()` runs `cargo build --profile module --no-default-features --features module --target wasm32-unknown-unknown -p $CARGO_PKG_NAME` and reads the module from `target/wasm32-unknown-unknown/module/`; a project with no `module` feature is refused with a message naming the feature
- [X] T022 [P] `sidecar/src/test/scala/ankka/sidecar/wasm/WasmHostSuite.scala`, `sidecar/src/test/scala/ankka/sidecar/SidecarClusterSuite.scala`, `RS/conformance.sh`, `docker-compose.yml`: every place that builds the Rust example to a module uses the new command and output path (`…/module/shopping_cart.wasm`); `conformance.sh`'s two module runs likewise
- [X] T023 `TPL/rust-wasm/` (R11): move today's `TPL/rust/` there unchanged, then make it this release's module project: the `Cargo.toml` feature line, the alias from T006, async handlers in `src/api.rs`; `build.sbt`'s template list and resource generator gain `rust-wasm`; `cli/src/test/scala/ankka/cli/TemplateSwitch.scala` knows the id; `cli/src/test/scala/ankka/cli/RustWasmTemplateSuite.scala` is today's `RustTemplateSuite` renamed and pointed at `--language rust --hosting wasm`. For this phase only, `Init` maps `--language rust` to `rust-wasm` so the tree builds; T058 gives it the real rule
- [X] T024 Prove the phase, and record the outputs in research.md under `## Verified`: `cargo test -p ankka --no-default-features --features module`; `cargo module -p shopping-cart` and its `wasm-objdump -j Import -x` equal to T002's baseline; a wasm32 build of `ankka` with default features fails with T005's message; `sbt 'sidecar/testOnly *WasmHostSuite'`; `RS/conformance.sh` (two runs) green; write `RS/module-dependencies.txt` from `cargo tree -p ankka --no-default-features --features module --edges normal,build` and diff it against the same command on `main` (only the crate's own version line may differ)

**Checkpoint**: the breaking change is whole. FR-004a, FR-016, FR-016a, FR-017 and SC-003 hold for a
module; nothing yet runs as a process.

---

## Phase 3: User Story 1 - A Rust service runs as a process and behaves as every other service does (Priority: P1) 🎯 MVP

**Goal**: `ankka::process::run(build)` serves protocol 1.24 to the sidecar; the conformance suite
passes against the Rust reference as a process for everything a module is also asked for.

**Independent Test**: quickstart 2 (without the process-only cases) and 3.

### Dependencies, then tests for User Story 1 (the tests are written first and fail until the implementation exists)

- [X] T025 [US1] `CR/Cargo.toml`, `CR/build.rs`, `SRC/proto.rs` (R1): add the optional, target-gated dependencies at the versions T003 recorded and wire them to `process`; with `CARGO_FEATURE_PROCESS` set, `build.rs` also generates the gRPC services (servers for every service but `Client`, a client for `Client`) from the same `protox` descriptors; `cargo build -p ankka` compiles natively and `RS/module-dependencies.txt` is unchanged
- [X] T026 [P] [US1] `CR/tests/process_conversations.rs`: an in-process gRPC client driving a served test service through each conversation, mirroring `GO/*_test.go`'s servicer tests: `EventSourced` (init with a snapshot, events, three commands, a refusal that records nothing, a query), `KeyValue`, `Workflow` (a `status` query answered "started" while a step is held open; a second concurrent step is a `Failure`; a step that panics is a `Failure` and not `StepOutcome.fail`), the unary kinds, discovery, and an unknown component answered `NotFound`
- [X] T027 [P] [US1] `CR/tests/process_client.rs`: the client against a fake sidecar: each unary call's wire and decoded reply; a call made while the fake is stopped completes once it is started again (R7); `UNIMPLEMENTED` from `ScheduleRecurring`, `AwaitEnd`, a client key call, `GetSubjectKey`, `Lifecycle` reported naming 1.12, 1.18, 1.20, 1.23, 1.24
- [X] T028 [P] [US1] `CR/tests/process_panics.rs` (SC-007, `features/polyglot/hosting.feature` "a Rust process whose handler fails says what the failure said"): a command, a step and a route that panic each fail one request carrying the panic's text; the next request to the same entity is answered; the process's log line holds the text
- [X] T029 [P] [US1] `CR/tests/process_waiting.rs` (SC-010): quickstart 4, reading the thread count through the platform's own means (`/proc/self/status` on Linux, skipped with a stated reason elsewhere)
- [X] T030 [P] [US1] `CR/tests/process_personal.rs` and `CR/tests/process_storage.rs`: the platform's `protocol/fixtures/personal/envelopes.json` written exactly and read back with a fake keyring; a foreign key never asked for with `create`; the cache dropped on a notice and on a stream ending; `protocol/fixtures/storage/rules.json` refused identically; the directory store's layout equal to `GO/storage_dir.go`'s; the choice of store from the environment as `GO/storage.go` chooses

### Implementation for User Story 1

- [X] T031 [US1] `SRC/process/mod.rs`, `SRC/process/workers.rs` (R4): `pub fn run(build: fn() -> Service) -> !`; N worker threads (`ANKKA_PROCESS_WORKERS`), each calling `build()` once, logging every `Problem` together and exiting non-zero before anything listens when `Service::build` fails; a current-thread runtime and local task set per worker; a `Send` handle that submits a job (a closure given `&Service`) to a chosen worker and returns its reply over a channel; round-robin for stateless work, a stable choice per conversation
- [X] T032 [US1] `SRC/process/server/mod.rs`, `discovery.rs` (R4, R7): the I/O runtime; the tonic server on `127.0.0.1:$ANKKA_PROCESS_PORT` with the receive bound lifted; `Discovery.Discover` answering the `Spec` (`sdk = "ankka-rust"`, `CARGO_PKG_VERSION`, protocol 1.24) with the same gates, oldest first, as `GO/spec.go`'s `refusal()` (the table in the survey: 1.2, 1.7, 1.9, 1.11, 1.13 to 1.17, 1.19, 1.20, 1.23); a sidecar of another major answered with the spec; `ReportError` logged once
- [X] T033 [P] [US1] `SRC/process/server/event_sourced.rs`, `key_value.rs`: one local task per stream on its pinned worker, holding the decoded state; `Init` and `Event` fold through the same `Registered::fold` path a module uses; each `Command` through `Registered::handle` with the held state, home and installation tracked as `GO/eventsourced.go` tracks them; EOF and Cancelled are a clean end
- [X] T034 [P] [US1] `SRC/process/server/workflow.rs`: commands answered on the loop from the state before a running step; `RunStep` as a second local task; one guarded sender for both; the step's task cancelled when the stream ends (mirror `GO/internal/server/workflow.go`)
- [X] T035 [P] [US1] `SRC/process/server/stateless.rs`, `agent.rs`, `http.rs` (unary `Handle` only), `mcp.rs`, `erasure.rs`: each rpc forwards to a worker and awaits `Service`'s typed method
- [X] T036 [US1] `SRC/process/guard.rs` and its use in T033 to T035: every handler call wrapped so a panic becomes a `Failure` with the panic's text (R4); the process sets no panic hook that aborts; `EX/Cargo.toml` and `RS/Cargo.toml` release profile is `unwind`
- [X] T037 [US1] `SRC/process/client.rs`, `SRC/host/process.rs`, `SRC/host/mod.rs` (R6, R7): the lazily connected channel to `$ANKKA_SIDECAR_ADDRESS`; every unary `Client` rpc with wait-for-ready (retry `UNAVAILABLE`, back-off bounded at one second, until the call's deadline) and the too-old reports; `host::` on a native build looks for a thread-local stand-in first, then this client; a worker awaits the I/O runtime through a oneshot
- [X] T038 [P] [US1] `SRC/storage/sigv4.rs`, `s3.rs`, `directory.rs`, `memory.rs`, `endpoint.rs`, `SRC/storage.rs` (R8): the three stores and the choice among them exactly as `GO/storage*.go`, `GO/sigv4.go` and `GO/storage_endpoint.go`; the `/_ankka/storage` endpoint added to a process's spec only where Go adds it (dropped with a warning before 1.21); `Bucket`'s existing methods have no size bound in a process
- [X] T039 [P] [US1] `SRC/process/keyring.rs`, `SRC/personal.rs` (R8): AES-256-GCM seal and open over the envelope of `protocol/ENCODING.md`; the cache with Go's bounds keyed by project, subject and home; `GetSubjectKey` on a miss with the worker waiting on the I/O runtime; the notices stream with acks and reconnects, `drop_all` on open, on end and after each discovery; before a payload is decoded the server reads the subjects of its envelopes and awaits their keys
- [X] T040 [US1] `SRC/process/shutdown.rs` and `SRC/process/mod.rs`: SIGTERM and SIGINT stop accepting, wait 25 seconds for conversations, then stop; configuration read from `std::env` by `config`, the system's clock and random source for `now` and `random` when a process is running
- [X] T041 [US1] `SRC/testkit/integration.rs` (contract, Test kits): `Process::of(build)` serves on `0.0.0.0:0` in the test's own process and `AnkkaTestKit::start` runs the sidecar container with `ANKKA_PROCESS_ADDRESS=host.docker.internal:<port>`, `ANKKA_SIDECAR_BIND=0.0.0.0` and `--add-host=host.docker.internal:host-gateway`, waits for `/_ankka/health` and the callback port, and points the process's client at the mapped 9011, as `GO/testkit/integration.go` and `containers.go` do; `restart()` for either hosting; a container that fails to start raises with its logs
- [X] T042 [US1] `EX/src/main.rs`, `EX/src/bin/conformance.rs`, `EX/src/lib.rs`, `RS/conformance.sh` (R15): `main` runs `ankka::process::run(shopping_cart::build)`; the launcher does what `GO/examples/shopping-cart/cmd/conformance/main.go` does (memory store unless set, listen on loopback, run sbt with `-Dankka.conformance.target=127.0.0.1:<port>`, honour `ANKKA_CONFORMANCE_ONLY`, `ANKKA_CONFORMANCE_SECRETS`, `ANKKA_BENCHMARKS`); `conformance.sh` gains the third run; `conformance::build` registers natively what Go's reference registers (the `approver` and `personal-contact` ids included once US2 lands; until then the run is narrowed as T043 says)
- [X] T043 [US1] Make the third run green for every case a module is also asked for: run `RS/conformance.sh` and fix what fails in `SRC/process/**` until the only failing cases are those `ConformanceSuite` excuses a module from (the lines that branch on `target.isModule`), then list those case ids in research.md under `## Verified` as US2's work
- [X] T044 [P] [US1] `EX/tests/process.rs` (feature `slow`): the cart through `Process::of(build)`: a command, a restart of the sidecar, the state read back; a journal a Scala sample wrote read by the Rust process and the reverse (`features/polyglot/entities.feature`, rows `Scala`/`Rust`), mirroring `GO/examples/shopping-cart/cart_slow_test.go` including its documented skip for `snapshotSeq`
- [X] T045 [P] [US1] `sidecar/src/test/scala/ankka/sidecar/conformance/ConformanceSuite.scala` comments and `modules/testkit/src/test/scala/ankka/testkit/replication/ReplicationSteps.scala`, `…/awaiting/AwaitSteps.scala` (R13): `LanguagesFeatures.commands` gains `"Rust WASM"` (the module's conformance command), `"Rust"` becomes the process's and `"Go"` is added; `AwaitSteps.languageRow` maps a row to its SDK directory through a table, not by lowercasing; both suites pass

**Checkpoint**: a Rust process is a peer of a Rust module for everything a module does. SC-002 and
SC-007 hold; SC-001 holds once US2's cases join.

---

## Phase 4: User Story 2 - A Rust process does what a module cannot (Priority: P2)

**Goal**: the capabilities of R9, each absent from a module build, and the whole conformance suite
green for the process with nothing excused that is not excused for Go.

**Independent Test**: quickstart 2 in full; the compile-fail cases of T046.

- [X] T046 [P] [US2] `CR/tests/compile_fail/` (`features/polyglot/hosting.feature` "code that declares what only a process can do does not build as a module"): one file per row (a socket route, a route that streams, an agent's reply read as a stream, a tool that requires approval, a watch on a view), each compiled with `--no-default-features --features module` by a second trybuild run in `CR/tests/compile_fail.rs`, each expected not to compile; and one test that the same five build with default features
- [X] T047 [US2] `SRC/components/endpoint.rs`, `SRC/process/server/http.rs`: `Routes::stream` and `Routes::sse` with their sinks, declared `streaming: true`; `Http.HandleStream` forwarding frames from the worker as they are written, ending `completed` or `failed` (mirror `GO/internal/server/http.go`); all behind `#[cfg(all(feature = "process", not(target_arch = "wasm32")))]`
- [X] T048 [US2] `SRC/components/socket.rs`, `SRC/components/endpoint.rs`, `SRC/process/server/http.rs`: `Routes::socket`, the `Socket` halves, `Http.HandleSocket` (open, frames, closed; `completed` when the handler returns, `failed` when it faults), the 1.9 gate from both ends, the principal and caller on the request (mirror `GO/socket.go`)
- [X] T049 [P] [US2] `SRC/client.rs`, `SRC/process/client.rs`: in a process `invoke_stream` returns a stream of tokens (text, approval, ended, failed; heartbeats swallowed); `query_stream` and `watch` returning row changes with `caught_up`; `await_end` over `AwaitEndStream` so a wait holds nothing; a module keeps today's forms
- [X] T050 [P] [US2] `SRC/client/autonomous.rs`, `SRC/components/agent.rs`, `SRC/components/autonomous.rs`: `notifications()` over `InvokeStream` as `GO/autonomous.go` reads it; `Tools::tool_requiring_approval`, MCP servers and result guardrails in a plan with the 1.11 gate; `Client::decide`
- [X] T051 [P] [US2] `SRC/storage.rs`, `SRC/storage/s3.rs`, `directory.rs`: `Bucket::put_stream` and `get_stream`, so an object larger than memory is never held whole
- [X] T052 [P] [US2] `SRC/join.rs`, `SRC/blocking.rs`, `SRC/lib.rs`: `ankka::join!`, `join_all` and `ankka::blocking`, with a test that two calls joined in a process are in flight together against the fake sidecar and that the same code under `abi::block_on` answers both
- [X] T053 [US2] `EX/src/conformance.rs`, `EX/src/process_only.rs`: behind the example's `process` feature, the reference's streaming route, socket routes (`/conformance/socket`, `socket-once`, `socket-fail`, `socket-log`), the `approver` agent, the notifications SSE route, the view stream and watch routes and the large-object route, each matching what `GO/examples/shopping-cart/conformance` declares, so `discovery.lists-every-component` compares equal
- [X] T054 [US2] Make the whole third run green: `RS/conformance.sh` with no narrowing; every case in T043's list passes; `RS/conformance-broken.sh` (new, mirroring `GO/scripts/conformance-broken.sh`) fails exactly the cases that read the broken refusal, for the module and for the process; record pass and skip counts for the three runs in quickstart.md beside proof 2
- [X] T055 [P] [US2] `EX/tests/process_only.rs` (feature `slow`): a socket relays frames and closes with its handler; a watch gives rows, `caught_up`, then a row that comes to match; an object of 8,000,000 bytes is kept and read back through the kit's directory store

**Checkpoint**: SC-001 holds. FR-012 to FR-014 hold.

---

## Phase 5: User Story 3 - The developer chooses the hosting when they start, build and deploy (Priority: P3)

**Goal**: `ankka init` defaults Rust to a process and takes `--hosting`; the process's image is one
static executable; local run follows the descriptor; the operator names a mismatched image; CI,
cluster and release cover both hostings.

**Independent Test**: quickstart 5 and 6.

### Tests for User Story 3

- [X] T056 [P] [US3] `cli/src/test/scala/ankka/cli/InitSuite.scala`, `SourceCommandsSuite.scala` (the three scenarios added to `features/polyglot/template.feature`): `--language rust` writes `"hosting": "process"`; `--hosting wasm` writes `"hosting": "wasm"`; each row of the refusal outline exits non-zero, names the language's hostings and writes nothing; a Rust project's default command is `cargo run --release` for `process` and `cargo module` for `wasm`
- [X] T057 [P] [US3] `operator/src/test/scala/ankka/operator/PodProblemSuite.scala`, `ProcessHostingRenderingSuite.scala`, `WasmHostingRenderingSuite.scala` (`features/polyglot/hosting.feature` "an image built for one hosting and described as the other is named in the report of its service"): an init container `cart-module` running 61 seconds is `ModuleNotHandedOver` with the contract's detail and one running 59 seconds is no problem; an app container whose termination message says it holds an ankka module gets the rewritten detail and one that exited saying nothing before declaring anything gets the symptom; `RenderingUnchangedSuite` and `RenderingGoldenSuite` pass unpinned (T004)

### Implementation for User Story 3

- [X] T058 [US3] `CLI/Init.scala`, `CLI/Scaffold.scala`, `CLI/Main.scala`, `CLI/Projects.scala` (R11, platform contract): `Language.hostings` as data-model.md's table; `--hosting` parsed, defaulting to the list's head, refused with `a <language> service is hosted as <list>; not as <hosting>`; the template id from the pair; help text, next steps for a Rust process, `Projects.addSteps`; remove T023's interim mapping
- [X] T059 [US3] `TPL/rust/` (a process): `Cargo.toml` (a `[[bin]]`, `ankka` with default features, dev-dependency `ankka` with `testkit`, the `slow` feature, release profile unwinding), `src/main.rs`, `src/{api,domain,item_entity,item_rows}.rs` (the same service as `TPL/rust-wasm`, routes `async`), `tests/item.rs` (component kit) and `tests/integration.rs` (`Process::of`, feature `slow`), `service.json` with `"hosting": "process"` and `"protocol": "{{protocol_version}}"`, `rust-toolchain.toml` with the musl targets, `.dockerignore`, `.gitignore`, `README.md`, `.github/workflows/{ci,deploy}.yml` mirroring `TPL/go`'s, and `Dockerfile`: the pinned `rust` image building `--release --target $(uname -m)-unknown-linux-musl`, then `gcr.io/distroless/static:nonroot`, `ENV ANKKA_PROCESS_PORT=9010`, the one executable as entrypoint (per T003's answer)
- [X] T060 [US3] `cli/src/test/scala/ankka/cli/RustTemplateSuite.scala`, `PolyglotTemplateSuite.scala`, `ProjectTemplateSuite.scala`, `cli/native-smoke.sh`, `build.sbt`: the Rust suite renders the process template, runs clippy, `cargo test --features slow` with none ignored, and builds the image, for `linux/amd64` and for `linux/arm64` (`docker buildx build --platform`, FR-020), asserting each holds the executable and no shell (`features/wasm/installing.feature` "a Rust process's image holds its one executable and no language runtime", as `GO`'s `TestTheImageHoldsTheExecutableAndNoRuntime`); `PolyglotTemplateSuite`'s hosting assertion reads the template's pair; the smoke script renders both; `-Dankka.template.tests` accepts `rust` and `rust-wasm`
- [X] T061 [P] [US3] `CLI/local/SourceCommands.scala`, `CLI/local/LocalRun.scala`, `CLI/local/LocalPlan.scala`, `CLI/mcp/AnkkaTools.scala`: what a Rust project builds and runs follows the descriptor's hosting (platform contract, local run); the two tool descriptions stop saying a Rust service is a module; `cli/src/test/scala/ankka/cli/LocalPlanSuite.scala` and `LocalCommandSuite.scala` gain a Rust process project
- [X] T062 [P] [US3] `EX/Dockerfile` (the process), `EX/Dockerfile.module` (today's copier), `EX/service.json` (`process`), `EX/service.module.json` (`wasm`), `EX/README.md`, `docker-compose.yml`'s `wasm` profile pointed at the renamed files
- [X] T063 [P] [US3] `CR/tests/installing.rs` and `RS/scripts/pack-smoke.sh` (`features/wasm/installing.feature`, the three SDK scenarios): the packaged crate, extracted and built alone, builds a process with nothing asked and a module with the module features; the module's dependency list equals `RS/module-dependencies.txt`; its imports equal T002's baseline
- [X] T064 [US3] `OP/ClusterSnapshot.scala`, `OP/LifecycleRules.scala`, `OP/Rendering.scala` (R12, per T004): `PodProblem.of` reports `ModuleNotHandedOver` for a `<service>-module` init container running past `ModuleHandoverSeconds` (60), read from the container's `startedAt` against the snapshot's clock; `LifecycleRules` rewrites an app container's problem whose message says the image holds an ankka module (T004: nothing rendered changes); T057 green
- [ ] T065 [US3] `sidecar/src/test/scala/ankka/sidecar/SidecarClusterSuite.scala`, `sidecar/src/test/resources/rust-released/Dockerfile` (R15): a Rust process image built inside Docker from `RS` with the crate's version rewritten to `1.4.0`; the cases named "… (Rust)", one for each outline of `features/polyglot/deploying.feature` that has a "Rust" row (ready only when both are; which SDK; the installation's version; scales; restarted one instance at a time with no read refused, SC-008; exposed, paused and resumed; the trace; a process that stops is started again) and one that it is not given the secret key, mirroring the Go set at lines 1640 to 1830; two mismatch cases (the Rust process image applied as `wasm`; the Rust module image applied as `process`) asserting the report's detail; skipped without cargo locally and failing under `CI`
- [X] T066 [P] [US3] `controlplane/src/test/scala/**/StorageClientClusterFeatures.scala`, `ObjectStorageClusterFeatures.scala`: `ranElsewhere` texts name the Rust process's tests for the "Rust" rows and the module's for "Rust WASM"
- [X] T067 [US3] `.github/workflows/ci.yml` (job `sdk-rust` and its filter), `.github/ci-coverage.py` if a pattern needs a home: the eleven steps of the platform contract, in order. **Protected path**: the pull request is held for a person; say so in its description
- [X] T068 [US3] `.github/workflows/release.yml` (job `sdk-rust`): the packaged crate built both ways before publishing (platform contract, Release). **Protected path**
- [ ] T069 [US3] Run and record: `sbt -Dankka.template.tests=rust,rust-wasm 'cli/testOnly *RustTemplateSuite *RustWasmTemplateSuite *InitSuite *SourceCommandsSuite'`; `sbt operator/test`; `gh workflow run cluster --ref 072-hosting-choice -f suite=SidecarClusterSuite` and its result, in quickstart.md beside proofs 5 and 6

**Checkpoint**: FR-018 to FR-023 and FR-033 hold; SC-004, SC-008 and SC-011 are proven.

---

## Phase 6: User Story 4 - What each hosting cannot do is said once, by hosting (Priority: P4)

**Goal**: one page for hosting; Rust's pages show both; limitations by hosting; skills and rule
files in step; a suite that fails on the old way of saying it.

**Independent Test**: quickstart 7.

Rust is the only language whose samples change. The other languages' tabs on shared pages are
untouched; no page gains a feature that another language must also show.

- [X] T070 [US4] `modules/testkit/src/test/scala/ankka/testkit/HostingDocumentationSuite.scala` (R14, platform contract "The documentation's own checks"; the six scenarios of `features/documentation/hosting.feature`): the five checks, each with a test that feeds it a page written the old way and expects a failure; written first, red until T071 to T076
- [X] T071 [US4] `docs/concepts/hosting.md` (new), `mkdocs.yml` (nav): what a process and a module are; the table of what each cannot do (a module: sockets, streamed replies, an agent's reply as a stream, notifications, view streams and watches, approvals and MCP servers in an agent, calls at the same time, objects over 4,000,000 bytes, a network or file system of its own, interruption, a debugger in place; a process: one container, an image that is only the service's code, code that reaches nothing but the platform); the table of languages and hostings; that Rust is the one language with a module and nothing is promised for another; a sentence each for the measured numbers once T088 has them
- [X] T072 [P] [US4] `docs/get-started/first-service-rust.md`: the process, from `ankka init` to a command answered, every sample included from `TPL/rust` or `EX`; SC-004's fifteen minutes walked once by hand and noted in quickstart.md
- [X] T073 [US4] `docs/reference/rust-sdk.md`: a "Choosing the hosting" section (the anchor T005's message names) with the `Cargo.toml` lines and a tested sample of a process's `main` and a module's `service!`; every component section's sample `async` where R2 says; a section per process-only capability marked "a process only" linking the hosting page; "Guest shapes" and "The time and random bytes" scoped to a module; "Running a service" and "Testing" for both; "What a module author changes" from the contract
- [X] T074 [P] [US4] `docs/reference/limitations.md`: re-state the 25 entries the survey lists (lines 128 to 677) by hosting: "A Rust service's put and get" becomes a module's; "The Rust client has no asynchronous invoke" is removed and "a module's calls are answered one after another" kept; lists of "Python, TypeScript, Rust or Go" that mean "not embedded" say "a process or a module"; "A module has no integration kit" corrected; add the one new entry that a process's and a module's image are told apart only by what they do when run
- [X] T075 [P] [US4] `docs/concepts/polyglot.md`, `docs/reference/wasm-abi.md`, `docs/deploy/images.md`, `docs/get-started/install.md`, `docs/index.md`, `docs/contributing/language-sdks.md`: link the hosting page; "The Rust SDK builds services this way" becomes "can"; the image page shows both Rust images
- [X] T076 [P] [US4] `docs/build/*.md` (the 20 pages carrying `rust`), `docs/concepts/{components,effects,replicated-entities,wire-names}.md`, `docs/reference/{error-codes,model-providers}.md`: each Rust tab's sample re-included from `EX` after Phase 2's changes (`just docs-sync`); on `http-endpoints.md`, `agents.md`, `autonomous-agents.md`, `views.md`, `object-storage.md` and `workflows.md` add the Rust process's sample for the capability the page already shows in Go (a socket, a streamed reply, notifications, a watch, a large object, a wait), each from `EX/src/process_only.rs` with `docs:start` markers
- [X] T077 [US4] `SK/ankka-rust/SKILL.md`, `SK/ankka/SKILL.md`, `SK/{ankka-agents,ankka-endpoints,ankka-entities,ankka-views-consumers,ankka-workflows}/SKILL.md`: the Rust skill covers both hostings and says a process is written when none is asked for; the map's three lines; each `## Rust differences` section split into the language's and a module's; then `just docs-sync` to regenerate `marketplace/plugins/ankka/skills/` and `ankka.g8/src/main/g8/.claude/skills/`
- [X] T078 [P] [US4] `modules/testkit-java/src/test/scala/**/steps/DocumentationSteps.scala`, `controlplane-api/src/test/scala/**/McpEndpointsDocumentationSuite.scala`, `modules/testkit/src/test/scala/**/ModelProvidersDocumentationSuite.scala`, `ProjectsDocumentationSuite.scala`: literals and patterns that name languages still match the pages as rewritten
- [X] T079 [P] [US4] `.claude/rules/sdk-rust.md` (new; `paths: sdks/rust/**, cli/src/main/templates/rust/**, cli/src/main/templates/rust-wasm/**`): the crate's two hostings, the commands, the traps met in this feature dated the day they cost time, and the backing table for every "Rust" row (T091 fills it); `.claude/rules/wasm.md` retitled for the module host and its `paths` adjusted; `.claude/rules/sdk-go.md` line 9 to 10; `.claude/rules/build-and-release.md` lines 125 to 128 and 279 to 298; `CLAUDE.md`'s rule table, commands and the `sbt 'sidecar/testOnly *WasmHostSuite'` note; `README.md`, `marketplace/README.md`, `homebrew/README.md` where they say Rust is a module
- [X] T080 [US4] `just docs`, `just features`, `sbt 'testkit/testOnly *HostingDocumentationSuite'` green; record in quickstart.md beside proof 7

**Checkpoint**: FR-024 to FR-029 hold; SC-006 is held by a suite.

---

## Phase 7: User Story 5 - A second module language is an SDK's work, and what is known is written down (Priority: P5)

**Goal**: the measurements module-languages.md lists, made through the platform's own host.

**Independent Test**: quickstart 8.

- [X] T081 [US5] `sidecar/src/test/scala/ankka/sidecar/wasm/WasmHostSpike.scala` and `sidecar/src/test/resources/spike-guests/` (sources only; built modules are not committed): guests for the cart round trip of module-languages.md in Rust, TinyGo `wasm-unknown` (leaking and conservative), TinyGo and standard Go `wasip1` (loaded through a spike-only loader that admits Chicory's WASI functions with empty options, never `ModuleLoader`), each built by the spike when its tool is on `PATH` and reported "not measured: <tool> not found" otherwise; three runs each on JDK 21; µs per KB, size, compile and build time printed as a table
- [X] T082 [US5] The same spike: a command handled with the module holding its state (016's 40 µs case) for both Go routes; TinyGo at its current release with a code-generated codec in place of `encoding/json`
- [X] T083 [P] [US5] The same spike, guarded by whether its artifact resolves: the modules of T081 under Endive at its current release; record "not measured: coordinates not found" if it does not resolve
- [X] T084 [P] [US5] The same spike: a Javy module that does one command's work (decode the cart, add a line, encode it) through its documented I/O, measured per command and for instantiate cost with and without pre-initialisation, and whether Chicory compiles it whole or falls back to the interpreter; and the same for Python (SC-009): CPython's WASI build run as a command under the spike-only WASI loader, start cost and one command's work; where no CPython build for a WASI the host admits can be fetched, record "not measured" with what was tried, and T085's recommendation says a reader would have to repeat that step
- [X] T085 [US5] `specs/072-hosting-choice/module-languages.md`: replace "To measure" with the results and their date and machine; revise each recommendation to build, wait or decline with the measured reason; state for FR-031 whether the WASI list is recommended and what it would contain; `docs/concepts/hosting.md`'s sentence on other languages agrees with it (`features/documentation/hosting.feature` "the documentation says which languages can be hosted as a module today")

**Checkpoint**: FR-030 to FR-032 and SC-009 hold.

---

## Phase 8: Polish & Cross-Cutting Concerns

- [X] T086 [P] `RS/README.md`, `CR/README.md`: both hostings, the commands, "What a module author changes"
- [X] T087 [P] Delete the throwaway spikes of Phase 1 (`CR/tests/spike_async.rs` and anything T002 to T004 left in the tree)
- [X] T088 `ANKKA_BENCHMARKS=on RS/conformance.sh` on one machine (R16): the `bench` case's numbers for the three runs into research.md under `## Measured`, and a sentence each into `docs/concepts/hosting.md`; no comparative claim anywhere that the numbers do not support
- [X] T089 [P] `docs/reference/` release notes source (wherever the last release's breaking changes were written; follow `.claude/rules/build-and-release.md`): this release is breaking for Rust modules, with the three steps; a module image built before it is reported by the symptom when described as a process
- [X] T090 `sbt scalafmtCheckAll`, `sbt compile`, `cargo fmt --check` and clippy as CI runs them (natively with default features and `testkit`; for wasm32 with `module`)
- [X] T091 `.claude/rules/sdk-rust.md`'s backing table (FR-015, SC-005): from `git diff main -- features`, every row named "Rust" with the test that backs it (a conformance case id, a `cargo test` name, a Scala suite's test), in `sdk-go.md`'s four columns, with PARTIAL and MISSING listed under a heading and each either fixed or put to the person; every "Rust WASM" row confirmed still backed by what backed "Rust" before
- [ ] T092 Run quickstart.md's nine proofs in order and tick each in the file with the date; `just gate` and report what it says

---

## Requirements and the tasks that hold them

| Requirement | Tasks |
|---|---|
| FR-001, FR-002, FR-019, FR-032 | T056, T058, T070, T071 |
| FR-003 | T043, T054 (a case that needs a platform change stops the build) |
| FR-004, FR-004a | T001, T007 to T020, T031, T052 |
| FR-005, FR-006 | T026, T033 to T035, T037, T043 |
| FR-007 | T028, T036 |
| FR-008 | T027, T037 |
| FR-009 | T030, T038, T051, T055 |
| FR-010 | T030, T039 |
| FR-011 | T040, T065 |
| FR-012, FR-013 | T046 to T053 |
| FR-014 | T042, T043, T054 |
| FR-015 | T045, T066, T079, T091 |
| FR-016, FR-016a, FR-017 | T005, T006, T022 to T024, T063, T068, T089 |
| FR-018, FR-020, FR-021 | T041, T059, T060, T061 |
| FR-022, FR-023, FR-033 | T057, T064, T065, T067, T069 |
| FR-024 to FR-029 | T070 to T080 (the glossary's words were written by the spec stage and are held by `just features`) |
| FR-030, FR-031 | T081 to T085 |
| SC-001, SC-002 | T054 · SC-003: T024, T063 · SC-004: T072 · SC-005: T091 · SC-006: T070 · SC-007: T028 · SC-008: T065 · SC-009: T081 to T085 · SC-010: T029 · SC-011: T057, T065 |

## Dependencies & Execution Order

### Phase Dependencies

- **Setup (Phase 1)**: no dependencies. T001 decides the handler form Phase 2 writes; T002 the
  profile; T003 the dependency versions T025 adds; T004 what T064 renders.
- **Foundational (Phase 2)**: after Phase 1. Blocks every story. T005 to T009 in order; T010 to
  T013 in parallel after T009; T014 after them; T015 and T016 after T014; T017 to T019 after T014;
  T020 to T023 after those; T024 last.
- **US1 (Phase 3)**: after T024. T025 first; tests T026 to T030 in parallel; T031 and T032, then
  T033 to T035 in parallel, T036 over them; T037 before T038 and T039; T041 after T037; T042 and
  T043 after all of them.
- **US2 (Phase 4)**: after US1 (it extends the server and the reference).
- **US3 (Phase 5)**: T056 to T061 and T064 need only Phase 2 and US1's `process::run`; T065 needs
  US2's reference for the image it deploys; T067 and T068 last, since they run everything.
- **US4 (Phase 6)**: after US2 (its samples come from the reference) and T058 (the suite reads
  `Language.hostings`).
- **US5 (Phase 7)**: independent of every other story; may run any time after Phase 1.
- **Polish (Phase 8)**: after all stories; T091 after T054, T065 and T080.

### User Story Dependencies

- **US1**: foundation only. The MVP: a Rust process passing what a module passes.
- **US2**: US1.
- **US3**: US1 for most; US2 for the cluster cases.
- **US4**: US2 and T058.
- **US5**: none.

### Parallel Opportunities

- Phase 1: T003 and T004 beside T001 and T002.
- Phase 2: T010 to T013 (one component family each); T017 and T018; T022 beside T020 and T021.
- US1: the five test files T026 to T030; T033 to T035; T038 and T039; T044 and T045.
- US2: T049 to T052; T055 beside T054's fixing.
- US3: the CLI (T058 to T061), the operator (T064) and the example's packaging (T062, T063) are
  three separate parts of the tree.
- US4: T072, T074 to T076, T078 and T079 after T071 and T073 set the words.
- US5 runs beside anything.

## Parallel Example: User Story 1

```text
T026 process_conversations.rs   T027 process_client.rs   T028 process_panics.rs
T029 process_waiting.rs         T030 process_personal.rs + process_storage.rs
then
T033 event_sourced.rs + key_value.rs   T034 workflow.rs   T035 stateless, agent, http, mcp, erasure
then
T038 storage/**                 T039 keyring.rs + personal.rs
```

## Implementation Strategy

### MVP First

Phases 1 to 3. After T043 a Rust service runs as a process and passes every conformance case a
module passes; the breaking change to modules was complete and proven at T024. That is a usable
stopping point, though not a releasable one: the template still starts a module by T023's interim
mapping.

### Incremental Delivery

US2 makes the process worth choosing; US3 makes it the default and reachable; US4 makes the
documentation true; US5 informs what comes next. One pull request carries all of it, because the
crate's default, the template's default and the documentation must change together: a release with
one and not the others would tell developers something false.

### What stops the build to ask

- T001 or T003 failing both the choice and its fallback.
- T004 finding that a roll on upgrade is forbidden with no mechanism.
- T043 or T054 finding a conformance case that cannot pass for a process without a change to the
  sidecar or the protocol (FR-003: name it, say why, and ask).
- T091 finding a "Rust" row nothing can back.

## Notes

- A task that says "mirror `GO/…`" means read the Go, keep its behaviour and its bounds, and write
  Rust in the crate's own style; where Go's behaviour is a trap `sdk-go.md` records, keep the fix.
- Commit after each task or small group, Conventional Commits with scope `072`; the pull request's
  title is `feat(072)!: …` with a `BREAKING CHANGE:` footer.
- A trap that costs time goes into `.claude/rules/sdk-rust.md` the day it does.
