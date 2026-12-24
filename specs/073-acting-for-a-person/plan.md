# Implementation Plan: A service acts for a person, on that person's leave

**Branch**: `073-acting-for-a-person` | **Date**: 2026-12-24 | **Spec**: [spec.md](spec.md)

**Input**: Feature specification from `/specs/073-acting-for-a-person/spec.md`, clarified
2026-12-24 (twelve answers, two of them asked while planning).

## Summary

A service that declares `actsForPeople` asks the control plane, as itself (its client
certificate), for a **leave**; a person signed in to the console or the command line is shown the
terms and gives or declines it. The leave is one event sourced entity, keyed by the digest of its
code, from asked to ended. The service then takes, whenever it needs one, a five-minute **token**
the control plane signs with the keys it already signs machine tokens with: its subject is the
person, and RFC 8693's `act` names the service. Nothing is made in the installation's issuer.

The control plane admits the token through a per-node index of leaves, as it admits a deploy
token, with the person's membership as it is at that request, never as a platform administrator,
only within the organizations the leave reaches and only where the organization admits acting
for people. Every service's runtime verifies it with the platform keys it already holds, `Oidc`
turns it into a principal that carries the **acting service**, and the admitter enforces the
rest in one place: a read-only leave opens a GET route (by GET or by HEAD, which the router now
answers for every GET route) and a route or gRPC method marked as only reading, and nothing
else; a route may refuse acting services; a stream ends with its token. Reads on the control
plane are counted per leave by one atomic statement per read.

Alongside: two route marks (one enforced, both in the OpenAPI document), a route that says
whether a person may read a project, a service's status that says since when, and members of
named projects. Every SDK gains the acting service on a principal, the marks, a `Leaves` client
(six new calls, protocol 1.25) and test kit helpers; a `LeaveDesk` stands in for the control
plane in tests, behind a sidecar and in `ankka local up`.

## Technical Context

**Language/Version**: Scala 3 on JDK 21 (control plane, runtime, http, auth-oidc, grpc, sidecar,
operator, CLI, testkit); Java 21 and Kotlin (their SDKs); Python, TypeScript on Node 24, Go, Rust
(their SDKs); TypeScript and React 19 (the console). No new library anywhere: `http` stays
JDK-only for token verification, nimbus stays in `auth-oidc`.

**Primary Dependencies**: `controlplane-api` (wire types, descriptor field), `controlplane`
(the leave entity, index, endpoint, authorization, reads, settings), `http` (platform tokens,
the admitter's rules, route marks, HEAD, the answer observer, the acting file), `auth-oidc`
(the principal), `grpc` (its admission), `runtime` and `sdk` (`Leaves`, attribution, `LeaveDesk`),
`protocol` and `sidecar` (1.25), `crd` and `operator` (`acting.json`), `cli` (leaves, members,
local), `console`, the seven SDKs, kustomize.

**Storage**: the control plane's journal (one new entity, additive fields on organization and
service events), one view (`LeaveRows`), one table made by code (`leave_reads`). No DDL file.
One new key in the `ankka-project` ConfigMap; one optional field on `AnkkaProject.spec`.

**Testing**: munit: entity and endpoint suites; offline `GherkinSuite`s per feature file over a
`LeavesHarness`; `LeaveRoutesFeatures` and conformance cases in `sidecar`; `LeaveContractSuite`
against the control plane and the desk; one k3s suite, `LeavesClusterFeatures`; each SDK's own
tests and conformance run; Playwright for the console; `just features`, `just docs`.

**Target Platform**: Kubernetes (k3s in tests, kind locally); a developer's machine with Docker.

**Project Type**: platform (control plane, runtime, protocol, operator, CLI, console, seven
SDKs, docs).

**Languages reached**: every one of Scala, Java, Kotlin, Python, TypeScript, Rust and Go, for the
acting service on a principal, refusing acting services, the only-reads mark, HEAD, the `Leaves`
client and the test kit helpers. Two things reach fewer, each for a limitation that already
exists and is named in `docs/reference/limitations.md`: the answers-for-its-caller mark and both
marks' appearance in an OpenAPI document (Scala, Java, Kotlin: only they have documents), and a
gRPC method marked as only reading (Scala, Java, Kotlin: a process cannot declare a gRPC
endpoint).

**Performance Goals**: SC-002 (first read within five seconds of the leave being given); SC-003
(no token admitted more than five minutes after its leave ended; a new one refused at once);
SC-008 (counts current within ten seconds; by R10 they are current before the read is answered);
SC-010 (an organization's refusal on its services' routes within two minutes).

**Constraints**: nothing made in the installation's issuer; no secret, code or token in the
journal; no variable added to a service's pod and nothing rolled by declaring or refusing;
`Acl.Authenticate` does no I/O; a service built before this release challenges the token; every
new wire field defaulted and every new entity command a new wire name; every new test switch
forwarded in `Test / javaOptions`.

**Scale/Scope**: one entity, one index, one view, one table, one endpoint (nine routes) and six
more routes on existing endpoints; four settings; one descriptor field; one CRD field; one
protocol minor with six calls and five fields; two enforced route marks and one described; three
CLI command groups; four console pages; two docs pages and about twenty changed; 112 scenarios
in thirteen feature files.

## Constitution Check

*GATE: Must pass before Phase 0 research. Re-check after Phase 1 design.*

`.specify/memory/constitution.md` is the unfilled template. The repository's standing rules
(`CLAUDE.md`, `.claude/rules/control-plane.md`, `runtime.md`, `sidecar.md`, `kubernetes.md`,
`console.md`, `testing.md`, `models.md`, `docs.md`) are the gates:

| Gate | Pre-research | Post-design |
|---|---|---|
| Keycloak authenticates, the control plane authorizes; no admin credential for the issuer | pass by intent | pass: the control plane signs with its own keys; nothing is made in the realm (R1, R12) |
| Cross-entity checks live in endpoints, never handlers | pass | pass: asking and giving are checked in `LeaveEndpoint` (R3) |
| `Acl.Authenticate` is synchronous and does no I/O; what every node must know is a `RuntimeExtension` with a write-through | pass | pass: `LeaveIndex` (R4); issuing asks the entity outside the ACL (R5) |
| No secret value in the control plane's journal | pass | pass: the entity is keyed by the code's digest; tokens are never stored (R2); `EventCompatibilitySuite` asserts it |
| A wire name is a versioning boundary; new fields default | pass | pass: new commands have new names (R2, R8, R17); R23 |
| Module direction: `http` gains no dependency; nimbus only in `auth-oidc`; `testkit` cannot see `auth-oidc` | pass | pass: verification is JDK-only in `http` (R6); the kit's principal is a header, not a token (R20) |
| The operator depends on `crd` only; platform variables said once | pass | pass: one optional CRD field, rendered into the project ConfigMap (R8); names in `PlatformVariables` (R14) |
| A project's resource is written whole, from one function | n/a | pass: `Projection.projectSpecOf` gains `acting`; `GrantRoutesSuite`'s sweep case gains it |
| A behaviour an older runtime must refuse is a new call or a discovery gate, not a field | n/a | pass: the leave calls are new calls; the two enforced marks are gated in discovery (R23) |
| A plan with several parties and delay carries a model | answered below | pass: no model, with the reason (R22) |
| Every acceptance scenario ends as a test that fails without the feature | n/a | pass: R21 names the suite for each file; no scenario is left unbacked |
| Could this check pass while the thing it checks is false? | | the desk and the control plane are held to one contract suite (R20); `ranElsewhere` names a case that exists or the suite fails; the read counts are asserted against a scripted run, refusals included; the 120-second scenario asserts the person's own token is still served |
| A test that binds a fixed port; forked tests and `-D` | n/a | pass: the desk and every suite bind port 0; no new switch |

## Model Check

*GATE: Answer before Phase 1 design is finished. The rules are `.claude/rules/models.md`.*

No protocol: a leave has one writer, its entity, and every other party only reads it late, within
a bound of time the spec gives (R22 says it in full, and names the one design that would have
needed a model and what replaced it).

## Project Structure

### Documentation (this feature)

```text
specs/073-acting-for-a-person/
├── plan.md
├── research.md          # R1–R24, verify-first list
├── data-model.md        # the leave, the token, settings, organization and service additions, the table, files
├── quickstart.md
├── contracts/
│   ├── control-plane.md # routes, refusals, settings, CLI, console
│   ├── token.md         # the claims, who verifies what
│   ├── runtime.md       # the principal, the admitter's rules, marks, HEAD, acting.json, attribution, the hook
│   ├── protocol.md      # 1.25: calls, fields, gates
│   ├── sdks.md          # the surface in each of seven languages; test kits
│   └── local.md         # the desk, local.json, `ankka local`
└── tasks.md
```

### Source Code (repository root)

```text
controlplane-api/src/main/scala/ankka/controlplane/api/
├── descriptors.scala        # ServiceSpec.actsForPeople; ServiceStatus.since, .actsForPeople; HistoryActor.acting; MemberSummary.projects; Invite.projects
├── Leaves.scala             # NEW: LeaveTerms, LeaveRequested, LeaveOutcome, LeaveView, LeaveToken, LeaveReadCounts, MayRead, ActingSetting
└── Compatibility.scala      # Protocol.version 1.25
controlplane/src/main/scala/ankka/controlplane/
├── leaves/                  # NEW: LeaveEntity, Leave (state, events), LeaveRows, LeaveIndex, LeaveEndpoint,
│                            #      LeaveTokens (signing), LeaveReads (+ in-memory), LeaveSettings, LeaveLifecycle, LeaveCodes
├── auth/Authorization.scala # acting principals; limited members; refuseLimited
├── api/ControlPlaneAcl.scala# the third branch
├── api/{OrganizationEndpoint,ProjectEndpoint,ServiceEndpoint}.scala   # acting; members' projects; readers; apply refusal
├── application/{OrganizationEntity,ServiceEntity,OrganizationRows,ServiceRows}.scala
├── domain/{model,events}.scala   # Member.projects, actingRefused, Actor.acting, Service.since, ServiceObserved.at
├── deploy/Projection.scala  # projectSpecOf + acting
└── ControlPlane.scala       # components, endpoints, extensions, the answer observer
modules/http/src/main/scala/ankka/http/
├── PlatformTokens.scala     # from MachineTokens: verify to claims
├── LeaveTokens.scala        # NEW: VerifiedLeave on the context
├── ActingRules.scala        # NEW: the four rules
├── ActingFile.scala         # NEW
├── Admission.scala, HttpServer.scala, HttpEndpoint.scala, RequestContext.scala, Caller.scala (local principal header)
└── openapi/{Description,OpenApi,Document}.scala
modules/auth-oidc/…/Oidc.scala            # context.leave → principal
modules/grpc/…/{Admission,GrpcEndpoint,Binding}.scala
modules/sdk/…/Leaves.scala, contexts.scala # NEW client; acting on command and event contexts
modules/runtime/…/leaves/{ControlPlaneLeaves,LeaveDesk}.scala, Attribution.scala, wire.scala, ControlPlaneHttp.scala
modules/testkit/…/AnkkaTestKit.scala       # asPerson, asActing, leaves
modules/sdk-java, modules/testkit-java, sdks/kotlin   # annotations, Principal.acting, Leaves, kit helpers
protocol/src/main/protobuf/ankka/protocol/v1/{client,endpoint,discovery,event_sourced}.proto
sidecar/src/main/scala/ankka/sidecar/{ClientLogic,ClientService,Discovery,RemoteEndpoint,LocalDeskMain}.scala
sdks/{python,typescript,go,rust}/…          # principal, marks, leaves, kits, references, proto copies
crd/…/AnkkaProject.scala, kustomization/components/crd/ankkaproject.yaml
operator/…/ProjectConfig.scala
kustomization/overlays/{local,cloud}/…, components/{controlplane,console}/…
cli/src/main/scala/ankka/cli/{Main,ControlPlaneClient,Output,LeavesCommand}.scala, local/{LocalFile,LocalPlan,LocalLeaves}.scala, console/…
console/package/src/{routes,client,testing}/…, console/e2e/…
features/{leaves,endpoint-acls,openapi-documents,organizations,deploying}/…
docs/…, tools/docs/skill/…, .claude/rules/{control-plane,runtime,sidecar,sdk-*.md}
.github/cluster-suites.py                  # only if the new suite is sharded
```

**Structure Decision**: the leave is a new package, `controlplane/leaves`, as erasure is one;
everything a service's runtime does is in `http` (so the sidecar and the control plane inherit
it), with `auth-oidc` touched in one function. Each SDK's work follows the shape of the last
capability threaded through all of them (protocol 1.24, feature 065).

## Order of work

1. **The words and the wire** (blocks everything): wire types, the descriptor field, protocol
   1.25 and its copies, `Principal.acting`, the route fields.
2. **The runtime's rules** (`http`, `auth-oidc`, `grpc`): platform tokens, the admitter, HEAD,
   marks, the kit's principal header. Proven with tokens the tests sign themselves, before any
   control plane code exists.
3. **The control plane** (US1, US3, US4, US5, US6): entity, index, endpoint, authorization,
   reads, settings; then the console and the CLI over its routes.
4. **The desk and the kits** (US7), held to the control plane by the contract suite.
5. **The languages** (US2's rows): sidecar, then the four process SDKs and Java and Kotlin in
   parallel, each ending in its conformance run.
6. **Alongside** (US8 to US12 are independent of each other and of 3 to 5 once 1 and 2 are in).
7. **The cluster suite, documentation, rule files.**

## Complexity Tracking

| Violation | Why Needed | Simpler Alternative Rejected Because |
|-----------|------------|-------------------------------------|
| One feature carries six separable things (the leave, HEAD, marks, may-read, status time, project members) | the person chose to take every ask of the request in one release | each as its own feature was offered and declined; the plan keeps them as independent stories so the build can land them in any order after the foundation |
| A stand-in for the control plane (`LeaveDesk`) | a laptop and a test kit have no control plane, and the spec asks for a real token path on both | a faked principal alone would leave token verification, the desk-less default, untested where developers work; one contract suite holds the two together |
