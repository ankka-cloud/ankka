# Tasks: A service acts for a person, on that person's leave

**Input**: Design documents from `/specs/073-acting-for-a-person/`

**Prerequisites**: [plan.md](./plan.md), [spec.md](./spec.md), [research.md](./research.md),
[data-model.md](./data-model.md), [contracts/](./contracts/), [quickstart.md](./quickstart.md)

**Tests**: included, and first. Each acceptance scenario ends as a test that fails without the
feature; research's *Verify first, gathered* list turns each assumed fact into a case before code
relies on it. R21 says where each feature file is run. A "case" is a `test(...)` in the named
suite, named for the scenario or the rule it holds. "Red cases" are written and seen failing
before the task that makes them green.

## Format: `[ID] [P?] [Story] Description`

- **[P]**: can run in parallel — different files, no dependency on an incomplete task
- **[Story]**: US1 (reads the control plane as a person), US2 (a route admits the token and tells
  who is acting), US3 (a leave ends), US4 (the link and the code), US5 (the record), US6
  (declaring and refusing), US7 (a laptop and a test), US8 (route marks), US9 (members of named
  projects), US10 (may read), US11 (status since), US12 (HEAD)

Paths are repository-relative. Abbreviations: `API`/`APIT` =
`controlplane-api/src/{main,test}/scala/ankka/controlplane/api`; `CP`/`CPT` =
`controlplane/src/{main,test}/scala/ankka/controlplane`; `HTTP`/`HTTPT` =
`modules/http/src/{main,test}/scala/ankka/http`; `OIDC`/`OIDCT` =
`modules/auth-oidc/src/{main,test}/scala/ankka/auth/oidc`; `GRPC`/`GRPCT` =
`modules/grpc/src/{main,test}/scala/ankka/grpc`; `SDK` = `modules/sdk/src/main/scala/ankka/sdk`;
`RT`/`RTT` = `modules/runtime/src/{main,test}/scala/ankka/runtime`; `TK`/`TKT` =
`modules/testkit/src/{main,test}/scala/ankka/testkit`; `SC`/`SCT` =
`sidecar/src/{main,test}/scala/ankka/sidecar`; `PROTO` =
`protocol/src/main/protobuf/ankka/protocol/v1`; `CRD` = `crd/src/main/scala/ankka/crd`;
`OP`/`OPT` = `operator/src/{main,test}/scala/ankka/operator`; `CLI`/`CLIT` =
`cli/src/{main,test}/scala/ankka/cli`; `KUST` = `kustomization`; `CON` = `console/package/src`;
`FEAT` = `features`. "R*n*" is a section of `research.md`; a contract is named by its file under
`contracts/`.

Work in the worktree of branch `073-acting-for-a-person`. Every `sbt` command takes
`-Dankka.cluster.tests=off` unless the task names the k3s suite, which is run with
`gh workflow run cluster --ref 073-acting-for-a-person -f suite=LeavesClusterFeatures` or
locally under `caffeinate -i`. Run sbt on JDK 21.

---

## Phase 1: Setup — verify first, then the words and the wire

- [X] T001 Verify-first 1, 2 and 5 (research): add to `CPT/AuthorizationMatrixSuite.scala` two principals as rows, written against the routes as they are today: a principal with no verified email (cases that no GET claims an invitation for it) and a request that carries a person's bearer over a service's certificate (case that person routes admit it); record in `research.md` under a new `## Verified during implementation` what each showed
- [X] T002 [P] Verify-first 3: a case in `HTTPT/GrantsFileSuite.scala` that a directory holding an unknown file beside `grants.json`, and a `grants.json` with an unknown top-level key, are both read without error by the runtime as released
- [X] T003 [P] Verify-first 4, 10: a case in `HTTPT/HttpServerSuite.scala` pinning where a handler's answer is known before it is written for a plain, a streamed and an SSE route; note in `research.md` whether Envoy keeps `Content-Length` on a HEAD (read `KUST/components/gateway` and the gateway spike suite)
- [X] T004 [P] Verify-first 6, 7, 11: read `KUST/components/controlplane` for the `/oauth/token` request limit's `HTTPRoute`, confirm a replacement in `KUST/components/console/kustomization.yaml` can fill an env entry of the control plane's deployment, and read `CLI/local/LocalVariables.scala` `isCommandOwned`; verify-first 12: confirm in `KUST/overlays/{local,cloud}` and `OP/Settings.scala` that the operator is always given the machine issuer, so `machines.json` reaches every project; write each finding under `## Verified during implementation` in `research.md`
- [X] T005 [P] Verify-first 8, 9: list every construction of the Java `Principal` record (`modules/sdk-java`, `modules/testkit-java`, `sdks/kotlin`, samples, docs samples) and find where the Rust SDK refuses an older runtime in discovery (`sdks/rust/ankka/src`); write both lists in `research.md`
- [X] T006 Create `API/Leaves.scala` with the wire types of contracts/control-plane.md (`LeaveTerms`, `LeaveRequested`, `LeaveOutcome`, `LeaveView`, `LeaveToken`, `LeaveReadCounts`, `MayRead`, `OrganizationActing`, `MemberProjects`) and their codecs in `Wire`; a status-word enum gets a string codec in its companion; samples for each in `APIT/ControlPlaneFixturesSuite.scala`
- [X] T007 [P] In `API/descriptors.scala` add `ServiceSpec.actsForPeople: Boolean = false`, `ServiceStatus.since: Option[Instant]`, `ServiceStatus.actsForPeople`, `HistoryActor.acting`, `MemberSummary.projects`, `Invite.projects`; cases in `APIT/DescriptorSuite.scala` that a descriptor without the field reads `false`, that the strict codec accepts it, and that each new field is omitted at its default
- [X] T008 [P] Protocol 1.25 (contracts/protocol.md): the six calls and their messages in `PROTO/client.proto`; `Principal.acting = 8` and `Acting` in `PROTO/endpoint.proto`; `Route.only_reads = 9`, `refuses_acting = 10`, `Endpoint.only_reads = 6`, `refuses_acting = 7` in `PROTO/discovery.proto`; one optional `acting` beside `attribution` on the event and command in `PROTO/event_sourced.proto`; `Protocol.version` 1.25 in `API/Compatibility.scala` and `WireProtocol.Version` in `RT/remote/Conversation.scala`; `protocol/README.md` with its history line; `CompatibilitySuite` and `ProtocolSuite` updated
- [X] T009 [P] Add `ANKKA_ACTING_FOR_PEOPLE`, `ANKKA_LEAVE_BOUND`, `ANKKA_ACTING_OWN_SERVICES`, `ANKKA_CONSOLE_URL` to `PlatformOnly` in `modules/core/src/main/scala/ankka/core/PlatformVariables.scala`, with cases in `PlatformVariablesSuite` that a descriptor setting one is refused and `PlatformDeclarationSuite` still finds one copy

---

## Phase 2: Foundational — what a runtime does with a token under a leave

**⚠️ Blocks every story.** Everything here is proven with tokens the tests sign themselves; no
control plane code exists yet.

- [X] T010 In `HTTP/HttpEndpoint.scala` add `Acting(project, service, leave, reference, allows)` and `Principal.acting: Option[Acting] = None`; add `onlyReads` and `refusesActing` to `Route` and `StreamRoute` with the scopes `onlyReading { … }` and `refusingActingServices { … }` and the endpoint members `onlyReads`, `refusesActing` (innermost wins, as `withAcl`); cases in `HTTPT/HttpEndpointSuite.scala` for scope nesting and the endpoint default
- [X] T011 [P] `HTTPT/PlatformTokensSuite.scala`: red cases, one per row of contracts/token.md's first two verifier rows (each fault refused; a machine token still verified as before; a token with `act` and `ankka_leave` answered as a `VerifiedLeave`; an unknown `kid` refetches at most every 30 s)
- [X] T012 Split `HTTP/MachineTokens.scala` into `HTTP/PlatformTokens.scala` (`verify` to claims) with the machine path over it, and add `HTTP/LeaveTokens.scala` and `RequestContext.leave: Option[VerifiedLeave]` in `HTTP/RequestContext.scala`, set in `HTTP/HttpServer.scala` for any calling workload with or without TLS, until T011 is green; `MachineTokens`' existing suite unchanged and green
- [X] T013 [P] `HTTPT/ActingRulesSuite.scala`: red cases for the four rules of contracts/runtime.md in their order, each with its words, plus: a socket route is refused under a read-only leave; a plain GET route is admitted by GET and by HEAD; an `allows` the runtime does not know is refused
- [X] T014 Create `HTTP/ActingRules.scala` and `HTTP/ActingFile.scala` (read as `GrantsFile`, R8) and call the rules from `Admitter.decide` in `HTTP/Admission.scala` after an `Allow` whose principal has `acting`, recording the refusal as refused; until T013 is green; a case in `HTTPT/ActingFileSuite.scala` for a missing file, a bad file keeping the last value, and a change read within the reload interval
- [X] T015 [P] `HTTPT/HeadSuite.scala`: red cases for contracts/runtime.md "HEAD" (the GET's status and headers, `Content-Length` kept, no entity; the handler run once; the route's ACL deciding; 405 for a path with no GET, for a stream, an SSE and a socket route; the span naming the GET route)
- [X] T016 In `HTTP/HttpServer.scala` `Router.matched` answer HEAD by a plain GET route as R16 says, until T015 is green; the sidecar's server inherits it (a case in `SCT/RemoteEndpointSuite.scala` that the process is handed a GET)
- [X] T017 [P] `OIDCT/OidcLeaveSuite.scala`: red cases with `TestIssuer` as the person's issuer and a second key as the platform's: a service listing the person's issuer admits a leave token with `subject`, `issuer` (the listed name), empty roles and `acting`; a service listing another issuer challenges it; a person's own token gives `acting = None`
- [X] T018 In `OIDC/Oidc.scala` `Issuers.apply` turn `context.leave` into a principal as R6 says, until T017 is green
- [X] T019 [P] `GRPCT/ActingAdmissionSuite.scala` red cases, then `GRPC/GrpcEndpoint.scala` (`DeclaredMethod.onlyReads`, `refusesActing`, the two scopes) and `GRPC/Admission.scala` calling `ActingRules`: a method is `PERMISSION_DENIED` with `the leave is read only` unless marked as only reading
- [X] T020 The local principal header (contracts/runtime.md): `LocalPrincipals` beside `LocalCallers` in `HTTP/Caller.scala`, honoured by `Admitter` only with TLS off, the process's token and an ACL holding a `TokenAuthenticator`; `TK/AnkkaTestKit.scala` `asPerson` and `asActing`; cases in `TKT/AnkkaTestKitSuite.scala` including that the header is ignored under TLS and with a wrong token
- [X] T021 [P] In `HTTP/HttpServer.scala` end an SSE or streamed answer admitted with `context.leave` at the token's `exp` (R9); a case in `HTTPT/StreamRevocationSuite.scala` with a token of a few seconds' life
- [X] T022 [P] Attribution and tracing (R11): `RT/Attribution.scala` (`ankka-attribution-acting`), `RT/wire.scala` (`JournalRecord.acting`), `SDK/contexts.scala` (`CommandContext.acting`, `EventContext.acting`), `RT/EventSourcedEntityHost.scala` and `RT/remote/RemoteEventSourcedHost.scala`, the HTTP entry span's `acting` and `leave` attributes; cases in `RTT/AttributionSuite.scala` and the recorder's suite; before touching either host, read the `// model:start` regions there beside `models/replication/handover.qnt` and follow `.claude/rules/models.md` if a region moves
- [X] T023 [P] `HttpServer.withAnswerObserver` (contracts/runtime.md) in `HTTP/HttpServer.scala`, with a case in `HTTPT/HttpServerSuite.scala` that it sees an admitted answer and an admitter's refusal with their statuses before anything is written, and that its exception answers 503

**Checkpoint**: a self-signed leave token is admitted, refused and attributed by a service in a
test exactly as contracts/runtime.md says; HEAD is answered; nothing knows of a control plane.

---

## Phase 3: User Story 1 — a service reads the control plane as a person, and no further (P1) 🎯 MVP

**Independent test**: quickstart 3 with `*LeaveGivingFeatures *LeaveUsingFeatures`.

- [X] T024 [P] [US1] `CPT/leaves/LeaveEntitySuite.scala` (entity test kit): red cases for every row of data-model's state table and every rule under it, including every order of give, decline, lapse and end on one leave, and that a second leave from the same person to the same service with another reference is another entity with its own bound and end
- [X] T025 [US1] Create `CP/leaves/Leave.scala` (state, events, fold), `CP/leaves/LeaveEntity.scala` (wire names `ask`, `give`, `decline`, `end`, `lapse`, `get`, `standing`; the timer at `openUntil` then at `bound`) and `CP/leaves/LeaveCodes.scala` (the code and its digest), registered in `CP/ControlPlane.scala`, until T024 is green; `CPT/EventCompatibilitySuite.scala` asserts no leave event holds a code, a token or an email
- [X] T026 [P] [US1] Create `CP/leaves/LeaveSettings.scala` (R14) with defaults in `controlplane/src/main/resources/reference.conf`; `CPT/leaves/LeaveSettingsSuite.scala`: every unknown value stops the start naming the key; the bound's limits; `own-services` parsed
- [X] T027 [US1] Create `CPT/leaves/LeavesHarness.scala` (from `GrantsHarness`: the control plane in-JVM on Postgres, a fake cluster, `TestIdentity`, in-memory keys, a service presented as `Caller.Service` through `asCaller`, a settable clock) and `CPT/leaves/LeaveSteps.scala`; `LeaveGivingFeatures`, `LeaveUsingFeatures` as `GherkinSuite("../features/leaves/giving.feature")` and `…/using.feature` with every step pending; `lazy val` for anything `ranElsewhere` reads
- [X] T028 [US1] Create `CP/leaves/LeaveRows.scala` (the view, by person and by service) and `CP/leaves/LeaveIndex.scala` (as `DeployTokenIndex`: cold replay, live follow, `admit`, `evict`, ended ids remembered, `fold` pure); `CPT/leaves/LeaveIndexSuite.scala` with the fold's cases and "give then use on the same node" and "end then refuse on the same node"
- [X] T029 [US1] Create `CP/leaves/LeaveTokens.scala` (signing the claims of contracts/token.md with `MachineKeys`) and `CP/leaves/LeaveEndpoint.scala` with `POST /leaves`, `GET /leaves/requests/{code}`, `GET /leaves/answer/{code}`, `POST …/give`, `POST …/decline`, `POST /leaves/{leaveId}/token` and their refusals (contracts/control-plane.md; R3, R5), the endpoint declared refusing acting services, wired in `ControlPlane.endpoints`
- [X] T030 [US1] In `CP/api/ControlPlaneAcl.scala` add the third branch (R4) and in `CP/auth/Authorization.scala` the rules for a principal with `acting` in `require` and `visible` (reach, no administrator, no claim); `MembershipAnswer` unchanged here (refusal by an organization is US6)
- [X] T031 [US1] Implement the steps of `FEAT/leaves/giving.feature` except the four of US4 and the two of the console and command line, and run `LeaveGivingFeatures` until those scenarios are green (asked, shown, sign-in first named in `ranElsewhere` to the console's Playwright test, given, declined, lapsed, no invitation claimed, the bound, no length, no changes, a deploy token and a machine, no declaration, not a member of the service's organization, the installation's own service)
- [X] T032 [US1] Implement the steps of `FEAT/leaves/using.feature` and run `LeaveUsingFeatures` until all twelve scenarios are green; the outline of changing routes is driven from the generated route table, every route whose method is not GET, so a new changing route is covered unlisted; two cases beside the scenarios: two instances of the service take a token under one leave at the same moment and each is given one; and the first read under a leave succeeds within five seconds of the leave being given (SC-002)
- [X] T033 [P] [US1] `CPT/leaves/LeaveReadsAsPersonSuite.scala` (SC-001): every GET route of the control plane asked with the person's own token and with a token under their leave is answered alike; fails when a route is added that answers them differently
- [ ] T034 [P] [US1] `CLI/ControlPlaneClient.scala`, `CLI/LeavesCommand.scala`, `CLI/Main.scala` (`leaves` in `builtIn`) and `CLI/Output.scala`: `ankka leaves give <code> [--yes]` and `decline`; `CLIT/LeavesCommandSuite.scala`; the scenario "a person gives the leave from the command line with the code" runs the real CLI against the harness
- [ ] T035 [P] [US1] Console: `CON/client/{schemas,control-plane}.ts`, `CON/routes/leaves.answer.tsx` and its line in `CON/routes.ts`, `CON/testing/fake-control-plane.ts`; a Playwright spec in `console/e2e/tests/leaves.spec.ts` for "a person who is not signed in signs in before they are shown what is asked" and giving and declining with scripts off; `console/e2e/parity.ts` lists the three service-only routes in `notThroughTheConsole`
- [ ] T036 [US1] `ANKKA_CONSOLE_URL`: the env entry in `KUST/components/controlplane/deployment.yaml`, the replacement in `KUST/components/console/kustomization.yaml`, `address` formed in `LeaveEndpoint`; a case in `CPT/RemoteOverlaySuite.scala` for an overlay with the console and one without; the scenario "an installation without a console gives a service a code and no address" green

**Checkpoint**: MVP. A service presented by certificate asks, a person gives, the service takes a
token and reads the control plane as that person and no further.

---

## Phase 4: User Story 2 — a route admits the token and can tell who is acting (P2)

**Independent test**: quickstart 2 and 4.

- [ ] T037 [US2] Create `RT/leaves/LeaveDesk.scala` (contracts/local.md: the service-facing routes, the issuer, the control routes) and `RTT/leaves/LeaveDeskSuite.scala`; create `CPT/leaves/LeaveContractSuite.scala`, one set of cases for the shared routes run against the desk and against `LeaveEndpoint` in the harness; a desk case that a control plane read under a leave is refused with `a local project has no control plane`
- [ ] T038 [US2] Create `SDK/Leaves.scala` (contracts/runtime.md) and `RT/leaves/ControlPlaneLeaves.scala` over `RT/ControlPlaneHttp.scala` (the setting `ankka.controlplane.url`, `ankka.secrets.records-url` defaulting to it; a bearer beside the certificate for `acting(leave).controlPlane`; one cached token per leave), offered as `clients.leaves` in `HTTP/EndpointClients.scala` and wherever `services` is; `RTT/leaves/ControlPlaneLeavesSuite.scala` against the desk, including each refusal's words, `LeavesUnavailable` with no URL, and that with the desk stopped a cached token is handed out only until a minute before its life ends and never after
- [ ] T039 [US2] `TK/AnkkaTestKit.scala`: the desk in the kit's JVM (`ankka.leaves.desk = in-memory`), `testKit.leaves` (`next`, `give`, `decline`, `end`); cases in `TKT/AnkkaTestKitSuite.scala`
- [ ] T040 [US2] Create `SCT/leaves/LeaveRoutesFeatures.scala` (`GherkinSuite("../features/leaves/routes.feature")`, services in-JVM, `TestIssuer` as the person's issuer, the desk signing) with its steps, and run it until the scenarios it can reach are green: principal, acting service beside it, no acting service for a person, a refusing route, GET and HEAD, other methods refused, a marked POST, gRPC and socket and MCP, no grant needed, a route that admits by calling workload, an unlisted issuer, a leave for named organizations (with an `acting.json` written by the test), a stream ended, the attributed event, the trace
- [ ] T041 [P] [US2] Sidecar: `SC/Discovery.scala` (the two marks read from `Route` and `Endpoint`, into the runtime's route fields), `SC/RemoteEndpoint.scala` and `RT/remote/Conversation.scala` (`RemotePrincipal.acting`), `SC/ClientLogic.scala` and `SC/ClientService.scala` (the six calls over `Leaves`, refused from an entity's handlers), `SC/GrpcConversation.scala`; `SCT/ClientLeavesSuite.scala` and cases in `SCT/DiscoveryAuthSuite.scala`
- [ ] T042 [US2] Conformance (contracts/sdks.md): the fifteen cases in `SCT/conformance/ConformanceSuite.scala`, a desk in `SCT/conformance/ConformanceTarget.scala`, and their routes in the Scala reference `SCT/conformance/ConformanceReference.scala`; green in process
- [ ] T043 [P] [US2] Java: `modules/sdk-java/src/main/java/ankka/javasdk/http/{Principal,Acting}.java` (seven-component constructor kept), annotations `@OnlyReads`, `@RefusesActingServices` in `…/annotations/`, `…/leaves/Leaves.java` and the bridge (`bridge/{Acls,Routes,Leaves}.scala`), gRPC `onlyReading(Runnable)` and `refusingActingServices(Runnable)`; `modules/testkit-java` `asPerson`, `asActing`, `leaves()`; the Java reference's routes in `modules/sdk-java/src/test/java/ankka/javasdk/reference/`; `SurfaceParitySuite` mapped; conformance green with `-Dankka.conformance.reference=java`
- [ ] T044 [P] [US2] Kotlin: `sdks/kotlin/ankka-kotlin/src/main/kotlin/ankka/kotlin/` (`actingOrNull` in `Nullability.kt`, `onlyReading { }` and `refusingActingServices { }` in `dsl/Routes.kt`, leaves), `ankka-kotlin-testkit`, the reference in `sdks/kotlin/samples/reference/`; `just kotlin-conformance` green
- [ ] T045 [P] [US2] Python: `sdks/python/src/ankka/{context,endpoint,server,client,leaves,service}.py` (`Acting`, `only_reads`, `refuses_acting`, `self.leaves`, `ACTING_SINCE = 25`), `testkit/{unit,integration}.py` (`person_headers`, `acting_headers`, `kit.leaves`, the sidecar started with `ANKKA_LEAVES_DESK=local`), `scripts/proto.py` run, `examples/shopping_cart/conformance.py`; `uv run pytest -q && uv run mypy && uv run conformance` green
- [ ] T046 [P] [US2] TypeScript: `sdks/typescript/src/{context,routes,spec,client,leaves}.ts`, `src/server/discovery.ts` (`ACTING_SINCE`), `src/testkit/{unit,integration}.ts`, `npm run proto`, `examples/shopping-cart/conformance.ts`; `npm run typecheck && npm test && npm run test:slow && npm run conformance` green
- [ ] T047 [P] [US2] Go: `sdks/go/{context,acl,endpoint,mcp,spec,leaves}.go` (the principal built in both places), `testkit/{components,integration,kinds}.go`, `scripts/proto.sh` run and the stubs committed, `examples/shopping-cart/conformance/`; `go vet ./... && go test ./... && ANKKA_SLOW=1 go test ./...` and `go run ./cmd/conformance` green; the row table in `.claude/rules/sdk-go.md`
- [ ] T048 [P] [US2] Rust: `sdks/rust/ankka/src/{components/endpoint.rs,components/mcp_endpoint.rs,leaves.rs,client.rs,host/mod.rs,host/native.rs,process/client.rs,service.rs}` (the `Import` variants, `method_of` and its table, the discovery gate found in T005), `src/testkit/{unit,integration}.rs` (principal and caller settable; `ScriptedLeaves`), `scripts/proto.sh` run, `examples/shopping-cart/src/conformance.rs`; `cargo test --workspace` and `./conformance.sh` green; the row table in `.claude/rules/sdk-rust.md`
- [ ] T049 [US2] `SC/Main.scala`: with `ANKKA_LEAVES_DESK=local` host the desk and its control routes behind the local caller token; `SCT/LocalDeskSuite.scala`
- [ ] T050 [US2] Create `SCT/leaves/LeaveLanguagesFeatures.scala` (`GherkinSuite("../features/leaves/languages.feature")`) whose `ranElsewhere` names, for each of the six outlines and seven rows, the conformance case and the run that holds it; the Scala rows run in the suite itself

**Checkpoint**: a route in each of seven languages tells a person from a service acting for one,
and a service in each asks for, uses and ends a leave against the desk.

---

## Phase 5: User Story 3 — a leave ends (P3)

**Independent test**: `*LeaveEndingFeatures`.

- [ ] T051 [US3] `LeaveEndingFeatures` (`GherkinSuite("../features/leaves/ending.feature")`) with every step pending; `ranElsewhere` names `LeavesClusterFeatures` for nothing here: all ten run offline
- [ ] T052 [US3] `LeaveEndpoint`: `POST /leaves/{leaveId}/end` (the service or the person; again is 204), `GET /leaves` (standing, and ended within 90 days), the token route's refusal saying how the leave ended; the index evicted on the node that ended it
- [ ] T053 [US3] Create `CP/leaves/LeaveLifecycle.scala`: a consumer that ends a service's standing leaves with `with-service` on `ServiceDeleted` and on an apply whose descriptor no longer declares `actsForPeople`, registered in `ControlPlane.componentsWith`; `CPT/leaves/LeaveLifecycleSuite.scala` including that a service applied again holds none
- [ ] T054 [US3] The bound and the sweep: the entity's timer records `LeaveEnded(bound)`; a daily pass removes leaves and `leave_reads` rows ended more than 90 days ago; cases with the harness's clock
- [ ] T055 [US3] Implement the steps of `FEAT/leaves/ending.feature` and run until all ten scenarios are green; "a token issued before its leave ended…" presents the token to the control plane and to an in-JVM service's authenticated route; a case that a request admitted before its leave was ended is answered and the next is refused
- [ ] T056 [P] [US3] `ankka leaves list` and `end` in `CLI/LeavesCommand.scala` and `CLI/Output.scala`, with `-o json`; `CLIT/LeavesCommandSuite.scala`
- [ ] T057 [P] [US3] Console: `CON/routes/leaves.tsx` (the person's leaves, an end button, scripts off), rail entry, fake and Playwright cases in `console/e2e/tests/leaves.spec.ts`

---

## Phase 6: User Story 4 — a person with only a link and a short code gives leave (P4)

**Independent test**: the four code scenarios of `giving.feature`.

- [ ] T058 [US4] `LeaveEndpoint`: the answer by code is the same 404, `no leave request is open to you under that code`, for a code never issued, answered, lapsed or of a service this person may not give leave; `TokenBucket` per person on `/leaves/answer/`; cases in `CPT/leaves/LeaveEndpointSuite.scala` that the four answers are byte for byte equal
- [ ] T059 [US4] The gateway's request limit for `/leaves/answer/` per client address, beside the `/oauth/token` one found in T004 (`KUST/components/controlplane`), with a case in the overlay suite that renders it
- [ ] T060 [US4] Console: `/leaves/answer` with no `code` shows a field for it and returns to the same code after sign-in; Playwright case "a person with only the link and the code gives the leave in a browser on any machine"
- [ ] T061 [US4] Implement the remaining steps of `giving.feature` (the link and the code; a code that names no request; a code good for one answer; guessing slowed, with `ranElsewhere` naming the cluster suite for the per-address half) and run `LeaveGivingFeatures` whole until green

---

## Phase 7: User Story 5 — what was done under a leave is on the record (P5)

**Independent test**: `*LeaveRecordFeatures`.

- [ ] T062 [P] [US5] `CPT/leaves/LeaveReadsSuite.scala`: red cases against Postgres and the in-memory twin: one statement per read; answered and refused apart; a 5xx counted as neither; two nodes' concurrent reads of one reading add up exactly; the table made at start
- [ ] T063 [US5] Create `CP/leaves/LeaveReads.scala` (the table made by code as `ReadRecordStore`'s, the upsert, `InMemoryLeaveReads`) and register the answer observer in `CP/ControlPlane.scala` (R10), until T062 is green; `GET /leaves/{leaveId}/reads` in `LeaveEndpoint`
- [ ] T064 [US5] `Actor.acting` (R11): `CP/domain/model.scala`, the metadata keys in `Attribution`, `CP/api/Attributing.scala`, `HistoryActor.acting` set in `Service.remember` (the protocol library's type, so every reader of it has the field, the MCP tools `service_history` and `project_history` included, with a case in their suite); `CPT/EventCompatibilitySuite.scala` pins that an event without it decodes and adds a fixture with it; `CLI/Output.scala` `history` and `CON/routes/service-history.tsx` render `via <service> of <project> (<reference>)`
- [ ] T065 [US5] `LeaveRecordFeatures` (`GherkinSuite("../features/leaves/record.feature")`): implement the steps and run until all six scenarios are green; the counts are asserted against the scenario's scripted reads, refusals included (SC-008)
- [ ] T066 [P] [US5] `ankka leaves reads <leave>` in the CLI and the counts on the console's `/leaves` page, with their tests

---

## Phase 8: User Story 6 — declaring, and refusing (P6)

**Independent test**: `*LeaveDeclaringFeatures`, and the cluster suite's 120-second scenario.

- [ ] T067 [P] [US6] `CPT/TenancyEntitySuite.scala`: red cases for `refuse-acting` and `admit-acting` (owner only at the endpoint; idempotent; in the history), then `CP/domain/{model,events}.scala`, `CP/application/OrganizationEntity.scala` (`actingRefused`, the two commands, `role-of` answering it) and `PUT /organizations/{organizationId}/acting` in `CP/api/OrganizationEndpoint.scala`
- [ ] T068 [US6] `Authorization`: a principal with `acting` is refused an organization that refuses, with the words of contracts/control-plane.md; `LeaveEndpoint` refuses a leave request from a service of such an organization; `ServiceEndpoint` refuses a descriptor declaring `actsForPeople` when the installation refuses, naming `ANKKA_ACTING_FOR_PEOPLE`; `ServiceStatus.actsForPeople` set; the start-up pass of a refusing installation ends every standing leave with `refused`
- [ ] T069 [P] [US6] `CRD/AnkkaProject.scala` (`acting: Option[ProjectActing]`) and `KUST/components/crd/ankkaproject.yaml`, held by `CrdSchemaSuite`; `CP/deploy/Projection.scala` `projectSpecOf` writes it, with a consumer that reprojects an organization's projects on `ActingRefused` and `ActingAdmitted`; `GrantRoutesSuite`'s sweep case asserts the sweep keeps `acting`
- [ ] T070 [P] [US6] `OP/ProjectConfig.scala` renders `acting.json` into the `ankka-project` ConfigMap, and `machines.json` whenever the machine issuer is set (verify-first 12); cases in `OPT/ProjectConfigSuite.scala` and the rendering golden suites that no pod template changed
- [ ] T071 [US6] `KUST/overlays/{local,cloud}/platform-configmap.yaml` (`actingForPeople`, `leaveBound`, `actingOwnServices`), the env entries in `KUST/components/controlplane/deployment.yaml` and the replacements; `CPT/RemoteOverlaySuite.scala`; `GET /installation` gains the two fields
- [ ] T072 [US6] `LeaveDeclaringFeatures` (`GherkinSuite("../features/leaves/declaring.feature")`): implement the steps and run until green, `ranElsewhere` naming `LeavesClusterFeatures` for "…is refused a route to a token under a leave within "120" seconds"
- [ ] T073 [P] [US6] `ankka organizations acting admit|refuse`, `ankka services get` showing `acts for people`, `ankka installation` showing the setting and the bound; the console's organization page and service page; their tests

---

## Phase 9: User Story 7 — a developer has a person, a leave and a token on a laptop and in a test (P7)

**Independent test**: quickstart 5.

- [ ] T074 [P] [US7] `CLIT/local/LocalPlanSuite.scala` and `LocalFileSuite`: red cases for contracts/local.md: `people` parsed strictly; the `ankka-desk` container planned when a service declares `actsForPeople` or `people` is not empty and not otherwise; the four variables on every service, to the sidecar for a process-hosted one; the `local` issuer added unless the values name one
- [ ] T075 [US7] `CLI/local/{LocalFile,LocalPlan,LocalVariables}.scala` and `SC/LocalDeskMain.scala`, until T074 is green
- [ ] T076 [US7] `CLI/local/LocalLeaves.scala` and `CLI/Main.scala` `localCommand`: `ankka local leaves list|give|decline|end` and `ankka local token --as`; `CLIT/local/LocalCommandSuite.scala` against `ScriptedEngine` and a desk in the test's JVM, including `give --as` a person the file does not name
- [ ] T077 [P] [US7] The local console's "Leaves" panel: `CLI/console/{ConsoleServer,LocalSource}.scala` and `cli/src/main/resources/console/`, with a case in the console server's suite
- [ ] T078 [US7] One case in `CLIT/local/LocalUpSuite.scala` (Docker, `-Dankka.local.tests=on`): two services, a leave given from the command line, a call through, the handler's principal and acting service read back
- [ ] T079 [US7] Tests named for the scenarios of `FEAT/leaves/local.feature` that the kits hold: in `TKT/AnkkaTestKitSuite.scala` (a person; an acting service; give, decline and end) and, for "the test kit is a person and an acting service in every language", one test named for the scenario in each of the seven kits' own suites

---

## Phase 10: User Story 8 — a route says that it only reads, and that it answers for its caller (P8)

**Independent test**: `sbt 'testkit/testOnly *OpenApiFeatures'`.

- [ ] T080 [US8] Steps for `FEAT/openapi-documents/marks.feature` in `OpenApiFeatures` (`TKT`), pending and failing (the suite runs its whole directory, so this file fails it until now: do this task first in the story)
- [ ] T081 [US8] `HTTP/openapi/Description.scala` (`answersForCaller`, for a route and an endpoint), `HTTP/openapi/OpenApi.scala` and `Document.scala` (`x-ankka-reads` from the route's field, `x-ankka-answers-for-caller` from the description, neither from a tag), until the four Scala scenarios are green
- [ ] T082 [P] [US8] Java `@AnswersForCaller` and `bridge/Described.scala`, `spi/RouteRegistrar.Description`; Kotlin `answersForCaller()` in `dsl/Routes.kt`; the language outline green in `OpenApiJavaFeatures` and Kotlin's `OpenApiFeaturesTest`

---

## Phase 11: User Story 9 — a person is a member of named projects (P9)

**Independent test**: `*ProjectMembersFeatures`.

- [ ] T083 [P] [US9] `CPT/TenancyEntitySuite.scala`: red cases for R17 (limit, unlimit, invite to projects and claim, an owner refused, a role change to owner clearing the set, a released project taken out of every set and every invitation, old events decoding)
- [ ] T084 [US9] `CP/domain/{model,events}.scala` and `CP/application/OrganizationEntity.scala` (wire names `invite-to-projects`, `limit-member`, `unlimit-member`; `role-of` answering `projects`), until T083 is green; `CPT/EventCompatibilitySuite.scala` fixtures
- [ ] T085 [US9] `CP/auth/Authorization.scala`: the limit in `project(…)`, `refuseLimited`, `visible`; each call site of verify-first 2 given its rule (`ProjectEndpoint` making and listing, `ErasuresEndpoint`, the organization's grants, `OrganizationSummary`); `CPT/AuthorizationMatrixSuite.scala` gains a member of named projects as a row across every route (SC-011)
- [ ] T086 [US9] `CP/api/OrganizationEndpoint.scala`: the two `…/members/{subject}/projects` routes, `Invite.projects`, `MemberSummary.projects`; `CP/application/OrganizationRows.scala` so listings and `whoami` show only the member's projects
- [ ] T087 [US9] `ProjectMembersFeatures` (`GherkinSuite("../features/organizations/project-members.feature")`) over `LeavesHarness`: implement the steps and run until all nine scenarios are green
- [ ] T088 [P] [US9] `ankka organizations members limit|unlimit`, `invitations create --project`, the members listing's column; the console's members page (each member's projects, limit and unlimit, the invitation form); their tests

---

## Phase 12: User Story 10 — whether a person may read a project (P10)

**Independent test**: `*MayReadFeatures`.

- [ ] T089 [US10] `MayReadFeatures` (`GherkinSuite("../features/organizations/may-read.feature")`) with steps pending; `GET /projects/{projectId}/readers/{subject}` in `CP/api/ProjectEndpoint.scala` (R18), until all six scenarios are green, including that nothing is recorded, claimed or counted for the person asked about
- [ ] T090 [P] [US10] `ankka projects readers <subject> -p <project>` and the client call; `CLIT`; the console's project page lists the route in `notThroughTheConsole` or shows it

---

## Phase 13: User Story 11 — a service's status says when it began (P11)

**Independent test**: `sbt 'controlPlane/testOnly *ServiceEntitySuite'`.

- [ ] T091 [US11] Three tests in `CPT/ServiceEntitySuite.scala` named for the three scenarios added to `FEAT/deploying/status.feature`, red; then `ServiceObserved.at`, `Service.since` set in the fold only where the lifecycle word changes (`CP/domain/{model,events}.scala`), `CP/application/ServiceEntity.scala` setting `at`, `ServiceRows` applying the same rule, `ServiceStatus.since`; a case that an observation restating the state records nothing, as before
- [ ] T092 [P] [US11] `ankka services get` prints `since`, `-o json` carries it; the console's service page; the MCP tool `get_service` passes it through; their tests

---

## Phase 14: User Story 12 — a GET route answers HEAD (P12)

**Independent test**: `sbt 'testkit/testOnly *HeadFeatures'`.

- [ ] T093 [US12] Create `TKT/HeadFeatures.scala` (`GherkinSuite("../features/endpoint-acls/head.feature")`) with its steps, green over T016; the language outline names the conformance cases `http.head-as-get` and `http.head-no-get-route` and each language's run in `ranElsewhere`, with the Scala row run here

---

## Phase 15: The cluster, the documentation and the rules

- [ ] T094 Create `CPT/LeavesClusterFeatures.scala` (k3s; reads `ankka.cluster.tests`; images by `BuildInfo.imageTag`) running the scenarios `ranElsewhere` sent it: a service asks by its certificate and takes a token; a route of another project is read with no grant; an organization's refusal refused on a running instance within 120 seconds while the person's own token is served; the per-address limit; add a line to `.github/cluster-suites.py` `SHARDS` only if the suite is split
- [ ] T095 Run `gh workflow run cluster --ref 073-acting-for-a-person -f suite=LeavesClusterFeatures` and the suites that deploy a project resource (`CrossProjectRouteGrantsFeatures`, `EndToEndClusterSuite`) until green; fix what they find
- [ ] T096 [P] Docs samples, Scala: the acting service on a principal, the three marks, asking for and using a leave, the test kit as a person and as an acting service, in `samples/` with `// docs:start` regions and tests
- [ ] T097 [P] Docs samples, Java: the same, in `samples/shopping-cart-java`
- [ ] T098 [P] Docs samples, Kotlin: the same, in `sdks/kotlin/samples`
- [ ] T099 [P] Docs samples, Python: the same without the answers-for-its-caller mark, in `sdks/python/examples`
- [ ] T100 [P] Docs samples, TypeScript: the same, in `sdks/typescript/examples`
- [ ] T101 [P] Docs samples, Rust: the same, in `sdks/rust/examples`
- [ ] T102 [P] Docs samples, Go: the same, in `sdks/go/examples`
- [ ] T103 Write `docs/build/acting-for-a-person.md` (all seven languages; the answers-for-its-caller mark and gRPC under `<!-- languages: scala, java, kotlin; … -->` with their limitations) and `docs/platform/acting-for-people.md`; add both to `mkdocs.yml` and to a skill's `pages:` in `tools/docs/skill/`
- [ ] T104 Change the pages R24 lists (`docs/build/{http-endpoints,openapi,calling-services,testing,local-projects}.md`, `docs/platform/{identity,organizations,cross-project-access}.md`, `docs/concepts/tenancy-and-access.md`, `docs/operate/{status-and-history,console}.md`, each `docs/reference/*-sdk.md`, `service-descriptor.md`, `glossary.md`, `sidecar-protocol.md`), a hand-written section for every new route in `docs/reference/control-plane-api.md`, and `docs/reference/limitations.md` (per-project roles and "issues none" reworded; the three new limitations)
- [ ] T105 `just docs-reference`, `just docs-sync` (check `git status` first), `just docs`; `ControlPlaneRoutesReferenceSuite`, `CliReferenceSuite`, `DocumentationDescriptorsSuite` green
- [ ] T106 [P] Rule files: `.claude/rules/control-plane.md` (leaves, the index, the reads table, members of named projects), `runtime.md` (platform tokens, the admitter's rules, HEAD, the answer observer), `sidecar.md` (1.25, the desk), `testing.md` (what backs `features/leaves/`), `CLAUDE.md` (the removed module hosting and `ankka.conformance.shape` it still mentions)
- [ ] T107 `just features`, `sbt scalafmtCheckAll`, `sbt -Dankka.cluster.tests=off test` under `caffeinate -i`, each SDK's full command from `CLAUDE.md`, `just test-console`; read what each run says it ran

---

## Requirements and the tasks that hold them

| Requirement | Tasks |
|---|---|
| FR-001 to FR-009, FR-045 (asking and giving) | T024–T027, T029, T031, T034–T036, T058–T061 |
| FR-010 to FR-015 (the token, the control plane) | T028–T030, T032, T033 |
| FR-016 to FR-022, FR-047, FR-048 (routes, languages, the client) | T010–T014, T017–T021, T037–T050 |
| FR-023 to FR-027 (ending) | T051–T057, T032, T087 (FR-027's limit) |
| FR-028 to FR-031 (the record) | T022, T062–T066 |
| FR-032 to FR-034 (declaring, refusing) | T007, T067–T073, T094 |
| FR-035, FR-036 (laptop, test kits) | T020, T039, T045–T049, T074–T079 |
| FR-037, FR-038, FR-044 (marks) | T010, T019, T043–T048, T080–T082 |
| FR-039 (may read) | T089, T090 |
| FR-040 (status since) | T091, T092 |
| FR-041 to FR-043 (members of named projects) | T083–T088 |
| FR-046 (HEAD) | T015, T016, T042, T093 |
| SC-001 | T033 · SC-002, SC-003, SC-004 | T032, T055 · SC-005, SC-006 | T032 · SC-007 | T042–T050 · SC-008 | T065 · SC-009 | T078, T103 · SC-010 | T072, T094 · SC-011 | T085 · SC-012 | T081 · SC-013 | T091 |

## Dependencies & Execution Order

- **Phase 1** first; T001–T005 may change a decision in `research.md`, and a changed decision
  stops the build to ask (below).
- **Phase 2** blocks every story. Within it: T010 → T012 → T014 → T018; T016 after T015; the
  rest in parallel.
- **US1** (Phase 3) needs Phase 2. **US3, US4, US5, US6** need US1. **US2** needs Phase 2 and
  T029 only for the contract suite (T037); its language tasks T043–T048 are parallel after T041
  and T042.
- **US7** needs T037 and T049. **US8** needs T010. **US9**, **US11**, **US12** need only
  Phases 1 and 2 (US12 only T016). **US10** needs US9 for one scenario (a member limited to
  other projects).
- **Phase 15** last; T096–T102 are parallel and precede T103.

## Parallel Example: User Story 2

```text
After T041 and T042:
  T043 Java · T044 Kotlin · T045 Python · T046 TypeScript · T047 Go · T048 Rust
each ends in its own conformance run and touches only its SDK's tree.
```

## Implementation Strategy

**MVP**: Phases 1 to 3. A service asks by certificate, a person gives from the console or the
command line, and the service reads the control plane as that person and no further.

**Then**, each a complete increment: US2 (routes and languages), US3 and US4 (ending; the code),
US5 (the record), US6 (refusing), US7 (laptop and kits); US8 to US12 in any order.

**What stops the build to ask**: a verify-first finding that contradicts a decision in
`research.md` (above all T001: a GET that changes something for a principal with no verified
email; T003: no place to count before the answer is written; T004: no way for the console
component to tell the control plane its address); a control plane route found in T032 or T085
whose answer under a leave or to a limited member is not decided by contracts/control-plane.md;
a change the protocol needs beyond contracts/protocol.md; anything that would put a variable on
every service's pod.

## Notes

- A new test switch is forwarded in `Test / javaOptions`; none is planned.
- Every suite binds port 0. Every `eventually` waits for the thing it asserts.
- `ranElsewhere` and `ranOutside` are `lazy val`s or `def`s, and a name in them that no suite
  holds fails the suite: keep them true.
- No secret, code or token in an event; `EventCompatibilitySuite` asserts it.
- Commit after each task or group, with `feat(073): …`, `test(073): …` or `docs(073): …`.
