# Implementation Plan: A leave that allows changes at the services it names

**Branch**: `074-changing-for-a-person` | **Date**: 2026-12-27 | **Spec**: [spec.md](spec.md)

**Input**: Feature specification from `/specs/074-changing-for-a-person/spec.md`, clarified
2026-12-27 (eight answers, one of them asked while planning).

## Summary

Feature 073 left `allows` a string on every wire so that this would be an addition, and it is
one. A leave's terms gain the value `change` and the services it names; the control plane refuses
the shapes that make no sense (no service, more than ten, a reach, the control plane itself),
applies a bound of its own (one hour unless set) and two refusals of its own (the installation's
and an organization's), and signs a token that says `change`, carries the named services and
lives **one minute**, so that none is admitted more than two minutes after its leave ended.

Every service's runtime decides the rest in the one function that already decides a read-only
leave, `ActingRules.check`: under a leave that allows changes, a service that the leave names
opens a route that reads or that its author **marked as changing for a person**, and nothing
else; a service it does not name, and the control plane, open nothing. The mark is a third route
field beside 073's two, in every language, written in the OpenAPI document, and refused at start
beside either of the marks it contradicts. A service of the release before this refuses the
token on every route, by a line that release already has; a suite freezes that line and holds it.

An organization's refusal reaches a named service through `acting.json`, as its refusal of
acting for people does. A named service counts, per leave, the requests its marked routes
answered and the ones it refused, as running totals in each instance, and reports them to the
control plane every ten seconds; a repeated report cannot count twice. The person and the acting
service read the counts. Every SDK gains the mark, `allowsChanges`, asking with named services
and the counts (protocol 1.26); the desk, `ankka local` and the test kits follow.

## Technical Context

**Language/Version**: Scala 3 on JDK 21 (control plane, runtime, http, auth-oidc, grpc, sidecar,
operator, CLI, testkit); Java 21 and Kotlin; Python, TypeScript on Node 24, Go, Rust;
TypeScript and React 19 (the console). No new library.

**Primary Dependencies**: `controlplane-api` (terms, views, counts), `controlplane`
(`leaves/`, the organization, settings, projection), `http` (`ActingRules`, `LeaveTokens`,
`PlatformTokens`, route fields, `ActingFile`, `ChangeCounts`, the OpenAPI document), `grpc`
(admission, the method mark), `sdk` and `runtime` (`Leaves`, the desk, the report), `protocol` and
`sidecar` (1.26), `crd` and `operator` (`acting.json`), `cli`, `console`, the seven SDKs,
kustomize.

**Storage**: the control plane's journal (additive fields on the leave's and the organization's
events); one table made by code (`leave_changes`). No DDL file. One optional CRD field; two keys
in the `ankka-platform` ConfigMap.

**Testing**: munit: `ActingRulesSuite` (the whole table), `OlderReleaseActingSuite`,
`RouteMarksSuite`, `LeaveChangesSuite`, the entity, endpoint, settings and contract suites;
offline `GherkinSuite`s (`LeaveChangingFeatures` and the existing `Leave*Features`);
`LeaveLanguagesFeatures` and conformance cases in `sidecar`; `LeavesClusterFeatures` on k3s; each
SDK's tests and conformance run; Playwright; `just features`, `just docs`.

**Target Platform**: Kubernetes (k3s in tests, kind locally); a developer's machine with Docker.

**Project Type**: platform (control plane, runtime, protocol, operator, CLI, console, seven SDKs,
docs).

**Languages reached**: every one of Scala, Java, Kotlin, Python, TypeScript, Rust and Go, for the
mark, reading that a leave allows changes, asking with named services, the counts and the test
kit helpers. Two things reach fewer, for limitations that exist and are named in
`docs/reference/limitations.md`: the mark's appearance in an OpenAPI document (Scala, Java,
Kotlin: only they have documents), and a gRPC method marked (Scala, Java, Kotlin: a process
cannot declare a gRPC endpoint).

**Performance Goals**: SC-003 (no token admitted more than two minutes after its leave ended);
SC-005 (an organization's refusal at its services within two minutes); SC-006 (counts equal to a
scripted run within sixty seconds; by R10 within about ten).

**Constraints**: no route of an unchanged service opens; a `0.23.0` service, command line and
console must go on working beside this release (no new word in a closed list they decode);
`Acl.Authenticate` does no I/O, and a change is never held up by the control plane; every new
wire field defaulted and every new entity command a new wire name; nothing rolled by a refusal;
every new test switch forwarded in `Test / javaOptions`.

**Scale/Scope**: one value of `allows`, one field of terms, one token claim, one route field, six
rules, two settings, one organization field with two commands, one CRD field, one table, two
control plane routes and one on the organization, one protocol minor with one call and five
fields, one CLI command and two changed, three console pages changed, one docs page grown and
about fifteen changed; 57 scenarios in eight feature files.

## Constitution Check

*GATE: Must pass before Phase 0 research. Re-check after Phase 1 design.*

`.specify/memory/constitution.md` is the unfilled template. The repository's standing rules
(`CLAUDE.md` and the rule files under `.claude/rules/`) are the gates:

| Gate | Pre-research | Post-design |
|---|---|---|
| Keycloak authenticates, the control plane authorizes; nothing made in the issuer | pass | pass: the same signer, one more claim (R3) |
| Cross-entity checks live in endpoints, never handlers | pass | pass: the organization's refusal and the installation's are checked in `LeaveEndpoint` (R7) |
| `Acl.Authenticate` is synchronous and does no I/O | pass | pass: the rules read the token and a file already held; counts are reported off the request (R5, R10) |
| No secret value in the journal | pass | pass: terms gain service names only |
| A wire name is a versioning boundary; new fields default | pass | pass: R17; `refuse-change-leaves`, `admit-change-leaves` are new names |
| A status-word enum has an explicit codec, and a released reader must still read what is sent | flagged | pass: `LeaveEnd` gains no word; `ended.of` is an optional field (R7) |
| Module direction: `http` gains no dependency; the operator depends on `crd` only | pass | pass: `ChangeCounts` reports through the control plane client `runtime` already supplies; `http` holds only the counters and a callback |
| A project's resource is written whole, from one function | pass | pass: `Projection.projectSpecOf` gains the field; the sweep case in `GrantRoutesSuite` gains it |
| A behaviour an older runtime must refuse is a new call or a discovery gate | n/a | pass: the mark and asking with `change` are gated at 1.26 (R11); an older *service* refuses by a line it already has, frozen in a suite (R4) |
| A plan with several parties and delay carries a model | answered below | pass: no model, with the reason (R16) |
| Every acceptance scenario ends as a test that fails without the feature | n/a | pass: R15 names the suite for each file |
| Could this check pass while the thing it checks is false? | | `OlderReleaseActingSuite` copies the released rule and does not call the new one; the 120-second scenario asserts the read-only leave is still served; the counts are asserted against a scripted run with refusals in it; `ranElsewhere` names a case that exists or the suite fails; the rule table is generated over every combination, not listed |
| A fixed port; forked tests and `-D` | n/a | pass: no new switch, every suite binds port 0 |

## Model Check

*GATE: Answer before Phase 1 design is finished. The rules are `.claude/rules/models.md`.*

No protocol: the leave has one writer, its entity; a token's life and a file's lateness are bounds
of time; and each row of change counts has one writer whose report is its whole state, so no two
parties write a thing they cannot change together (R16 says it in full and names the suite that
checks every order of reports).

## Project Structure

### Documentation (this feature)

```text
specs/074-changing-for-a-person/
├── plan.md
├── research.md          # R1–R18, verify-first list
├── data-model.md
├── quickstart.md
├── contracts/
│   ├── control-plane.md # routes, refusals, settings, CLI, console
│   ├── token.md         # the claims, what an older party does
│   ├── runtime.md       # the rules, the mark, acting.json, change counts
│   ├── protocol.md      # 1.26
│   ├── sdks.md          # seven languages; test kits; conformance cases
│   └── local.md         # the desk, `ankka local`
└── tasks.md
```

### Source Code (repository root)

```text
controlplane-api/src/main/scala/ankka/controlplane/api/
├── Leaves.scala             # LeaveTerms.services, problems; LeaveAsked/LeaveView/LeaveOutcome.services; LeaveEnded.of; LeaveChangeCounts; ChangeReport
├── descriptors.scala        # installation and organization answers gain the two settings
└── Compatibility.scala      # Protocol.version 1.26
controlplane/src/main/scala/ankka/controlplane/
├── leaves/LeaveEndpoint.scala   # validation, refusals, the change bound, /leaves/changes, /leaves/{id}/changes
├── leaves/LeaveSigner.scala     # services claim, lifetime by terms
├── leaves/LeaveIndex.scala      # services; ended entries kept ten minutes
├── leaves/LeaveSettings.scala   # changing, change-bound
├── leaves/LeaveLifecycle.scala  # ends on ChangeLeavesRefused; the start-up pass
├── leaves/LeaveChanges.scala    # NEW: the table and its in-memory twin
├── leaves/{Leave,LeaveRows}.scala
├── application/OrganizationEntity.scala, domain/{model,events}.scala   # changesRefused
├── api/OrganizationEndpoint.scala   # PUT …/acting/changes
├── deploy/Projection.scala          # projectSpecOf + changesRefused
└── ControlPlane.scala               # the control plane's ActingSource says it is one
modules/http/src/main/scala/ankka/http/
├── ActingRules.scala        # the six rules; RouteFacts.changesForPerson; ActingStanding.self, changesRefused, controlPlane
├── LeaveTokens.scala, PlatformTokens.scala   # services
├── ActingFile.scala         # changesRefused
├── ChangeCounts.scala       # NEW
├── HttpEndpoint.scala, HttpServer.scala, Admission.scala   # the mark, refusal at start, counting
└── openapi/{Description,Document}.scala      # x-ankka-changes-for-person
modules/grpc/…/{Admission,GrpcEndpoint,Binding}.scala
modules/sdk/…/Leaves.scala                    # LeaveTerms.changing, changes
modules/runtime/…/leaves/{ControlPlaneLeaves,LeaveDesk,ChangeReporter}.scala
modules/testkit/…/AnkkaTestKit.scala          # asActing(changesAt), the kit's own name
modules/sdk-java, modules/testkit-java, sdks/kotlin
protocol/src/main/protobuf/ankka/protocol/v1/{client,endpoint,discovery}.proto
sidecar/src/main/scala/ankka/sidecar/{ClientLogic,ClientService,Discovery,RemoteEndpoint}.scala
sdks/{python,typescript,go,rust}/…
crd/…/AnkkaProject.scala, kustomization/components/crd/ankkaproject.yaml
operator/…/ProjectConfig.scala
kustomization/overlays/{local,cloud}/…, components/controlplane/…
cli/src/main/scala/ankka/cli/{LeavesCommand,Output,Main,ControlPlaneClient}.scala, local/LocalLeaves.scala
console/package/src/{routes,client,testing}/…, console/e2e/…
features/{leaves,openapi-documents}/…
docs/…, tools/docs/skill/…, .claude/rules/…
```

**Structure Decision**: no new package or module. Everything a service's runtime decides stays in
`http`, so the sidecar and the control plane inherit it; the control plane's additions sit in
`controlplane/leaves` beside what they extend.

## Order of work

1. **The words and the wire** (blocks everything): terms and views, protocol 1.26 and its
   copies, `Acting.services`, the route field.
2. **The runtime's rules** (`http`, `grpc`): the six rules over a generated table, the mark and
   its refusals at start, the token's new claim, the frozen older rule. Proven with tokens the
   tests sign, before any control plane code.
3. **The control plane** (US1, US3, US4, US5): validation, signer, bound, settings, the
   organization's refusal and its projection; then the command line and the console.
4. **Change counts** (US6): the counters, the reporter, the table, the route.
5. **The desk and the kits** (US8), held by the contract suite.
6. **The languages** (US2): sidecar, then the four process SDKs and Java and Kotlin in
   parallel, each ending in its conformance run.
7. **The cluster suite** (US7's released image, the 120 seconds), **documentation, rule files.**

## Complexity Tracking

| Violation | Why Needed | Simpler Alternative Rejected Because |
|-----------|------------|-------------------------------------|
| A copy of released code in a test (`OlderReleaseActingSuite`) | FR-030 is a claim about a release that is not this branch | calling the branch's own function would pass whatever the old release did; deploying the old image is done too, but only on k3s |
| Counters in each instance's memory, reported late | a change must not wait on the control plane (clarified) | one statement per request at the control plane was put to the person and declined |
