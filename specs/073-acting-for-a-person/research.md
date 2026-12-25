# Research: A service acts for a person, on that person's leave

Decisions for [plan.md](plan.md), numbered. The spec's twelve clarifications are not repeated
here; each decision below is one the spec left to the plan. Code named here was read on `main` at
`67e437a` (ankka 0.22.0 plus what followed), 2026-12-24, by four read-only passes over the tree.
Where a fact was inferred and not seen run, it is in *Verify first, gathered* at the end.

Abbreviations: `CP` = `controlplane/src/main/scala/ankka/controlplane`, `API` =
`controlplane-api/src/main/scala/ankka/controlplane/api`, `HTTP` =
`modules/http/src/main/scala/ankka/http`, `RT` = `modules/runtime/src/main/scala/ankka/runtime`,
`OIDC` = `modules/auth-oidc/src/main/scala/ankka/auth/oidc`, `OP` =
`operator/src/main/scala/ankka/operator`, `CLI` = `cli/src/main/scala/ankka/cli`.

## R1. The control plane issues the token, with the keys it signs machine tokens with

**Decision**: a token under a leave is signed by the control plane with `MachineKeys`
(`CP/auth/MachineKeys.scala`), under the issuer `MachineSettings.issuer` (`https://api.<base>`),
and published through the JWKS the control plane already serves on its main port and on the
`keys` port, 7629. Nothing is asked of the installation's issuer (Keycloak), and nothing is made
in it.

Claims ([contracts/token.md](contracts/token.md)): `iss`, `aud: ["ankka"]`, `typ: Bearer`,
`iat`/`nbf`/`exp` (five minutes), `jti`, `sub` (the person's subject), `name`, `act: {"sub":
"service:<project>/<service>"}` (RFC 8693), and `ankka_leave: {id, reference, allows,
organizations?, issuer}` where `issuer` is the URL of the issuer the person was signed in with
when they gave the leave.

**Rationale**: the control plane holds no credential for the issuer's administration, by design
(`.claude/rules/control-plane.md`), and a `KeycloakRealmImport` is one-shot, so anything that
needs a new client or a token-exchange permission in the realm is a job done by hand on every
existing installation, which FR-005 and FR-032 forbid. The control plane already signs tokens,
rotates the keys every thirty days, and every service instance already reads those keys
(`machines.json` in the `ankka-project` ConfigMap, `HTTP/MachineTokens.scala`). A service built
before this feature refuses the token as it should: `MachineTokens.verify` answers "subject is
not a machine" and `OidcVerifier` "issuer not accepted", so an old instance challenges it.

**Alternatives**: Keycloak's token exchange (RFC 8693 at the issuer): needs a confidential client
per acting service and a realm permission, made by an administrator. A second key set for leave
tokens: a second rotation, a second JWKS and a second file on every pod, for no separation that
`act` and `sub` do not already give (a machine's subject is `machine:…`, a leave token's never
is).

## R2. One entity, `leave`, from asked to ended; its id is the digest of its code

**Decision**: `LeaveEntity` (event sourced, component id `leave`) holds a leave through its whole
life: `asked → given | declined | lapsed`, and `given → ended(how)`. Its id is the lower-case hex
SHA-256 of the code; the code itself is in no event and no state. The leave's public id is that
digest. The code is eight characters from a twenty-letter alphabet with no vowels, shown as
`WDJB-MJHT` (the device grant's shape), valid for the request's open time (ten minutes).

Events: `LeaveAsked(service, terms, askedAt, openUntil)`, `LeaveGiven(person, display, issuer,
bound, at)`, `LeaveDeclined(person, at)`, `LeaveLapsed(at)`, `LeaveEnded(how, by, at)` with `how`
one of `service`, `person`, `bound`, `with-service`, `refused`. Commands (wire names): `ask`,
`give`, `decline`, `end`, `lapse`; queries `get`, `standing`.

`bound` and `openUntil` are instants in the state, and every read derives from them: a leave past
its bound is ended whether or not `LeaveEnded(bound)` has been recorded yet. A timer
(`ankka_timers`, one per leave) records the lapse or the end at the bound so that the record and
the person's list say so without being read.

**Rationale**: one writer for the whole life makes "answered at most once", "no token under an
ended leave" and "a code is good for one answer" properties of one actor's fold, which the entity
test kit already runs in every order. Keying by the digest means answering by code is one entity
lookup and no view (a view lags, and a code is used within seconds of being issued), and that the
journal holds no code (`EventCompatibilitySuite` asserts the absence, as it does for a deploy
token's secret).

**Alternatives**: a request entity and a leave entity: giving becomes two writes with a gap
between them. A leave id of its own with a code-to-id view: the answer route would read a
projection that may not yet hold a request made a second ago.

## R3. Who asks is read from the certificate; who answers, from the person's token

**Decision**: one `LeaveEndpoint`, prefix `/leaves`, with the ACL
`Acl.anyOf(ControlPlaneAcl.oidc…, Acl.allowCallers(Callers.anyService))`, and each route decides
which of the two it takes, as `CP/erasure/ErasureRoutes.scala` does (`filerOrMember`). The asking
service is `Caller.Service(project, name)` from the client certificate on the control plane's
main port, which is mutual TLS in a cluster; `Caller.Local` is handled explicitly, as there.
Routes: [contracts/control-plane.md](contracts/control-plane.md).

Asking checks, in the endpoint (cross-entity checks live in endpoints): the installation admits
acting for people; the service exists and its current descriptor declares `actsForPeople`; the
service's organization admits acting for people; `allows` is `read`; the organizations named
exist to the asker no more than to anyone (they are not checked: a leave naming an organization
the person is not in opens nothing there); the length is within the bound.

Giving checks: the principal is a person (not `kind=deploy-token`, not a machine, no `acting`);
the person is a member of the service's organization, or the service is one of the installation's
own (R14); the request is open.

**Rationale**: the precedent exists, the network policy already admits every managed workload to
port 9000, and the runtime already has a client that calls the control plane over the service's
certificate (`RT/ControlPlaneHttp.scala`, used by erasures and secret reads).

## R4. A leave token is admitted on the control plane through a per-node index

**Decision**: `ControlPlaneAcl.composite` gains a third branch. A bearer with two dots whose
unverified `iss` is the control plane's own issuer is verified against `MachineKeys`' public keys
and looked up in `LeaveIndex`, a per-node `RuntimeExtension` built exactly as `DeployTokenIndex`
is (cold replay of the `leave` journal, live follow, write-through `admit` on give and `evict` on
end from the node that handled it, ended ids remembered). An ended or unknown leave is a 401, the
same words as an expired token. The principal is `subject = sub`, `name`, no email, no roles,
`acting = Acting(project, service, leave, reference, allows)`.

Because the principal carries no roles, it is never a platform administrator (FR-014), and
because it carries no verified email, no invitation is ever claimed through it (FR-009;
`InvitationClaim` reads only a verified email).

`Authorization` (`CP/auth/Authorization.scala`) gains, in `require` and `visible`, for a
principal with `acting`: the organization must be within the leave's reach (else the entity's own
`no such organization`), and must admit acting for people (else 403, `organization '<id>'
refuses acting for people`; `MembershipAnswer` gains `actingRefused`).

**Rationale**: `Acl.Authenticate` is synchronous on the server's dispatcher, so the check cannot
ask an entity. The index makes an ended leave refused on the control plane within a second
everywhere and at once on the node that ended it, which is stricter than the spec's "within the
token's life" and costs what deploy tokens already cost.

## R5. Issuing a token asks the entity, then signs

**Decision**: `POST /leaves/{leaveId}/token` reads the calling service from the certificate,
asks `LeaveEntity.standing` (a query, answered by the one writer in order), refuses unless the
leave is given, not past its bound, and given to exactly that service, and then signs. The
refusal of an ended leave says how it ended (FR-026). Issuing writes nothing to the journal.
`TokenBucket` limits each leave to sixty tokens a minute per node.

**Rationale**: a token read from the index could be issued by a node that has not yet heard of
an end made on another node; asking the entity makes "a new exchange is refused" true the moment
the end is recorded. A token signed a moment before an end lives at most five minutes, which is
the bound the spec gives.

## R6. On a service's route: verified in `http`, turned into a principal by `Oidc`, enforced in the admitter

**Decision**, in three parts.

*Verifying.* `HTTP/MachineTokens.scala` is generalised: its checks up to the subject become
`PlatformTokens.verify`, which answers the claims; the machine path keeps its rule (subject a
machine, certificate the gateway's). A new `LeaveTokens` in `http` takes any request's bearer
whose unverified `iss` is the platform's issuer and which carries `act`, verifies it with the
same keys, and puts a `VerifiedLeave` on the `RequestContext` (`context.leave`). It runs for any
calling workload, under TLS or not, since an acting service calls directly and not through the
gateway. It stays JDK-only: `http` gains no dependency.

*Becoming a principal.* `Oidc`'s `Issuers.apply` (`OIDC/Oidc.scala`) admits a request with
`context.leave` when one of the service's listed issuers has the URL the token's
`ankka_leave.issuer` names: the principal's `issuer` is that listed name, `subject` the person,
`acting` set. A service that does not list that issuer challenges the token (FR-016's "lists the
installation's issuer"). The sidecar uses the same `Oidc`, so every process language is covered
by this one change. The control plane's own ACL reads `context.leave` too (R4).

*Enforcing.* `Admitter.decide` (`HTTP/Admission.scala`), the one place an HTTP ACL becomes a
decision, runs `ActingRules.check` after an `Allow` whose principal has `acting`:

1. the route refuses acting services → Forbidden, `this route admits no service acting for a
   person`;
2. the leave is read only and the route is not a plain GET route (reached by GET or HEAD), not
   marked as only reading, or is a socket route → Forbidden, `the leave is read only`;
3. the project's acting file (R8) says the organization refuses acting for people → Forbidden;
4. the leave names organizations and the service's organization is not one of them, or is
   unknown → Forbidden.

`grpc/Admission.scala` has its own copy of the decision and gains the same call: a gRPC method is
admitted under a read-only leave only when marked as only reading. An MCP endpoint's routes are
POST and are refused by rule 2 before any tool is considered.

`Principal` (`HTTP/HttpEndpoint.scala:63`) gains `acting: Option[Acting] = None`;
`Acting(project, service, leave, reference, allows)`.

**Rationale**: the answer to "what does a route under `Authenticate` answer to another project's
service presenting a person's token" is, today, *admitted*: `Admitter.decide` passes only the
context to the authenticator and nothing compares the calling workload with the principal. So
FR-020 needs no grant and no new rule; what this feature adds is that the service can no longer
be mistaken for the person. Enforcing in the admitter and not in `Oidc` means a route's own
`Acl.Authenticate(fn)` that builds a principal with `acting` gets the same rules.

**Alternatives**: verify inside `auth-oidc` with nimbus: the control plane's issuer would have to
be a listed issuer on every service, which is configuration FR-016 says is not added.

## R7. A route's two enforced marks are route fields, not description

**Decision**: `Route` (`HTTP/HttpEndpoint.scala:211`) and `StreamRoute` gain `onlyReads: Boolean`
and `refusesActing: Boolean`; `DeclaredMethod` (`grpc/GrpcEndpoint.scala:167`) gains `onlyReads`
and `refusesActing`. They are stated by scope, as `withAcl` is: Scala `onlyReading { … }` and
`refusingActingServices { … }`, each also available for a whole endpoint as an overridable
member. `answersForCaller` is description only: `Description.answersForCaller`, stated with
`described(_.answersForCaller)` or for the endpoint. The OpenAPI document
(`HTTP/openapi/OpenApi.scala`) writes `x-ankka-reads: true` from the route's field and
`x-ankka-answers-for-caller: true` from its description, and neither otherwise.

Per language ([contracts/sdks.md](contracts/sdks.md)): Java `@OnlyReads`,
`@RefusesActingServices`, `@AnswersForCaller` on a method or a class; Kotlin the same
annotations and `onlyReading { }` / `refusingActingServices { }` in the routes DSL; Python
`only_reads=True`, `refuses_acting=True` on a route decorator and on the endpoint class;
TypeScript `RouteOptions.onlyReads`, `.refusesActing`; Go `.OnlyReads()`, `.RefusesActing()`
chained on a route; Rust `.only_reads()`, `.refusing_acting()`. In the protocol, `Route` gains
`only_reads = 9` and `refuses_acting = 10`, `Endpoint` gains the same two at 6 and 7
([contracts/protocol.md](contracts/protocol.md)).

**Rationale**: the comment on `described` says a description changes nothing of what a route
answers, and the router never reads one at request time. A mark that decides admission must not
live where the code promises nothing is decided. Java and Kotlin have one ACL per endpoint class
for HTTP, but these are not ACLs: they are facts about a route, and an annotation on the method
is where Java already says such facts.

The answering-for-caller mark exists only where a document does (Scala, Java, Kotlin), as the
spec says; the protocol carries no route descriptions and gains none here.

## R8. An organization's refusal reaches instances as a file beside the grants

**Decision**: `AnkkaProjectSpec` gains `acting: Option[ProjectActing]`,
`ProjectActing(organization, refused)`; `Projection.projectSpecOf` writes it (the one function
both the trigger and the sweep use); `OP/ProjectConfig.scala` renders `acting.json`
(`{"organization":"acme","refused":false}`) into the `ankka-project` ConfigMap, beside
`grants.json`. `HTTP/ActingFile.scala` reads it as `GrantsFile` reads grants: beside the file
`ANKKA_PROJECT_DECLARATIONS` names, checked by modification time at most once per
`ankka.grants.reload-interval` (ten seconds), last good value kept, missing file = not refused
and organization unknown. No pod template changes and nothing is rolled.

The `Organization` entity gains `actingRefused: Boolean` and the events `ActingRefused` and
`ActingAdmitted` (commands `refuse-acting`, `admit-acting`, owner only); a consumer reprojects
every project of the organization when either is recorded.

**Rationale**: this is the channel that already carries a change to running instances within two
minutes with no restart, and the scenario asks for exactly that bound. The organization's id is
needed there anyway for FR-047 (R6, rule 4).

**Consequence, said in the docs**: with an operator older than this release the file is missing,
so an instance does not know its organization and refuses a leave that names organizations. A
leave that reaches all the person's organizations is unaffected.

## R9. A stream opened under a leave ends with its token

**Decision**: `Router` registers an SSE or streamed answer admitted with `context.leave` as a
`Revocable` with a deadline at the token's `exp`; the server's existing timer ends it through the
same kill switch a revoked grant uses. A socket is never admitted under a read-only leave (R6).

**Rationale**: found while planning: streams admitted by `Authenticate` are never re-checked, so
without this an acting service could hold a stream open for hours past the leave's end.

## R10. Reads are counted in a table, one atomic increment per read, before the answer

**Decision**: `LeaveReads` (`CP/leaves/LeaveReads.scala`) keeps the table `leave_reads(leave_id,
reading, answered, refused, first_at, last_at)` in the control plane's own database, created by
code at start as `ReadRecordStore` creates `secret_reads`, with an in-memory twin for suites.
`HttpServer` gains one generic hook, `withAnswerObserver((context, route, status) => Unit)`,
called on the request's own virtual thread after the handler has produced its answer and before
it is written. The control plane registers an observer that, for a request whose principal has
`acting`, runs one statement: `INSERT … ON CONFLICT (leave_id, reading) DO UPDATE SET answered =
answered + 1` (or `refused`). `reading` is the method and the path as requested, without its
query (`GET /projects/shop`). Answered is a status below 400; refused is 401, 403, 404 or 409; a
5xx is neither. An increment that cannot be written turns the answer into a 503.

A leave's counts are read at `GET /leaves/{leaveId}/reads` by the service it was given to or the
person who gave it; anyone else is answered as for a leave that never existed. Rows are swept
ninety days after the leave ended, with the leave's row.

**Rationale**: one statement by the node that served the read is atomic, so no read is counted
twice and none answered uncounted, with no flush, no sequence numbers and nothing between two
parties to be late or repeated. It is one indexed write per read under a leave, on a path that
already reads an entity. The journal gains nothing per read, which the clarification asked for.

**Alternatives**: counters in each node's memory, flushed to the entity: a flush retried after a
timeout counts twice unless every flush is numbered, a crash loses what was not flushed, and the
arrangement needs a model. Counting from recorded spans: a span's outcome is not the request's
status.

## R11. The acting service on the record

**Decision**: control plane: `Actor` (`CP/domain/model.scala:16`) gains `acting:
Option[ActingRecord] = None` (`project`, `service`, `reference`, `leave`), carried in command
metadata as `ankka.actor.acting.{project,service,reference,leave}`; the wire `HistoryActor`
gains the same optional field; `Output.history` appends `via <service> of <project> (<reference>)`
and the console's history page the same. The leave's own events carry the person and the service
by construction, and `GET /leaves` is their reader. `EventCompatibilitySuite` pins that an event
without the field still decodes.

Services: the runtime's attribution (`RT/Attribution.scala`) stays one string in metadata under
`ankka-attribution`, and a second key, `ankka-attribution-acting`, carries
`service:<project>/<service> <leave> <reference>`; `JournalRecord` gains `acting` beside
`attribution`, omitted when absent; `CommandContext.acting` / `EventContext.acting` read it; the
protocol's event and command messages gain one optional field each. The HTTP entry span gains
the attributes `acting` and `leave` through `Recorder.withAttribute` (exported as
`ankka.acting`, `ankka.leave`).

**Rationale**: no change can be made under a read-only leave, so on the control plane the new
`Actor` field is exercised by a decoded fixture and by rendering (the scenario "an actor that
acted under a leave is shown…" is exactly that), and by the leave's own events. On a service a
GET route's handler can record an event, and that is where FR-031 is proven end to end.

## R12. The leave page is the console's; the command line answers the same routes

**Decision**: the console gains `/leaves` (the person's leaves: list, end, counts) and
`/leaves/answer` (enter or receive `?code=`, be shown the terms, give or decline), both working
with scripts off as every console page does, signing the person in through the existing
`ankka-console` client. The control plane is told the console's address by a new setting,
`ankka.controlplane.console-url` (`ANKKA_CONSOLE_URL`), filled by a kustomize replacement from
`ankka-platform.consoleAuthority` that lives in the console component, so an installation that
leaves the console out has none. With it, a leave request's `address` is
`<console>/leaves/answer?code=<code>`; without it, the answer has no `address`.

The command line gains a top-level word, `ankka leaves`: `give <code>` (prints the terms and asks,
`--yes` to skip), `decline <code>`, `list`, `end <leave>`, `reads <leave>`. It is added to
`Main.builtIn`. The gateway's route for the control plane gains a request limit on
`/leaves/answer/` per client address, as `/oauth/token` has, and the endpoint limits answers per
person with `TokenBucket`.

**Rationale**: the person's decision (Clarifications). The console already holds the only
browser sign-in in the installation, and its parity check (`console/e2e/parity.ts`) forces every
new control plane route to be exercised through it or listed as not through it.

## R13. Declaring: one descriptor field, no change to a pod

**Decision**: `ServiceSpec` gains `actsForPeople: Boolean = false` (`API/descriptors.scala`).
`ServiceEndpoint` refuses an apply that declares it when the installation refuses acting for
people, as `erasureProblems` refuses what the installation cannot do. `ServiceStatus` gains
`actsForPeople`, and `ankka services get` and the console's service page show `acts for people`.
The field goes no further: not to the `AnkkaService` resource, the operator or the pod.

When a service is deleted, or applied without the declaration, a consumer on the service's
events (`LeaveLifecycle`) ends every standing leave of that service with `how = with-service`,
finding them through the view `LeaveRows` (by service and by person).

**Rationale**: the control plane is the only reader of the declaration: it decides who may ask.
The runtime's leave client needs only the control plane's address, which every pod's
configuration already has (`ankka.secrets.records-url`; R15). Adding nothing to the pod means
declaring it rolls nothing.

## R14. Installation settings

**Decision**:

| ConfigMap key | Variable | Config | Values | As shipped |
|---|---|---|---|---|
| `actingForPeople` | `ANKKA_ACTING_FOR_PEOPLE` | `ankka.controlplane.leaves.acting` | `admitted`, `refused` | `admitted` |
| `leaveBound` | `ANKKA_LEAVE_BOUND` | `…leaves.bound` | a duration, 5 minutes to 24 hours | `8h` |
| `actingOwnServices` | `ANKKA_ACTING_OWN_SERVICES` | `…leaves.own-services` | `project/service`, comma separated | empty |
| (console component) | `ANKKA_CONSOLE_URL` | `…console-url` | a URL or empty | from `consoleAuthority` |

`LeaveSettings.from(config)` beside `OrganizationPolicy`: any other value stops the control plane
at start, naming the key. With `refused`, a start-up pass ends every standing leave with `how =
refused` (the "comes to refuse" of FR-033 is a restart with the setting changed). `GET
/installation` reports the first two. The request's open time (ten minutes) and the token's life
(five minutes) are constants. The names are added to `PlatformVariables.PlatformOnly`, and
`RemoteOverlaySuite` gains the keys.

## R15. The service's side: one client, `Leaves`, on every context that may call a service

**Decision**: `ankka.sdk.Leaves` in `modules/sdk`, beside `ServiceClient` and `Erasures`, over a
transport the runtime supplies (`RT/leaves/ControlPlaneLeaves.scala`, on `ControlPlaneHttp`):

- `ask(terms): LeaveRequest` (`code`, `address: Option`, `openUntil`)
- `outcome(code): LeaveOutcome` (`Open | Given(leave, person, bound) | Declined | Lapsed`)
- `token(leave): LeaveToken` (`value`, `expiresAt`); the runtime caches one per leave until a
  minute before it expires
- `end(leave)`, `reads(leave)`
- `acting(leave): ActingClients`, with `.service(name)` / `.service(project, name)` (a
  `ServiceClient` that adds `Authorization: Bearer <token>`) and `.controlPlane` (`get(path)`,
  through `ControlPlaneHttp` with the token)

Reached as `clients.leaves` in endpoints and `leaves` in every context that already offers
`services` (not an entity's handlers, as for `services`). The address is a new setting
`ankka.controlplane.url`, which `ankka.secrets.records-url` defaults to and which the Kubernetes
overlay sets; no variable is added to a pod.

In the protocol ([contracts/protocol.md](contracts/protocol.md)) these are six new calls on
`Client` (`AskLeave`, `LeaveOutcome`, `LeaveToken`, `EndLeave`, `LeaveReads`,
`ControlPlaneRead`), protocol 1.25. Calling another service under a leave needs no protocol
change: the SDK takes the token and sets the header on the existing `ServiceRequest`.

**Rationale**: "a behaviour an older runtime must refuse is a new call, not a new field"
(`.claude/rules/sidecar.md`): an older sidecar answers `UNIMPLEMENTED` and the SDK names the
version. `AskErasure` (1.23) is the precedent for a handler asking the control plane as the
service, in all four process SDKs.

## R16. HEAD is answered by the router, for every language at once

**Decision**: `Router.matched` (`HTTP/HttpServer.scala`) treats a HEAD request as a GET when
choosing among plain routes (`Route`), runs the admission and the handler exactly as for the
GET with `context.method = "HEAD"` kept for the admitter and the span, and writes the answer's
status and headers with an empty entity and the GET's `Content-Length`. Stream, SSE and socket
routes are not matched by HEAD, and a path with no GET route answers as today (405). The
process behind a sidecar is handed the request as a GET: the protocol does not change and no SDK
declares anything. pekko-http's `transparent-head-requests` stays off, so the rule is the
router's and is the same on the sidecar's server.

**Rationale**: the person's decision (Clarifications). Done in the router it is one change,
proven once per language by a conformance case, with no protocol minor and no SDK surface.

**Alternatives**: a `head` verb in every SDK and `HEAD` in `Route.method`: seven SDK surfaces and
a discovery gate for something a handler has nothing to say about. pekko's transparent HEAD: it
would bypass the router's own matching, ACL and span.

## R17. Members of named projects live in the organization's own state

**Decision**: `Member` (`CP/domain/model.scala:73`) gains `projects: Option[Set[String]] =
None`; `Invitation` the same. Events: `MemberInvited.projects` and `InvitationClaimed.projects`
(defaults `None`), `MemberLimited(subject, projects)`, `MemberLimitRemoved(subject)`. Commands
get new wire names, never a changed payload: `invite-to-projects`, `limit-member`,
`unlimit-member`. The fold of the existing project release (`release-project`, sent when a
project is deleted) also removes the project from every member's set. `role-of` answers
`MembershipAnswer(role, exists, disabled, projects, actingRefused)`.

`Authorization` enforces it beside the project token's scope, in the same places: `project(…)`
answers `no such project '<id>'` for a project outside the set; `refuseScoped` becomes
`refuseLimited` and gives the same 403 on organization routes to a project token and to a
limited member; `GET /projects` filters by the set. A limited member may read the organization
itself (`GET /organizations/{id}`), with projects and usage counted over their set only. An
owner cannot be limited (the entity refuses, "an owner is a member of every project"), and
making a limited member an owner removes the limit. `MemberSummary` gains `projects`.

The call sites that reach projects without `authz.project` are each given the rule: `POST
/projects/{id}` (refused), `GET /erasures`, `GET /organizations/{id}/grants` (refused, an
organization route), `OrganizationSummary`.

**Rationale**: a project token's scope is a claim on its principal, but a person's token comes
from the issuer and carries nothing of the control plane's; the organization entity is what is
asked on every request, so a limit recorded there takes effect on the next request, as removal
does.

## R18. Whether a person may read is asked of the entities and nothing else

**Decision**: `GET /projects/{projectId}/readers/{subject}` → `{"subject", "mayRead"}`. The asker
passes `authz.project(principal, projectId, write = false)` first (so a project the asker cannot
read answers `no such project`); then the control plane asks the project's organization
`role-of(subject)` and applies the limit of R17. It claims nothing for the subject, records
nothing and counts nothing against them; under a leave it is one counted reading of the asker's.
A platform administrator's standing is not part of the answer: it lives in the token and the
subject alone does not show it, and the docs say so.

## R19. Since when: a time folded with the lifecycle, not with the report

**Decision**: `ServiceObserved` gains `at: Option[Instant] = None`, set by `ServiceEntity.observe`
from its clock; `Service` state gains `since: Option[Instant]`; `Service.fold` sets `since` only
where the lifecycle word changes (in `onObserved` and in each of `onApplied`, `onPaused`, …, from
the event's `at`). `ServiceStatus` gains `since`. `ServiceRowsView` applies the same rule.

The dedupe that keeps the journal from growing is unchanged: `ServiceEntity.observe` compares
`onObserved(event)` with the current state, and an observation that restates the lifecycle
leaves `since` as it was, so the states are equal and nothing is recorded. A state folded from a
journal written before this release has `since = None` until the next transition.

## R20. On a developer's machine: a desk that stands in for the control plane

**Decision**: `LeaveDesk` (`RT/leaves/LeaveDesk.scala`, JDK and `http` only) is an in-memory
implementation of the service-facing leave routes and of an issuer: it holds people, leave
requests and leaves, signs person tokens and leave tokens with a key made at start, and serves
its JWKS. Three things host it:

- `AnkkaTestKit` (and `testkit-java`): in the kit's JVM; `ankka.leaves.desk = in-memory` points
  the runtime's `Leaves` transport and `LeaveTokens`' keys at it. `testKit.leaves.give(code,
  person)`, `.decline`, `.end`, `.next()`.
- The sidecar, when `ANKKA_LEAVES_DESK=local`: for the process languages' integration kits, with
  the desk's control routes under `/_ankka/desk/` guarded by the local caller token.
- `ankka local up`: one infrastructure container, `ankka-desk` (the sidecar image, main
  `ankka.sidecar.LocalDeskMain`), started when any service of the project declares
  `actsForPeople` or `local.json` names `people`. The command sets on every service
  `ANKKA_CONTROLPLANE_URL` (the desk), `ANKKA_MACHINE_ISSUER`, `ANKKA_MACHINE_JWKS_URL`, and adds
  an issuer named `local` to `ANKKA_AUTH_ISSUERS` (the desk, audience `local`) unless the
  project's values already list one of that name. `local.json` gains `people: [{subject, name,
  email?}]`. Subcommands: `ankka local leaves list | give <code> --as <subject> | decline <code>
  | end <leave>` and `ankka local token --as <subject>` (prints a person's own token, for
  `curl`). The local console gains a panel over the same desk routes.

For a route called in a test with no token at all, the kit's `asPerson(subject, …)` and
`asActing(person, service, reference)` return a header, `X-Ankka-Local-Principal: <token>
<encoded principal>`, honoured only without TLS and only with the per-JVM (or
`ANKKA_LOCAL_CALLER_TOKEN`) token, by `Admitter` for an ACL that holds a `TokenAuthenticator`:
the same device `asCaller` uses for a workload, so `testkit` needs no dependency on `auth-oidc`.
Every process SDK's kit gains the same two helpers, and the Rust unit kit's hard-coded `None`
for principal and caller becomes settable.

One contract suite, `LeaveContractSuite`, runs against the control plane's endpoint and against
the desk, so the stand-in cannot drift from what it stands for.

**Rationale**: `ankka local up` has no control plane and every caller is `Local`; a companion
Keycloak gives services nothing by itself. A desk that issues real signed tokens exercises the
real verification path on a laptop, which a faked principal would not.

## R21. Where each scenario is run

| Feature file | Run by |
|---|---|
| `leaves/giving`, `using`, `ending`, `record`, `declaring` | one offline `GherkinSuite` each in `controlplane` tests (`LeaveGivingFeatures`, …) over `LeavesHarness` (the control plane in-JVM on a real Postgres, a fake cluster, `TestIdentity`, in-memory keys, services presented as `Caller.Service` through `asCaller`); the three declaring and ending scenarios that need a running service name the cluster suite in `ranElsewhere` |
| `leaves/routes` | `LeaveRoutesFeatures` in `sidecar` tests (which see `testkit` and `auth-oidc`'s `TestIssuer`), services in-JVM with a `LeaveDesk`; the cross-project and 120-second scenarios also in the cluster suite |
| `leaves/languages`, `endpoint-acls/head` (language rows) | conformance cases `leave.*`, `http.acting-*`, `http.only-reads-*`, `http.head-*` in `ConformanceSuite` and all seven references; a `LeaveLanguagesFeatures` `GherkinSuite` whose `ranElsewhere` names the case and the run for each row; the tables in `.claude/rules/sdk-go.md` and `sdk-rust.md` gain the rows |
| `leaves/local` | `LocalPlanSuite` and `LocalCommandSuite` (scripted engine), one case in `LocalUpSuite` (Docker), and a test named for each test kit scenario in each kit |
| `endpoint-acls/head` | `HeadFeatures` in `testkit` tests |
| `openapi-documents/marks` | steps added to `OpenApiFeatures`; the language outline in `OpenApiJavaFeatures` and Kotlin's `OpenApiFeaturesTest` |
| `organizations/project-members`, `may-read` | `ProjectMembersFeatures`, `MayReadFeatures`, offline, over `LeavesHarness` |
| `deploying/status` (three added) | tests named for the scenarios in `ServiceEntitySuite` |
| the cluster | `LeavesClusterFeatures` (k3s, one runner): a real certificate asks, a token is taken, a route in another project is read with no grant, an organization's refusal reaches a running instance within 120 seconds, a leave ends with its service |

`OpenApiFeatures` runs its whole directory, so `marks.feature` fails it from the moment the file
exists until its steps do: those steps are the first task of that story.

## R22. Model check, in full

No model. A leave has one writer, its entity (R2), and the properties that must never fail are
that entity's alone: a request is answered at most once; no token is issued under a leave that
is not given, or to another service (R5 asks the entity); a code names one request. The entity
test kit runs every order of one actor's commands.

Every other party reads the leave late and changes nothing: a node's `LeaveIndex`, a service
verifying a token it was handed, an instance reading `acting.json`. What the spec asks of them is
a bound on the lateness (a token's life, 120 seconds), and a model has no clock. The one design
here that did have several writers of one number, counts flushed from each node's memory, was
replaced by one atomic statement per read (R10) so that there is nothing to model.

What holds the running code: `LeaveEntitySuite` (every order of give, decline, lapse and end),
`LeaveUsingFeatures` ("a service with no leave…", "…given to another service"),
`LeaveEndingFeatures`, and the cluster suite's 120-second scenario.

## R23. Compatibility

- **Wire**: every new field has a default and is omitted at it; `ServiceSpec.actsForPeople` is a
  positive boolean. New entity commands have new wire names. `Principal` in Java stays
  constructible with seven components (a second constructor); `SurfaceParitySuite` maps the new
  Scala declarations to Java forms.
- **Protocol 1.25**: new calls on `Client`; `Principal.acting = 8`; `Route.only_reads = 9`,
  `refuses_acting = 10`; `Endpoint.only_reads = 6`, `refuses_acting = 7`; one optional acting
  field on the event and command messages. A sidecar refuses a spec that sets either route mark
  from an SDK older than 1.25 never (an older SDK cannot set them), and each SDK refuses to
  declare either mark to a runtime older than 1.25, naming the version, because an older runtime
  would read the mark as absent and *admit* a route its author said refuses acting services.
  That is a refusal an old runtime must make, so it is gated in discovery, as sockets and grants
  are.
- **Rolling update**: an instance older than this release challenges a leave token (R1). An
  acting service's SDK reports a control plane older than this release as too old (404 on
  `/leaves`).
- **Schema**: no DDL file. `leave_reads` is the control plane's own table, made by code.

## R24. Documentation

New pages: `docs/platform/acting-for-people.md` (operators and owners: the settings, refusing,
who may ask, the record) and `docs/build/acting-for-a-person.md` (developers: declaring, asking,
tokens, calling under a leave, what a route sees, the marks, testing, on a laptop), each in
`mkdocs.yml` and in a skill's `pages:`. Changed: `build/http-endpoints.md` (the acting service,
the two marks, HEAD), `build/openapi.md` (the marks), `build/calling-services.md`,
`build/testing.md`, `build/local-projects.md`, `platform/identity.md`,
`platform/organizations.md` and `concepts/tenancy-and-access.md` (members of named projects),
`platform/cross-project-access.md` (what a route under `Authenticate` answers to another
project's service), `operate/status-and-history.md` (`since`, the acting service),
`operate/console.md`, `reference/{service-descriptor,control-plane-api,cli,configuration,
sidecar-protocol,limitations,glossary}.md` and each SDK's reference page. `limitations.md` loses
"no per-project roles" and "issues none" in their present words and gains: changing under a
leave; a leave for something that is not a service; counts of a service's own routes. Samples
are in every language, from tested code.

## Verify first, gathered

Each is turned into a test or a read before code relies on it.

1. That the control plane's GET routes change nothing for a principal with no verified email:
   `claimAll` before listings and `whoami` is the one known write on a GET.
2. Every control plane route that reaches a project without `authz.project` (R17 lists six);
   `AuthorizationMatrixSuite` gains a limited member and an acting principal as rows.
3. That `Codecs.make`'s reader for `grants.json` and the project ConfigMap tolerate a new key,
   so an older runtime ignores `acting.json`.
4. That the handler's answer is available to a hook before it is written, on the request's own
   thread, for plain, streamed and SSE routes (R10); a streamed answer is counted when it
   starts.
5. That `ControlPlaneHttp` can carry a bearer beside the service's certificate, and that the
   control plane's person routes do not refuse a request because the certificate is a service's.
6. Where the gateway's per-path request limit for `/oauth/token` is declared, to give
   `/leaves/answer/` the same.
7. That a kustomize replacement living in the console component can fill an env entry of the
   control plane's deployment, and that the entry is absent when the component is.
8. The Java `Principal` record's users in tests and samples, before a component is added.
9. Where Rust refuses an older runtime in discovery (not found by reading).
10. That a HEAD answered by the router keeps `Content-Length` through the gateway (Envoy).
11. `LocalVariables.isCommandOwned`: `ANKKA_MACHINE_*` and `ANKKA_CONTROLPLANE_URL` must be the
    command's to set.
12. `machines.json` is rendered only when the operator is given a machine issuer
    (`ProjectConfig`, `machines: Option`). Confirm both shipped overlays give it one; the
    operator renders the file whenever the issuer is set, and a pod without it challenges every
    token under a leave, which the platform page says.

## Design finished

2026-12-24: analyze reported nothing above LOW.

## Verified during implementation

- **1, no GET claims for a principal with no verified email**: held. `AuthorizationMatrixSuite` case 20
  asks every GET route, read from the endpoints themselves, as a subject with no email and as one
  whose email is unverified, with an invitation open for that address: it stays pending.
- **2, the routes that reach a project without `authz.project`**: left to T085, which gives each its
  rule; the acting principal's and the limited member's rows join the matrix there and in T032.
- **3, an older runtime reads past `acting.json`**: held. `GrantsFileSuite` reads a `grants.json` with
  an unknown key, beside an unknown file.
- **4, an answer is known before it is written**: held. `HttpServerSuite` shows the status of a plain,
  a streamed and an event answer settled with no byte read and no event pulled.
- **5, a person's bearer over a service's certificate**: admitted as the person (case 21).
- **6, the request limit**: `/oauth/token` has an `HTTPRoute` of its own
  (`components/controlplane/httproute.yaml`, `ankka-controlplane-token`) that `BackendTrafficPolicy`
  `ankka-token-limit` targets. `/leaves/answer/` gets the same pair.
- **7, the console component fills `ANKKA_CONSOLE_URL`**: held, rendered on both overlays. The base
  value is empty. The component carries a patch giving `https://CONSOLE_AUTHORITY` and a replacement
  of what follows `//` with `consoleAuthority`; an overlay without the component keeps the empty one.
- **8, the Java `Principal` record** is constructed in `Principal.of` and in
  `modules/sdk-java/.../bridge/Acls.scala` (once from a Scala principal, once to one) and nowhere
  else: no test kit, Kotlin source or sample constructs it.
- **9, Rust refuses an older runtime** in `sdks/rust/ankka/src/service.rs`, one function per feature
  answering `refused(naming, what, "<minor>")`, beside `PROTOCOL_VERSION`.
- **10, HEAD through the gateway**: shown by `LeavesClusterFeatures` on k3s. Envoy passes the router's `Content-Length` on
  and sends no body.
- **11, `isCommandOwned`** is `PlatformOnly`, a few names and three prefixes. `ANKKA_MACHINE_ISSUER`
  and `ANKKA_MACHINE_JWKS_URL` are in `PlatformOnly` already. `ANKKA_CONTROLPLANE_URL` is in none (only
  the keyring's own settings read that name), so T074 adds it to `LocalVariables.Names`.
- **12, `machines.json` reaches every project**: held. `Settings.machineIssuer` derives the issuer from
  `ANKKA_BASE_DOMAIN`, which both overlays give the operator.

## Found during implementation

- **An entity sets no timer** (T025). `EventSourcedEntityContext` holds no scheduler, so the leave's one
  timer is kept by a consumer of the leave's own events (`LeaveDeadlines`): set at `openUntil` when
  asked, at the bound when given, removed otherwise. The timed action asks the entity to `lapse`,
  which records only what the leave's times have already decided. Nothing R2 decides changes.

### A leave's refusal is final in a combined ACL (T032)

`Acl.anyOf(people, allowCallers(…))` took the first member that admitted. A service that presents
a token under a read-only leave also presents its certificate, so on a changing route that admits
both kinds of caller the person's member refused it, and the workload's then admitted it as
itself. FR-019 has the leave open reads only, so the refusal of an acting service is now final
whatever else the ACL admits and in whatever order. A service that asks as itself presents no
token under a leave. No contract says otherwise, and none changed.

### Names (T029)

The signer is `LeaveSigner`, not `LeaveTokens`: `ankka.http.LeaveTokens` is the verifier, and the
endpoint uses both packages.

### A leave that is over is removed by its own timer (T054)

The task says a daily pass. Every leave has one timer already, so it is set once more, for ninety
days after the leave was declined, lapsed or ended: it removes the read counts, then the leave, and
the listing's row goes with it. Nothing has to look at every leave each day, and what is kept, and
for how long, is unchanged.

### What ends a service's leaves looks twice (T053)

The consumer that follows services ends the leaves its listing shows, and the listing follows the
leaves. One given in the moment before its service was deleted may not be in it yet, so the
consumer sets a timer that looks again a minute later, and ends only what was given before the
service went. Until then the token route refuses by itself: it asks whether the service still
declares that it acts for people.

### A kit lists the issuer, not the test (T043 to T048)

contracts/local.md has a test list no issuer. A sidecar refuses an authenticated route when none is
configured, which is feature 022's rule and stays, so the process kits list a placeholder
themselves unless the test names issuers of its own. No token is verified against it.

### Two answers the person gave while building (T085, T086)

Both change the design that was signed off, so the pull request is held for a person until it is
signed again.

- **Inviting to named projects is on the existing route and command**: `POST
  /organizations/{organizationId}/members` and `ankka organizations members add --project`. The
  contract had named an `/invitations` route and an `invitations create` command that do not exist.
- **A member of named projects is not shown the organization's quota.** `GET /organizations/{id}`
  leaves `quota` out for them, set or not, and counts `projects` and `usage` over their projects.

### An index that reads the journal stopped hearing it (T052)

`LeaveIndex` was built as `DeployTokenIndex` is, and took its fault with it. The live query looks
back over recent events some ten seconds after them, and what it finds then carries no event;
reading `envelope.event` threw, the stream ended, and the node heard of no later revocation or end
until it restarted. The suites were all shorter than ten seconds. `JournalFollower` loads such an
event and runs a failed stream again from where it was, and both indexes use it.
`JournalFollowerSuite` holds both: with the deploy token index as it was, its case failed. A deploy
token revoked on one instance of the control plane had stayed good on the others.

### An organization says whether it refuses acting for people (T088)

The contract gives the console's organization page the answer and no route a field for it.
`GET /organizations` and `GET /organizations/{id}` carry `actingRefused`, `false` unless an owner refused.

### A signing key was used before every instance published it (T094)

The first run of the leaves suite against a control plane of two instances had half of all requests
under a leave refused, and every one at a service. A signing key is written to a Secret and used at
once by the instance that made it, while the others see it only when the kubelet next projects the
Secret, up to two minutes later: until then they publish a key set without it. Machine tokens had
the fault since feature 040, on a new installation and at every rotation.

A mounted key now signs once it is five minutes old; before any is, every instance signs with the
oldest it holds. The first key is made when the control plane starts. A key is dropped only when its
successor has been held for an hour, so a rotation that came late refuses nothing alive.

What remains: a verifier fetches the key set again when a token names a key it does not hold, without
holding up the request that named it. The first token a service instance sees after a rotation is
therefore still refused, once, as it was.

### A new leave's first token waits for the other instances (T094)

Each instance of the control plane admits a token by its own index, which hears of a leave another
instance was given at the journal's next poll. A service that read the control plane at once was
refused by the other instance for part of a second. The token route now holds a token until four
polls (two seconds) after the leave was given. What admits a token is unchanged, as the contract
has it. A control plane with no mounted keys has one instance and waits for nothing.

### What the reviews before the pull request changed (T107)

The review and the attack review of the branch led to five decisions, each the person's and each in the
spec's Clarifications. R6 compared nothing between a token under a leave and the workload that sent it.
It does now: the server reads a leave from a bearer only when the sender's certificate is the acting
service's, so a service that was sent a token cannot use it. The gateway is not the acting service
either, so a token sent in from outside opens nothing. A runtime before this release never admitted one.

An organization's refusal was asked when a leave was requested and not again: its services went on being
given tokens. The token route and the answer routes ask it now, and its event ends their leaves.

Two rules of the design are kept by the platform in both servers: a refusal of an acting service is
final in `anyOf`, which gRPC did not hold to, and `HEAD` is counted with `GET` by an edge rule that
names `GET`, since it does the same work.
