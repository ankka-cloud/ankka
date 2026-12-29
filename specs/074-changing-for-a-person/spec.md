# Feature Specification: A leave that allows changes at the services it names

**Feature Branch**: `074-changing-for-a-person`

**Created**: 2026-12-27

**Status**: Draft

**Input**: User description: "check the requirements in
ankka-smith/notes/ankka-requests/changing-for-a-person.md" (a request from the smith's repository,
read against ankka `v0.23.0`: a leave that allows changes at services it names, given, used, ended
and recorded as a read-only leave is. It follows the request feature 073 answered, which left
changing out and asked for room to be left for it.)

## Context

A person in a meeting says yes to a proposal the smith put to them, and the smith confirms it at
an ankka-forge instance, for that person. The instance's core is a service of the same
installation, and confirming is a request that changes something there.

At `0.23.0` a leave only reads. A leave that would allow changes cannot be asked for, and a token
under a leave opens a route whose method is GET or HEAD, or one its author marked as only reading.
Confirming a change is not only reading, and marking it so would be false. The way round it is for
the person to sign in to a client of the smith's own, and then the smith holds the person's whole
sign-in, which feature 073 was made to avoid.

This feature adds the missing leave:

- **A leave that allows changes at the services it names.** The service that asks names the
  services, by project and name. At a named service the leave opens what a read-only leave opens,
  and the routes whose author said a service acting for a person may change something there.
  Everywhere else, the control plane included, it opens nothing.
- **A mark a route's author gives.** Beside "only reads" and "refuses acting services": this route
  may be used to change something for a person. No route that exists is opened by this feature
  until its author marks it.
- **Words a person cannot mistake.** The person is shown that the leave allows changes, and at
  which services, wherever a leave is shown.
- **A refusal and a bound of its own.** An installation's operator and an organization's owner can
  refuse leaves that allow changes and keep read-only ones, and the installation sets a shorter
  bound for them.
- **A shorter end.** A token already taken under such a leave stops being admitted within two
  minutes of the leave's end, not six.
- **A record of changes.** The person and the acting service see that a leave was used to change
  something, at which service and how often.

Everything else about a leave holds as feature 073 left it: who may ask and who may give, the
token's subject and acting service, that it is admitted only from the service it names, that it
carries no administrator's standing, and how a leave ends.

## Clarifications

### Session 2026-12-27

- Q: Are leaves that allow changes admitted or refused until an operator or an owner decides? → A:
  Admitted by default, by an installation and by each organization, as read-only leaves are. The
  person's answer to a request that names each service, and the route author's mark, are the
  guards.
- Q: A leave names a service of an organization the person is not a member of. Does it open that
  service, and does the organization's refusal still close it? → A: It opens it: naming the service
  is what opens it, whatever the person's membership, and the service's handler decides who the
  person is. An organization that refuses leaves that allow changes is opened by none, member or
  not.
- Q: After a leave that allows changes ends, how long may a token already taken be admitted? → A:
  Two minutes at most: such a token lives one minute, and the minute clocks may differ by.
- Q: Does a leave that allows changes read the control plane? → A: No. A token under it is refused
  on every route of the control plane, reads included. A service that also reads for the person
  holds a second, read-only leave.
- Q: Do the five proposed glossary terms stand ("leave that allows changes", "named service",
  "marked as changing for a person", "change counts", "refuses leaves that allow changes")? → A:
  All accepted as written.
- Q: Must a service say more in its descriptor before it may ask for a leave that allows changes? →
  A: No. "Acts for people" covers both kinds of leave; no second declaration.
- Q: How long may a leave that allows changes last when the operator has set nothing? → A: One hour.
- Q: How exact must change counts be when an instance of a named service stops without warning?
  (asked while planning) → A: Each instance reports its running totals every ten seconds and a
  repeated report cannot count twice; a change never waits on the control plane. An instance that
  stops without warning loses what it had not reported, at most ten seconds of counts.

## User Scenarios & Testing *(mandatory)*

### User Story 1 - A service changes something at a named service for a person, and nowhere else (Priority: P1)

A service that acts for people asks for a leave that allows changes and names the services it may
change something at, by project and name, with a reference of its own and a length within the
installation's bound for such leaves. The person is shown the request and gives it. The service
takes a token under the leave, as itself, and sends a request to a route of a named service that
its author marked as changing for a person: the handler runs and reads the person as the
principal, the acting service, the reference and that the leave allows changes. The same token is
refused at a route of that service that changes something and is not marked, at every route of a
service the leave does not name, and at every route of the control plane. A token under a
read-only leave is refused at the marked route. The read-only leave the person gave the same
service earlier is untouched and goes on reading.

**Why this priority**: this is the gap. The smith cannot confirm a person's yes at an ankka-forge
instance without it, or without holding the person's sign-in.

**Independent Test**: with a control plane, two services with authenticated routes (one named, one
not), one route marked as changing for a person and one not, and an acting service: ask naming one
service, give, take a token, call each route and the control plane, and read what the handler was
told.

**Acceptance Scenarios** *(each names a scenario in a living feature; none is written here)*:

- changed `features/leaves/giving.feature`: a leave that allows changes and names no service cannot be asked for
- added `features/leaves/changing.feature`: a service asks for a leave that allows changes at the services it names
- added `features/leaves/changing.feature`: a leave that allows changes cannot name the control plane
- added `features/leaves/changing.feature`: a leave that names more services than a leave may name is refused, naming how many it may
- added `features/leaves/changing.feature`: a leave that allows changes states no reach and is refused when it states one
- added `features/leaves/changing.feature`: a token under a leave that allows changes carries that it allows changes and the services it names
- added `features/leaves/changing.feature`: a leave that allows changes opens a route marked as changing for a person at a named service
- added `features/leaves/changing.feature`: the handler reads the person, the acting service, the reference and that the leave allows changes
- added `features/leaves/changing.feature`: a leave that allows changes is refused on a route of a named service that changes something and is not marked
- added `features/leaves/changing.feature`: a leave that allows changes opens at a named service what a read-only leave opens
- added `features/leaves/changing.feature`: a leave that allows changes opens no route of a service it does not name
- added `features/leaves/changing.feature`: a token under a leave that allows changes is refused on every route of the control plane
- added `features/leaves/changing.feature`: a read-only leave is refused on a route marked as changing for a person
- added `features/leaves/changing.feature`: a route that refuses acting services refuses a leave that allows changes
- added `features/leaves/changing.feature`: a leave that allows changes opens a gRPC method marked as changing for a person, and no socket and no MCP tool
- added `features/leaves/changing.feature`: a person who is not a member of a named service's organization gives a leave that names it, and it opens that service
- added `features/leaves/changing.feature`: a leave that names a service that does not exist is given and opens nothing
- added `features/leaves/changing.feature`: a person holds a read-only leave and a leave that allows changes with one service, and each opens only its own
- added `features/leaves/changing.feature`: a token under a leave that allows changes opens nothing for a service it does not name as acting

---

### User Story 2 - A route's author says a route may be used to change something for a person (Priority: P2)

A route's author marks a route, or a gRPC method, as changing for a person: a service acting for a
person may use it to change something for them. The mark is stated where the route is declared, in
every language a service is written in, and is written in the route's description in the service's
OpenAPI document beside the other two. Without it a route that changes something refuses every
leave, as today, so a service that is upgraded and changes no code opens nothing new. The handler
reads what the leave allows beside the acting service, as it reads it now.

**Why this priority**: the leave opens nothing without the mark, and the mark is the consent of the
service that is changed. It is second only because the first story needs both to be shown.

**Independent Test**: in each language, declare one marked route and one unmarked; call both under
a leave that allows changes and names the service; write the document and read the mark.

**Acceptance Scenarios** *(each names a scenario in a living feature; none is written here)*:

- added `features/leaves/languages.feature`: a leave that allows changes opens a route marked as changing for a person in every language
- added `features/leaves/languages.feature`: a handler reads that the leave allows changes in every language
- added `features/leaves/languages.feature`: a service asks for a leave that allows changes at a named service and calls it under the leave in every language
- added `features/openapi-documents/marks.feature`: a route marked as changing for a person says so in the document
- added `features/openapi-documents/marks.feature`: a route marked as changing for a person and as only reading is refused when the service starts
- added `features/openapi-documents/marks.feature`: a route marked as changing for a person and as refusing acting services is refused when the service starts
- added `features/openapi-documents/marks.feature`: a route marked as changing for a person says so in the document in every language that has one

---

### User Story 3 - A person sees that a leave allows changes, and where (Priority: P3)

A person shown a leave request that allows changes sees that it allows changes, in words that
cannot be taken for a read-only one, with each named service and its project, the reference and
until when. The console and the command line both say it before the person answers, and both say
it again in the person's list of leaves, where a leave that allows changes and a read-only leave
given to the same service cannot be confused.

**Why this priority**: the person's answer is the first guard, and it is worth nothing if they
cannot tell what they are answering.

**Independent Test**: ask for one leave of each kind with the same reference; open each in the
console and from the command line; give both and list them.

**Acceptance Scenarios** *(each names a scenario in a living feature; none is written here)*:

- added `features/leaves/giving.feature`: a person shown a leave request that allows changes is shown that it allows changes and each service it names
- added `features/leaves/giving.feature`: a person giving a leave that allows changes from the command line is shown that it allows changes and each service it names before they confirm
- added `features/leaves/ending.feature`: a person's list of leaves says which allow changes, and at which services
- added `features/leaves/giving.feature`: the service learns that a leave that allows changes was given, by whom, and its bound

---

### User Story 4 - A leave that allows changes ends sooner, and its tokens with it (Priority: P4)

The installation sets a bound for leaves that allow changes, shorter than its bound on a leave: a
request for longer is refused, naming it, and a request that states no length is given it. The
service ends the leave when the change has ended, the person ends it, or it ends at its bound, as
any leave does. Once it has ended no new token is given, and a token already taken is admitted
nowhere more than two minutes later, because a token under a leave that allows changes lives one
minute.

**Why this priority**: six minutes is long for a change. The story follows the first three because
nothing ends before it is given and used.

**Independent Test**: set the bound; ask for longer and for no length; give a leave, take a token,
end the leave, and present the token at a marked route after one minute and after two.

**Acceptance Scenarios** *(each names a scenario in a living feature; none is written here)*:

- added `features/leaves/ending.feature`: a leave that allows changes asked for longer than the installation's bound for such leaves is refused, naming the bound
- added `features/leaves/ending.feature`: a leave that allows changes asked for without a length lasts as long as the installation allows such a leave
- added `features/leaves/ending.feature`: the installation's bound for leaves that allow changes cannot be set longer than its bound on a leave
- added `features/leaves/ending.feature`: a token under a leave that allows changes lives one minute
- added `features/leaves/ending.feature`: a token taken before a leave that allows changes ended is refused at a named service within two minutes
- added `features/leaves/ending.feature`: a service ends a leave that allows changes and is refused a new token under it
- added `features/leaves/ending.feature`: a stream answered under a leave that allows changes is ended when the token's life is over

---

### User Story 5 - An operator or an owner refuses leaves that allow changes and keeps read-only ones (Priority: P5)

An installation's operator refuses leaves that allow changes for the whole installation: none can
be asked for, every one that stands is ended, and read-only leaves go on as before. An
organization's owner refuses them for their organization: its services cannot ask for one, the
ones its services hold are ended, and no service of the organization is opened by one, whoever the
person is and whether or not they are a member, within two minutes and with no restart. Read-only
leaves are still asked for, given and admitted there. An installation or an organization that
refuses acting for people altogether refuses these too.

**Why this priority**: the capability ships admitted, so the refusal is what lets an operator or an
owner take it away without losing reading.

**Independent Test**: refuse leaves that allow changes for one organization of two; ask for each
kind of leave from a service of each; call a marked route of a service of each under a leave that
names both; then refuse them for the installation.

**Acceptance Scenarios** *(each names a scenario in a living feature; none is written here)*:

- added `features/leaves/declaring.feature`: an installation that refuses leaves that allow changes refuses a request for one and still gives a read-only leave
- added `features/leaves/declaring.feature`: an installation that comes to refuse leaves that allow changes ends every one and no read-only leave
- added `features/leaves/declaring.feature`: a service of an organization that refuses leaves that allow changes cannot ask for one and still asks for a read-only leave
- added `features/leaves/declaring.feature`: a service of an organization that refuses leaves that allow changes is opened by none within "120" seconds, and still by a read-only leave
- added `features/leaves/declaring.feature`: the leaves that allow changes held by an organization's own services end when it comes to refuse them
- added `features/leaves/declaring.feature`: only an owner changes whether their organization admits leaves that allow changes
- added `features/leaves/declaring.feature`: an organization that refuses acting for people is opened by no leave that allows changes

---

### User Story 6 - What was changed under a leave is on the record (Priority: P6)

Wherever a change made under a leave is recorded, the person, the acting service and the leave's
reference are recorded with it, as they are for any request under a leave. And the person and the
acting service can each see that a leave was used to change something: for each named service, how
many requests under the leave its marked routes answered and how many were refused, current within
a minute. The control plane kept counts only of its own readings until now, so a change at a
service was counted nowhere.

**Why this priority**: the record is what lets a person check what a service did with their yes. It
depends on stories 1 and 2.

**Independent Test**: under one leave send a marked route three requests that are answered and two
to an unmarked route that are refused; read the counts as the service and as the person; read the
attribution of an event the marked handler recorded.

**Acceptance Scenarios** *(each names a scenario in a living feature; none is written here)*:

- added `features/leaves/record.feature`: changes under a leave are counted by named service, answered and refused apart
- added `features/leaves/record.feature`: the acting service and the person each read a leave's change counts, and nobody else does
- added `features/leaves/record.feature`: a leave's change counts are kept after the leave has ended
- added `features/leaves/record.feature`: a request under a leave that allows changes to a route that only reads is counted as no change
- added `features/leaves/record.feature`: an event recorded by a handler run under a leave that allows changes is attributed to the person, the acting service and the reference
- added `features/leaves/record.feature`: giving and ending a leave that allows changes are recorded with the services it names

---

### User Story 7 - A service that has not been upgraded opens nothing more (Priority: P7)

An installation is upgraded before its services are. A service still running a release from
before this feature is sent a token under a leave that allows changes and names it. It refuses the
token or treats it as it would a token under a read-only leave, and never as more: no route that
changes something runs, and a route of a service the leave does not name is not opened either.

**Why this priority**: a named service is whatever release its owner deployed, and a leave must not
be wider at an old service than at a new one.

**Independent Test**: run a service on the release before this feature; send it a token under a
leave that allows changes, naming it and not naming it, at a GET route and at a route of another
method.

**Acceptance Scenarios** *(each names a scenario in a living feature; none is written here)*:

- added `features/leaves/changing.feature`: a service of a release before leaves that allow changes opens no route that changes something to a token under one
- added `features/leaves/changing.feature`: a service of a release before leaves that allow changes opens nothing to a token under one that does not name it

---

### User Story 8 - A developer has a leave that allows changes on a laptop and in a test (Priority: P8)

`ankka local up` gives a project's services leaves that allow changes as it gives read-only ones:
a service asks naming another service of the project, the developer gives it as one of the
project's people from the command line or the local console, which say that it allows changes and
where, and the token under it is admitted by the named service as a deployed one is. The test kit,
in every language, calls a route as a service acting for a person under a leave that allows
changes at the service under test, and under one that does not name it, so a test proves what a
marked handler does and that an unmarked one never runs.

**Why this priority**: a mark nobody can exercise without a cluster is marked wrong the first
time.

**Independent Test**: on a machine with Docker only, bring up a project with an acting service and
a service with a marked route; give a leave that allows changes from the command line; call
through. In a unit test, call a marked and an unmarked route as a service acting for a person.

**Acceptance Scenarios** *(each names a scenario in a living feature; none is written here)*:

- added `features/leaves/local.feature`: a leave that allows changes at a service of a local project is given from the command line, which says that it allows changes
- added `features/leaves/local.feature`: a token under a local leave that allows changes opens a route marked as changing for a person at the named service and no other service
- added `features/leaves/local.feature`: the test kit calls a route as a service acting for a person under a leave that allows changes at the service under test
- added `features/leaves/local.feature`: the test kit calls a route under a leave that allows changes and does not name the service under test, and is refused
- added `features/leaves/local.feature`: the test kit is an acting service under a leave that allows changes in every language

---

### Edge Cases

- **A named service is deleted while the leave stands.** The leave stands and opens nothing there.
  A service applied again under the same project and name is the service the leave names, and is
  opened by it until the leave ends.
- **The acting service names itself.** It may: its own marked routes are then opened to it for the
  person, as any named service's are.
- **A leave names the same service twice.** It names it once.
- **A named service's organization comes to refuse leaves that allow changes while a leave that
  names it stands.** The leave stands for the other services it names and opens nothing of that
  organization's, within two minutes. If the organization admits them again, the leave opens its
  services again until it ends.
- **A person is removed from the organization of the acting service after giving the leave.** The
  leave is not ended by it, as a read-only leave is not.
- **A request admitted under a leave is being handled when the leave ends.** It is answered; the
  next is decided anew. A change that takes long is followed by later requests, each under a token
  the service takes then.
- **The acting service cannot reach the control plane for a new token.** It has no token after a
  minute and is told so; it is never given a stale one.
- **A route is marked as changing for a person and its handler does more than its author meant.**
  The mark is the author's statement of what an acting service may do there; the handler decides
  what is done for whom, with the person, the acting service and the reference in its hands.
- **A marked route's ACL admits only a calling workload.** A token under a leave opens nothing
  there, as today: the mark widens nothing for a route that does not admit the person's own token.
- **A token under a leave that allows changes is presented to a web-hosted service, or outside the
  installation.** It is a token like any other there; nothing in this feature makes a program that
  is not an ankka service read what a leave names.
- **A command line or a console of a release before this feature lists a leave that allows
  changes.** It shows what the leave allows as the control plane says it, and does not show it as
  read only.
- **An installation shortens its bound for leaves that allow changes while some stand.** They keep
  the bound they were given with.

## Requirements *(mandatory)*

### Functional Requirements

**Asking for and giving**

- **FR-001**: A service that declares it acts for people MUST be able to ask for a leave that
  allows changes, naming the services it may change something at, each by project and name, with a
  reference and a length. A request that allows changes and names no service MUST be refused,
  saying so.
- **FR-002**: The control plane MUST NOT be nameable. A request that names more than ten services
  MUST be refused, naming the number. A named service need not exist, and the answer to a request
  MUST NOT say whether it does.
- **FR-003**: A leave that allows changes states no reach: where it reaches is the services it
  names. A request that allows changes and states organizations MUST be refused. A read-only leave
  names no service, and a read-only request that names one MUST be refused.
- **FR-004**: Who may ask and who may give MUST be as for a read-only leave: the asking service
  declares that it acts for people (the one declaration serves both kinds of leave), and the person is a member of its organization who may read
  its project, or the service is the installation's own. The person need not be a member of a
  named service's organization, and need not be able to read its project.
- **FR-005**: The installation MUST set a bound for leaves that allow changes, no longer than its
  bound on a leave, and one hour until its operator sets another. A request for longer MUST be refused, naming the bound, and a request that
  states no length MUST be given it.

**What the person sees**

- **FR-006**: Before they answer, a person MUST be shown that the leave allows changes, in words
  different from those for a read-only leave, with each named service and its project, the asking
  service, the reference and until when. The console and the command line MUST both show it.
- **FR-007**: A person's list of leaves, in the console and on the command line, MUST say of each
  leave whether it allows changes, and of one that does, each service it names. The outcome the
  service learns MUST say the same.

**What it opens**

- **FR-008**: A token under a leave that allows changes MUST carry that the leave allows changes
  and the services it names, beside what a token under any leave carries. It MUST be taken as any
  token under a leave is: by the acting service, as itself, with nothing of the person's.
- **FR-009**: At a service the leave names, the token MUST open a route or a gRPC method that
  admits the person's own token and that its author marked as changing for a person, and MUST open
  what a token under a read-only leave opens there. On every other route, gRPC method, socket and
  MCP tool of that service it MUST be refused, saying that the route is not marked as changing for
  a person, and no handler runs.
- **FR-010**: At a service the leave does not name, the token MUST open nothing: every route MUST
  refuse it, GET routes included, saying that the leave does not name the service, and no handler
  runs.
- **FR-011**: The control plane MUST refuse a token under a leave that allows changes on every
  route, reads included, saying that such a leave opens nothing of the control plane.
- **FR-012**: A token under a read-only leave MUST be refused on a route marked as changing for a
  person whose method is not GET or HEAD, saying that the leave is read only, as it is today.
- **FR-013**: A named service of an organization the person is not a member of MUST be opened as
  any named service is. The platform makes no check of the person's membership at a named
  service; the handler is told the person and decides.
- **FR-014**: Everything else MUST hold as for a token under a read-only leave: its subject is the
  person, it names the acting service, it is admitted only from the service it names where
  services are known by their certificates, it carries no platform administrator's standing, it
  opens nothing on a route that admits by calling workload, a route that refuses acting services
  refuses it, and the acting service needs and gains no grant.

**What a route's author says**

- **FR-015**: A route's author MUST be able to mark a route, and a gRPC method, as changing for a
  person, where it is declared, in Scala, Java, Kotlin, Python, TypeScript, Go and Rust; a gRPC
  method only in the languages that have gRPC endpoints. A mark stated for an endpoint MUST apply
  to every route in it.
- **FR-016**: A route with no such mark MUST refuse every leave on a request that a read-only leave
  does not open, as today. No route of a service that changes no code MUST be opened by this
  feature.
- **FR-017**: A route marked both as changing for a person and as only reading, or both as changing
  for a person and as refusing acting services, MUST be refused when the service starts, naming
  the route.
- **FR-018**: The handler MUST be able to read, beside the acting service and the reference, that
  the leave allows changes, in every language, as it reads that a leave is read only.
- **FR-019**: The service's OpenAPI document MUST say of each route whether it is marked as
  changing for a person, in every language that has a document, and MUST say nothing of it for a
  route without the mark.
- **FR-020**: Every SDK MUST let a service ask for a leave that allows changes at named services,
  learn its outcome, take a token under it, call a named service under it and end it.

**Ending**

- **FR-021**: A leave that allows changes MUST end as any leave ends: by the service, by the
  person, at its bound, with its service, or by a refusal. Once it has ended no token MUST be
  issued under it.
- **FR-022**: A token under a leave that allows changes MUST live no longer than one minute, so
  that none is admitted anywhere more than two minutes after its leave ended. A stream answered
  under it MUST be ended no later than the token's life.

**Refusing**

- **FR-023**: An installation's operator MUST be able to refuse leaves that allow changes for the
  whole installation and still admit read-only leaves. Then a request for one MUST be refused,
  naming the setting, and every one that stands MUST be ended; no read-only leave is ended.
- **FR-024**: An owner of an organization MUST be able to refuse leaves that allow changes for
  that organization and still admit read-only leaves, and to admit them again. While they are
  refused: a service of the organization MUST be refused a request for one; every one its services
  hold MUST be ended; and no service of the organization MUST be opened by one, whoever gave it,
  within two minutes and with no restart. Only an owner MUST be able to change it, and the change
  MUST be in the organization's history.
- **FR-025**: An installation or an organization that refuses acting for people MUST refuse leaves
  that allow changes with it, whatever its setting for them says.
- **FR-026**: Leaves that allow changes MUST be admitted by an installation and by an organization
  until its operator or an owner refuses them.

**The record**

- **FR-027**: An event a handler records while handling a request under a leave that allows
  changes MUST be attributed to the person, with the acting service and the reference, and the
  request's trace MUST carry the acting service and the leave, as for any leave.
- **FR-028**: For each leave that allows changes and each service it names, the control plane MUST
  keep how many requests under the leave that service's routes marked as changing for a person
  answered, and how many requests under the leave the service refused. The counts MUST be current
  within sixty seconds, MUST be readable by the acting service and by the person and by nobody
  else, and MUST be kept after the leave has ended for as long as the ended leave is. A request
  that a read-only leave would open is not counted.
- **FR-029**: Asking for, giving, declining and ending a leave that allows changes MUST be recorded
  as for any leave, with the services it names.

**Services that have not been upgraded**

- **FR-030**: A service of a release before this feature MUST open to a token under a leave that
  allows changes nothing that it would not open to a token under a read-only leave, and nothing at
  all when the leave does not name it.

**On a developer's machine and in tests**

- **FR-031**: `ankka local up` MUST let a service ask for a leave that allows changes at services
  of the local project; the command line and the local console MUST say that it allows changes and
  where when it is answered and listed; and the token under it MUST be admitted by the project's
  services as a deployed one is.
- **FR-032**: The test kit in every language MUST be able to call a route as a service acting for
  a person under a leave that allows changes, naming the service under test or not naming it, and
  to give, decline and end such leaves that the service under test asks for.

### Key Entities *(include if feature involves data; each a term in the project glossary)*

- **Leave that allows changes**: a leave that names services and opens, at each, what a read-only
  leave opens and the routes marked as changing for a person. It reaches nothing else.
- **Named service**: a service a leave that allows changes names, by project and name.
- **Marked as changing for a person**: of a route or a gRPC method: its author stated that a
  service acting for a person may use it to change something for them.
- **Change counts**: for one leave and one named service, how many requests under the leave its
  marked routes answered and how many requests under the leave it refused.
- **Refuses leaves that allow changes**: of an installation or an organization: admits read-only
  leaves and no leave that allows changes.
- **Bound for leaves that allow changes**: the longest such a leave may last, set by the
  installation, no longer than its bound on a leave.

## Success Criteria *(mandatory)*

### Measurable Outcomes

- **SC-001**: A service holding a leave that allows changes at one service changes something there
  through a marked route, and in a suite that sends the same token to every other route of that
  service that changes something, to every route of a service not named and to every route of the
  control plane, every one is refused.
- **SC-002**: No route of any service that existed before this feature is opened to a leave that
  allows changes until its author marks it: the suite's unmarked services answer a token under one
  exactly as they answer a token under a read-only leave.
- **SC-003**: After a leave that allows changes ends, a new token is refused at once and no token
  taken under it is admitted anywhere more than two minutes later.
- **SC-004**: A person shown a request tells a leave that allows changes from a read-only one, and
  names the services it may change something at, from one page or one command's output, without
  reading documentation.
- **SC-005**: An organization that refuses leaves that allow changes is opened by none within two
  minutes, and a read-only leave reads there throughout.
- **SC-006**: After a scripted run of changes under a leave, the leave's change counts equal the
  script's, for each named service, within sixty seconds of the last request.
- **SC-007**: A service running the release before this feature opens nothing to a token under a
  leave that allows changes that it does not open to a token under a read-only leave.
- **SC-008**: The same scenarios pass in each of the seven languages (Scala, Java, Kotlin, Python,
  TypeScript, Go, Rust): the mark, what the handler reads, and asking for and using the leave.
- **SC-009**: A person confirms a change through an acting service during a meeting without
  signing in to anything of that service's, and the acting service holds no credential of theirs
  at any time.

## Assumptions

- **The installation's bound for leaves that allow changes is one hour** unless its operator sets
  another, and can be set no longer than its bound on a leave (eight hours unless set).
- **A token under a leave that allows changes lives one minute**; a token under a read-only leave
  still lives five. The acting service takes one when it needs one, as it does today.
- **A leave names at most ten services.** The smith names one.
- **A named service is named by project and name**, not by instance, generation or image, and the
  control plane does not check that it exists: a request must not tell an asking service which
  services exist in a project it cannot read.
- **The same declaration serves both kinds of leave.** A service that declares it acts for people
  may ask for either; no second word is added to a descriptor.
- **Sockets and MCP tools are not marked** and stay closed to every leave, as today. A route or a
  gRPC method is what an author marks.
- **The mark is the author's statement**, as "only reads" is. The platform checks only that a
  leave names the service and that the route carries the mark; what the handler changes, and for
  which person, is the handler's.
- **Roles are not carried.** A token under a leave carries no role from the identity provider; a
  named service decides who the person is by the token's subject (asked of ankka-forge, not of
  ankka).
- **Change counts are kept by service, not by route**, and are the platform's count of requests it
  admitted to marked routes and refused, not of what a handler went on to do. A named service that
  cannot reach the control plane goes on serving; its counts arrive when it can. An instance that
  stops without warning loses the counts it had not yet reported, at most ten seconds of them; the
  change itself is still attributed in the named service's own record.
- **A named service's organization that refuses leaves that allow changes closes its services
  within two minutes**, as an organization that refuses acting for people does today; the leave
  itself is ended only when the asking service's organization refuses.
- **Changing anything on the control plane under a leave is a later feature.** What a leave allows
  and what it names are said so that "the control plane" can later be something a leave names.
- **A leave for a single act is left out**, as is any change to a read-only leave or to what a
  person's own token may do.
- **A leave does not travel between installations**, as before; a named service is a service of
  the installation that gave the leave.
