# Research: Protection at the Gateway

Read 2026-12-19. What Envoy Gateway does is taken from its source at tag **v1.9.5** (API types
under `api/v1alpha1`, the translator, the `v1.9` documentation, the release notes) and Envoy
v1.39.6; nothing here was run on a cluster. Every statement marked **to prove** is a task of the
build's first phase (R14), with the fallback written beside it.

## R1. The gateway release: Envoy Gateway v1.9.5

**Decision**: move the pin from v1.9.1 to v1.9.5 in the three places it is written
(`kustomization/components/envoy-gateway/kustomization.yaml`, `GatewayStack.scala`, the comment in
`OperatorClusterSuite.scala`).

**Rationale**: v1.9.2 is the release that makes a per-address limit usable: "Fixed local rate
limiting for Distinct client selectors to retain up to 10,000 per-value token buckets per wildcard
descriptor … instead of relying on Envoy's default of 20." v1.9.5 (2026-12-10) is the newest patch
of the line and carries security fixes; its breaking notes after v1.9.1 concern Lua scripts,
`EnvoyPatchPolicy` users and the dynamic resolver, none of which the platform uses. It bundles
Gateway API v1.6.1, as v1.9.1 does, so `OperatorClusterSuite`'s standard CRDs stay. Its support
matrix names Kubernetes 1.33 to 1.36; the install page says 1.32 and is corrected (FR-039).

**Alternatives**: v1.9.2, the least that works, was passed over for the fixes since. v1.10.x is a
minor version with its own notes and is a separate change.

## R2. The default limit: one policy on the Gateway

**Decision**: a `BackendTrafficPolicy` named `ankka-default-limit` in `ankka-gateway`, targeting
the Gateway `ankka`, in the `gateway` component, with two local rules: per address over
`0.0.0.0/0` and over `::/0`, each `type: Distinct`, each at the installation's default a minute.
The number is the platform value `requestLimitDefault`, copied into both rules by a kustomize
replacement, as `httpsPort` is copied into the redirect route's numeric `port`.

**Rationale**: the documentation states "Limit is applied per route. Even if a
BackendTrafficPolicy targets a gateway, each route in that gateway still has a separate rate limit
bucket", which is FR-002 for free, for the platform's own routes and every service's. One selector
holds one range, so IPv4 and IPv6 are two rules. A rule with selectors does not draw on the default
bucket, and with no rule lacking selectors the default bucket is unlimited, which is what is wanted.

**To prove (P4)**: two routes on one Gateway count the same address apart. Fallback: the operator
writes a limit policy for every exposed service, stated or not (R4 already renders one for a
service that states a limit).

**Alternatives**: the global limiter, exact across proxies, needs a Redis and a limiter in every
installation and was rejected in the treatment.

## R3. What a refusal looks like

**Decision**: over the limit is HTTP 429 with the body `local_rate_limited` and the
`X-RateLimit-Limit`, `-Remaining` and `-Reset` headers Envoy Gateway turns on by default; `-Reset`
is "when to try again" (FR-003). A gRPC call over the limit ends with status `UNAVAILABLE` on an
HTTP 200, Envoy's default. Not admitted is HTTP 403. The documentation names all three; no
`Retry-After` is sent and none is promised.

**A limit is a bucket, refilled continuously** (seen 2026-12-19): the whole limit at once, then
`requests / period` back, one at a time. At 5 a minute a spent address is answered once every 12
seconds. In any one period an address gets at most twice the limit.

**To prove (P7)**: the headers on a 429, and the gRPC status. Fallback: none needed; the
documentation and the scenarios say "refused as over the limit" and the test asserts what is seen.

## R4. A service's own limits: one route and one policy per limit

**Decision**: the operator renders, for an exposed service whose descriptor states protection:

- for a service-wide `rateLimit`: a `BackendTrafficPolicy` named as the service's route, targeting
  it, with the two per-address rules of R2 at the service's figure. A route's policy replaces the
  Gateway's for that route ("only the most specific configuration takes effect");
- for each path rule with a `rateLimit`: an `HTTPRoute` of its own, `<service>-edge-<id>`, with
  the service's hostnames and parents, matching the rule's path as `PathPrefix` and, when the rule
  names methods, one match per method; and a `BackendTrafficPolicy` of the same name targeting
  it. When the service declares gRPC as well as HTTP, the route has a second rule, the same matches
  with the gRPC content type header, to the gRPC port, exactly as the service's own route splits
  them.

`<id>` is the first ten hex characters of the SHA-256 of the path, a NUL and the sorted methods,
so a rule keeps its objects when the list is reordered.

**Rationale**: Gateway API's own precedence is FR-022 word for word: among routes on one hostname
the longest path prefix wins, then a method match, then header matches. A request served by a
path rule's route is counted by that route's policy and no other, which is FR-023. A single policy
with path and method selectors was the alternative and was rejected on three facts read from the
source: where several rules match "the strictest limit is applied", so a path could never be given
more than the service; a policy holds 16 rules and each limit needs two (IPv4 and IPv6), so seven
path limits at most; and the selector's path match is on the raw path, where `Exact` fails on a
query string. An `HTTPRoute` holds 16 rules, which one route per path rule never approaches.

**Consequence, stated in the spec (FR-002)**: Envoy keeps a bucket per route entry, and a
hostname is a virtual host with entries of its own. A service's derived hostname, each custom
hostname, its gRPC calls, each path rule and each method a path rule names are counted apart, and
so are the two prefixes of the sign-in route (R7).

**A limit on `/` for every method** would be a route with exactly the matches of the service's own,
and between two such routes the older wins: the limit would never count. It is therefore rendered
as the limit policy of the service's own route, in place of the service-wide limit, which it
leaves nothing to count.

**To prove (P2)**: a route's policy replaces the Gateway's rather than adding to it; a path
rule's route wins over the service's for requests under its path, and the method route over the
path route. Fallback for replacement not holding: `mergeType` unset is documented as replace; if a
merge is seen, the build stops (no fallback keeps FR-021).

## R5. A closed path: one authorization policy for the service, by label

**Decision**: for a service with at least one `allowFrom`, the operator renders one
`SecurityPolicy`, `<service>-edge`, in the project's namespace. It targets by
`targetSelectors` every `HTTPRoute` carrying the service's own label, so the service's route and
every path rule's route are covered the moment they exist. Its `authorization` is
`defaultAction: Allow` with rules in this order:

1. for each of the installation's denied ranges: `Deny`, any path;
2. for each closed path, longest first: `Allow` with `operation.path` (`PathPrefix`) and
   `principal.clientCIDRs` the rule's ranges; then `Deny` with the same path and
   `clientCIDRs: [0.0.0.0/0, ::/0]`.

**Rationale**: the treatment believed authorization could not match on a path; at v1.9.5 it can
(`Operation.Path`: "Support Exact, PathPrefix and RegularExpression"), and "the first matching
rule will be applied". This is better than a route per closed path in the way that matters: the
authorization matcher compiles `PathPrefix /admin` to `^/admin(/.*|\?.*|#.*|;.*|$)`, so
`/admin;x=1/…` is closed at the gateway, where a route's `PathPrefix` (Envoy's
`path_separated_prefix`) would let it fall to the service. Envoy normalises the path before any
filter (`normalize_path` is always on, RFC 3986; slashes are merged; an escaped slash is unescaped
and redirected), so `/%61dmin`, `//admin` and `/items/../admin` are `/admin` when the rule is
read (FR-025). Matching is case sensitive, as the platform's own server is.

A route's `SecurityPolicy` replaces the Gateway's, so the denied ranges are repeated as the first
rules of every policy the operator writes (FR-006, FR-033).

**Fail closed (FR-036)**: when translation of a `SecurityPolicy` fails, Envoy Gateway answers 500
on the routes it targets ("Return a 500 direct response to avoid unauthorized access"). A policy
that does not exist protects nothing, which is what the order of writes is for (R6).

**To prove (P5)**: each spelling in `admitted-ranges.feature`'s outline against a real gateway;
that `targetSelectors` reaches a route created after the policy. Fallback for the selector:
`targetRefs` naming every route, written before the route is (the model's order covers it).

## R6. The order of writes, and what "holds" means

**Decision**: the model `models/gateway/closedpath.qnt` is the rule. A service that closes a path
and whose route does not exist, or exists with no backend, is **held**: its route is written with
its hostnames, parents and matches and no `backendRefs`, which the gateway answers with a 500, until
its `SecurityPolicy` is `Accepted` at its own generation; the next pass writes the backends. A route
that already has backends keeps them. The operator watches the policies it owns, so acceptance
starts that pass. In one reconcile pass the
operator ensures policies before routes and removes routes before policies:
`EnsureEdgeAuthorization`, `EnsureEdgeLimit*`, then `EnsureHttpRoute` (the service's, then the
path rules'), and on the way out `RemoveHttpRoute` for path-rule routes and the service's route
before `RemoveEdge*`. `status.edge` is `accepted` only when every policy the service needs exists,
carries an `Accepted: True` condition for the gateway whose `observedGeneration` equals the
policy's own `metadata.generation`, and every path rule's route is accepted; otherwise `pending`,
or `rejected: <reason>` with the gateway's reason.

**Rationale**: the gateway's controller lists each kind from a cache its own watch fills
(`controller.go`, `r.client.List`), so the order of two writes is not the order it sees them in.
The model found three designs that fail: the route before its policy; the policy first with
nothing waited for, which is what this section said until 2026-12-19; and a report read from an
acceptance of an earlier generation. The planned design holds both invariants in every reachable
state at three changes of mind. An acceptance is enough because the controller never sees an older
policy after a newer one: once it has the policy, it has it when the backends arrive.

On the way out nothing is waited for: routes are removed before policies, and a path may be answered
for a moment after the member unexposes the service or opens the path, which they asked for.

**To prove (P5)**: a route with no backend is answered 500 and the policy on it is accepted.
Fallback: a held route names a backend Service that does not exist, which is also a 500.

## R7. The sign-in host: three routes

**Decision**: the `keycloak` component's one route becomes three, all on `auth.<base domain>`:

| Route | Matches | Policy |
|---|---|---|
| `ankka-keycloak` | `PathPrefix /realms/ankka/`, `PathPrefix /resources/` | none of its own: the Gateway's default limit |
| `ankka-keycloak-sign-in` | `POST` with `PathPrefix /realms/ankka/protocol/openid-connect/token` or `/realms/ankka/login-actions/` | `BackendTrafficPolicy` `ankka-sign-in-limit`: 120 a minute per address |
| `ankka-keycloak-closed` | `PathPrefix /` | `SecurityPolicy` `ankka-keycloak-closed`: `defaultAction: Deny`, no rule; labelled `ankka.cloud/edge-admits: trusted` (R9) |

The route keeps its name so the overlays' replacements and `KeycloakStack` go on finding it; each
new route is added to the same replacement targets (`spec.hostnames.0`, the `X-Forwarded-Port`
header value).

**Rationale**: Keycloak's own guide ("Exposed path recommendations", 26.8) says `/realms/` and
`/resources/` are exposed and `/admin/`, `/realms/master/`, `/metrics` and `/health` are not. The
realm is `ankka` in every installation (`AuthConfig` derives the issuer from it), so the public
prefix is a literal. A route's `PathPrefix` matches by whole element, so `/realms/ankka;x/…` and
`/realms/ankkax/` are not public and fall to `/`, and normalisation makes `/realms/ankka/../master`
what it is. The issuer's administration signs in through the master realm, which is closed too:
whoever may use one may use the other. A limit as a route of its own, and not as a selector on the
public route's policy, keeps the public route on the Gateway's default without repeating its
number.

Nothing of the platform's calls a closed path through the public name: realm set-up is `kcadm`
inside the pod and a `KeycloakRealmImport`, the control plane reads keys from the in-cluster
service, the console's back channel is in-cluster; the public callers are the browser, the CLI's
device flow and the test stacks, all under `/realms/ankka/`.

**To prove (P6)**: the console's sign-in, `ankka login`, a brokered sign-in and the telemetry
store's sign-in complete with the split in place; the outline of spellings in
`platform-hostnames.feature`. Fallback: a path a sign-in needs outside the two prefixes is added
to the public route, and named in the page.

## R8. The control plane's token route, and the telemetry store

**Decision**: a second route in the `controlplane` component, `ankka-controlplane-token`
(`POST`, `Exact /oauth/token`), with a `BackendTrafficPolicy` at 120 a minute per address. The
`telemetry-store` component gains a `SecurityPolicy` on the `grafana` route, default deny,
labelled `ankka.cloud/edge-admits: trusted`.

**Rationale**: `MachineTokenEndpoint` serves `POST /oauth/token` and limits per client id inside
the control plane, per instance; the gateway's limit is beside it, not in place of it. A route
match is on the normalised path without its query, so `Exact` is right here where a limit
selector's would not be.

## R9. The installation's address lists: stated once, written by the operator

**Decision** (the person's, 2026-12-19): three platform values in `ankka-platform`,
comma-separated ranges, each an empty string by default: `trustedRanges`, `ownAddresses`,
`deniedRanges`. Replacements copy them to the operator as `ANKKA_TRUSTED_RANGES`,
`ANKKA_OWN_ADDRESSES`, `ANKKA_DENIED_RANGES`. A new reconciler in the operator,
`EdgeReconciler`, watches `SecurityPolicy` objects labelled `ankka.cloud/edge-admits` and
server-side-applies their `spec.authorization.rules` and nothing else:

- `ankka.cloud/edge-admits: trusted`: `Deny` each denied range, then `Allow` the trusted ranges
  and the own addresses; the component's `defaultAction: Deny` closes the rest;
- `ankka.cloud/edge-admits: all` (the Gateway's `ankka-denied`, in the `gateway` component,
  `defaultAction: Allow`): `Deny` each denied range.

The components' manifests state `defaultAction` and never `rules`, so whatever applies them (a
person, Flux) does not own the field the operator writes, and before the operator has acted a
closed path is closed to everyone. An installation's own routes are guarded the same way: a
`SecurityPolicy` with the label and `defaultAction: Deny`.

**Rationale**: kustomize copies a scalar, not a comma-separated string into a list, and a route's
policy replaces the Gateway's, so the lists are needed in several objects; writing them by hand in
each is how a list falls out of step. The cost, accepted: the operator's role gains
`gateway.envoyproxy.io` `securitypolicies` and `backendtrafficpolicies`, and the comment that it
"cannot change where traffic enters" is rewritten to say what it can now do: refuse addresses.

A value that is not a list of ranges fails the operator's start, naming the variable, as a bad
base domain does. The local overlay states `trustedRanges: "0.0.0.0/0,::/0"` (FR-017).

## R10. The installation's limits

**Decision**: two platform values, numbers of requests a minute: `requestLimitDefault` ("1200";
"60000" in the local overlay) and `requestLimitCeiling` ("12000"; "60000" local). The default
goes to the Gateway's policy (R2) and to the control plane as `ANKKA_REQUEST_LIMIT_DEFAULT`; the
ceiling to the control plane as `ANKKA_REQUEST_LIMIT_CEILING`. `EdgeSettings.from(config)` in the
control plane reads `ankka.controlplane.edge.{default-limit,limit-ceiling}`, refuses at start a
value that is not a positive whole number or a ceiling below the default, and is passed to
`ServiceEndpoint` (the ceiling check) and `InstallationEndpoint` (the report), as `TopicPolicy` is.

**Rationale**: a minute is the period the spec's figures are in; one period for the installation
keeps the replacement a number and the comparison a rate. A descriptor's limit is compared as a
rate: `requests × 60 ≤ ceiling × seconds(per)`, in `Long`. The check needs the installation's
value, so it is the endpoint's, beside the object-storage and erasure checks, and not in
`ServiceSpec.problems`, which the CLI runs without one (FR-027's shape rules are there). FR-032
follows from where the check is: nothing re-reads a stored descriptor against the ceiling.

## R11. The Gateway's connection bounds and the caller's address

**Decision**: a `ClientTrafficPolicy` `ankka-clients` on the Gateway: `connection.connectionLimit.value: 10000`,
`timeout.http.requestHeadersReceivedTimeout: 10s`, `timeout.http.idleTimeout: 60s`, and `path.escapedSlashesAction:
UnescapeAndRedirect` written out though it is the default. No `clientIPDetection`: the address is
the connection's peer and a caller's `X-Forwarded-For` is not believed. The `EnvoyProxy` states
`envoyService.externalTrafficPolicy: Local`, the API's default, so that it is pinned by
`RemoteOverlaySuite` and not by a default.

**Rationale**: the wait is for a request's headers, not its body: the storage routes take bodies
of gigabytes. FR-005's check is a command in the install pages: a request to the control plane's
public name, then the gateway's access log line for it, whose downstream address must be the
caller's.

**To prove (P1)**: the proxies see the caller's address, on kind and again through a cloud load
balancer. On kind every request from the host arrives from the node's bridge address, which is
why P1 on kind proves only that the address is a peer's and not a proxy's own; the cloud proof is
the installation's, named in the install page.

## R12. What a member reads

**Decision**: `ServiceStatus` gains `edge: Option[EdgeStatus]`: the limit that holds
(`rateLimit`, and `default: true` when it is the installation's), the path rules as stated, a
`state` (`holding`, `pending`, `rejected`, `not exposed`) and a `reason`. `Service.toStatus` fills
the stated parts; `ServiceEndpoint` adds the default from `EdgeSettings`, as `withHostname` adds
the hostname. The state comes from `AnkkaServiceStatus.edge` through `StatusIngest`, carried on the
observation event as an optional field. The CLI prints a `protection` block; `get_service` returns
the wire type whole, so the agent tool needs only its description changed. `Installation` gains
`requestLimits: Option[InstallationRequestLimits]`, printed by `ankka installation`.

## R13. Tests, and where each scenario runs

**Decision**:

- Offline: `DescriptorSuite` (shape rules), `EdgeRulesSuite` (ceiling as a rate),
  `ServiceProjectionSuite`, `AnkkaServiceCodecSuite`, `CrdSchemaSuite` (the nested `edge` object,
  field for field), `EdgeRenderingSuite` and a golden fixture in the operator,
  `RenderingUnchangedSuite` untouched for a service with no protection, `EdgeSettingsSuite`,
  `StatusIngestSuite`, `EventCompatibilitySuite`, `InstallationFactsFeatures`,
  `InstallationCommandSuite`, `RemoteOverlaySuite` (every new value arrives; the sign-in host has
  three routes with one hostname; no policy ships with rules), `OperatorManifestSuite` (the role's
  new group, pinned exactly).
- `features/edge-protection/` on k3s, by `EdgeProtectionClusterFeatures` in `controlplane`'s tests
  (`GatewayStack`, the operator, the real CLI), with the default set low by the suite. The scenarios
  that need the issuer (`platform-hostnames.feature`) run in `EdgePlatformClusterFeatures`, which
  adds `KeycloakStack`. Scenarios no cluster suite can reach are tests named after them: the
  refusal outlines in `DescriptorSuite`/`ServiceEndpoint`'s suite, the installation's report in
  `InstallationFactsFeatures`, the local platform's two in `RemoteOverlaySuite`.
- A request "from the client address X" on k3s is a request from a pod, whose address the suite
  reads and names in the ranges it applies; two addresses are two pods.

## R14. The proofs, first in the build

| | Proves | If it fails |
|---|---|---|
| P1 | the proxy's downstream address for a request from outside the cluster is the caller's | the build stops: nothing here works |
| P2 | a route's limit policy replaces the Gateway's; path and method routes take precedence as Gateway API says | stops |
| P3 | (dropped with the exemption, R9's second answer) | n/a |
| P4 | a Gateway-level limit counts each route apart | the operator writes a policy for every exposed service |
| P5 | the spellings of a closed path; `targetSelectors` reaches a later route | `targetRefs`, policy first |
| P6 | every documented sign-in with the three routes; the sign-in host's spellings | add the missing public prefix |
| P7 | 200 token posts at once: 120 reach the issuer; the 429's headers; gRPC's status | assert what is seen; stop if not limited |

P6 needs the sign-in host's three routes and is proved with them, in Phase 4 of the tasks; each
other is a case of `EdgeProofsClusterSuite`, kept afterwards as a regression of the gateway's
behaviour at the pinned release.

## Decisions the person made in this design

- The telemetry store's route is closed in this feature.
- The shipped default is 1,200 a minute and the ceiling 12,000.
- The descriptor's names stand: `edge`, `rateLimit`, `rules`, `path`, `methods`, `allowFrom`.
- The glossary's 19 terms; the features say "protection".
- The proofs are the build's first phase.
- The token route's limit is 120 a minute.
- The local platform states 60,000 a minute.
- The operator fills in the address lists.
- No address is exempt from the sign-in limit.
- FR-036 is narrowed: closed from first exposure, closed when the gateway refuses, waiting (and
  shown as waiting) while a path newly closed on an exposed service is programmed.
- A service that closes a path is held, with no backend, until the gateway accepts its policy.
- Each method a path rule names, and the sign-in host's two kinds of post, are counted apart.
- A limit is what an address may send at once, given back evenly; the figures stay.

## Proofs, as run

2026-12-19, by hand on k3s v1.35.1 with Envoy Gateway v1.9.5 and plain HTTP, two client pods and
`traefik/whoami` as the backend; `EdgeProofsClusterSuite` repeats them behind the platform's own
Gateway.

| | Seen |
|---|---|
| P1 | the access log's `downstream_remote_address` and the backend's `X-Envoy-External-Address` are the client pod's; a client's own `X-Forwarded-For` is passed on and not believed |
| P2 | a route's policy of 10 answers 10 and the Gateway's 5 does not also apply; `/login` has its own count, `/logins` does not draw on it; a `POST` route is preferred to one for every method; `POST` and `PUT` of one route are counted apart; a second route on `/` for every method is never reached (R4) |
| P4 | at 5 a minute, 5 of 8 at one route, and the same address is answered at the other route and the other address at the first. No fallback needed |
| P5 | `/%61dmin`, `//admin`, `/admin//x`, `/items/../admin`, `/items/%2e%2e/admin`, `/admin;x=1/y`, `/./admin`, `/items/..;/admin` are 403; `/admin%2fx` and `/items/..%2fadmin/x` are redirected to `/admin/x`; `/admin%00/x` is 400; `/admin%3bx/y` and `/ADMIN/x` reach the service, whose own first element is then `admin;x` and `ADMIN`. A route made after the policy is covered by `targetSelectors`. A route with no backend is 500 and the policy over it is `Accepted` at its generation; a policy with no route has no status at all |
| P7 | 120 of 200 posts sent at once; 144 of 200 sent over 12 seconds (R3). 429 carries `x-ratelimit-limit`, `-remaining` and `-reset`; gRPC ends with status 14, message `local_rate_limited`, on HTTP 200 |
| others | `defaultAction` with no `rules` is admitted and is that action for everyone. A policy made invalid reads `Accepted: False`, reason `Invalid`, at its generation; its route answers 500, and 403 where the rest of the policy still closes it |

P6 is proved with the sign-in host's routes (T025). The suite ran green, 8 of 8, at 12:24 the same
day: no fallback was taken.

## Found during implementation

- A service's public buckets have routes with its identity labels, so an authorization that selected
  by those would close a bucket beside a path. The routes protection covers carry a label of their
  own, `ankka.cloud/edge`, and path rules' routes `ankka.cloud/edge-rule` beside it.
- A held route is released by an acceptance of the rules being written, told by a digest the operator
  notes on the authorization, not by any acceptance: ranges can change while a service is held.
- Two rules that close one path for different methods would be two answers to one question, since a
  path is closed whatever the method. Refused when applied (data-model.md).
- A rollback applies an earlier descriptor, so it is held to the ceiling too.
- A service exposed again after it was unexposed answers 503 for some seconds, until the gateway has
  the route's backend TLS policy; that is as it was before this feature. Its limit holds from the
  first request, and before the member is shown that it does (six exposures, watched).
- The ceiling as a rate alone allowed an hourly limit to be a burst of sixty times it, so it bounds
  the number of requests as well (decided by the person, after the review).
- The gateway decodes unreserved characters alone before it compares: with `/@admin` and
  `/v1/items:export` closed, `/%40admin` and `/v1/items%3Aexport` answered 200 on v1.9.5. A path rule
  holds no other character (decided by the person, after the attack review).
- The header wait starts at a request's first byte. Measured on v1.9.5: half a request closed after
  11 s; a connection that sent nothing, and one idle after an answer, still open after 120 s; with
  `idleTimeout: 20s` both closed, after 20 and 26 s. Set to 60 s (decided by the person).
- A service's policy deleted by hand is written again within a second: the operator watches them.
- The checks can fail: with the sign-in host's closed policy allowing by default and a path rule's
  route left without its limit, the closed-path outline, the published spellings and the path rule's
  scenario went red and the scenarios beside them stayed green (2026-12-19).
- The range parser is `AddressRanges` in `core`, compiled by the operator as `PlatformVariables` is,
  rather than one in each.

## Design finished

2026-12-19: the build ran the analysis in full, because the design's last round had searched the
text and not read it, and this section had been written on that. It found one HIGH (the order of
two writes is not the order the gateway sees them in, R6), two MEDIUM (counts per method, R4 and R7;
a limit on `/` that would never count, R4) and wording. All are applied above, two of them as the
person decided. Nothing above LOW remains.
