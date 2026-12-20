# Review: feat(072)!: hosting is a choice (origin/main...072-hosting-choice, at a802c6c)

**Verdict:** Request changes
**What it does:** The Rust crate builds a service as a native process (now the default) as well as a WebAssembly module, from one source, with every handler that may call made `async` in both. `ankka init` takes `--hosting`, the operator names an image built for the other hosting, the documentation and skills state limits by hosting, and modules in Go, JavaScript and Python are measured and recorded.
**Should it exist:** yes. The language decided the hosting only through the SDK, the templates and the documentation. The change stays there, leaves the protocol and the module ABI alone, and adds one change to the platform, which the plan names.
**Read:**
- In full: `spec.md`, `plan.md`, `tasks.md`, `quickstart.md`, both contracts, `module-languages.md`; the crate's `process/`, `live/`, `host/`, `join.rs`, `abi/block_on.rs` and `lib.rs`; the diffs of its `components/`, `service.rs`, `client.rs`, `storage.rs` and `testkit/`; the operator, CLI and workflow diffs; the `rust` template; `SidecarClusterSuite`, `WasmHostSuite` and `HostingDocumentationSuite`; `docs/concepts/hosting.md`, `docs/reference/rust-sdk.md`, the `limitations.md` diff, the `ankka-rust` skill and `.claude/rules/sdk-rust.md`.
- Skimmed: `research.md`, the process test files, the example's `conformance.rs` (mechanical `async` conversion), `process_only.rs` and `process_samples.rs`, the `docs/build/` diffs, the feature rows, the spike guests.
- Not read line by line: the copies under `marketplace/` and `ankka.g8/` (rendered), `Cargo.lock`, the `.stderr` files.
- Opened outside the diff: the project template's workflows, `Projects.scala`, `PlatformVariables.scala`, the Go SDK's client, keyring and workflow server, `docs/build/{mcp-servers,streaming}.md`.
- Needs another reader: the new dependencies and the hand-written SigV4 and envelope code have had no adversarial security review (see Blocking).
**Size:** 636 files, +28,848 -7,270; about +16,800 -2,600 outside specs, docs, features and rendered copies. That is far above the size where defects are found reliably. The crate, the template and the documentation do have to change their default together, as `tasks.md` argues. The module-language measurements (US5) depend on none of it and could be a pull request of their own.

## Blocking

- `cli/src/main/templates/project/.github/workflows/service-checks.yml:62`, `cli/src/main/templates/project/.github/workflows/deploy.yml:117` — issue (blocking): a Rust service added to a project with the new default fails the project's checks and can never be deployed by it.
  Both workflows run `cargo module` for every service whose language is `rust`. That is an alias, defined in the template's `.cargo/config.toml`, which this change moved to `rust-wasm`; the `rust` template has none. `ankka init stock --language rust` inside a project writes the `rust` template (`Projects.addService` through `Scaffold.template`), so CI stops with ``error: no such command: `module` ``, which is what cargo answers in a project without the alias (run). `deploy.yml` needs `checks` to pass and would then fail the same way itself.
  No test sees it: `ProjectTemplateSuite` case 11 only asserts that each workflow contains the word `rust`. This breaks FR-018 and FR-001 for projects.
  Suggestion: decide by the descriptor's hosting, as `SourceCommands.default` now does. Have the resolve step read `.service.hosting` from `service.json`, run `cargo module` only for `wasm`, and only build the image for a process. Then hold it with a `ProjectTemplateSuite` case that adds a Rust service of each hosting and checks that the commands the workflow runs for it exist in that service.
  Resolved: both workflows read the descriptor's hosting; `InitSuite` runs their scripts for a Rust service of each hosting, 5936ca8
- `docs/build/mcp-servers.md:5` — issue (blocking): a Rust process can now list MCP servers and check their results, and the page for them does not name Rust.
  `Agent::mcp_servers`, `McpServer` and `Guardrails::result_guardrail` are new here, and the conformance cases `mcp.tools-offered` and `mcp.result-guardrail-withholds` pass for it. The page's `languages` are `[scala, java, kotlin, python, typescript, go]`, it has no Rust tab, and the diff does not touch it. `REVIEW.md` makes a page whose `languages` leave out an SDK the feature reaches "Request changes". `docs check` cannot see it, because it holds tabs to the `languages` a page states. The cause is T076, which took "the pages carrying `rust`".
  Suggestion: add `rust` to `languages` and a Rust tab to each set (listing a server, credentials, the result guardrail in prose or a tab), from a marked region of the example. In "Testing", leave Rust out with the reason that its kits hold no scripted MCP server, and state that in `docs/reference/limitations.md`, which does not say it today. Line 17, "in Python and TypeScript the process never sees a server's credential", should say "a process".
  Resolved: `rust` and its tabs from `process_samples.rs`; the kits' missing MCP server is a limitation the page names, 1f05dc8
- `docs/build/streaming.md:5` — issue (blocking): the same for streamed agent replies, one of the reasons the spec gives for a Rust process.
  `AgentHandlers::streaming`, `Client::invoke_stream` and `Routes::stream` are what this page is about, and Rust is in neither its `languages` nor its tabs. The example already marks a region for it, `stream-agent` in `process_only.rs:149`, that no page includes.
  Suggestion: add `rust` and its tab to the four sets (declaring, registering, consuming, serving over HTTP), and say in one line that a module gives the reply whole.
  Resolved: `rust` and its four tabs, and a line on what a module does, 1f05dc8
- `docs/build/testing.md:2423` and `:2143` — issue (blocking): two tab sets leave Rust out for a reason that is only a module's.
  The first is the section on scripting the real sidecar's model with `ANKKA_MODEL_SCRIPT`, and its reason is "a module's unit kit scripts the model in-process". A Rust process does exactly what the section shows: `tests/process_only.rs:75` passes that variable to `AnkkaTestKit::start_with`, inside a region named `scripted-sidecar` that no page includes. The second shows Python and Go doing the same and gives the same module-only reason.
  Suggestion: include `scripted-sidecar` as the Rust tab of both, and take the module clause out of the reasons.
  Resolved: `scripted-sidecar` is the Rust tab of both, and the module clauses are gone, 1f05dc8
- `Description` — issue (blocking): the change carries no `attack-review` report, which `REVIEW.md` ("Security") requires of it.
  It adds dependencies (tonic, tokio, hyper, rustls with ring, aes-gcm, hmac), a credentialed S3 client signed by hand, an HTTP endpoint at `/_ankka/storage`, sealing of personal fields, two workflow changes, and agents' approvals and MCP servers. The rule names each of those kinds and says a missing report is "Request changes". Nothing in the feature's directory mentions one.
  Suggestion: run `attack-review` over the range, model questions included, and put the report and the answer to each finding on the pull request when it is opened.
  Resolved: `attack-review.md`, its findings fixed or answered; it goes on the pull request, 5329ceb

## Should fix

- `sdks/rust/ankka/src/process/storage/mod.rs:440` — issue (non-blocking): `Bucket::put_stream` answers `Ok(())` when the memory store refused the object.
  The `Store::Memory` arm of `put` drops what `m.answer(..)` replied and returns `Ok(())`, and `reach` admits any bucket for that store. Run with `ANKKA_STORAGE_BACKEND=memory` and a bucket the service never declared, `put` gave `Err(Unavailable("this service has no bucket named 'never-declared'…"))` and `put_stream` gave `Ok(())`, with nothing kept. A test on that store passes where the deployed service refuses.
  Suggestion: match the reply as the `get` arm does, `Some(Reply::Error(e)) => Err((ErrorCode::from_proto(e.code), e.message))`, and add a `put_stream` to an undeclared bucket to `contract` in `tests/process_storage.rs`, which calls no streaming method today.
  Resolved: the refusal is answered; the contract test streams and is refused on every store, 5329ceb
- `sdks/rust/ankka/src/process/mod.rs:76` — issue (non-blocking): a Rust process has no public way to listen on anything but loopback, so on Linux the sidecar container of `docker compose up -d` or `ankka local run` cannot reach it.
  `docs/reference/limitations.md:165`, reworded here to speak of every process, says that on Linux "such a process listens on every interface". Go offers that with `ankka.Host("0.0.0.0")`, and the Python and TypeScript servers accept a host. In Rust the address is fixed in `Settings::from_env`, and `Settings` and `start` are `#[doc(hidden)]`. The template's README and the first-service page therefore give Linux developers steps that cannot work and no way round them (FR-018, SC-004). Read from the code and the repository's own limitation; not run on Linux.
  Suggestion: accept the address as the other SDKs do, loopback or `0.0.0.0` and nothing else, through a documented option of `process::run` or a variable, and name it in the limitation and the README.
  Resolved: `process::run_on`, loopback or `0.0.0.0` (the person chose a function over a variable), 5329ceb
- `docs/build/calling-services.md:39` — issue (non-blocking): the page still says "A service written in Rust is a WebAssembly module the runtime loads, and the rule is the same with one difference", which is now false for the default Rust service (FR-026, SC-006).
  The paragraph before it was reworded in this change and this one was missed.
  Suggestion: "A service built to a module keeps the same rule with one difference…".
  Resolved: as suggested, 1f05dc8
- `docs/build/local-projects.md:152` — issue (non-blocking): the table of what `ankka local run` runs says Rust is "`cargo module`, then its runtime loads the module". `SourceCommands.default` now runs `cargo run --release` for a process and `cargo module` only for `wasm`.
  Suggestion: two rows, "Rust, as a process" and "Rust, as a module".
  Resolved: two rows, 1f05dc8
- `cli/src/test/scala/ankka/cli/HostingDocumentationSuite.scala:84-116` — issue (non-blocking): the suite reads `limitations.md` and the skills only, so it cannot hold SC-006, which is a claim about every published page and says the check fails on one that breaks it.
  The two findings above are in pages it never opens, and the first would not match `RustForModule` if it did.
  Suggestion: run the rule over every page under `docs/`, and add the shape "Rust … is a (WebAssembly) module" to it, with the sentence from `calling-services.md` as its red case.
  Resolved: it reads every page under `docs/`, with both old sentences as red cases, 1f05dc8
- `.claude/rules/sdk-rust.md:195` — issue (non-blocking): the `Rust` row for the secret store on the Secret Manager backend is backed by Go's command, `go run ./cmd/conformance`, "wired in `cmd/conformance/main.go`", and says no run is recorded. The summary at line 242 still says nothing is missing.
  That row is unbacked for Rust, which FR-015, SC-005 and T091 rule out.
  Suggestion: run `ANKKA_CONFORMANCE_SECRETS=secret-manager ./conformance.sh process`, which the launcher supports, record the result, and name that command in the row.
  Resolved: run and recorded, 188 passed, 6 skipped, none failed, 1f05dc8
- `.claude/rules/sdk-rust.md:55-58` — issue (non-blocking): the trap about panics says two things the code does not do.
  "The message is taken in the panic hook": a process installs no hook; `words` in `process/workers.rs:41` reads the panic's payload. "Only the module template's profile sets it": `rust-wasm/Cargo.toml` sets no `panic`, as research S2 decided. An agent following this file would look for a hook that is not there.
  Suggestion: say that the words come from the caught payload and that no profile sets `panic`.
  Resolved: as suggested, 1f05dc8
- `cli/src/main/templates/rust/.github/workflows/deploy.yml:56` — suggestion (if-minor): the deploy workflow builds for the runner's architecture alone. For a module that did not matter; a Rust process's image now has one, and on an arm64 node it will not start. `docs/deploy/images.md` says the workflow a generated project carries builds for both.
  Suggestion: `docker buildx build --platform linux/amd64,linux/arm64 --push` with QEMU set up, as the Kotlin template does, or correct the sentence. The Go, Python and TypeScript templates share the gap from before this change.
  Resolved: both architectures, and a build cache for each, 5936ca8

## Nits

- `sdks/rust/ankka/src/client/autonomous.rs:14-16` — nitpick (non-blocking): the module's documentation says an instance's notifications "are not offered here", which `InstanceCalls::notifications` now offers in a process. docs.rs builds with every feature, so both appear together.
  Resolved: 5329ceb
- `sdks/rust/ankka/src/abi/block_on.rs:22` — nitpick (non-blocking): the unit kits use this for a process's handlers too, so a handler that awaits a timer or an HTTP library in `cargo test` fails with "a handler in a module waited on…" in a project with no module. Name the unit kit in the message as well.
  Resolved: the message names the unit kit, 5329ceb
- `sdks/rust/ankka/src/process/client.rs:340` — nitpick (non-blocking): `send` drops its failure with no word anywhere. A line at `Warn` would let a developer find a call that never arrived.
  Resolved: logged at `Warn`, 5329ceb
- `sdks/rust/ankka/src/process/client.rs:143-157` — nitpick (non-blocking): a call waits for the sidecar for ever and logs nothing, so a wrong `ANKKA_SIDECAR_ADDRESS` looks like a hung handler. Research R7 says "until the call's own deadline", and there is none. Log once when a wait passes a few seconds.
  Resolved: logged once after ten seconds, 5329ceb
- `sdks/rust/ankka/src/process/server.rs:607` — nitpick (non-blocking): `running.set(true)` repeats what `running.replace(true)` did nine lines before.
  Resolved: 5329ceb
- `docs/build/agents.md:2715`, `docs/build/multi-agent-orchestration.md:596`, `docs/build/testing.md:839` — nitpick (non-blocking): sample comments and one sentence still explain Rust by what a module does ("the reply is whole, since a module cannot stream one"; "the module's exports"). The comments are in the example's `weather.rs` and `planner.rs`.
  Resolved: 1f05dc8
- `sdks/rust/examples/shopping-cart/src/process_samples.rs:196` — nitpick (non-blocking): the region `large-object` is marked for a page and included by none. T076 named `object-storage.md` for it, where `put_stream` and `get_stream` have only a sentence.
  Resolved: the markers are removed; the sentence stays, 1f05dc8

## Questions

- `operator/src/main/scala/ankka/operator/LifecycleRules.scala:178` — question: a process that ends within ten seconds and leaves no termination message is reported as one that "never declared its components". A process that declared them and then crashed early, which writes its reason to standard error and not to the termination log, is told the same. Is it meant to say what was not observed? "exited at once and said nothing" would hold in both cases.
  Answered: it was not meant to claim that. It now says "exited at once and left no message" (the person chose the words), 7bd25cd
- `sdks/rust/ankka/src/process/storage/s3.rs:192` — question: the S3 client trusts the bundled webpki roots and never the image's or `SSL_CERT_FILE`'s. Can a bucket a project supplies, or an installation's own store, present a certificate from a private authority? If so the Rust process refuses it where an SDK that reads the system's roots may not, and that belongs in `limitations.md`.
  Answered: a supplied bucket can, and it is refused; `limitations.md` says so, 1f05dc8
- `.github/workflows/ci.yml:939-961` — question: the `sdk-rust` job now makes five whole conformance runs (three, then two against the broken reference) and an emulated arm64 release build, in one job. How long does it take beside the next slowest check? If it sets the length of every Rust pull request, a matrix by hosting would halve it.
  Answered: `sdk-rust` took 19 minutes on the last full run and `build (testkit)` 37. The pull request's own run will say what it takes now; left as one job unless it is the longest

## Praise

- `sdks/rust/ankka/tests/compile_fail.rs` with `tests/process_only/` — praise: each thing only a process can do is held in both directions, compiling as a process and refused as a module, so the case cannot pass by failing for another reason.
- `sdks/rust/conformance-broken.sh` — praise: it requires exactly the named cases to fail, for both hostings, and treats a suite that did not run as a failure.
- `sidecar/src/test/scala/ankka/sidecar/WasmHostSuite.scala:557` — praise: the silent fallback to Chicory's interpreter was found, written down as a trap, and is now refused by a test.
- `sdks/rust/ankka/src/components/mod.rs` (`Lent`) — praise: a handler that panics cannot lose a conversation's state, and events are encoded before the state moves on.
- `specs/072-hosting-choice/module-languages.md` — praise: it separates what was measured, read and inferred, says how noisy the machine was, and names what was not measured.

## Out of scope

- note: `docs/build/timers.md:713` and `:735` leave Rust out of their tab sets without naming it in the reason, as they did before this change.
- note: `cli/src/main/templates/{go,python,typescript,web}/.github/workflows/deploy.yml` build one architecture, as the Rust one does. Worth one issue for all of them.

## Checks applied

**General checklist:** applied: Correctness, Design and scope, Error handling, Concurrency (workers, the I/O runtime, the keyring's cache and flights), Security (read for secrets, the directory store's tokens, constant-time comparison, SigV4 against AWS's vectors; not a substitute for `attack-review`), Tests, Observability, API and compatibility (both breaking commits carry `!` and a footer), Dependencies, Documentation, Commit hygiene. Skipped: Data and migrations (no schema, no stored format changed). There is no pull request, so its title, body and checks were not reviewed.

**Language checklists:** `pr-review-rust` (no `unsafe` in the new library code; guards and borrows across awaits, dropped results, panics, features, edition 2024) and `pr-review-scala` (operator, CLI, suites).

**Project rules read:** `CLAUDE.md`, `REVIEW.md`, `CONTRIBUTING.md`, `docs/contributing/`, and from `.claude/rules/`: `sdk-rust.md`, `sidecar.md`, `docs.md`, `testing.md`, `models.md`, with the diffs of `wasm.md`, `sdk-go.md` and `build-and-release.md`. Model check: the plan's "no protocol" answer is complete, and no marked region is touched.

**REVIEW.md, every sample in every language:** applied to every page whose `languages` leave Rust out and to every `<!-- languages: -->` reason. `blueprints`, `judgments`, `grpc-endpoints` and `openapi` leave it out for limits the limitations page states. `mcp-servers`, `streaming` and two sets of `testing` do not.

**Run:** `docs check` (119 pages, no problems); `.github/features-check.sh` (0 findings); `cargo test -p ankka` with the default features (all pass); a probe of the memory store's `put_stream`; `cargo module` in a project without the alias. Not run: sbt suites, conformance, the Docker and k3s suites, the templates' suites, and the `module` feature's tests, for time. `quickstart.md` records them as passing, and SidecarClusterSuite at `b635bd9`, after which only documentation and the spike guests changed.

**Enforced by tooling, not reviewed:** rustfmt, clippy, scalafmt, `-Werror`, the commit-message hook, `docs check`'s shape rules, `ci-coverage.py`.

## Second round

The fixes, `a802c6c...e85c0ba`.

**Verdict:** Request changes
**What it does:** Answers the first round: a project's workflows follow a Rust service's hosting, a process can listen for a container on Linux, its sockets and its keyring hold a bounded amount, and the documentation shows a Rust process on the pages that left it out.
**Read:** the hand-written diff in full; around it `process/{server,client,keyring,mod}.rs`, `live/routes.rs`, the project's `deploy.yml`, the sidecar's socket relay, `Sockets.scala`, Go's `Host`, and the pages on sockets, streaming and running locally. The copies under `marketplace/` and `ankka.g8/` were not read line by line.
**Size:** 121 files, +2,606 -266, of which 74 files, +1,588 -168, are the two rendered copies.

### Blocking

- `cli/src/main/templates/rust/Dockerfile:9` — issue (blocking): the new two-architecture build can fail at random, because both architectures write one cargo registry cache at the same time.
  `target/` now has a cache for each architecture and `/usr/local/cargo/registry` still has one for both. Cargo's lock on it is a file in `/usr/local/cargo`, outside the mount, so the two builds do not see each other's. Run with the template's base image, its registry mount and a small dependency list, `cargo fetch` for both platforms from an empty cache failed in one run of four: ``failed to open `…/windows-sys-0.61.2/.cargo-ok` `` / `File exists (os error 17)`. A GitHub runner starts with an empty cache, so each release of a Rust process, from its own workflow or a project's, takes that chance. Before this change one architecture was built at a time.
  Suggestion: `--mount=type=cache,id=registry-$TARGETARCH,target=/usr/local/cargo/registry`, here and in `sdks/rust/examples/shopping-cart/Dockerfile:9` and `sidecar/src/test/resources/rust-released/Dockerfile:11`; then `just docs-sync`, and extend the trap in `.claude/rules/sdk-rust.md`, which names `target/` alone.
  Resolved: each mount names `TARGETARCH`, in the three Dockerfiles, b00142f
- `sdks/rust/ankka/src/process/server.rs:1040` — issue (blocking): a socket closed because too much was waiting is reported as finished when its handler then returns, so frames are lost and the client is told all went well.
  `relay` answers the refusal, but `closed` holds it for ten seconds and the `select!` takes the handler's own end first. A handler that reads until `None` and returns, as the documented samples do, normally ends inside that time. Run: 3,000 frames to a handler that starts reading after half a second gave `read 1024 Some("unread")`, then `completed`, which the sidecar closes as `1000`, finished. The 1,976 frames after the bound are gone. `a_closed_sockets_handler_has_ten_seconds` sees `failed` only because its handler is too slow to finish.
  Suggestion: keep the refusal where both arms can read it (an `Rc<RefCell<Option<CommandError>>>` set by the relay) and answer `handler_failed(ended).or(refused)`. Add the case above to `process_live.rs`.
  Resolved: the refusal is answered however the handler ends; the case given is in `process_live.rs`, 9d82255

### Should fix

- `docs/reference/limitations.md:473`, `docs/reference/configuration.md:193`, `docs/build/http-endpoints.md:683` — issue (non-blocking): what these pages say of unread frames is not so for a Rust process.
  They say more than 64 waiting frames (`ANKKA_SOCKET_UNREAD_FRAMES`) close a socket `1008`, unread. A Rust process now takes frames from the sidecar as they come, so that bound is seldom reached: its own is 1,024 frames or 4 MiB, the setting does not move it, and the client is closed `1011`, failed. `Socket::next` says the socket is "closed as `unread`", which is what the handler reads and not what the client is told.
  Suggestion: state the Rust process's bound and code in `limitations.md` and in `Socket::next`, and point to it from the setting.
  Resolved: the bound and its code are in `limitations.md` and `Socket::next`, and the setting points to them, 13fcda0
- `docs/get-started/first-service-rust.md:434`, `docs/deploy/run-locally.md:159` — issue (non-blocking): the two pages that tell a reader to start the sidecar's container and then `cargo run` say nothing of Linux, where those steps cannot work. `run_on` is in the Rust reference, the limitation and the template's README only. The second page says that on Linux `host-gateway` is what is needed, which is not enough for a process on loopback.
  Suggestion: one sentence on each, linking to the reference: on Linux, start it with `process::run_on("0.0.0.0", build)` while it runs locally.
  Resolved: both pages say it, 13fcda0

### Nits

- `sdks/rust/ankka/src/process/client.rs:356` — nitpick (non-blocking): `send` now logs a call that did not arrive, but not one that was refused. A refusal comes back as an `InvokeReply` with an `error`, which is `Ok` to `unary` and is dropped unread. The line also does not name the component or handler. Decode the reply and log its error too, with the request's component and handler.
  Resolved: as suggested, 9d82255
- `specs/072-hosting-choice/research.md:284` — nitpick (non-blocking): the decision still quotes "never declared its components" as the operator's words; the note at line 471 supersedes it without a pointer.
  Resolved: it points to the later note, 13fcda0

### Questions

None.

### Resolutions of the first round

Those not named here hold.

- **Does not hold in full: "both architectures, and a build cache for each"** (the template's `deploy.yml`). The workflow builds both, and `target/` is separate; the registry cache is not (Blocking, above).
- **Holds in part: `process::run_on`.** The function, its refusals and its test are right. The first-service page, which the finding named, is unchanged (Should fix, above).
- **Holds in part: `send` "logged at `Warn`".** A failure to reach the sidecar is; a refusal is not (Nits, above).
- **Holds: the project's workflows by hosting.** `InitSuite` runs the steps' own scripts with a `cargo` that has only the aliases its project declares, so it fails as the old workflow did.
- **Holds: the documentation in every language.** `mcp-servers`, `streaming` and both sets of `testing` show Rust from tested code. The one set that leaves it out gives a reason `limitations.md` now states. `.stream` routes are server-sent events, so the streaming sample shows what its page is about.
- **Holds: the suite over every page**, with both old sentences as red cases.
- **Holds: the operator's words**, in the code, its test, the contract and the spec.
- **Taken on its word: the Secret Manager conformance run** (188 passed, 6 skipped), which was not run again.
- **Open until there is a pull request: the attack review on it**, and how long `sdk-rust` takes.

### Praise

- `cli/src/test/scala/ankka/cli/InitSuite.scala:280` — praise: it runs the shell the workflow holds rather than looking for words in it, which is what let the defect through before.
- `sdks/rust/ankka/src/process/mod.rs:102` — praise: the address is refused by a rule with its reason in the message, and the test covers both sides of it.

### Out of scope

- note: the Go, Python and TypeScript first-service pages do not mention Linux either; the limitation now covers all four.

### Checks applied

**General checklist:** Correctness, Design and scope, Error handling, Concurrency, Security, Tests, Observability, Dependencies (`tokio` and `rustls-webpki` alone moved in the lockfile), Documentation, Commit hygiene. Skipped: Data and migrations. **Language checklists:** `pr-review-rust`, `pr-review-scala`. **Project rules:** `CLAUDE.md`, `REVIEW.md`, `.claude/rules/sdk-rust.md`. No marked model region is touched.

**Run:** `docs check` (119 pages, no problems); `cargo test` for `ankka` with each hosting and for `shopping-cart` (all pass); `HostingDocumentationSuite`, `InitSuite` and `LifecycleRulesSuite` (74 pass); the socket probe and the registry probe above, outside the tree. **Not run:** conformance, the slow kit, the k3s suites, the templates' own suites and a whole two-architecture release build, for time and disk space.
