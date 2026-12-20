---
paths:
  - "sdks/rust/**"
  - "cli/src/main/templates/rust/**"
  - "cli/src/main/templates/rust-wasm/**"
---

# The Rust SDK

One crate, `ankka`, and two hostings: a service is a **process** beside the sidecar (the default,
feature 072) or a **WebAssembly module** the runtime loads. The components, effects, codec and unit
kits are one; what differs is what sits beneath `Service`. The module's host, its ABI and its traps
are in `wasm.md`; the process protocol is in `sidecar.md`.

## The features, and what each may depend on

`process` (default) is `src/process/` and `src/live/`: a tonic server and client, tokio, rustls. It
is compiled under `all(feature = "process", not(target_arch = "wasm32"))`, never `feature` alone, so
a wasm build with the defaults left on fails with one message and not five hundred. `module` is the
`ankka1_` exports and imports; **a module's dependency list may not gain tonic, tokio or rustls**
(`scripts/pack-smoke.sh` checks the packed crate). `testkit` is the Docker kit, for both.

**A handler that may call something is `async`; the rest are not.** Both hostings poll it: a module's
import answers before it returns, so a module polls a handler once and it is ready; a process parks
it on its worker. Handlers are not `Send`: each of a process's worker threads owns a `Service` of its
own, so state a service keeps in a thread-local or an `Rc` is per worker. Only the IO runtime crosses
threads.

`src/live/` is what only a process has (streams, sockets, watches, notifications, approvals, MCP
servers, `put_stream`). Its types do not exist in a module, which is how "does not build as a module"
is held: `tests/process_only/*.rs` pass as a process and fail as a module with the message in
`.stderr`.

```bash
cd sdks/rust
cargo test --workspace                                     # fast, offline, as a process
cargo test -p ankka --no-default-features --features module    # the same crate as a module's
cargo test -p shopping-cart --features slow,conformance    # Docker: the kit with each hosting
./conformance.sh [stateless|stateful|process]              # the suite three ways from one reference
./conformance-broken.sh                                    # a broken refusal: named, and nothing else
scripts/pack-smoke.sh                                      # the packed crate builds both hostings
ANKKA_BENCHMARKS=on ./conformance.sh process               # bench.request-latency as well
sbt -Dankka.template.tests=rust,rust-wasm 'cli/testOnly *RustTemplateSuite *RustWasmTemplateSuite'
```

There are two templates, `rust` (the process) and `rust-wasm`; `Language.hostings` says which a
language has and `Scaffold.template` picks the directory. Both are held to `cargo fmt` by their suites.

## Traps

- **One large function costs a module its compiler, in silence** (2026-12-19). With the async handlers
  inlined into it, `Service::call` passed the JVM's bound on a method, and Chicory ran it in its
  interpreter: every case passed, slower. Each export's work is a function of its own
  (`#[inline(never)]`), and `WasmHostSuite`'s "the Rust modules compile whole" refuses the fallback.
- **A panic must unwind in a process** (2026-12-19). It is caught per handler and answered with its words.
  `panic = "abort"` in a release profile turns one bad request into a container restart, so no profile
  sets it, a module's included: `wasm32-unknown-unknown` aborts by itself. The words come from the
  caught payload, a `String` or a `&str` (`words` in `process/workers.rs`); a module's come from the
  panic hook `service!` installs.
- **A tokio runtime may not be dropped inside another** (2026-12-19). `Serving` dropped from an async test
  panicked in the drop; its shutdown runs on a scoped thread.
- **Two architectures built at once share a cache mount** (2026-12-19). `target/` in one
  `--mount=type=cache` for both lets each copy out the other's executable, and one cargo registry for both
  fails at random (`File exists`), its lock being outside the mount: each mount's id names `TARGETARCH`.
- **An emulated Rust build takes 24 minutes on an amd64 runner** (2026-12-20), against two compiled
  across. The template's Dockerfile runs on `$BUILDPLATFORM` with `clang` (for `ring`'s C) and `rust-lld`
  for the other architecture only: set for both, the linker breaks proc macros, which link for the
  machine that builds. CI's `sdk-rust` sets up no QEMU, so a step that needs it fails there.
- **A socket's `send` does not fail after the client has closed** (2026-12-19). Frames already received
  are still the handler's to answer, so `send` is infallible and a handler that outlives its socket
  by ten seconds is dropped.
- **A handler abandoned at its deadline is dropped where it waits**, so nothing after that `.await` runs.
  Code that must run goes in a `Drop`.
- **The integration kit's variables are the sidecar's** (2026-12-19): a process is in the test's own
  process and reads the test's environment. What it reads while it is built is given with
  `with_config(&[..], build)` inside `Process::of`.
- **The whole conformance reference does not start in the kit as a process** (2026-12-19): its `approver`
  names an MCP server the sidecar must reach at start. A kit test registers what it needs of the
  reference (`tests/reads.rs`).
- **Two kits started in one instant took one name** (2026-12-19), and the second's container was refused
  with a 409. `unique` counts as well as reading the clock.
- **A crate vendored out of the workspace keeps its `[lints] workspace = true`** (2026-12-19), and cargo
  then refuses to build it in a template's image. RustTemplateSuite strips it; the published crate has
  it resolved by `cargo package`.
- **A `///` above `ankka::service!(..)` is an unused doc comment** (2026-12-19), a warning that `-D
  warnings` refuses. Use `//`.

## What backs each Rust row of the living features

`Rust` is the process and `Rust WASM` the module. Every `Rust WASM` row is backed by what backed
`Rust` before feature 072 (the module conformance runs, the crate's tests, the module cases of
SidecarClusterSuite). The table is the `Rust` rows. `conformance <id>` is a case of
`ConformanceSuite`, run by `conformance.sh process`; a test named alone is in `sdks/rust/ankka/tests`;
`cart.rs`, `orders.rs` and "the example's" are in `sdks/rust/examples/shopping-cart/tests`; (slow)
needs `--features slow`. PARTIAL means a Then is not asserted for Rust.

| Feature file | Scenario | Backed by |
|---|---|---|
| agents/languages.feature | a tool that requires approval waits for a decision in every language | conformance approval.awaits |
| agents/languages.feature | an approved tool call runs once after a restart in every language | conformance approval.approved-runs-once (restarts the target between request and decision) |
| agents/languages.feature | an autonomous agent's wait for a decision uses none of the task's budget in every language | conformance auto.approval.waits-without-budget |
| agents/languages.feature | a tool's call to another service is admitted in every language | conformance svc.tool-calls-service |
| agents/languages.feature | an MCP server's tools are offered to the model in every language | conformance mcp.tools-offered |
| agents/languages.feature | a result guardrail keeps an MCP server's result from the model in every language | conformance mcp.result-guardrail-withholds |
| agents/model-providers.feature | an agent naming the model provider openai is answered by it in every language | PARTIAL: conformance agent.names-a-model |
| autonomous-agents/languages.feature | an endpoint of a process watches an agent instance's notifications | conformance auto.notifications-in-order (through the reference's streaming route); conformance auto.notifications-no-replay |
| awaiting-workflows/languages.feature | a handler sends a command and is answered with the state in every language | conformance wf.start-and-await; the feature's runner `LanguagesFeatures` (AwaitSteps) assumes the row away naming `sdks/go/examples` |
| awaiting-workflows/languages.feature | a handler that waits for a workflow that fails is answered with the failure in every language | conformance wf.await-failed; `LanguagesFeatures` (AwaitSteps) assumes the row away naming `sdks/go/examples` |
| documentation/hosting.feature | the documentation says which hostings each language has | HostingDocumentationSuite (`cli`), the test of the scenario's name |
| documentation/hosting.feature | the documentation says which languages can be hosted as a module today | HostingDocumentationSuite (`cli`), the test of the scenario's name |
| documentation/hosting.feature | the documentation of the Rust SDK shows a service hosted as a process and as a module | HostingDocumentationSuite (`cli`), the test of the scenario's name |
| documentation/hosting.feature | the documentation's limitations name a hosting where the hosting is the cause | HostingDocumentationSuite (`cli`), the test of the scenario's name |
| documentation/hosting.feature | a coding agent asked for a Rust service writes a process unless a module is asked for | HostingDocumentationSuite (`cli`), the test of the scenario's name |
| documentation/modules.feature | the documentation of the Rust SDK says where a module's time comes from | `docs check` (`docs/reference/rust-sdk.md`, "The time and random bytes", its sample from tested code) |
| endpoint-acls/route-acls.feature | a route that states no ACL answers to its endpoint's, in every language | conformance http.caller-service |
| endpoint-acls/route-acls.feature | a route's own ACL applies to that route alone, in every language | conformance http.route-acl-overrides-the-endpoint |
| endpoint-acls/stating-an-acl.feature | an endpoint that states no ACL is refused at registration | `compile_fail.rs` (`endpoint_without_acl.rs` does not compile) |
| endpoint-acls/stating-an-acl.feature | an endpoint that states it allows all serves everyone | conformance, every open route; `cart.rs` `the_api_answers_from_the_cart_behind_it` |
| erasure/languages.feature | an SDK writes the same personal envelope and reads it back into its own personal type | conformance personal.envelope-written, personal.envelope-read, personal.erased-decodes, personal.erased-write-refused; the envelope fixtures in `process/keyring.rs` |
| mcp-endpoints/languages.feature | a Python, TypeScript or Rust service declares an MCP endpoint and the platform answers the protocol for it | conformance mcp-endpoint.lists-tools, mcp-endpoint.unknown-tool-is-protocol-error, mcp-endpoint.bad-argument-is-protocol-error |
| mcp-endpoints/languages.feature | a service's own code is asked to run a tool with typed arguments and the principal, and never sees the credential | conformance mcp-endpoint.call-reaches-handler, mcp-endpoint.client-key-admits-subject, mcp-endpoint.token-admits-subject |
| mcp-endpoints/languages.feature | a service's own code issues, lists and revokes client keys through its client | conformance mcp-endpoint.client-key-admits-subject |
| observability/telemetry-settings.feature | a service exports whatever language it is written in, with no change to its code | SidecarClusterSuite (k3s, `cluster` workflow) "the trace ... (Rust)" (the spans reach the collector) |
| polyglot/agents.feature | a tool runs in the developer's code with the model's arguments | conformance agent.tool-invoked-in-process |
| polyglot/agents.feature | a guardrail is consulted in the developer's code | conformance agent.guardrail-blocks |
| polyglot/agents.feature | an agent's reply reaches its caller as a stream while the model produces it | conformance agent.stream |
| polyglot/agents.feature | a session survives a restart of the developer's code | RemoteAgentSuite (for any process); the conformance case is skipped for every target |
| polyglot/agents.feature | a tool that fails is told to the model and the loop goes on | conformance agent.tool-error-continues |
| polyglot/components.feature | a key value entity's state is kept and recovered after a restart | conformance kv.recover-after-restart |
| polyglot/components.feature | a view's rows follow its source's events and are removed with its source | conformance view.row-removed-with-source, view.row-updated |
| polyglot/components.feature | a consumer is given each event at least once and in the order its entity recorded them | conformance consumer.at-least-once-in-order |
| polyglot/components.feature | a consumer publishes the messages its handler produces | conformance consumer.single-produce-unchanged, consumer.produce-all-in-order |
| polyglot/components.feature | a timer set by a handler runs its timed action, and again after a failure | conformance timer.fires; `kinds.rs` `a_timed_action_succeeds_or_fails_and_is_tried_again` |
| polyglot/components.feature | a timer due while the process is not running runs once it is | RemoteProjectionSuite (for any process); the conformance case is skipped for every target |
| polyglot/components.feature | a workflow's steps run in the developer's code and each step is recorded | conformance wf.runs-steps-in-order |
| polyglot/components.feature | a step that fails is retried and then failed over as the workflow declared | conformance wf.step-failure-compensates; `kinds.rs` `a_workflow_declares_its_steps_and_the_recovery_the_runtime_applies` |
| polyglot/components.feature | a command to a workflow during a step is answered from the state before the step | `process_conversations.rs` `a_workflow_answers_a_command_while_its_step_runs_and_runs_one_step_at_a_time` |
| polyglot/components.feature | a call through the SDK's client reaches its component wherever it runs | conformance wf.step-calls-client; `process_client.rs` `a_call_is_made_and_answered_and_one_made_while_the_program_is_away_waits_for_it`; SidecarClusterSuite (k3s, `cluster` workflow) "... restarted one instance at a time (Rust)" |
| polyglot/components.feature | a call made by a handler is nested under that handler in the trace | conformance topology.call-attributed, client.trace-propagates; SidecarClusterSuite (k3s, `cluster` workflow) "the trace ... (Rust)" |
| polyglot/conformance.feature | the conformance suite passes against the reference service in every language | `sdks/rust/conformance.sh process` (188 passed, 6 skipped; the six are skipped for every target) |
| polyglot/conformance.feature | an SDK's MCP endpoint answers as the Scala reference does | conformance mcp-endpoint.* (lists-tools, call-reaches-handler, handler-error-is-tool-error, unknown-tool-is-protocol-error, bad-argument-is-protocol-error, client-key-*, token-admits-subject, metadata-names-issuer, reference-tool) |
| polyglot/conformance.feature | a behaviour broken in an SDK is named and no other | `sdks/rust/conformance-broken.sh`, run by CI `sdk-rust` |
| polyglot/deploying.feature | a service hosted as a process runs beside the platform's own program and is ready only when both are | SidecarClusterSuite (k3s, `cluster` workflow) "... ready only when both are (Rust)" |
| polyglot/deploying.feature | a deployed service says which SDK its code was built with | SidecarClusterSuite (k3s, `cluster` workflow) "... says which SDK (Rust)" (a build against a released version); `process_conversations.rs` `discovery_says_which_sdk_and_refuses_a_runtime_too_old_for_the_service` |
| polyglot/deploying.feature | a deployed service runs the platform's own program at the installation's version | SidecarClusterSuite (k3s, `cluster` workflow) "... at the installation's version (Rust)" |
| polyglot/deploying.feature | a service written in another language scales into one cluster without replacing an instance | SidecarClusterSuite (k3s, `cluster` workflow) "... scales into one cluster (Rust)" |
| polyglot/deploying.feature | a service written in another language is restarted one instance at a time and refuses no request | SidecarClusterSuite (k3s, `cluster` workflow) "... restarted one instance at a time (Rust)" |
| polyglot/deploying.feature | a service written in another language is exposed, paused and resumed like any other service | PARTIAL: SidecarClusterSuite (k3s, `cluster` workflow) "... (Rust, pauses)" and "(Rust, resumes)"; exposing is ProcessHostingRenderingSuite's and ExposureClusterSuite's |
| polyglot/deploying.feature | the trace of a deployed service attributes each handler's time to the component that did the work | SidecarClusterSuite (k3s, `cluster` workflow) "the trace ... (Rust)" |
| polyglot/deploying.feature | a process that stops is started again while its instance stays in the cluster | SidecarClusterSuite (k3s, `cluster` workflow) "a process that stops ... (Rust)" |
| polyglot/documentation.feature | the first service in a language needs no JVM | `docs check` (`docs/get-started/first-service-rust.md`, its samples from the template and the example) |
| polyglot/documentation.feature | the documentation of a language states every kind of component with a tested sample | `docs check` (`docs/reference/rust-sdk.md` and the Rust tabs of the build pages, every sample from tested code) |
| polyglot/documentation.feature | a coding agent writing a component in a language is told how the language differs | `docs check` and the rendered skills (`tools/docs/skill/ankka-rust`, the Rust differences in the others); HostingDocumentationSuite |
| polyglot/encoding.feature | every fixture is read and written again exactly by an SDK | `encoding_fixtures.rs` `every_fixture_decodes_to_its_value_and_re_encodes_to_its_bytes` |
| polyglot/entities.feature | a command runs its handler in the developer's code and records the events it names | conformance es.persist-and-reply; `process_conversations.rs` `an_entity_recovers_folds_answers_refuses_and_holds_its_state` |
| polyglot/entities.feature | a refused command records nothing and its caller is told the refusal | conformance es.refusal-persists-nothing |
| polyglot/entities.feature | a handler that fails records nothing and the service goes on serving | conformance es.fault-is-failed-not-refused; `process_conversations.rs` `a_handler_that_panics_fails_its_command_with_its_words_and_nothing_else` |
| polyglot/entities.feature | a restarted entity is recovered through the developer's code before its next command | conformance es.recover-after-restart |
| polyglot/entities.feature | a snapshot is the developer's code's own, and recovery reads only the events after it | conformance es.snapshot-on-request; `process_conversations.rs` `an_entity_recovers_folds_answers_refuses_and_holds_its_state` |
| polyglot/entities.feature | a service written in one language recovers what a service written in another recorded | `cart.rs` `journal_portable_to_a_process` (slow); conformance es.journal-portable |
| polyglot/entities.feature | a query that would record an event is refused before the service is built | `compile_fail.rs` (`persisting_query.rs` does not compile) |
| polyglot/hosting.feature | one service's code built as a process and as a module answers a caller the same | `sdks/rust/conformance.sh`, one reference built three ways; `cart.rs` and `reads.rs`, one body run for each hosting (slow) |
| polyglot/hosting.feature | a Rust process whose handler fails says what the failure said | `process_conversations.rs` `a_handler_that_panics_fails_its_command_with_its_words_and_nothing_else`; `process_client.rs` `a_route_that_panics_fails_its_request_with_its_words_and_the_next_is_answered` |
| polyglot/hosting.feature | code that declares what only a process can do does not build as a module | `compile_fail.rs` `what_only_a_process_can_do_builds_as_a_process_alone` (`tests/process_only`, both hostings) |
| polyglot/hosting.feature | a handler that waits is written once and runs in a process and in a module | `process_client.rs` `a_thousand_handlers_that_wait_hold_no_thread`; `service_calls.rs` in both hostings; `conformance.sh` |
| polyglot/releasing.feature | a release publishes an SDK at its version after the platform's own | `.github/workflows/release.yml` `sdk-rust` (after `publish`, trusted publishing) |
| polyglot/releasing.feature | a change to the protocol that an SDK's copy does not have fails the build | CI `sdk-rust`: `diff -r` of the protocol and the fixtures against the crate's copies |
| polyglot/standing.feature | a handler reads a running workflow's standing in every language | conformance wf.lifecycle-running |
| polyglot/standing.feature | a handler reads a failed workflow's standing with the reason and the retries in every language | conformance wf.lifecycle-failed |
| polyglot/standing.feature | a handler reads the standing the platform records for a workflow in every language | `reads.rs` (crate) `each_standing_the_platform_records_is_read`; the example's `reads.rs` (slow) |
| polyglot/standing.feature | the component test kit answers a workflow's standing it was told | `unit_testkit.rs` `an_answer_the_kit_was_told_wins_over_the_workflow_it_runs` |
| polyglot/standing.feature | the Rust component test kit answers the standing of a workflow it runs | `unit_testkit.rs` `the_kit_answers_the_standing_of_a_workflow_it_runs` |
| polyglot/standing.feature | an answer a Rust component test kit was told wins over the workflow it runs | `unit_testkit.rs` `an_answer_the_kit_was_told_wins_over_the_workflow_it_runs` |
| polyglot/standing.feature | the component test kit refuses a standing it was not told | `unit_testkit.rs` `a_read_the_kit_neither_ran_nor_was_told_is_refused` |
| polyglot/standing.feature | the test kit reads a workflow's standing from the running service | the example's `reads.rs` `the_test_kit_reads_a_standing_and_a_copy_from_the_running_process` (slow) |
| polyglot/starting.feature | a service is not ready until its process has declared its components | SidecarClusterSuite (k3s, `cluster` workflow) "... ready only when both are (Rust)"; the rule is the sidecar's, for any process |
| polyglot/starting.feature | a service whose code declares what the platform cannot host does not start | `process_conversations.rs` `a_service_with_problems_is_not_served`; `registration.rs` `every_problem_is_reported_together` |
| polyglot/starting.feature | a service whose code declares several problems is told every one at once | `registration.rs` `every_problem_is_reported_together` |
| polyglot/starting.feature | a service whose code speaks a protocol version the platform does not is refused, naming both | conformance discovery.refuses-wrong-major; `process_conversations.rs` `discovery_says_which_sdk_and_refuses_a_runtime_too_old_for_the_service` |
| polyglot/template.feature | a service started from the template passes its tests with none left out | RustTemplateSuite "the project's own tests ... pass against this commit's SDK", the slow one included (CI `sdk-rust`) |
| polyglot/template.feature | a service started from the template runs beside the platform's own program of the template's version | RustTemplateSuite (the slow test starts the sidecar the template names); PolyglotTemplateSuite's cases, inherited |
| polyglot/template.feature | a service started in Rust with no hosting named is hosted as a process | InitSuite; RustTemplateSuite |
| polyglot/template.feature | a service started in Rust as a module is hosted as a module | InitSuite; RustWasmTemplateSuite |
| polyglot/template.feature | starting a service with a hosting its language does not have is refused, naming the hostings it has | InitSuite |
| polyglot/testing.feature | the component test kit shows a command's effect as values | `unit_testkit.rs` `a_command_persists_events_folds_them_and_replies_from_the_state_after` |
| polyglot/testing.feature | a value the encoding cannot write fails in the component test kit | `unit_testkit.rs` `an_input_that_does_not_decode_is_a_fault_the_test_sees`; `encoding.rs`'s refusals |
| polyglot/testing.feature | the component test kit follows a workflow to where it waits for a command | `kinds.rs` `a_workflow_runs_its_steps_from_the_input_its_command_handed_over`, `a_paused_workflow_goes_on_when_its_timeout_would_end_the_pause` |
| polyglot/testing.feature | the test kit is ready before the test begins | `cart.rs` `a_process_survives_a_restart` (slow) |
| polyglot/testing.feature | the test kit restarts the platform's own program on the same database | `cart.rs` `a_process_survives_a_restart` (slow) |
| replication/languages.feature | an entity in every language is told where a change was written and whether it is at the home | conformance es.replicated-context; `replicated.rs` `over_the_exports_a_replayed_event_is_told_where_it_was_written` |
| replication/status.feature | a handler reads the home, the replication set and the position of a copy in every language | conformance es.replication-status |
| replication/status.feature | a handler reading how a copy of an entity that is not replicated stands is refused in every language | conformance es.replication-refused |
| replication/status.feature | the component test kit answers how a copy stands as it was told | `unit_testkit.rs` `an_answer_the_kit_was_told_wins_over_the_workflow_it_runs` (a standing and a copy) |
| replication/status.feature | the component test kit answers a handover waiting and a conflict as it was told | `reads.rs` (crate) `a_copy_reads_its_home_its_set_a_handover_a_conflict_and_its_position` |
| replication/status.feature | the Rust component test kit answers how a copy stands from the entity it runs | `unit_testkit.rs` `the_kit_answers_how_a_copy_stands_from_the_entity_it_runs` |
| replication/status.feature | the test kit reads how a copy stands from the running service | the example's `reads.rs` `the_test_kit_reads_a_standing_and_a_copy_from_the_running_process` (slow) |
| secrets/languages.feature | a service secret is kept and read in every language | conformance secret.put-then-get |
| secrets/languages.feature | the database holds a service secret only encrypted in every language | conformance secret.stored-encrypted |
| secrets/languages.feature | a service secret that was never kept is read as none in every language | conformance secret.absent |
| secrets/languages.feature | keeping a service secret again replaces its value in every language | conformance secret.overwrite |
| secrets/read-record.feature | a read through a process or a module is recorded without a component | conformance secret.put-then-get (asserts the record's hosting and no component for a process target) |
| secrets/secret-key.feature | the process of a deployed service is not given the secret key | SidecarClusterSuite (k3s, `cluster` workflow) "... not given the secret key (Rust)" |
| secrets/secret-manager.feature | a service in every language passes every behaviour of the secret store on the Secret Manager backend | conformance secret.* with `ANKKA_CONFORMANCE_SECRETS=secret-manager ./conformance.sh process` (2026-12-19: 188 passed, 6 skipped) |
| service-calls/calling.feature | a service in every language is admitted by name by a route that admits only it | SidecarClusterSuite (k3s, `cluster` workflow) "... admitted by name (Rust)"; conformance service.request-reaches-target |
| service-calls/calling.feature | a refusal by the service called reaches the calling handler as that refusal | conformance service.refusal-is-the-answer |
| service-calls/calling.feature | a call to a service that cannot be found fails, naming the service, and is not sent | conformance service.unresolvable; `services.rs` `each_way_a_call_gets_no_answer_is_the_error_of_its_name` |
| service-calls/calling.feature | a call is not sent to a workload that is not the service asked for | conformance service.identity-mismatch |
| service-calls/calling.feature | on a developer's machine a service in every language calls another service running there | conformance service.request-reaches-target |
| service-calls/sdks.feature | the conformance suite's call to another service passes for every SDK | conformance service.answer-reaches-handler |
| service-calls/sdks.feature | an SDK's type checks accept a call to another service | `services.rs` compiles and runs every form of the call; clippy over the workspace |
| service-identity/languages.feature | an authenticated route admits a verified token in every language | conformance http.auth-admits-verified-token |
| service-identity/languages.feature | an authenticated route challenges a token that does not verify in every language | conformance http.auth-challenges-expired, http.auth-challenges-unlisted-issuer |
| service-identity/languages.feature | a claim reaches the handler by name in every language | conformance http.auth-claims |
| service-identity/languages.feature | a service with an authenticated route and no issuer listed does not start | SidecarClusterSuite (k3s, `cluster` workflow) "a process-hosted service with an authenticated route and no issuer listed does not start": the refusal is the sidecar's, of the declaration every SDK sends alike |
| sockets/languages.feature | frames cross a socket both ways in every language | conformance socket.frames-in-order; `process_live.rs` `a_socket_carries_frames_both_ways_and_closes_when_its_handler_returns` |
| sockets/languages.feature | the handler of an authenticated socket route is told the principal in every language | conformance socket.principal-and-caller |
| sockets/languages.feature | a request to open a socket with no token is challenged in every language | conformance socket.challenged-without-token |
| sockets/languages.feature | a socket is closed when its handler finishes in every language | conformance socket.closed-when-handler-returns |
| sockets/languages.feature | a service does not declare a socket route to a platform older than socket routes | `process_live.rs` `discovery_declares_them_and_refuses_a_runtime_too_old_for_them` |
| storage-client/languages.feature | an object is kept and read through the storage client in every language | conformance "storage.round-trip: an object kept is read back with its content type and length" |
| storage-client/languages.feature | the storage client lists, tells what an object is and deletes in every language | conformance "storage.list: ...", "storage.stat: ...", "storage.delete-twice: ..." |
| storage-client/languages.feature | no object passes through the platform's own program | conformance "storage.large: an object above the import's bound is kept by a process, refused to a module" |
| storage-client/languages.feature | every SDK refuses the same object names for the same reasons | conformance storage.rules; `storage.rs` `every_name_prefix_and_bucket_name_in_the_fixture_gets_its_verdict_and_its_words` |
| storage-client/languages.feature | the storage client in every language keeps its objects in a directory on a developer's machine | `process_storage.rs` `every_store_of_a_process_keeps_the_contract`; the example's `process_only.rs` (slow) |
| timers/languages.feature | a recurring timer fires once for each period in every language | conformance timer.recurring.cadence |
| timers/languages.feature | a recurring timer set again keeps its next due time in every language | conformance timer.recurring.set-again |
| timers/languages.feature | a cancelled recurring timer does not fire again in every language | conformance timer.recurring.cancel |
| timers/languages.feature | a handler is told the due time of the timer that ran it in every language | conformance timer.recurring.due-time |
| topology/languages.feature | a service declares the same connections in every language | conformance "topology.declared-sources: a service declares the same connections in every language" |
| topology/languages.feature | a call is attributed to its caller in every language | conformance "topology.call-attributed: a call is attributed to its caller in every language" |
| view-streams/languages.feature | every row is given as a stream in every language that can read one | conformance view.stream-named (3 rows, not 5000) |
| view-streams/languages.feature | a watcher is given the rows now and then a row that comes to match in every language that can read one | conformance view.watch-named; `process_live.rs` `a_views_rows_are_read_as_they_come_and_a_watch_is_let_go_with_its_route` |
| views/languages.feature | a recursive query answers with the same rows in every language | conformance "a recursive query answers with the same rows in every language" |
| views/languages.feature | a service whose view declares a statement that reads another table does not start in every language | conformance "a service whose view declares a statement that reads another table does not start in every language" |
| views/languages.feature | a view of several sources reads every one of them in every language | conformance "a view of several sources reads every one of them in every language"; `views.rs` `a_keyed_view_is_discovered_with_its_sources_and_no_single_source` |
| views/languages.feature | a view finds the rows an event is about by asking a query of its own in every language | conformance "a view finds the rows an event is about by asking a query of its own in every language" |
| views/languages.feature | the topology shows a view connected to each of its sources in every language | conformance "the topology shows a view connected to each of its sources in every language" |
| wasm/installing.feature | the Rust SDK added from the package registry builds a process | `scripts/pack-smoke.sh` (the packed crate, default features) |
| wasm/installing.feature | the Rust SDK builds a module when a module is asked for | `scripts/pack-smoke.sh` (the packed crate, `module` alone, for wasm32) |
| wasm/installing.feature | a module built with the SDK asks the platform for nothing a process needs | `scripts/pack-smoke.sh` (the module's dependencies hold no tonic, tokio or rustls); WasmHostSuite's import cases |
| wasm/installing.feature | a Rust process's image holds its one executable and no language runtime | RustTemplateSuite "its image for linux/amd64 ..." and "... linux/arm64 ..." |
| workflow-sources/languages.feature | a view reads a workflow in every language | conformance "view.workflow-completed: a view reads a workflow in every language" |
| workflow-sources/languages.feature | a consumer is handed a failed workflow's standing in every language | conformance "consumer.workflow-end-once: a consumer is handed a failed workflow's standing", "view.workflow-failure-recorded: a failed workflow's standing in every language" |
| workflow-sources/languages.feature | the topology shows a view connected to the workflow it reads in every language | conformance "topology.declared-sources: ..." (asserts `checkout -> checkout-rows` and `checkout -> checkout-ends` of kind `workflow`) |
| workflow-sources/languages.feature | the component test kit hands a view a workflow change in every language | `orders.rs` `a_view_of_a_workflow_is_handed_the_standing` |
| zero-trust/callers.feature | a service in any language is told the same calling workload | conformance http.caller-service (as `local/orders`, on loopback through the local caller header) |

### Missing

None. PARTIAL (2), as for every process SDK: the provider `openai` is proven once by
`OpenAiProviderSuite`, not through each SDK; no cluster suite exposes a process-hosted service.

Backed by a proof that names no language (3): the session and the timer that outlive a restart of the
process, which the conformance suite skips for every target, and the sidecar's refusal of an
authenticated route with no issuer.
