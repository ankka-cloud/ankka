# Tasks: A leave that allows changes at the services it names

**Input**: Design documents from `/specs/074-changing-for-a-person/`

**Prerequisites**: [plan.md](./plan.md), [spec.md](./spec.md), [research.md](./research.md),
[data-model.md](./data-model.md), [contracts/](./contracts/), [quickstart.md](./quickstart.md)

**Tests**: included, and first. Each acceptance scenario ends as a test that fails without the
feature; research's *Verify first, gathered* list turns each assumed fact into a finding before
code relies on it. R15 says where each feature file is run. A "case" is a `test(...)` in the named
suite, named for the scenario or the rule it holds. "Red cases" are written and seen failing
before the task that makes them green.

## Format: `[ID] [P?] [Story] Description`

- **[P]**: can run in parallel: different files, no dependency on an incomplete task
- **[Story]**: US1 (changes at a named service, and nowhere else), US2 (the mark, in every
  language), US3 (what a person sees), US4 (ends sooner), US5 (refusing and keeping read-only),
  US6 (the record), US7 (a service not upgraded), US8 (a laptop and a test)

Paths are repository-relative. Abbreviations: `API`/`APIT` =
`controlplane-api/src/{main,test}/scala/ankka/controlplane/api`; `CP`/`CPT` =
`controlplane/src/{main,test}/scala/ankka/controlplane`; `HTTP`/`HTTPT` =
`modules/http/src/{main,test}/scala/ankka/http`; `GRPC`/`GRPCT` =
`modules/grpc/src/{main,test}/scala/ankka/grpc`; `SDK` = `modules/sdk/src/main/scala/ankka/sdk`;
`RT`/`RTT` = `modules/runtime/src/{main,test}/scala/ankka/runtime`; `TK`/`TKT` =
`modules/testkit/src/{main,test}/scala/ankka/testkit`; `SC`/`SCT` =
`sidecar/src/{main,test}/scala/ankka/sidecar`; `PROTO` =
`protocol/src/main/protobuf/ankka/protocol/v1`; `CRD` = `crd/src/main/scala/ankka/crd`;
`OP`/`OPT` = `operator/src/{main,test}/scala/ankka/operator`; `CLI`/`CLIT` =
`cli/src/{main,test}/scala/ankka/cli`; `KUST` = `kustomization`; `CON` = `console/package/src`;
`FEAT` = `features`. "R*n*" is a section of `research.md`; a contract is named by its file under
`contracts/`; "073" is `specs/073-acting-for-a-person`.

Work in the worktree of branch `074-changing-for-a-person`. Every `sbt` command takes
`-Dankka.cluster.tests=off` unless the task names the k3s suite, which is run with
`gh workflow run cluster --ref 074-changing-for-a-person -f suite=LeavesClusterFeatures` or
locally under `caffeinate -i`. Run sbt on JDK 21.

---

## Phase 1: Setup: verify first, then the words and the wire

- [X] T001 Verify-first 1, 2, 4, 7 (research): read where the control plane's own workload identity is known (`CP/ControlPlane.scala`, `HTTP/Caller.scala`), where a service learns its project and name (`HTTP/GrantsFile.scala`, `modules/core/src/main/scala/ankka/core/PlatformVariables.scala` `ServiceName`, `CLI/local/LocalPlan.scala`, `TK/AnkkaTestKit.scala`), and whether every service's pod is given the control plane's address and may reach it (`OP/`, `KUST/components`); write each finding, and the fallback taken where it is not so, under a new `## Verified during implementation` in `specs/074-changing-for-a-person/research.md`
- [X] T002 [P] Verify-first 3, 5, 8: read how the SDK's acting client decides to take a new token (`RT/leaves/ControlPlaneLeaves.scala` and each of `sdks/{python,typescript,go,rust}`), what a stopping `HttpServer` can still do before it unbinds (`HTTP/HttpServer.scala`, `.claude/rules/runtime.md` shutdown order), and where gRPC's close status is seen (`GRPC/Binding.scala`); write the findings in `research.md` under the same heading
- [X] T003 [P] Verify-first 6: find whether the cluster suites can deploy a released sample image (`CPT/` cluster fixtures, `build.sbt` `sampleImageForClusterTests`, the registry the `0.23.0` shopping cart image is published to); write in `research.md` whether `LeavesClusterFeatures` deploys it or the two older-release scenarios name `OlderReleaseActingSuite` alone
- [X] T004 In `API/Leaves.scala`: `LeaveTerms.services: Vector[ServiceName] = Vector.empty`, `LeaveTerms.Change`, and `problems` as R1 (every refusal's words from contracts/control-plane.md); `services` on `LeaveAsked`, `LeaveView` and `LeaveOutcome`; `LeaveEnded.of: Option[String] = None`; `LeaveChangeCounts`, `ServiceChanges`, `ChangeReport`, `OrganizationChanging` with codecs in `Wire`; cases in `APIT/DescriptorSuite.scala` or the suite that holds `LeaveTerms` today for each refusal, that a service named twice is kept once, that each new field is omitted at its default, and that a `0.23.0` `LeaveView` and `LeaveEnded` still decode; samples in `APIT/ControlPlaneFixturesSuite.scala`
- [X] T005 [P] Protocol 1.26 (contracts/protocol.md): `AskLeaveRequest.services = 6`, `ServiceRef`, `allows` and `services` on `LeaveStanding`, the call `LeaveChanges` and its messages in `PROTO/client.proto`; `Acting.services = 6` in `PROTO/endpoint.proto`; `Route.changes_for_person = 11`, `Endpoint.changes_for_person = 8` in `PROTO/discovery.proto`; `Protocol.version` 1.26 in `API/Compatibility.scala` and `WireProtocol.Version` in `RT/remote/Conversation.scala`; `protocol/README.md` with its history line; `CompatibilitySuite` and `ProtocolSuite` updated
- [X] T006 [P] Add `ANKKA_CHANGING_FOR_PEOPLE` and `ANKKA_CHANGE_LEAVE_BOUND` to `PlatformOnly` in `modules/core/src/main/scala/ankka/core/PlatformVariables.scala`, with cases in `PlatformVariablesSuite` that a descriptor setting either is refused and that `PlatformDeclarationSuite` still finds one copy

---

## Phase 2: Foundational: what a runtime does with a token under a leave that allows changes

**⚠️ Blocks every story.** Everything here is proven with tokens the tests sign themselves; no
control plane code is needed.

- [X] T007 Cases in a new `HTTPT/OlderReleaseActingSuite.scala` (R4): the body of `ActingRules.check` as released in `0.23.0`, copied verbatim into the suite as a private function with a comment naming the tag, given a principal whose `allows` is `change` for every `RouteFacts` (reads or not, refuses acting or not) and every standing; each must be refused. The suite never calls the branch's `ActingRules`. Seen green at once (it is the released behaviour); break the copied line once to see it red, and restore it
- [X] T008 Red cases in `HTTPT/ActingRulesSuite.scala` (create if the rules are tested elsewhere today, moving nothing): a table generated over `allows` (`read`, `change`, an unknown word) × route (reads, marked as changing, neither, socket) × refuses acting × named (this service among the leave's, not among them, own name unknown) × standing (admitted, refuses acting, refuses changes, the control plane), asserting the answer and the words of contracts/runtime.md for every row; a case that `allows` and `services` are read from the `VerifiedLeave` when the principal says otherwise; a case that every `read` row answers as it did before this feature; a case that an acting service that the leave names is served its own marked route; a case that a standing whose `changesRefused` goes back to `false` opens again
- [X] T009 Make T008 green in `HTTP/ActingRules.scala`: `RouteFacts.changesForPerson`; `ActingStanding.self`, `changesRefused`, `controlPlane`; the six rules of R5 in order ("not named" before every rule that reads the route or the organization); the last line for an unknown word kept; `HTTP/HttpEndpoint.scala` `Acting.services`, `Acting.Change`, `allowsChanges`
- [X] T010 [P] Red then green in `HTTPT/LeaveTokensSuite.scala` and `HTTP/{PlatformTokens,LeaveTokens}.scala` (contracts/token.md): the claim `ankka_leave.services` read into `VerifiedLeave` and `Acting`; a `change` token with no services, an empty list or an entry not shaped `<project>/<service>` proves no leave; a `read` token is read as before
- [X] T011 [P] Red then green in `HTTPT/ActingFileSuite.scala` and `HTTP/ActingFile.scala`: `changesRefused` read, a missing key `false`, a `0.23.0` file read unchanged; the standing's `self` filled from the service's own identity as T001 found it, unknown when either part is missing
- [X] T012 Red cases in a new `HTTPT/RouteMarksSuite.scala`, then the mark (R6) in `HTTP/HttpEndpoint.scala` (`changingForPerson { }`, `changesForPerson` on an endpoint, the field on `Route` and `StreamRoute`), `HTTP/HttpServer.scala` (refusing to start, naming the route and both marks, for `changesForPerson` with `onlyReads` and with `refusesActing`, the endpoint's value counted) and `HTTP/Admission.scala` (the route's fact handed to `ActingRules`); cases that a mark stated for an endpoint applies to every route in it and that a socket route cannot carry it
- [X] T013 [P] The mark on a gRPC method: `GRPC/GrpcEndpoint.scala` (`changingForPerson { unary(…) }`, `DeclaredMethod.changesForPerson`), `GRPC/Admission.scala` and `GRPC/Binding.scala` handing the fact to `ActingRules`, the same refusal at start; cases in `GRPCT/` beside the existing only-reading ones: a marked method is `OK` under a leave that allows changes and names the service, an unmarked one `PERMISSION_DENIED` with the rule's words
- [X] T014 [P] `x-ankka-changes-for-person` in `HTTP/openapi/{Description,Document}.scala`, absent when unmarked; steps for the three Scala scenarios of `FEAT/openapi-documents/marks.feature` this feature added in the suite that runs that file, the two refusals at start naming `RouteMarksSuite` in `ranElsewhere`
- [X] T015 `TK/AnkkaTestKit.scala`: `asActing(person, project, service, reference, changesAt = Seq(ServiceRef(…)))`, the kit's server told its own project (`local`) and name, both overridable (R12); cases in `TKT/` that a marked route is run when `changesAt` names the service under test, refused with `the leave does not name this service` when it names another, and that an unmarked route never runs
- [X] T016 Sidecar (contracts/protocol.md): `SC/Discovery.scala` reads `changes_for_person` on a route and an endpoint and refuses the two contradictions in the words `HttpServer` uses; `SC/RemoteEndpoint.scala` hands `Acting.services` and `allows` to the process; red-then-green cases in `SCT/` beside the 1.25 discovery cases, with `ProcessDouble` declaring a marked route

**Checkpoint**: `sbt 'http/test' 'grpc/test' 'testkit/testOnly *Acting*' 'sidecar/testOnly *Discovery*'` green; the rule table has no row that opens anything but "named, and reads or marked".

---

## Phase 3: User Story 1: a service changes something at a named service, and nowhere else (P1) 🎯 MVP

**Goal**: ask naming services, give, take a one-minute token, be served a marked route at a named
service and refused everywhere else, the control plane included.

**Independent test**: `sbt 'controlPlane/testOnly *LeaveChangingFeatures *LeaveEndpointSuite *LeaveEntitySuite'`.

- [X] T017 [US1] `CPT/leaves/LeavesHarness.scala` and `LeaveSteps.scala`: a named service with authenticated routes (marked, unmarked, GET, marked only reading, refusing acting) served by an `HttpServer` at port 0 that verifies the harness's own signer, with its own name set; steps for "a leave that allows changes at {service} of {project}"; a new `CPT/leaves/LeaveChangingFeatures.scala` running `FEAT/leaves/changing.feature`, every scenario red, with `ranElsewhere` naming `LeavesClusterFeatures` for the gRPC, socket and MCP scenario and, per T003, `OlderReleaseActingSuite` or `LeavesClusterFeatures` for the two older-release scenarios
- [X] T018 [US1] Red cases in `CPT/leaves/LeaveEndpointSuite.scala` for every new refusal of `POST /leaves` in contracts/control-plane.md, and that the answer for a named service that exists equals the answer for one that does not, byte for byte apart from the code
- [X] T019 [US1] `CP/leaves/LeaveEndpoint.scala`: accept `change` under `LeaveTerms.problems`; refuse the control plane's own identity (and the gateway's and the operator's) in `services` as T001 found it (R2); no existence check; `CP/leaves/Leave.scala` and `LeaveRows.scala` carry `services`; `CPT/EventCompatibilitySuite.scala` gains a `0.23.0` `LeaveAsked` read as read only with no services
- [X] T020 [US1] `CP/leaves/LeaveSigner.scala`: the `services` claim under `change`; `lifetime(terms)` one minute for `change`, five for `read` (R3); cases in the signer's suite for both, and that a token of each kind is verified by `HTTP/LeaveTokens`
- [X] T021 [US1] `CP/leaves/LeaveIndex.scala` carries `services`; `CP/ControlPlane.scala` gives the control plane's `ActingSource` `controlPlane = true`; cases in `CPT/leaves/LeaveUsingFeatures.scala`'s harness or `CPT/AuthorizationMatrixSuite.scala` that a principal whose leave allows changes is answered 403 with R2's words on a GET, a POST and a `/leaves` route, and that `leave_reads` gains no row
- [X] T022 [US1] `FEAT/leaves/giving.feature`: steps in `CPT/leaves/LeaveGivingFeatures.scala` for the changed scenario "a leave that allows changes and names no service cannot be asked for" and "the service learns that a leave that allows changes was given, by whom, and its bound" (`GET /leaves/requests/{code}` gains `allows`, `services`)
- [X] T023 [US1] Make `LeaveChangingFeatures` green for every scenario it runs itself; run `just features`

**Checkpoint**: US1 is demonstrable offline: a marked POST is served under the leave and the same token is refused at an unmarked POST, at a service not named and on the control plane.

---

## Phase 4: User Story 2: a route's author says a route may be used to change something for a person (P2)

**Goal**: the mark, reading `allowsChanges`, asking with named services and calling, in all seven
languages; the mark in the document where there is one.

**Independent test**: `sbt 'sidecar/testOnly *ConformanceSuite *LeaveLanguagesFeatures'` and each SDK's conformance run.

- [X] T024 [US2] `SDK/Leaves.scala`: `LeaveTerms.changing(services, reference, lasts)`, `LeaveOutcome.Given.allows` and `.services`, `acting(leave).controlPlane` and the sidecar's `ControlPlaneRead` failing under `change` before any request is made; `RT/leaves/ControlPlaneLeaves.scala` sends and reads them; `SC/{ClientLogic,ClientService}.scala` carry `services` on `AskLeave` and `LeaveStanding`; cases in `RTT/` and `SCT/leaves/ClientLeavesSuite.scala`
- [X] T025 [US2] Conformance cases in `SCT/` `ConformanceSuite` (contracts/sdks.md): `http.change-opens-marked`, `http.change-refuses-unmarked`, `http.change-refuses-unnamed`, `http.change-opens-get-when-named`, `http.read-only-refuses-marked`, `http.acting-allows-changes`, `leave.ask-change-and-call`; the Scala reference's `/private` endpoint gains one marked and one unmarked POST; `SCT/leaves/LeaveLanguagesFeatures.scala` gains steps for the three new outlines of `FEAT/leaves/languages.feature`, rows for other languages naming the conformance cases in `ranElsewhere`
- [X] T026 [P] [US2] Java: `@ChangesForPerson` (method and class), `Acting.allowsChanges()` and `services()`, `LeaveTerms.changing`, in `modules/sdk-java`; the facade's mapping to the Scala declarations and `SurfaceParitySuite`; the Java reference service's routes; `samples/shopping-cart-java` OpenAPI feature rows (`OpenApiJavaFeatures`) for the marked route; `conformance-java` run green
- [X] T027 [P] [US2] Kotlin: the annotation and `changingForPerson { }` in `routes { }`, `allowsChanges`, `LeaveTerms.changing` in `sdks/kotlin`; its reference routes, its OpenAPI row, its conformance run
- [X] T028 [P] [US2] Python (`sdks/python`): `changes_for_person=True` on a route and a class, the discovery field, the 1.26 gates (`CHANGING_SINCE`), `Acting.services` and `allows_changes`, `leaves.ask(changes_at=…)`, the outcome's `allows` and `services`; proto copies refreshed; `examples/shopping_cart/conformance.py` routes; `uv run pytest -q && uv run mypy && uv run conformance`
- [X] T029 [P] [US2] TypeScript (`sdks/typescript`): `RouteOptions.changesForPerson` and the static, discovery, the gates, `acting.allowsChanges` and `services`, `leaves.ask({ changesAt })`; proto refreshed; `examples/shopping-cart/conformance.ts`; `npm run typecheck && npm test && npm run conformance`
- [X] T030 [P] [US2] Go (`sdks/go`): `.ChangesForPerson()`, `EndpointChangesForPerson()`, the gates, `Acting.Services` and `AllowsChanges()`, `LeaveTerms.ChangesAt`; committed stubs regenerated; `examples/shopping-cart/conformance`; `go vet ./... && go test ./...` and the conformance run
- [X] T031 [P] [US2] Rust (`sdks/rust`): `.changing_for_person()`, the gates, `acting.services()` and `allows_changes()`, `LeaveTerms::changing`; the example's routes; `cargo test --workspace` and `./conformance.sh`
- [X] T032 [US2] The OpenAPI outline "a route marked as changing for a person says so in the document in every language that has one" green for scala, java and kotlin in the suites that run `FEAT/openapi-documents/marks.feature`

**Checkpoint**: the seven conformance runs pass the new cases; an SDK asked to declare the mark to a 1.25 runtime refuses, naming 1.26.

---

## Phase 5: User Story 3: a person sees that a leave allows changes, and where (P3)

**Goal**: the console and the command line say "changes" and name each service, before the answer and in the list.

**Independent test**: `sbt 'cli/testOnly *LeavesCommandSuite *OutputSuite'`, `just test-console`.

- [X] T033 [US3] `GET /leaves/answer/{code}` and `GET /leaves` carry `services` (`CP/leaves/LeaveEndpoint.scala`); steps in `LeaveGivingFeatures` and `LeaveEndingFeatures` for the three "shown" scenarios, asserting the words of R13 through the command line's own rendering functions
- [X] T034 [P] [US3] `CLI/LeavesCommand.scala` and `CLI/Output.scala`: `allowed` for `change` ("changes at <service> of <project>", one line per service), ALLOWS `changes` and the column `AT` in the list, an unknown word printed as sent with "this version does not know what that allows"; `-o json` carries `services`; cases in `CLIT/` for each, and that a read-only leave prints exactly as before
- [X] T035 [P] [US3] Console: `CON/routes/leaves.answer.tsx` shows a leave that allows changes under its own heading with the services as a list and a treatment not carried by colour alone; `CON/routes/leaves.tsx` gains "Changes at"; `CON/client` types; fakes in `CON/testing`; Playwright cases in `console/e2e/tests/leaves.spec.ts` that the request names each service, never says "changes nothing", and that the read-only request is unchanged

---

## Phase 6: User Story 4: a leave that allows changes ends sooner, and its tokens with it (P4)

**Goal**: the bound of its own; a token dead within two minutes of the end.

**Independent test**: `sbt 'controlPlane/testOnly *LeaveEndingFeatures *LeaveSettingsSuite'`.

- [X] T036 [US4] Red then green in `CPT/leaves/LeaveSettingsSuite.scala` and `CP/leaves/LeaveSettings.scala` (R9): `ankka.controlplane.leaves.change-bound` / `ANKKA_CHANGE_LEAVE_BOUND`, default one hour or the leave bound when that is shorter, refusing to start when set longer, naming both variables and values; `reference.conf`
- [X] T037 [US4] `CP/leaves/LeaveEndpoint.scala` applies the change bound to `change` (refusal `a leave that allows changes lasts at most <bound>`; no length = the bound; a standing leave keeps its bound); steps in `CPT/leaves/LeaveEndingFeatures.scala` for the seven scenarios this story added to `FEAT/leaves/ending.feature`, the harness's clock moved for "1 minute" and "120 seconds", "the installation does not start" naming `LeaveSettingsSuite` in `ranElsewhere`
- [X] T038 [US4] A case in `HTTPT/` (the suite that holds R9 of 073, a stream ended with its token) that a stream admitted under a one-minute token is ended at its `exp`; a case in `RTT/` that the acting client takes a new token when the one it holds is within ten seconds of its end, whatever its life (verify-first 3; fix in `RT/leaves/ControlPlaneLeaves.scala` and each SDK found to assume five minutes in T002)

---

## Phase 7: User Story 5: an operator or an owner refuses leaves that allow changes and keeps read-only ones (P5)

**Goal**: two refusals; read-only leaves untouched; a named service closed within two minutes.

**Independent test**: `sbt 'controlPlane/testOnly *LeaveDeclaringFeatures *OrganizationEntitySuite *LeaveLifecycleSuite'`, `sbt operator/test`.

- [X] T039 [US5] Installation (R7): `ankka.controlplane.leaves.changing` / `ANKKA_CHANGING_FOR_PEOPLE` in `CP/leaves/LeaveSettings.scala`, refused whenever acting for people is; `POST /leaves` with `change` answers 403 naming the variable; the start-up pass in `CP/leaves/LeaveLifecycle.scala` ends every leave that allows changes with `how = refused`, `of = changes`, and no read-only leave; `GET /installation` gains `changingForPeople`, `changeLeaveBound`; red-then-green cases in `LeaveSettingsSuite`, `LeaveLifecycleSuite` and `LeaveEndpointSuite`
- [X] T040 [US5] Organization: `changesRefused`, `ChangeLeavesRefused`, `ChangeLeavesAdmitted`, commands `refuse-change-leaves` and `admit-change-leaves` (owner only) in `CP/domain/{model,events}.scala` and `CP/application/OrganizationEntity.scala`; `MembershipAnswer.changesRefused`; `PUT /organizations/{organizationId}/acting/changes` in `CP/api/OrganizationEndpoint.scala`, in the organization's history; cases in `CPT/` `OrganizationEntitySuite`, `EventCompatibilitySuite`, `AuthorizationMatrixSuite` and the routes reference suite
- [X] T041 [US5] `POST /leaves` with `change` from a service of a refusing organization answers 403 `organization '<id>' refuses leaves that allow changes`; `LeaveLifecycle` ends that organization's services' leaves that allow changes on `ChangeLeavesRefused` and leaves the read-only ones; `POST /leaves/{leaveId}/token` answers 409 `the leave was ended by a refusal of leaves that allow changes`; `LeaveEnd`'s sentence chosen with `of` in `API/Leaves.scala`; cases in `LeaveLifecycleSuite` (wait for the leave to be in the listing first, `.claude/rules/testing.md`)
- [X] T042 [P] [US5] The file (R8): `CRD/AnkkaProject.scala` `ProjectActing.changesRefused`, `KUST/components/crd/ankkaproject.yaml`, `CP/deploy/Projection.scala` `projectSpecOf`, the reprojecting consumer hearing the two new events, `OP/ProjectConfig.scala` rendering it; cases in `CPT/` `GrantRoutesSuite`'s sweep case and `OPT/` `ProjectConfigSuite`
- [X] T043 [P] [US5] Command line and console: `ankka organizations acting admit|refuse <organization> --changes` in `CLI/Main.scala` and `ControlPlaneClient.scala`; the organization page in `CON/routes` gains the second setting, disabled with its reason while acting for people is refused; `console/e2e/parity.ts`; Playwright and `CLIT` cases
- [X] T044 [P] [US5] Kustomize: `changingForPeople` and `changeLeaveBound` in the `ankka-platform` ConfigMap and their replacements onto the control plane in `KUST/overlays/{local,cloud}` and `KUST/components/controlplane`; the overlay suites that read them
- [X] T045 [US5] Steps in `CPT/leaves/LeaveDeclaringFeatures.scala` for the seven scenarios this story added to `FEAT/leaves/declaring.feature`; the two "within 120 seconds" scenarios name `LeavesClusterFeatures` in `ranElsewhere`, and offline cases in `HTTPT/ActingRulesSuite` already hold the rule

---

## Phase 8: User Story 6: what was changed under a leave is on the record (P6)

**Goal**: change counts per named service, read by the acting service and the person; attribution as for any leave.

**Independent test**: `sbt 'http/testOnly *ChangeCountsSuite' 'controlPlane/testOnly *LeaveChangesSuite *LeaveRecordFeatures'`.

- [X] T046 [US6] Red then green: `HTTP/ChangeCounts.scala` and `HTTPT/ChangeCountsSuite.scala` (R10, contracts/runtime.md "Change counts"): counted from `Admission` (a rule's refusal) and the answer path on HTTP, and from `GRPC/Binding.scala` on gRPC, as T002 found the status; cumulative totals with first and last; nothing counted for a read-only leave, a route that reads or a 5xx; an entry dropped ten minutes after its last request once acknowledged; a callback `report: Vector[LeaveTotals] => Boolean` and no dependency added to `http`
- [X] T047 [US6] `RT/leaves/ChangeReporter.scala`: every `ankka.leaves.changes-report-interval` (10 s, `reference.conf`) sends the unacknowledged totals with the instance's random id through the control plane client the runtime already has; a failed report is sent whole next time; one more report on a graceful stop where T002 found it possible; with no control plane address nothing is counted and one line is logged; wired where `ControlPlaneLeaves` is, for an embedded service and the sidecar; cases in `RTT/` with a stand-in control plane on port 0
- [X] T048 [US6] Red then green: `CP/leaves/LeaveChanges.scala` (the table made by code as `LeaveReads` makes its own, and an in-memory twin) and `CPT/leaves/LeaveChangesSuite.scala`: the upsert keeping the greater; for generated sequences of reports from several instances, delivered in any order with repeats and losses, the stored sum equals the sum of each instance's greatest delivered report (R16); rows swept with the leave
- [X] T049 [US6] `POST /leaves/changes` and `GET /leaves/{leaveId}/changes` in `CP/leaves/LeaveEndpoint.scala` (contracts/control-plane.md): an entry is applied only when `LeaveIndex` says the leave names the caller; an ended leave's entry kept ten minutes in `CP/leaves/LeaveIndex.scala`; every named service listed, zeros included; 404 for anyone but the acting service and the person; the bounds of R10 (1,000 entries a report, 600 reports a minute for a service on an instance of the control plane, 100 instance rows for a leave and service with the rest as `other`), each with a case; cases in `LeaveEndpointSuite` and `LeaveIndexSuite`; the route joins `notThroughTheConsole` in `console/e2e/parity.ts`
- [X] T050 [P] [US6] `Leaves.changes(leave)` in `SDK/Leaves.scala` and `RT/leaves/ControlPlaneLeaves.scala`; the call `LeaveChanges` in `SC/`; the conformance case `leave.changes`; each of the seven SDKs' spelling of it (contracts/sdks.md) with a unit case, added in the SDK's own directory
- [X] T051 [P] [US6] `ankka leaves changes <leave> [-o json]` in `CLI/`; the change counts on `CON/routes/leaves.tsx`; `CLIT` and Playwright cases
- [X] T052 [US6] Steps in `CPT/leaves/LeaveRecordFeatures.scala` for the six scenarios this story added to `FEAT/leaves/record.feature`, the harness's named service reporting through a real `ChangeCounts` and the endpoint; the history and audit lines for a leave say "allows changes at …" from its terms (R14) in `CP/` where a leave's line is written today

---

## Phase 9: User Story 7: a service that has not been upgraded opens nothing more (P7)

**Goal**: FR-030 held by something that is not this branch's code.

**Independent test**: `sbt 'http/testOnly *OlderReleaseActingSuite'`; the cluster case.

- [X] T053 [US7] Extend `HTTPT/OlderReleaseActingSuite.scala` (T007) with the token path: a token signed as T020 signs one is read by the released `LeaveTokens.verify` logic (copied beside the rule, with the tag) into an `Acting` whose `allows` is `change`, and the copied rule refuses it on a GET and a POST route, named and not; the two scenarios of `FEAT/leaves/changing.feature` are test names in this suite when T003 found no released image to deploy
- [X] T054 [US7] Where T003 found a released image: a case in `CPT/` `LeavesClusterFeatures` that deploys the `0.23.0` shopping cart beside the branch's, gives a leave that allows changes naming it, and asserts every route of it refuses the token while the branch's named service serves its marked route

---

## Phase 10: User Story 8: a developer has a leave that allows changes on a laptop and in a test (P8)

**Goal**: the desk, `ankka local`, the local console and every kit.

**Independent test**: `sbt 'controlPlane/testOnly *LeaveContractSuite *LocalProjectLeavesSuite' 'cli/testOnly *LocalPlanSuite *LocalCommandSuite'`, each kit's tests.

- [X] T055 [US8] `RT/leaves/LeaveDesk.scala` (R12, contracts/local.md): `change` with `services` under the shape rules, one-minute tokens with the claim, `allows` and `services` on its control routes, `POST /leaves/changes` and `GET /leaves/{leaveId}/changes` from memory; `CPT/leaves/LeaveContractSuite.scala` gains every new route and shape refusal and runs them against the desk and the control plane
- [X] T056 [US8] `CLI/local/{LocalPlan,LocalLeaves}.scala`: every service started knows its project and name as T001 found; `ankka local leaves list|give` print R13's words; the local console's "Leaves" panel shows `allows` and the services (`CLI/console/{ConsoleServer,LocalSource}.scala` and `cli/src/main/resources/console/`, with a case in the console server's suite); cases in `CLIT/` `LocalPlanSuite`, `LocalCommandSuite` and `CPT/leaves/LocalProjectLeavesSuite.scala` for the first two scenarios this story added to `FEAT/leaves/local.feature`
- [X] T057 [P] [US8] Java and Kotlin kits: `asActing(…, changesAt)` overloads in `modules/testkit-java` and `sdks/kotlin`, the kit's own name; `testKit.leaves` gives, declines and ends a leave that allows changes; a case each
- [X] T058 [P] [US8] Python, TypeScript, Go and Rust kits (contracts/sdks.md "Test kits"): the unit kit's principal with `allows = "change"` and services, the integration helpers' `changes_at`, each kit's server knowing its own name; a case each that a marked route runs when the service under test is named and is refused when another is; `kit.leaves` gives, declines and ends a leave that allows changes
- [X] T059 [US8] Steps for the three test kit scenarios of `FEAT/leaves/local.feature` in the suite that runs that file, rows for other languages naming each kit's case in `ranElsewhere`

---

## Phase 11: The cluster suite

- [X] T060 `CPT/` `LeavesClusterFeatures`: the scenarios the offline suites name: the gRPC, socket and MCP scenario of `changing.feature`; the two "within 120 seconds" scenarios of `declaring.feature`, each asserting the read-only leave or the person's own token is still served; one scripted run of changes whose counts equal the script within sixty seconds (SC-006); `.github/cluster-suites.py` `SHARDS` updated if the file's scenarios are grouped there; run with `gh workflow run cluster --ref 074-changing-for-a-person -f suite=LeavesClusterFeatures`

---

## Phase 12: Documentation, samples and rule files

Samples first, each in its SDK's tested examples, then the page that includes them. Three new
regions on `docs/build/acting-for-a-person.md`: `acting-changes` (ask naming a service, call it),
`acting-changing-mark` (the mark, and a handler reading that the leave allows changes),
`acting-changes-kit` (a test of a marked and an unmarked route).

- [X] T061 [P] Scala samples: the three regions in `samples/shopping-cart/src/main/scala/shoppingcart/api/{AssistantEndpoint,CustomerOrdersEndpoint}.scala` and `samples/shopping-cart/src/test/scala/shoppingcart/ActingSuite.scala`
- [X] T062 [P] Java samples: the three regions in `samples/shopping-cart-java/src/test/java/shoppingcart/javasdk/{AssistantEndpoint,CustomerOrdersEndpoint,ActingChecks}.java`
- [X] T063 [P] Kotlin samples: the three regions in `sdks/kotlin/samples/shopping-cart/src/test/kotlin/shoppingcart/kotlin/samples/{Acting.kt,ActingSamplesTest.kt}`
- [X] T064 [P] Python samples: the three regions in `sdks/python/examples/shopping_cart/{acting.py,test_acting.py}`
- [X] T065 [P] TypeScript samples: the three regions in `sdks/typescript/examples/shopping-cart/{acting.ts,acting.test.ts}`
- [X] T066 [P] Go samples: the three regions in `sdks/go/examples/shopping-cart/samples/{acting.go,acting_slow_test.go}`
- [X] T067 [P] Rust samples: the three regions in `sdks/rust/examples/shopping-cart/{src/acting.rs,tests/acting.rs}`
- [X] T068 `docs/build/acting-for-a-person.md`: a section "A leave that allows changes" with the three regions in seven tabs, what the leave opens and what it does not, the one-minute token, and the counts; `docs/build/openapi.md` gains the extension with `<!-- languages: scala, java, kotlin; … -->` as its other marks have; `docs/build/grpc-endpoints.md` gains the method mark for the languages that have gRPC endpoints
- [X] T069 [P] `docs/platform/acting-for-people.md` (what a person is shown, the two refusals, the bound, the two minutes, the change counts and what they cannot do), `docs/platform/organizations.md`, `docs/operate/console.md`; the two settings where the installation's settings are listed; `docs/deploy/upgrading.md` (control plane and operator first; a service of the release before refuses the token)
- [X] T070 [P] Reference: `just docs-reference` for the command line and the control plane's routes; `docs/reference/sidecar-protocol.md` (1.26); each `docs/reference/<language>-sdk.md`; `docs/reference/limitations.md` gains: nothing on the control plane changes under a leave, sockets and MCP tools cannot be marked, counts not yet reported are lost with an instance that stops without warning, a release before this one refuses the token
- [X] T071 [P] The skill pages under `tools/docs/skill/` for endpoints and the platform gain the mark and the leave; `just docs-sync`
- [X] T072 [P] Rule files: `.claude/rules/control-plane.md`, `runtime.md`, `sidecar.md`, each `sdk-*.md` and `testing.md` gain what R15 and the verify-first findings say a later change must know (the frozen older rule and why it calls nothing of the branch; `LeaveEnd` gains no word; the kit's own name)
- [ ] T073 `just docs`, `just features`, `sbt scalafmtCheckAll`, `python3 .github/ci-coverage.py`, `sbt -Dankka.cluster.tests=off test`; walk `specs/074-changing-for-a-person/quickstart.md` on a laptop and record under `## Verified during implementation` what each step showed

---

## Dependencies

- Phase 1 → Phase 2 → everything. T004 and T005 block every later phase; T001 to T003 block the tasks that name them.
- US1 (Phase 3) needs Phase 2 only. US2 needs T016 and T024; its language tasks (T026 to T031) are independent of each other.
- US3 needs T019. US4 needs T019 and T020. US5 needs T019; T042 is independent of T040's routes once the event exists.
- US6 needs US1 (a marked route served under a leave) and T021's index. US7 needs T020 for its token. US8 needs T019's shape rules (shared through `LeaveTerms`) and T046 for the desk's counts.
- Phase 11 needs US1, US5, US6 and, where T003 allows, US7. Phase 12's samples need each language's task in Phase 4, 8 and 10.

## Parallel examples

- After T009: T010, T011, T013, T014 together.
- After T025: T026, T027, T028, T029, T030, T031 together, one per SDK.
- In US5: T042, T043, T044 together after T040.
- Phase 12: T061 to T067 together; then T068; T069 to T072 together.

## Implementation strategy

MVP is Phases 1 to 3: a leave that allows changes can be asked for, given and used at a Scala
service's marked route, and is refused everywhere else, offline. Then US2 makes it true in every
language, US3 to US5 make it safe to ship switched on (what a person sees, the shorter end, the
refusals), US6 puts it on the record, US7 holds the older release, US8 puts it on a laptop. The
cluster suite and the documentation close it.
