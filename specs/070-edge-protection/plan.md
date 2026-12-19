# Implementation Plan: Protection at the gateway

**Branch**: `070-edge-protection` | **Date**: 2026-12-19 | **Spec**: [spec.md](spec.md)

**Input**: Feature specification from `specs/070-edge-protection/spec.md`

## Summary

Every request from outside an installation already passes its gateway, which today only routes.
This feature makes the gateway refuse: a request limit for each client address on every route
(one policy on the Gateway, counted per route), the sign-in host split into public paths, sign-in
posts limited to 120 a minute, and everything else closed to all but the installation's trusted
ranges and own addresses, the same for the telemetry store, a limit per address on the control
plane's token route, and installation-wide denied ranges. A member states a service's own
protection in the descriptor's new `edge` object: a limit for the service, and path rules with a
limit, admitted ranges or both. The control plane validates it (shape in `controlplane-api`, the
ceiling at the endpoint), projects it into the `AnkkaService` resource, and the operator renders
it as Envoy Gateway policies and one extra route per limited path, holding
a newly exposed route without a backend until its policy is accepted, as the model `models/gateway/closedpath.qnt` requires. The
operator also fills the installation's address lists, stated once as platform values, into the
policies the components ship closed. A member reads what holds, and whether the gateway accepted
it, wherever they read a service. Envoy Gateway moves to v1.9.5. The build's first phase proves on
a cluster the six behaviours of the gateway this rests on ([research.md](research.md) R14).

## Technical Context

**Language/Version**: Scala 3.9.0 on JDK 21 (control plane, `controlplane-api`, `crd`, operator,
CLI); YAML (kustomize components and overlays, the CRD schema); Quint (the model); Markdown
(documentation).

**Primary Dependencies**: Envoy Gateway v1.9.5 (`BackendTrafficPolicy`, `SecurityPolicy`,
`ClientTrafficPolicy`, `EnvoyProxy`, group `gateway.envoyproxy.io/v1alpha1`) and the Gateway API
v1.6.1 it bundles; fabric8's Kubernetes client (typed `HTTPRoute`, generic resources for the
policy kinds, server-side apply); jsoniter through `Codecs`; kustomize replacements; Keycloak 26
as the issuer behind the sign-in host.

**Storage**: none new. The descriptor travels in the service's existing events; one optional field
is added to the observation event; the resource and its status carry the rest.

**Testing**: munit. Offline: `DescriptorSuite`, `EdgeRulesSuite` (new), `ServiceProjectionSuite`,
`StatusIngestSuite`, `EventCompatibilitySuite`, `EdgeSettingsSuite` (new),
`InstallationFactsFeatures`, `InstallationCommandSuite`, `AnkkaServiceCodecSuite`, `CrdSchemaSuite`,
`EdgeRenderingSuite` (new), `RenderingGoldenSuite`, `RenderingUnchangedSuite`,
`OperatorManifestSuite`, `RemoteOverlaySuite`, `DocumentationDescriptorsSuite`, `CliReferenceSuite`,
`McpServerSuite`. On k3s: `EdgeProofsClusterSuite`, `EdgeProtectionClusterFeatures`,
`EdgePlatformClusterFeatures` (all new, in `controlplane`'s tests). `just features`, `just models`,
`just docs`.

**Target Platform**: a Kubernetes cluster (1.33 or later, Envoy Gateway's own floor at v1.9) running
an ankka installation; the local platform on kind.

**Project Type**: platform feature across the control plane, the operator, the CLI, the kustomize
components and the documentation.

**Languages reached**: every one of Scala, Java, Kotlin, Python, TypeScript, Rust and Go, and
web-hosted services, without a line of SDK: the `edge` object is the descriptor's (FR-034). The
page that teaches it shows `service.json` only, which is not a language tab; no SDK sample is
needed and none is written.

**Performance Goals**: a change to a service's protection holds within 60 seconds of the apply
(FR-029); a limit refuses at the proxy without a call to anything else.

**Constraints**: a service that states no protection renders byte for byte what it rendered
(`RenderingUnchangedSuite` is not repinned); a closed path is never open unasked and never shown as
holding while open (the model's two invariants); no shipped policy states address rules; nothing
installation-specific enters the repository (the example ranges are the documentation ranges of RFC
5737 and RFC 3849); the DDL, `.github/` and the other protected paths are not touched; the operator
keeps `crd` as its only ankka dependency.

**Scale/Scope**: one descriptor object (four case classes), one resource object, one status word,
two wire additions, two settings classes, one renderer and one reconciler in the operator, five
new actions, about ten kustomize objects across four components, five platform values in two
overlays, three cluster suites, one model, 63 scenarios in five feature files, one new
documentation page and edits to about nine.

## Constitution Check

`.specify/memory/constitution.md` is the unfilled template; ankka's `CLAUDE.md` principles stand in.

| Principle | Holds? | How |
|---|---|---|
| Ask of every check: could it pass while the thing is false? | yes | each limit scenario asserts answered and refused counts, not "some 429"; a closed path is asserted by a request that must be answered from inside the ranges as well as one refused from outside; `EdgeProofsClusterSuite` breaks each behaviour's precondition once (R14); `RemoteOverlaySuite` asserts the shape a replacement must produce, not a string's presence |
| Effects are inert data; one executor touches the world | yes | `EdgeRendering` is pure and returns `Action`s; `Fabric8Executor` applies them; `EdgeReconciler` decides rules purely from settings and a policy's label |
| Explicit registration, no scanning | yes | nothing is discovered but policies carrying a label the components wrote on purpose |
| Module direction | yes | shape rules and wire types in `controlplane-api`; `crd` gains fields and depends on nothing; the operator reads the resource and its own settings; the five variable names are in `core`'s `PlatformVariables`, which the operator already compiles |
| The wire name is a versioning boundary | yes | new optional fields only, each defaulting to absent; an older control plane, CLI or journal reads as no protection; `EventCompatibilitySuite` pins the observation |
| Within a supported range the schema is additive | yes | no DDL; the CRD gains optional fields |
| A plan with a handover or a reconcile pass carries a model | yes | Model Check, below |
| Every spec's scenarios live in living features; the checker is green | yes | `just features`: 0 findings after the plan's two questions |
| A page stands alone; samples come from tested code | yes | every `service.json` block is held by `DocumentationDescriptorsSuite`; the new page names no feature number |
| The honest not-implemented list | yes | FR-037: the limitations page is rewritten, per proxy, per hostname, no ban, no inspection |
| Nothing installation-specific in a public repo | yes | values are platform values an overlay states; the private treatment is named and none of its figures or names are copied |
| The Justfile is thin | yes | no recipe is added |
| Tests are serialised; fixed ports are not bound | yes | the new suites use the shared stacks and `HttpServer.at(…, 0)` |

No violations; Complexity Tracking is empty.

## Model Check

| Question | Answer |
|---|---|
| The parties that act | a member (applies, exposes); the operator (one write at a time towards what the member stated); the gateway's controller (programs the proxies from the objects as it last read them); the operator again, reporting |
| The state they share and cannot change together | the route and the policy that guards it, two objects in the cluster; the proxies' programmed copy of both |
| What between them can be late, repeated or lost | the controller's read, which may fall between the operator's two writes; an acceptance read after the member has changed their mind |
| What must never happen, one line each | a closed path answers an address outside its ranges when nobody stated it open; a member is shown that protection holds while the proxies answer the path openly |
| The model, and an existing one it extends | `models/gateway/closedpath.qnt`, new; extends none |
| What it found | at three changes: the route written before its policy opens a closed path from first exposure (`routeFirst violates neverOpenUnasked`); so does writing the policy first and waiting for nothing, because the controller's watches are separate (`policyFirstOnly violates neverOpenUnasked`), which was this plan until the build read it; acceptance read without its generation shows holding under a policy the member has replaced (`staleAcceptance violates shownOnlyWhenClosed`). Holding the route with no backend until the policy is accepted keeps both invariants in every reachable state; the person chose it over accepting the window. Held by `status.feature` ("a path closed when a service is first exposed is never answered to an address outside its ranges", "a path closed on a service that is already exposed is shown as waiting until the gateway accepts it") and by `EdgeRenderingSuite`'s order and held-route tests |

The model's header says `mirrors: nothing yet`; the build marks the order of the edge actions in
`Rendering.render` (`closedpath.order`) and `EdgeStatus.decide` (`closedpath.report`) as its
regions and records their digests.

## Project Structure

### Documentation (this feature)

```text
specs/070-edge-protection/
├── plan.md
├── research.md          # R1 to R14: the gateway's behaviour, the mechanism, the proofs
├── data-model.md        # the descriptor, the settings, the resource, the rendered objects, what is read
├── quickstart.md        # the suites, the proofs, then by hand on a local platform
├── contracts/
│   ├── descriptor-edge.md   # the public object and what a reader may rely on
│   ├── gateway-objects.md   # every object at the gateway, shipped, filled or rendered; the order; the role
│   └── reading.md           # the service's and the installation's reads; the platform values
├── checklists/requirements.md
└── tasks.md             # /speckit-tasks
```

### Source Code (repository root)

```text
modules/core/src/main/scala/ankka/core/PlatformVariables.scala          # five names, none a service's
controlplane-api/src/main/scala/ankka/controlplane/api/
├── descriptors.scala          # EdgeSpec, RequestLimit, EdgeRule; ServiceSpec.edge; EdgeStatus on
│                              # ServiceStatus; InstallationRequestLimits on Installation; codecs
└── EdgeRules.scala            # new: shape problems, ranges, periods, the ceiling as a rate
controlplane/src/main/
├── resources/reference.conf                                            # ankka.controlplane.edge
└── scala/ankka/controlplane/
    ├── tenancy/EdgeSettings.scala                                      # new
    ├── api/{ServiceEndpoint,InstallationEndpoint}.scala                # the ceiling; the default; the report
    ├── deploy/{ServiceProjection,StatusIngest}.scala                   # project edge; fold status.edge
    ├── domain/{events,model}.scala                                     # the observation's edge; toStatus
    └── ControlPlane.scala                                              # wiring
crd/src/main/scala/ankka/crd/AnkkaService.scala                         # EdgeResource…; status.edge
kustomization/components/
├── crd/ankkaservice.yaml                                               # the schema, every level
├── envoy-gateway/kustomization.yaml                                    # v1.9.5
├── gateway/{default-limit,denied,clients}.yaml, envoyproxy.yaml, kustomization.yaml
├── keycloak/{httproute,sign-in-limit,closed}.yaml, kustomization.yaml  # three routes, two policies
├── controlplane/{httproute,token-limit}.yaml, deployment.yaml          # the token route; two variables
├── telemetry-store/{closed}.yaml, kustomization.yaml
└── operator/operator.yaml                                              # three variables; the role
kustomization/overlays/{local,cloud}/{platform-configmap,kustomization}.yaml   # five values, their replacements
operator/src/main/scala/ankka/operator/
├── Settings.scala             # EdgeAddresses
├── EdgeRendering.scala        # new, pure: policies and path-rule routes for one service; the order
├── EdgeStatus.scala           # new, pure: accepted | pending | rejected from what the gateway said
├── EdgeReconciler.scala       # new: the labelled policies' rules
├── Rendering.scala, Action.scala, Executor.scala, ServiceReconciler.scala, Names.scala, ClusterSnapshot.scala
cli/src/main/scala/ankka/cli/{Output.scala, mcp/AnkkaTools.scala}       # the protection block; the limits line
models/gateway/closedpath.qnt, models/README.md
features/edge-protection/*.feature, GLOSSARY.md                         # written by specify and clarify
docs/
├── deploy/protect.md                                                   # new: a service's protection
├── reference/{service-descriptor,limitations,configuration,control-plane-api,cli}.md
├── platform/{networking,identity,install-local,install-cloud,install-gke}.md
├── deploy/{expose,custom-hostnames}.md, operate/troubleshooting.md
mkdocs.yml, tools/docs/skill/ankka-deploy/SKILL.md, tools/docs/skill/ankka-platform/SKILL.md
.claude/rules/kubernetes.md                                             # the traps this feature learns

Tests: controlplane-api/src/test (DescriptorSuite, EdgeRulesSuite), crd/src/test, operator/src/test
(EdgeRenderingSuite, EdgeReconcilerSuite, golden/edge.txt, CrdSchemaSuite, OperatorManifestSuite,
GatewayStack), controlplane/src/test (EdgeSettingsSuite, ServiceProjectionSuite, StatusIngestSuite,
EventCompatibilitySuite, InstallationFactsFeatures, RemoteOverlaySuite, KeycloakStack,
EdgeProofsClusterSuite, EdgeProtectionClusterFeatures, EdgePlatformClusterFeatures), cli/src/test.
```

**Structure Decision**: the feature follows the path every descriptor field already takes
(`controlplane-api` → control plane → `crd` → operator) and adds no module. What is new in kind is
confined to two places: the operator's `Edge*` files, the first to write Envoy Gateway's own kinds,
and `EdgeReconciler`, the first reconciler that acts on objects the components shipped and not on
an `AnkkaService`. Both are named in `.claude/rules/kubernetes.md` by the build.

## Phases for the build

1. **Proofs** (R14): Envoy Gateway v1.9.5 in `GatewayStack`, then `EdgeProofsClusterSuite`. The
   build stops here on a failure with no fallback.
2. **The installation's side**: the platform values, the Gateway's three policies, the sign-in
   host's three routes, the token route, the telemetry store's policy, the operator's settings,
   role and `EdgeReconciler`. This is User Stories 1 and 2, and is shippable alone.
3. **The descriptor and the ceiling**: `EdgeSpec`, its rules, `EdgeSettings`, the endpoint's check,
   the installation's report.
4. **The resource and the rendering**: the CRD, the projection, `EdgeRendering`, the actions and
   their order, the model's regions. User Stories 3 and 4.
5. **What is read**: `EdgeStatus` in the operator, the ingest, the wire type, the CLI and the agent
   tool. User Story 5.
6. **The scenarios on k3s**, then the documentation and the limitations page.

## Complexity Tracking

Empty: no violation to justify.
