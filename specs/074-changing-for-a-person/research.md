# Research: A leave that allows changes at the services it names

Decisions, each with why and what else was weighed. Paths are abbreviated: `CP/` is
`controlplane/src/main/scala/ankka/controlplane/`, `API/` is
`controlplane-api/src/main/scala/ankka/controlplane/api/`, `HTTP/` is
`modules/http/src/main/scala/ankka/http/`. "073" is feature 073, whose research (`R1` to `R24`
there) this builds on; a decision here that only extends one of those says which.

## R1. One more value of `allows`, and the services beside it

**Decision**: `LeaveTerms.allows` gains the value `change`, and `LeaveTerms` gains
`services: Vector[ServiceName] = Vector.empty` (`ServiceName(project, name)` exists in
`API/Leaves.scala`). `LeaveTerms.problems` becomes:

- `read`: `services` must be empty (`a read-only leave names no service`);
- `change`: `services` must hold one to ten entries (`a leave that allows changes names the
  services it allows them at`; `a leave names at most 10 services`), each shaped as a project id
  and a service name, repeated entries folded to one; `organizations` must be absent (`a leave
  that allows changes states no reach`);
- anything else: `a leave allows 'read' or 'change'`.

No existence check is made (FR-002): the answer to `POST /leaves` is the same for a service that
exists and one that does not.

**Rationale**: 073 left `allows` a string on every wire, in the entity, the index and the token so
that this is an addition. The leave entity, its states, its timer and who may ask and give are
untouched.

**Alternatives**: a second entity for a leave that allows changes: two of everything (index,
rows, listing, end) for one extra field.

## R2. The control plane cannot be named, and opens nothing

**Decision**, in two parts.

*Naming.* The control plane is not a service of a project, so a `ServiceName` cannot denote it by
accident. `LeaveEndpoint` refuses a request whose `services` holds the control plane's own
workload identity (the project and name its certificate carries, read from the same place
`Caller` decoding reads it) with `a leave cannot name the control plane`. The gateway's and the
operator's identities are refused in the same words.

*Admitting.* `ActingStanding` gains `controlPlane: Boolean` (the control plane's `ActingSource`
sets it; today's `everyOrganization` is that same source). `ActingRules.check` answers a
principal whose leave allows changes, on a standing that is the control plane's, with
`a leave that allows changes opens nothing of the control plane`, before any other rule. It holds for reads too (clarified).

**Rationale**: the second part is what holds; the first is so that a person is never shown "the
control plane" in a request. The control plane's read counts stay empty for such a leave, so no
change is needed in `LeaveReads`.

## R3. The token: `allows: "change"`, `services`, and a life of one minute

**Decision**: `LeaveSigner.Claim` gains `services: Option[Vector[String]]`, each
`"<project>/<service>"`, present only under `change`. `LeaveSigner.lifetime(terms)` is five
minutes for `read` and **one minute** for `change`. Everything else in the token is as 073's
`contracts/token.md` says.

`HTTP/PlatformTokens` reads the new claim; `VerifiedLeave` and `Acting` gain
`services: Vector[ServiceRef]` (empty for a read-only leave); `Acting` gains
`def allowsChanges: Boolean` beside `readOnly`.

**Rationale** (clarified): a token already taken is admitted at most two minutes after its leave
ends: its one minute and the sixty seconds of skew `PlatformTokens.verify` allows. No list of
ended leaves reaches services and no service asks the control plane before a change.

**Cost, said in the docs**: an acting service that follows a change takes a token a minute.
`POST /leaves/{leaveId}/token` is limited to thirty a minute for each service on each instance
(073), which a few leaves in use at once stay under; the SDK's `acting(leave)` client already
takes a new token only when the one it holds is within ten seconds of its end (verify-first 3).

## R4. What a service that has not been upgraded does: it refuses the token

**Decision**: nothing to build; a test to keep. `ActingRules.check` at `0.23.0` holds the line
`else if acting.allows != Acting.Read then Some("this service does not know what a leave that
allows '…' allows")`, ahead of every rule that opens anything. A `0.23.0` service therefore
refuses a token whose `allows` is `change` on every route, GET included, named or not (FR-030,
the stricter of the two the request allows).

The proof is `OlderReleaseActingSuite` (`modules/http` tests): the `0.23.0` rule, copied verbatim
into the suite as a frozen function with the tag it was copied from, is given a principal under a
leave that allows changes for every `RouteFacts` the new code can produce and must refuse each.
The cluster suite adds one case that deploys the released `0.23.0` sample image beside the
branch's and sends it a real token (verify-first 6).

**What must stay true from now on**: the new rule keeps the same last line for an `allows` it has
no word for, so the next kind of leave is refused by this release as this kind is by the last.

**Alternatives**: a new claim name so that old services see a read-only token: an old service
would then open its GET routes to a leave that does not name it, which FR-010 forbids.

## R5. The admitter's rules for a leave that allows changes

**Decision**: `RouteFacts` gains `changesForPerson: Boolean`. `ActingStanding` gains
`self: Option[ServiceRef]` (which service this is) and `changesRefused: Boolean`.
`ActingRules.check`, for a principal whose leave allows changes, in this order, the first that
refuses answering:

1. the standing is the control plane's → R2;
2. this service is not among the leave's services, or does not know which service it is → `the
   leave does not name this service`;
3. the route refuses acting services → `this route admits no service acting for a person`;
4. the organization refuses acting for people → `this organization refuses acting for people`;
5. the organization refuses leaves that allow changes → `this organization refuses leaves that
   allow changes`;
6. the route neither reads (073's `reads`) nor is marked as changing for a person, or it opens a
   socket → `this route is not marked as changing for a person`;
7. otherwise admitted.

A read-only leave is decided exactly as today; on a marked route whose method is not GET it gets
`the leave is read only` from the existing rule, since such a route does not read.

Where the request carries a `VerifiedLeave`, `allows` and `services` are read from it and not
from the principal an authenticator built, so a service's own `Acl.Authenticate` cannot widen a
leave. With no leave on the request (the local principal header) they are the principal's.

`grpc/Admission` calls the same function with the method's facts. An MCP endpoint's routes and a
socket route are never marked (R6), so rule 6 refuses them.

**Which service this is**: `ActingStanding.self` is filled from the service's own identity: the
project `grants.json` already names and `ANKKA_SERVICE_NAME` (`PlatformVariables.ServiceName`),
which every pod is given; the test kit and `ankka local up` set both (R12). Unknown: refused
(rule 2), never admitted.

**Rationale**: "not named" comes before every rule that reads the route or the organization, so
that a service the leave does not name tells an acting service nothing about its routes or its
organization's settings (FR-010); among the rest, the refusals that say most come first. No membership check is added: 073's R6 found that a service's route makes none, which is
what FR-013 needs.

## R6. The mark: a third route field

**Decision**: `Route`, `StreamRoute` and gRPC's `DeclaredMethod` gain `changesForPerson: Boolean
= false`, beside `onlyReads` and `refusesActing` (073 R7). Scala: `changingForPerson { post(…) }`
and `override def changesForPerson = true` on an endpoint; the other spellings are in
`contracts/sdks.md`. A socket route and an MCP endpoint have no such field.

`HttpServer` refuses to start, naming the route and both marks, when a route's effective marks
(its own, or its endpoint's) hold `changesForPerson` with `onlyReads`, or with `refusesActing`
(FR-017). The sidecar refuses a process's declaration in the same words at discovery.

OpenAPI: `x-ankka-changes-for-person: true` on the operation when marked; the key is absent
otherwise (`openapi/Document.scala`, where `x-ankka-reads` is written).

**Rationale**: a mark the admitter reads must be a route field (073 R7); the conflict is refused
at start because either pairing is an author's mistake that would otherwise be decided silently by
rule order.

## R7. Refusing leaves that allow changes: one more setting at each level

**Decision**.

*Installation.* `ANKKA_CHANGING_FOR_PEOPLE` (`ankka.controlplane.leaves.changing`), `admitted` or
`refused`, default `admitted`. Refused: `POST /leaves` with `change` answers 403 naming the
variable, and the start-up pass that ends every leave of a refusing installation (073) ends every
leave that allows changes. `ANKKA_ACTING_FOR_PEOPLE=refused` implies it, whatever it says
(FR-025). `GET /installation` gains `changingForPeople` and `changeLeaveBound`.

*Organization.* `Organization` gains `changesRefused: Boolean = false`; events
`ChangeLeavesRefused`, `ChangeLeavesAdmitted`; commands with new wire names
`refuse-change-leaves`, `admit-change-leaves`, owner only; route
`PUT /organizations/{organizationId}/acting/changes` `{admitted}`. `role-of`'s
`MembershipAnswer` gains `changesRefused`. Recording either event:

- reprojects every project of the organization (the consumer 073 added for `ActingRefused` does
  it for these events too), so `acting.json` gains `"changesRefused": true` (R8);
- on refusal, ends every standing leave that allows changes held by a service of the
  organization, through `LeaveLifecycle`, as 073 does for `ActingRefused`.

`POST /leaves` with `change` from a service of a refusing organization answers 403
`organization '<id>' refuses leaves that allow changes`.

*How such a leave is said to have ended.* `LeaveEnd` is a closed word list whose codec fails on a
word it does not know, and a command line or console of `0.23.0` reads it. So the word stays
`refused`, and `LeaveEnded` gains `of: Option[String] = None`, `"changes"` when the refusal was
of leaves that allow changes. This release says "ended by a refusal of leaves that allow
changes"; an older reader says "by a refusal of acting for people", and lists the leave.

**Rationale**: the setting is separate, not a third value of the existing one, because an owner
who refuses changes and admits reading must not have to know the order of two words; and an
organization that refuses acting for people altogether needs no second answer (rule 4 of R5 comes before rule 5).

## R8. The refusal reaches a named service in the file it already reads

**Decision**: `ProjectActing` (`crd`) gains `changesRefused: Boolean = false`;
`Projection.projectSpecOf` writes it; `ProjectConfig` renders it into `acting.json`
(`{"organization":"acme","refused":false,"changesRefused":true}`); `ActingFile.parse` reads it,
absent meaning not refused. The CRD's schema in `kustomization/components/crd/` gains the field.

**Rationale**: the channel 073 R8 chose reaches every instance within two minutes with no
restart, which is the bound FR-024 gives. The named service's organization is the one whose file
the instance reads, so "whoever gave it, member or not" needs nothing more.

**Consequence, said in the docs**: with an operator older than this release the key is missing
and an instance does not refuse; the upgrade page says to upgrade the operator with the control
plane, as it does already.

## R9. The bound for leaves that allow changes

**Decision**: `ANKKA_CHANGE_LEAVE_BOUND` (`ankka.controlplane.leaves.change-bound`), one minute
to the value of `ANKKA_LEAVE_BOUND`, default `1h`. `LeaveSettings` refuses to start, naming both
variables and both values, when it is longer than the bound on a leave. `LeaveEndpoint` uses it
for `change` exactly where it uses the bound for `read`: `a leave that allows changes lasts at
most <bound>`; no length asked = the bound. A leave keeps the bound it was given with.

When an operator sets `ANKKA_LEAVE_BOUND` below one hour and sets no change bound, the change
bound is the leave bound, not a failure to start: the default is "one hour, or the bound on a
leave when that is shorter".

## R10. Change counts: each instance's running totals, reported every ten seconds

**Decision** (clarified while planning).

*At the named service.* `HTTP/ChangeCounts.scala`: a map in the instance's memory from leave id
to `(answered, refused, first, last)`, written by the admitter and by the answer path:

- **refused** is incremented when `ActingRules` refuses a principal whose leave allows changes
  (any rule of R5), and when a route marked as changing for a person answers such a principal
  401, 403, 404 or 409;
- **answered** is incremented when a route marked as changing for a person answers such a
  principal with a status below 400 (gRPC: `OK`);
- a 5xx is neither, and a request to a route that reads is not counted (FR-028).

Totals are cumulative from the instance's start. Every ten seconds
(`ankka.leaves.changes-report-interval`), when any total moved since the last report that was
acknowledged, the instance sends all its unacknowledged totals to the control plane as itself:
`POST /leaves/changes` `{instance, counts: [{leave, answered, refused, first, last}]}`.
`instance` is a random id made at start. A leave's entry is dropped from memory once its totals
were acknowledged and ten minutes have passed since its last request.

*At the control plane.* Table `leave_changes(leave_id, project, service, instance, answered,
refused, first_at, last_at)`, primary key `(leave_id, project, service, instance)`, made by code
at start as `leave_reads` is, with an in-memory twin. For each entry: the caller, read from its
certificate, must be a service the leave names (`LeaveIndex` gains `services`, and keeps an ended
leave's entry for ten minutes after its end so late reports land); otherwise the entry is dropped
without a word, the others still applied. One statement per entry: `INSERT … ON CONFLICT … DO
UPDATE SET answered = GREATEST(leave_changes.answered, EXCLUDED.answered)`, likewise `refused`
and `last_at`, `LEAST` for `first_at`.

*What bounds what a named service writes.* A report holds at most 1,000 entries; a service sends
at most 600 reports a minute on each instance of the control plane (a hundred instances, each
reporting every ten seconds), counted apart from its leave requests; and a leave keeps at most 100 instance rows for one named service: a
report from an instance beyond that is added into one row, `other`, by the greater-value rule, so
a service that invents instance ids fills one row and no more.

`GET /leaves/{leaveId}/changes`, for the acting service and the person and nobody else: per named
service, the sums over instances, and the earliest `first` and latest `last`; a named service
with no row is listed with zeros. Rows are swept with the leave, ninety days after its end.

**Why this is exact enough and cannot count twice**: a report is the instance's whole truth about
a leave, not an increment, so a report repeated after a timeout, or arriving after a later one,
changes nothing (`GREATEST`). Each row has one writer, the instance it names; a restart is a new
instance id and a new row; the sum is over rows.

**What it cannot do, said in the docs**: an instance that stops without warning loses what it
counted since its last acknowledged report, at most ten seconds; on a graceful stop it reports
before the server unbinds (`HttpServer`'s shutdown hook order: verify-first 5). The counts are
the named service's own statement, signed by nothing but its certificate. The change itself is
in the named service's journal, attributed (073 R11), and in its traces.

**Alternatives**: one statement at the control plane before each answer (as 073 R10 counts its
own reads): every change would wait on the control plane and fail without it; put to the person
and declined. Increments, flushed: a repeated flush counts twice (073 R10's reason).

## R11. The acting service's side: `Leaves` and protocol 1.26

**Decision**: `LeaveTerms` in `ankka.sdk` gains `services`; `LeaveTerms.changing(services,
reference, lasts?)` is the constructor each language spells its own way. `LeaveOutcome.Given`
gains `allows` and `services`. `Leaves` gains `changes(leave): LeaveChangeCounts`.
`acting(leave).service(project, name)` is unchanged: it attaches the token, and a service the
leave does not name refuses it. `acting(leave).controlPlane` under a leave that allows changes
fails before any request: `a leave that allows changes opens nothing of the control plane`.

Protocol **1.26**, additive:

- `client.proto`: `AskLeaveRequest.services = 6` (repeated `ServiceRef {project, name}`);
  `LeaveStanding` gains `allows` and `services`; new call `LeaveChanges(leave)` →
  `services[] {project, name, answered, refused}` or `Error`.
- `endpoint.proto`: `Acting.services = 6` (repeated `ServiceRef`); `allows` may now be
  `"change"`.
- `discovery.proto`: `Route.changes_for_person = 11` (optional), `Endpoint.changes_for_person =
  8`.

Gates, each naming 1.26: an SDK refuses to declare `changes_for_person` to an older runtime (the
older runtime would read it as absent and the route would never open, with nothing to say why);
an SDK refuses `ask` with `change` to an older runtime (an older sidecar would drop `services`
and the control plane would answer that none was named); an older sidecar answers `LeaveChanges`
`UNIMPLEMENTED` and the SDK reports the runtime as too old. An SDK older than 1.26 behind a new
sidecar declares no mark, so nothing of it opens; its handlers read `allows == "change"` on a GET
route of a named service, which every SDK since 1.25 carries as a string.

**Rationale**: the shape of 073 R15 and R23, one minor later.

## R12. On a developer's machine and in a test

**Decision**: `LeaveDesk` accepts `change` with `services` under R1's rules, signs one-minute
tokens with the claim, lists and shows `allows` and `services` on its control routes, and answers
`POST /leaves/changes` and `GET /leaves/{leaveId}/changes` from a map in memory. It has no
organizations and no settings, so nothing is refused and the bound is the desk's fixed one hour.
`LeaveContractSuite` gains the new routes and refusals and runs against the desk and the control
plane.

`ankka local up` gives every service `ANKKA_SERVICE_NAME` and its project already (verify-first
4); a named service of a local project is `{project: <the project's name>, name}`.
`ankka local leaves list|give` print what the control plane's command line prints. The local
console's panel shows the same words.

Test kits: `asActing(person, project, service, reference, changesAt = Seq(ServiceRef(…)))` builds
a principal whose `acting.allows` is `change` with those services; given no `changesAt` it is
read only, as today. `AnkkaTestKit` tells the server which service it is (`ActingStanding.self`):
project `local` and the name the kit started the service under, both overridable; a kit that
names the service under test in `changesAt` is admitted on a marked route, and one that names
another is refused by rule 2. `testKit.leaves` gives, declines and ends leaves that allow changes
through the desk as it does read-only ones. The four process kits get the same through the
sidecar's desk (`ANKKA_LEAVES_DESK=local`).

## R13. What a person is shown

**Decision**: one function per reader decides the words, keyed on `allows`:

| `allows` | Request and list |
|---|---|
| `read` | as today ("Read what you may read. It changes nothing." / `read`) |
| `change` | "**Change things** at: `<service>` of `<project>`" (one line per named service), then "It can also read there. It reaches nothing else." |
| anything else | the word as sent, and "this version does not know what that allows" |

Console: `leaves.answer.tsx` shows a leave that allows changes under a heading of its own
("allows changes"), with the services as a list and a visually distinct treatment from the
read-only request (not colour alone); `leaves.tsx` gains a "Changes at" column and the change
counts; the organization page gains the second setting. Command line: `ankka leaves give` prints
`allows:  changes at core of instance` and one line per further service; `ankka leaves list`
prints `changes` in ALLOWS and the services in a column `AT`; `ankka leaves changes <leave>`;
`ankka organizations acting admit|refuse <organization> --changes`. `-o json` carries `services`.

A command line or console of `0.23.0` prints `change` for such a leave (it prints `allows` as
sent when it is not `read`; checked in `LeavesCommand.allowed`, `leaves.answer.tsx:119`,
`leaves.tsx:81`), and does not show the services. It never says read only.

## R14. The record

**Decision**: nothing new for attribution: an event recorded under any leave already carries the
person, the acting service and the reference (073 R11), and a marked route's handler is run as
any handler. `LeaveAsked` (the event) carries `terms`, so `services` is recorded with it;
`LeaveGiven` and `LeaveEnded` are of that leave. The history and the audit log's lines for a
leave gain "allows changes at …" from the terms (`LeaveRows` gains `allows` already; it gains
`services`).

## R15. Where each scenario is run

| Feature file | Run by |
|---|---|
| `leaves/changing.feature` | `LeaveChangingFeatures` (control plane, over `LeavesHarness`, which gains a named service with marked and unmarked routes); the gRPC, socket and MCP scenario and the two older-release scenarios name `LeavesClusterFeatures` and `OlderReleaseActingSuite` in `ranElsewhere` |
| `leaves/giving.feature`, `ending.feature`, `declaring.feature`, `record.feature` | their existing `Leave*Features`, with new steps; the two 120-second scenarios and "the installation does not start" name `LeavesClusterFeatures` and `LeaveSettingsSuite` |
| `leaves/languages.feature` | `LeaveLanguagesFeatures`; rows for other languages are conformance cases (`http.change-opens-marked`, `http.change-refuses-unmarked`, `http.change-refuses-unnamed`, `http.acting-allows-changes`, `leave.ask-change-and-call`) |
| `leaves/local.feature` | `LocalProjectLeavesSuite`, `LocalCommandSuite`, each kit's own tests |
| `openapi-documents/marks.feature` | the suite that runs it today, and `RouteMarksSuite` for the two refusals at start |

Console scenarios (a person is shown…) are also Playwright cases in `console/e2e/tests/leaves.spec.ts`.

## R16. Model check, in full

No model. The leave still has one writer, its entity. What is new:

- *A token's life and a file's lateness* are bounds of time (one minute; two minutes), and a
  model has no clock.
- *Change counts* have several senders, but no state two of them write: each row is one
  instance's, a report carries that instance's whole totals, and the control plane keeps the
  greater. Late, repeated and reordered reports are the cases, and they are a property of one
  function over one row: `LeaveChangesSuite` checks, for generated sequences of reports from
  several instances delivered in any order with repeats and losses, that the stored sum equals
  the sum of each instance's greatest delivered report.
- *A rolling update* of named services has old and new instances answering one token
  differently, but neither changes anything the other holds: an old one refuses (R4).

What must never happen, and what holds it: a route that is not marked is run under a leave
(`LeaveChangingFeatures`, `ActingRulesSuite`'s table over every combination of marks, `allows`,
named and standing); a service the leave does not name runs a handler (the same); a token is
admitted more than two minutes after its leave ended (`LeaveEndingFeatures`, with the clock the
harness holds); a release before this one opens a changing route (`OlderReleaseActingSuite`).

## R17. Compatibility

- **Wire**: every new field has a default and is omitted at it (`services`, `of`,
  `changesRefused`, `changesForPerson`). `allows` is a string everywhere it was. New entity
  commands have new wire names. No word is added to a closed list a released reader decodes
  (R7).
- **Journal**: `LeaveAsked.terms.services` defaults to empty; `EventCompatibilitySuite` gains a
  `0.23.0` `LeaveAsked` and reads it as read only with no services.
- **Protocol**: 1.26, R11.
- **Rolling update**: control plane first. An old control plane answers `change` with `only a
  read-only leave can be asked for`; each SDK passes that on. Old services refuse the token
  (R4). An old operator renders no `changesRefused` (R8).
- **Schema**: no DDL file. `leave_changes` is the control plane's own table, made by code.
- **CRD**: one optional boolean on `AnkkaProject.spec.acting`.

## R18. Documentation

`docs/platform/acting-for-people.md` gains the second kind of leave: what it opens, the mark, the
refusals, the bound, the two minutes, the counts and what they cannot do. `docs/build/` pages for
endpoints gain the mark in every language (tabs) with tested samples; the OpenAPI page gains the
extension; `docs/reference/` gains the settings, the routes (generated), the command line
(generated), protocol 1.26 and its history line; `docs/reference/limitations.md` gains: no change
on the control plane under a leave; sockets and MCP tools not marked; counts lost with an
instance that stops without warning; a release before this refuses the token. `docs/deploy/
upgrading.md` gains the order. The skill pages under `tools/docs/skill/` for endpoints and the
platform gain the mark. Rule files: `control-plane.md`, `runtime.md`, `sidecar.md`, each
`sdk-*.md`, `testing.md` (the suites of R15).

## Verify first, gathered

Each is read in the code before the task that relies on it is started; what to do when it is not
so is beside it.

1. **The control plane's own workload identity** is readable where `LeaveEndpoint` validates
   (R2). If it has none as a `ServiceName`, the "cannot name" refusal matches the reserved
   project the platform's own workloads use, and the scenario's step names that.
2. **`grants.json` names the project and every pod has `ANKKA_SERVICE_NAME`** (R5). If a pod can
   lack either, `acting.json` gains `project` and `service` from the operator, which knows both.
3. **The SDK's acting client refreshes a token near its end**, not on a fixed five minutes (R3).
   If it assumes five minutes, it reads `expiresAt`.
4. **`ankka local up` and the test kits set a service's name and project** where
   `ActingStanding.self` can read them (R12). If not, the plan adds them to `LocalPlan` and the
   kit's settings.
5. **A stopping server can run a last report before it unbinds** (R10). If the shutdown order
   does not allow a call out, the docs say a rolled instance loses up to ten seconds as a
   crashed one does, and the scenario's count is asserted without a roll.
6. **A released `0.23.0` sample image can be deployed by the cluster suite** beside the branch's
   (R4). If not, `OlderReleaseActingSuite` alone holds FR-030 and the two scenarios name it.
7. **Every service's pod can reach the control plane and is given its address** (R10), as an
   acting service's is. If only acting services are, the operator gives it to every service (no
   new variable: the one 073 uses), and a service without it counts nothing and logs so once.
8. **The answer path can see the final status on HTTP and gRPC** where `ChangeCounts` needs it
   (`withAnswerObserver` exists for HTTP; gRPC's close status is in `grpc/Binding`).

## Design finished

2026-12-27: analyze reported nothing above LOW.

## Verified during implementation

The *Verify first, gathered* list, read against the code before anything relied on it.

1. **The control plane's own identity** is `ankka://platform/controlplane`
   (`ControlPlaneHttp.ControlPlaneUri`), so as a service it is `platform/controlplane`. `platform` is a
   reserved project id (`ProjectId.Reserved`), so the shape rule refuses every service of `platform`,
   which covers the control plane, the console, the gateway and the operator without a list of names.
2. **A deployed service knows its project and name** from its certificate: `Admitter.self` (HTTP) and
   `Admission.self` (gRPC) hold it, and neither starts under TLS without one. No setting is read.
   Outside TLS both are `local/local`, which is not a statement of who the service is: there the
   project and the name come from `ankka.service.project` and `ankka.service.name`, and with no name
   stated the service does not know which it is and admits no leave that allows changes.
3. **The acting client's spare is a full minute, not ten seconds** (`ControlPlaneLeaves.Spare`), so a
   one-minute token would never be fresh and every call would take another. T038 changes it to ten
   seconds. No SDK keeps a token of its own: Python, TypeScript, Go and Rust each ask the sidecar,
   which holds this one cache, so the one change is enough. The limit on tokens is sixty a minute
   under one leave (`LeaveEndpoint.TokensAMinute`), not thirty for each service as R3 says.
4. **`ankka local up` tells a service its name and not its project** (`LocalPlan`,
   `PlatformVariables.ServiceName`). The fallback taken: a new variable `ANKKA_SERVICE_PROJECT`
   (`ankka.service.project`), given beside the name; a service run alone is of project `local`.
5. **A stopping server can still report.** `HttpServer.stop` unbinds, closes sockets and terminates
   within extensions' own stop, which coordinated shutdown starts in its first phase and waits for in
   its last, up to 20 seconds. The runtime's HTTP client is the JDK's and outlives the server, so the
   last report is sent by an extension stopped after the servers.
6. **The released sample can be deployed.** `ghcr.io/ankka-cloud/sample-shopping-cart:0.23.0` is public
   for amd64 and arm64, so `LeavesClusterFeatures` deploys it for the two older-release scenarios
   (T054), and `OlderReleaseActingSuite` holds the rule offline as well.
7. **Every pod is given the control plane's address** by the Kubernetes overlay
   (`ankka.controlplane.url`, a runtime default the operator does not render), and may reach it:
   records of secret reads take the same path (`SecretsClusterSuite`).
8. **gRPC's status is seen in two places** in `Binding.calls`: the refusal, before a handler, and
   `Outgoing`'s `ended` callback, called once with the status the call closed with.
9. **The quickstart's walk, on a laptop** (2026-12-27). Three containers of this branch's shopping cart
   (`smith`, `core`, `till`, all of `shop`) and the desk, by `ankka local up`. `smith` asked for a leave
   that allows changes at `core`; `ankka local leaves give` said "changes at core of shop" and gave it for
   an hour. Through `smith` an order was placed, 200. With the token `smith` takes (a life of 60 seconds):
   `core`'s marked route and a plain read 200; its unmarked `POST` 403 "this route is not marked as changing
   for a person"; a route that refuses acting services 403; `till`'s marked route 403 "the leave does not
   name this service". The counts read 2 made and 2 refused. After `ankka local leaves end` a token `smith`
   already held was still good, as agreed, and refused with a 401 106 seconds later, inside the two minutes.
10. **Each process's reference conforms at 1.26** (2026-12-27): TypeScript, Python, Go and Rust 217
   cases, 0 failed, as Scala, Java and Kotlin; two runs cannot share a machine, since the sidecar's callback port,
   9011, is fixed.
11. **On a cluster** (2026-12-29). `LeavesClusterFeatures` on k3s: 8 run, 0 failed, in 906 s, with the
   published 0.23.0 cart beside this branch's. An earlier run met cert-manager making two keys for one
   database authority on a fresh cluster and backing off for an hour, and another met a laptop asleep.
12. **Every module's suite** (2026-12-29), cluster suites off, each module on JDK 21: 0 failed. The four
   Quint models hold and no marked code changed. Broken on purpose, each seen red and put back: the rule
   that a service must be named, the organization's refusal of changes, the count of a test's own acting
   service, and the mark in the OpenAPI document.

## Found during implementation

- **A leave forgotten by a service and used again would lose counts** (T046, R10). An entry is dropped ten
  minutes after its last request once acknowledged, and a leave may last an hour: counted again from one under
  the same instance name, its totals would be lower than those the control plane holds, which keeps the greater.
  The name a report carries as `instance` is therefore of a *run* of counting: a process takes a new one whenever
  it drops an entry, for what it counts from then on, and entries it kept go on in their own. The wire and the
  table are as the contract says.
- **An ended leave names its services for ten minutes on every node** (T049). `LeaveIndex` keeps where an ended
  leave allowed changes from the time of its end, not of its replay, so a node that starts later agrees.
- **No history or audit line is written about a leave today** (T052, R14). A leave's record is its own journal and
  its listing, which carry the terms and so the services. The line of a service's history that names an acting
  service is of a change made *under* a leave, and no leave changes anything of the control plane. There was no
  line to add "allows changes at …" to, and none was invented.
- **Where the gRPC, socket and MCP scenario runs.** T060 names the cluster suite for it. The sample image
  the cluster runs has no authenticated gRPC service, so the scenario runs offline in `LeaveRoutesFeatures`
  (the sidecar's tests), which serves all three kinds with a verified token. `LeaveChangingFeatures` names it
  in `ranElsewhere`. No behaviour differs.
- **A marked socket.** The SDKs for processes refuse a mark put on a socket route itself, when the service is
  described; a mark on a whole endpoint does not cover its sockets. The platform ignores such a mark, and
  opens no socket under a leave that allows changes either way.
- **A process not yet discovered** does not know its runtime's version, so it asks for a leave that allows
  changes without checking it. An older runtime would drop the services; the control plane refuses a leave
  that names none.
