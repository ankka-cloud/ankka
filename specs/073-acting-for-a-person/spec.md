# Feature Specification: A service acts for a person, on that person's leave

**Feature Branch**: `073-acting-for-a-person`

**Created**: 2026-12-24

**Status**: Draft

**Input**: User description: "requirements are in
ankka-smith-001-meeting-in-text/notes/ankka-requests/acting-for-a-person.md" (a request from the
smith's repository, read against ankka `v0.22.0`: a service must be able to do a thing for one
person and no more than that person can; and, asked alongside, five smaller things about what a
route says of itself, who may read what, and when a status began.)

## Context

A service sometimes does a thing for one person and must be able to do no more than that person
can. The smith is such a service: a person in a meeting asks it about the installation's running
systems, and it reads the control plane and other services' routes as that person. It must hold no
permission of its own that reaches further.

Today a service has two ways to do this, and neither is right. It can forward a token the person
handed it, which lives five minutes while a meeting lasts an hour and the person is speaking, not
sending requests. Or it can sign the person in to itself and keep their sign-in, as the console
does, and then it holds everything the person is, in every organization, reads and changes alike,
for as long as the sign-in lives, and nothing the platform records says a service did what was
done. The control plane's token route serves machines only, and no token names anyone acting for
its subject.

This feature adds the missing thing, and five smaller things asked with it:

- **A leave.** A person's recorded permission for one named service to act as them, for one stated
  purpose, for a bounded time. It is narrower than the person in what (read only), where (all their
  organizations, or named ones) and how long. The service asks; the person, signed in, is shown
  what is asked and gives it or declines.
- **A token under that leave.** The service obtains it whenever it needs one, as itself, with
  nothing of the person's in its hands. The token says who the person is and which service is
  acting. The control plane and every service's authenticated routes admit it as they admit the
  person's own token, with the person's permissions as they are at that request, narrowed by the
  leave.
- **An end.** The service ends the leave when its purpose is over, the person ends any leave they
  gave, and every leave ends by itself at its bound.
- **A record.** Whatever the platform records about who did a thing says the person, the acting
  service and the leave's reference, and reads made under a leave are counted by leave.
- **Alongside**: a route says that it only reads, and that it answers for its caller; the control
  plane says whether a person may read a project without the reading being made; a service's
  status says when it began; and a person can be a member of named projects of an organization
  instead of all of it.

Changing anything under a leave is not delivered. The leave says what it allows so that "read and
change" has a place to go; in this feature only a read-only leave can be asked for.

## Clarifications

### Session 2026-12-24

- Q: The request lists five smaller asks alongside the leave. How many does this feature take? → A:
  All five.
- Q: What does a read-only leave open on an ordinary service's authenticated routes, where the
  platform cannot know what a handler changes? → A: HTTP routes whose method is GET or HEAD, and
  nothing else, with a refusal that says the leave is read only.
- Q: Does the "this route only reads" mark widen that? → A: Yes. A read-only leave opens GET and
  HEAD routes and any route or gRPC method its author marked as only reading.
- Q: A platform administrator gives a service leave. What does the token under it carry? → A:
  Membership only. A token under a leave never carries a platform administrator's standing.
- Q: What shape does a per-project role take? → A: Membership limited to named projects, as a
  project token already is. No new role word.
- Q: What does the control plane keep about reads made under a leave? → A: Counts per leave, by
  what was read: how many times each reading was answered and how many times refused. No line per
  read.
- Q: Which SDKs deliver reading the acting service on a route, and asking for, using and ending a
  leave? → A: Every language.
- Q: Which services may ask a given person for leave? → A: A service of an organization the person
  is a member of, or a service the installation's operator has named as the installation's own.
  No other service obtains a leave from them, whatever they are shown.
- Q: Is acting for people admitted or refused until someone decides? → A: Admitted by default, by
  an installation and by each organization.
- Q: Do the fifteen proposed glossary terms stand? → A: All accepted as written.
- Q: Where does a person see and answer a leave request in a browser? (asked while planning: the
  control plane serves no pages, and the console may be left out) → A: The console, with the
  command line beside it. An installation without the console gives a code and no address, and
  its people answer from the command line. Nothing is made by hand in the installation's issuer.
- Q: No service route can have the method HEAD today. What does this feature do about HEAD?
  (asked while planning) → A: Adds it: every GET route answers HEAD, in every language, and a
  read-only leave opens it.

### Session 2026-12-25 (while building)

- Q: The contract put inviting a person to named projects on a route and a command that do not
  exist. Where does it go? → A: On the ones that do: `POST /organizations/{id}/members` and
  `ankka organizations members add --project`. There is one way to invite.
- Q: A member of named projects may read the organization itself. Are they shown its quota? → A: No.
  It is left out of what they are answered, and the documentation says that for them an absent
  quota does not mean there is none.
- Q: A token under a leave works for whoever holds it, so a service that is sent one can use it
  elsewhere for the rest of its life. Is it bound to the acting service? → A: Yes. It is admitted
  only from the service it names, as its certificate says; from any other sender, the installation's
  gateway included, it opens nothing. Where there are no certificates (a developer's machine, a test
  kit) nothing is compared.
- Q: An organization comes to refuse acting for people. What of the leaves its own services hold?
  → A: They end, by a refusal; an open request of theirs can no longer be given; and admitting it
  again brings none back.
- Q: May a member of named projects give a leave to a service of another project of the
  organization? → A: No. The request is not open to them, as it is not to a stranger. A service the
  installation names as its own is open to everyone still.
- Q: How long after its leave ends may a token be admitted, and what does may-read say of a platform
  administrator? → A: Six minutes at most: its five, and the minute clocks may differ by. May-read
  answers by membership, and says no of an administrator who is not a member.
- Q: What bounds what an acting service writes? → A: Thirty leave requests a minute for each service
  on each instance; at most a hundred organizations named in a request, each shaped as an
  organization's id; and a thousand different readings counted apart for a leave, the rest together.

## User Scenarios & Testing *(mandatory)*

### User Story 1 - A service reads the control plane as a person, and no further (Priority: P1)

A service that declared it acts for people asks for a leave: read only, for a reference of its own
(a meeting), for all the person's organizations or named ones, until a time within the
installation's bound. The person opens the address the service shows them, signs in if they are
not signed in, sees which service asks, what it may do, where, for what and until when, and gives
it. The service learns that the leave was given and by whom. From then on it takes a token under
the leave whenever it needs one, with no part played by the person, and reads the control plane
with it: it lists the projects the person may read, is told there is no such project for one they
may not, and is refused everything that changes anything, with a refusal that says the leave is
read only. What the person may read is decided at each request, so a person removed from an
organization is refused there on the service's next read.

**Why this priority**: this is the gap. Without it the smith cannot be built honestly, and spec
001 of its repository waits on it.

**Independent Test**: with a control plane, a person who is a member of one organization and not
of another, and a service that declares it acts for people: ask, give, take a token, list
projects, read one of each organization, try a change, remove the person, read again.

**Acceptance Scenarios**:

- added `features/leaves/giving.feature`: a service asks for a leave and is given an address and a code for the person
- added `features/leaves/giving.feature`: a person who opens the address is shown the service, what it may do, where, for what and until when
- added `features/leaves/giving.feature`: a person who is not signed in signs in before they are shown what is asked
- added `features/leaves/giving.feature`: a person gives the leave and the service learns who gave it
- added `features/leaves/giving.feature`: a person declines and the service learns that it was declined
- added `features/leaves/giving.feature`: a leave request nobody answers lapses
- added `features/leaves/giving.feature`: giving a leave claims no invitation and makes no one a member
- added `features/leaves/giving.feature`: a leave asked for longer than the installation's bound is refused, naming the bound
- added `features/leaves/giving.feature`: a leave asked for without a length lasts as long as the installation allows
*Superseded:* "a leave that would allow changes cannot be asked for" was changed by feature 074, which
delivers such a leave: the scenario now reads "a leave that allows changes and names no service cannot
be asked for".
- added `features/leaves/giving.feature`: a deploy token or a registered machine cannot give a leave
- added `features/leaves/giving.feature`: a service that does not declare that it acts for people cannot ask for a leave
- added `features/leaves/giving.feature`: a person cannot give a leave to a service of an organization they are not a member of
- added `features/leaves/giving.feature`: a member of named projects cannot give a leave to a service of another project
- added `features/leaves/giving.feature`: a person gives a leave to a service the installation names as its own, whatever organization it is in
- added `features/leaves/using.feature`: a service takes a token under a leave as itself, with nothing of the person's
- added `features/leaves/using.feature`: a token under a leave names the person as its subject and the acting service
- added `features/leaves/using.feature`: a service with a read-only leave lists the projects the person may read
- added `features/leaves/using.feature`: a service with a read-only leave is told there is no such project for one the person may not read
- added `features/leaves/using.feature`: a token under a read-only leave is refused on every route of the control plane that changes anything
- added `features/leaves/using.feature`: a leave for named organizations opens nothing of the person's other organizations
- added `features/leaves/using.feature`: a person removed from an organization is refused there on the acting service's next read
- added `features/leaves/using.feature`: a token under a platform administrator's leave reaches only the organizations they are a member of
- added `features/leaves/using.feature`: a service with no leave from a person obtains no token for them, whatever it presents
- added `features/leaves/using.feature`: a service cannot take a token under a leave given to another service
- added `features/leaves/using.feature`: a token under a leave opens nothing for a service it does not name
- added `features/leaves/using.feature`: a token under a leave gives no leave, ends none and lists none
- added `features/leaves/using.feature`: a token under a leave lives no longer than a person's own

---

### User Story 2 - A service's route admits a person's token under a leave and can tell who is acting (Priority: P2)

A route that authenticates with the installation's issuer admits a token under a leave as it
admits the person's own, with nothing added to the service's configuration. Its handler reads the
person as the principal, and reads beside it that a service is acting, which one, under which
reference, and that the leave is read only; a route's author can refuse a service acting for a
person where only the person themself will do. A read-only leave opens the route when its method
is GET or HEAD or when its author marked it as only reading, and is refused on every other route,
gRPC method, socket and MCP tool. A service of another project needs no grant to make such a
call: the route is opened by the person's token, and the acting service's own reach is not
widened. This holds in every language a service is written in.

**Why this priority**: the smith reads other services' routes as well as the control plane, and a
route's author must be able to see, and refuse, a service acting for a person.

**Independent Test**: a service with an authenticated route in one project and an acting service
in another, with no grant between them; call the route with the person's own token and with a
token under their leave, GET and POST, marked and unmarked, and read what the handler was told.

**Acceptance Scenarios**:

- added `features/leaves/routes.feature`: an authenticated route admits a token under a leave and tells its handler the person as the principal
- added `features/leaves/routes.feature`: the handler reads the acting service, the leave's reference and that the leave is read only beside the principal
- added `features/leaves/routes.feature`: a handler given a person's own token reads no acting service
- added `features/leaves/routes.feature`: a route whose author refuses acting services refuses a token under a leave and admits the person's own
- added `features/leaves/routes.feature`: a read-only leave opens a route whose method is GET or HEAD
- added `features/leaves/routes.feature`: a read-only leave is refused on a route of another method, saying the leave is read only
- added `features/leaves/routes.feature`: a read-only leave opens a route of another method that its author marked as only reading
- added `features/leaves/routes.feature`: a read-only leave is refused on a gRPC method, a socket and an MCP tool, and opens a gRPC method marked as only reading
- added `features/leaves/routes.feature`: a service of another project, acting for a person, is served a route the person's token opens with no grant
- added `features/leaves/routes.feature`: a token under a leave opens nothing on a route that admits by calling workload
- added `features/leaves/routes.feature`: a leave for named organizations opens no route of a service of another organization
- added `features/leaves/routes.feature`: a stream answered under a leave is ended when the token's life is over
- added `features/leaves/routes.feature`: a service that does not list the installation's issuer challenges a token under a leave
- added `features/leaves/routes.feature`: an event recorded by a handler run under a leave is attributed to the person, the acting service and the reference
- added `features/leaves/routes.feature`: a request made under a leave is traced with the acting service and the leave
- added `features/leaves/languages.feature`: a handler reads the principal and the acting service in every language
- added `features/leaves/languages.feature`: a route marked as refusing acting services refuses a token under a leave in every language
- added `features/leaves/languages.feature`: a service asks for a leave, learns it was given and takes a token under it in every language
- added `features/leaves/languages.feature`: a service calls another service's route under a leave in every language
- added `features/leaves/languages.feature`: a service ends a leave in every language
- added `features/leaves/languages.feature`: a read-only leave opens a route marked as only reading in every language

---

### User Story 3 - A leave ends, by the service, by the person, or by itself (Priority: P3)

The service ends a leave when its purpose is over. The person lists the leaves they have given,
with the service, what, where, the reference and until when, and ends any of them. A leave ends
by itself at its bound. However it ended, no new token is given under it, and a token already
issued stops being admitted within the token's own short life. A leave also ends when the service
it was given to is deleted or stops declaring that it acts for people.

**Why this priority**: a leave that cannot be ended is a sign-in by another name. The story is
third only because nothing can be ended before it is given and used.

**Independent Test**: give three leaves; let the service end one, the person end one, and the
third reach its bound; after each, ask for a token and present one issued earlier.

**Acceptance Scenarios**:

- added `features/leaves/ending.feature`: a service ends a leave and is refused a new token under it
- added `features/leaves/ending.feature`: a token issued before its leave ended is refused once its own life is over
- added `features/leaves/ending.feature`: a person lists the leaves they have given
- added `features/leaves/ending.feature`: a person ends a leave they gave
- added `features/leaves/ending.feature`: a person cannot list or end another person's leaves
- added `features/leaves/ending.feature`: a leave ends by itself at its bound
- added `features/leaves/ending.feature`: a leave ends when its service is deleted
- added `features/leaves/ending.feature`: a leave ends when its service no longer declares that it acts for people
- added `features/leaves/ending.feature`: an ended leave is kept, with who ended it and when
- added `features/leaves/ending.feature`: a service is told why a leave ended when it asks for a token under it

---

### User Story 4 - A person with only a link and a short code gives leave (Priority: P4)

A person who is not at the machine the service is speaking to, or whose browser is on another
device, is shown the service's link and a short code, as the device grant shows a member signing
in from a terminal. They open the link in any browser, enter the code, sign in, and are shown and
answer the same question. The service, which has been waiting, learns the outcome.

**Why this priority**: a meeting is exactly the place where the person's browser is not where the
service is. It follows the browser flow because it is the same question reached another way.

**Independent Test**: ask for a leave, read the code aloud to a browser on another machine, give
it there, and see the service told.

**Acceptance Scenarios**:

- added `features/leaves/giving.feature`: a person with only the link and the code gives the leave in a browser on any machine
- added `features/leaves/giving.feature`: a person gives the leave from the command line with the code
- added `features/leaves/giving.feature`: an installation without a console gives a service a code and no address
- added `features/leaves/giving.feature`: a code that names no leave request is answered as a code never issued
- added `features/leaves/giving.feature`: a code is good for one answer and no more
- added `features/leaves/giving.feature`: guessing codes is slowed for each client address

---

### User Story 5 - What was done under a leave is on the record, and reads are counted by leave (Priority: P5)

A person, the acting service and an installation's operator can each tell afterwards what was done
under a leave. The control plane's history of a thing names the person, the acting service and the
leave's reference wherever a thing was done under a leave. For every leave the control plane keeps
how many times each of its readings was answered and how many times refused, current within
seconds, readable by the service and by the person; the smith checks its own basis for an answer
against it.

**Why this priority**: the record is what lets a person trust a service that acted for them, and
the smith's basis is checked against it. It depends on stories 1 and 2.

**Independent Test**: under one leave read two projects several times and one the person may not;
read the counts as the service and as the person.

**Acceptance Scenarios**:

- added `features/leaves/record.feature`: reads under a leave are counted by what was read, answered and refused apart
- added `features/leaves/record.feature`: the acting service and the person each read a leave's counts, and nobody else does
- added `features/leaves/record.feature`: a read made with the person's own token is counted under no leave
- added `features/leaves/record.feature`: a leave's counts are kept after the leave has ended
- added `features/leaves/record.feature`: giving, declining and ending a leave are recorded with the person, the service and the reference
- added `features/leaves/record.feature`: an actor that acted under a leave is shown with the acting service and the reference

---

### User Story 6 - A service declares that it acts for people, and an operator or an owner can refuse it (Priority: P6)

A service says in its descriptor that it acts for people, and the installation does whatever that
needs: nobody creates anything in the installation's issuer by hand. The service's report says
that it acts for people. An installation's operator can refuse the capability for the whole
installation: a descriptor that declares it is then refused, naming the setting, and every leave
is ended. An organization's owner can refuse it for their organization: nothing of that
organization is then opened by a token under a leave, on the control plane or on its services'
routes, and its own services cannot ask for one.

**Why this priority**: declaring is a few words; refusing is what makes the capability safe to
ship switched on.

**Independent Test**: apply a descriptor that declares it and one that does not; refuse the
capability for one organization of two and read both under one leave; refuse it for the
installation.

**Acceptance Scenarios**:

- added `features/leaves/declaring.feature`: a service whose descriptor declares that it acts for people may ask for a leave with nothing made by hand
- added `features/leaves/declaring.feature`: the report of a service says that it acts for people
- added `features/leaves/declaring.feature`: an installation that refuses acting for people refuses a descriptor that declares it, naming the setting
- added `features/leaves/declaring.feature`: an installation that comes to refuse acting for people ends every leave
- added `features/leaves/declaring.feature`: an organization that refuses acting for people is opened by no token under a leave
- added `features/leaves/declaring.feature`: a service of an organization that refuses acting for people is refused a route to a token under a leave within "120" seconds
- added `features/leaves/declaring.feature`: a service of an organization that refuses acting for people cannot ask for a leave
- added `features/leaves/declaring.feature`: the leaves of an organization's own services end when it comes to refuse acting for people
- added `features/leaves/declaring.feature`: only an owner changes whether their organization admits acting for people

---

### User Story 7 - A developer has a person, a leave and a token under it on a laptop and in a test (Priority: P7)

`ankka local up` gives a project's services people who can give leave with no identity provider
for the developer to set up: the project's local file names them, a leave a service asks for is
given, declined or ended from the command line or the local console, and the token under it is
admitted by the project's other services exactly as a deployed one is. The test kit can be a
person calling a route with their own token, a person who has given a service leave, and the
answerer of a leave the service under test asks for, so a test proves what a handler does with a
person, with an acting service, and with a leave that is declined or ended.

**Why this priority**: a capability nobody can exercise without a cluster and an identity
provider is written wrong the first time.

**Independent Test**: on a machine with Docker only, bring up a project with an acting service and
a service with an authenticated route; give a leave from the command line; call through. In a unit
test, call a route as a person and as a service acting for that person.

**Acceptance Scenarios**:

- added `features/leaves/local.feature`: a local project names its people and a service's leave is given by one of them with no issuer set up
- added `features/leaves/local.feature`: a token under a local leave is admitted by another service of the local project with the person as its principal
- added `features/leaves/local.feature`: a developer declines and ends a local leave from the command line
- added `features/leaves/local.feature`: the test kit calls a route as a person
- added `features/leaves/local.feature`: the test kit calls a route as a service acting for a person under a read-only leave
- added `features/leaves/local.feature`: the test kit gives, declines and ends the leaves the service under test asks for
- added `features/leaves/local.feature`: the test kit is a person and an acting service in every language

---

### User Story 8 - A route says that it only reads, and that it answers for its caller (Priority: P8)

A route's author marks a route as only reading: handling it changes nothing a later request could
observe. And marks a route as answering for its caller: what it answers depends on who asked, so
the answer is for the asker alone. Both marks are part of the route's description and are written
in the service's OpenAPI document, in every language that has one, where a reader such as the
smith finds them. The first mark can be stated in every language, since it is also what lets a
read-only leave open a route that is not GET or HEAD (story 2).

**Why this priority**: the smith works without it by its own tags; the mark makes the fact the
author's and the platform's.

**Independent Test**: mark one route each way, write the document, read the marks; call the marked
route under a read-only leave.

**Acceptance Scenarios**:

- added `features/openapi-documents/marks.feature`: a route marked as only reading says so in the document
- added `features/openapi-documents/marks.feature`: a route marked as answering for its caller says so in the document
- added `features/openapi-documents/marks.feature`: a route with neither mark says neither
- added `features/openapi-documents/marks.feature`: a mark stated for an endpoint applies to every route in it
- added `features/openapi-documents/marks.feature`: a route's marks are in the document in every language that has one

---

### User Story 9 - A person is a member of named projects of an organization (Priority: P9)

An owner invites a person as a member of named projects, or limits an existing member to named
projects, and widens them again. In those projects the person does what any member does; every
other project of the organization reads to them as if it had never existed; they are refused the
organization's settings, members, tokens and the making of projects, as a project token is. A
token under their leave reads exactly as far. The control plane's listings, the command line and
the console show who is limited to what.

**Why this priority**: "may read this project and not that one" is the question the smith answers
for every listener, and today the only answer is membership of the whole organization.

**Independent Test**: limit a member to one of two projects; as them, list projects, read each,
apply in each, list members; then widen them.

**Acceptance Scenarios**:

- added `features/organizations/project-members.feature`: an owner invites a person as a member of named projects
- added `features/organizations/project-members.feature`: a member of named projects does in them what any member does
- added `features/organizations/project-members.feature`: a member of named projects is told there is no such project for any other project of the organization
- added `features/organizations/project-members.feature`: a member of named projects is refused the organization's members, tokens, settings and the making of a project
- added `features/organizations/project-members.feature`: an owner limits a member to named projects and widens them again
- added `features/organizations/project-members.feature`: an owner cannot be limited to named projects
- added `features/organizations/project-members.feature`: a deleted project is taken out of every member's named projects
- added `features/organizations/project-members.feature`: the members of an organization are listed with the projects each is limited to
- added `features/organizations/project-members.feature`: a token under the leave of a member of named projects reads those projects and no other

---

### User Story 10 - The control plane says whether a person may read a project, without the reading being made (Priority: P10)

Someone who may read a project asks the control plane whether a named person may read it too, and
is answered yes or no. Nothing is read for that person, nothing is counted against them, and the
question tells an asker nothing about a project the asker may not read. The smith asks it, under
the asker's leave, before it gives an answer drawn from a project to everyone in a meeting.

**Why this priority**: the smith has a workable substitute (the members list); the question is
exact where the substitute is approximate, above all once story 9 exists.

**Independent Test**: as a member of a project, ask about another member, about a member limited
to another project, and about a stranger; ask about a project the asker cannot read.

**Acceptance Scenarios**:

- added `features/organizations/may-read.feature`: a member asks whether another person may read a project and is told that they may
- added `features/organizations/may-read.feature`: a member is told that a person who is not a member may not read the project
- added `features/organizations/may-read.feature`: a member is told that a member limited to other projects may not read the project
- added `features/organizations/may-read.feature`: asking about a project the asker may not read is answered as for a project that never existed
- added `features/organizations/may-read.feature`: an acting service asks under a leave whether another person may read a project
- added `features/organizations/may-read.feature`: asking whether a person may read makes no reading for them

---

### User Story 11 - A service's status says when it began (Priority: P11)

The status of a deployed service says since when it has been in its lifecycle state, as the
control plane recorded the transition. A report that restates the same state does not move the
time. The smith can then say "running since" and not only "last changed".

**Why this priority**: smallest and least depended on; it is here because it was asked alongside.

**Independent Test**: deploy a service, read its status, let it be reported again, stop its
instance and let it be replaced, and read the time after each.

**Acceptance Scenarios**:

- added `features/deploying/status.feature`: the status of a service says since when it has been in its lifecycle state
- added `features/deploying/status.feature`: a report that restates the same lifecycle state does not change when the status began
- added `features/deploying/status.feature`: the status of a service last reported before statuses were timed says no time until its lifecycle state next changes

---

### User Story 12 - A GET route answers HEAD (Priority: P12)

A request with the method HEAD to a route whose method is GET is answered as the GET would be,
with its headers and no body, in every language a service is written in and with no change to
the service. The route's ACL decides it as it decides a GET. Until now such a request was told
the path had no such method, so "GET and HEAD" could not be said of a read-only leave.

**Why this priority**: it exists so that the read-only rule can be stated in the web's own terms;
it is otherwise independent of the leave.

**Independent Test**: send HEAD to a GET route, to a route with no GET, to a stream and to a
socket route; compare the headers with the GET's.

**Acceptance Scenarios**:

- added `features/endpoint-acls/head.feature`: a HEAD request to a GET route is answered as the GET is, with no body
- added `features/endpoint-acls/head.feature`: a HEAD request is decided by the ACL of the GET route
- added `features/endpoint-acls/head.feature`: a HEAD request to a path with no GET route is answered as a method the path does not have
- added `features/endpoint-acls/head.feature`: a route that answers as a stream and a socket route do not answer HEAD
- added `features/endpoint-acls/head.feature`: a GET route answers HEAD in every language

---

### Edge Cases

- **The person is removed from every organization the leave names.** The leave stands and opens
  nothing; it still ends at its bound, and the person can still list and end it.
- **The acting service is rolled out, restarted or scaled while it holds a leave.** The leave is
  the service's, not an instance's: any instance of the service takes a token under it.
- **Two instances take tokens under one leave at once.** Each is given one; the leave is not
  consumed by use.
- **A leave is ended while a request made under it is being handled.** The request already
  admitted is answered; the next is decided anew.
- **The control plane cannot be reached when a service needs a token.** The service is told the
  token could not be had, never given a stale one past its life, and a route goes on admitting
  tokens it can verify, as it does when an issuer cannot be reached.
- **A person gives the same service a second leave with another reference.** Both stand, each with
  its own bound, its own counts and its own end.
- **A person opens the address of a leave request already answered, lapsed, or meant for someone
  else's browser.** They are told it is no longer open and shown nothing of it. A leave request is
  answered by whoever is signed in when the question is shown, if they may give that service leave
  (FR-045); the service learns who that was and decides whether that is the person it meant.
- **A person is signed in to an installation whose issuer is another installation's.** They give
  leave as any person signed in to this installation does.
- **A token under a leave is presented to a web-hosted service, or to a route outside the
  installation.** It is a token like any other there: nothing in this feature makes a program that
  is not an ankka service understand the acting service (Assumptions).
- **An organization refuses acting for people while leaves that reach it stand.** The leaves stand
  for the person's other organizations and open nothing of this one from the next request to the
  control plane and within two minutes on its services' routes.
- **A member limited to named projects has their last named project deleted.** They remain a
  member with no project, see the organization and nothing in it, and an owner removes or widens
  them.
- **A member is limited to named projects while a leave they gave is in use.** The next read
  under the leave is decided by the new limit.
- **A route is marked as only reading and its handler changes something.** The mark is the
  author's statement and the platform does not check it; the documentation says so where the mark
  is described.

## Requirements *(mandatory)*

### Functional Requirements

**Asking for and giving a leave**

- **FR-001**: A service that declares it acts for people MUST be able to ask the control plane for
  a leave, as itself, stating what the leave allows, where it reaches (all the person's
  organizations, or named ones), a reference of its own, and how long. It MUST be answered a
  short code, until when the request stays open, and, on an installation that has a console, an
  address to send the person to.
- **FR-002**: In this feature the only thing a leave may allow is reading. A request for a leave
  that allows changes MUST be refused, saying that only a read-only leave can be asked for.
- **FR-003**: The installation MUST set an upper bound on how long a leave lasts. A request for
  longer MUST be refused, naming the bound; a request that states no length MUST be given the
  bound.
- **FR-004**: A person signed in to the installation MUST be shown, before they answer: the
  service and its project, what the leave allows, where it reaches, the reference, and until when.
  They MUST be able to give it or decline it, and nothing else.
- **FR-005**: The question MUST be reachable by opening the address directly, by opening the
  console and entering the code, in a browser on any machine, and from the command line with the
  code. A person who is not signed in MUST be signed in first, by the installation's issuer, and
  then shown the question. Nothing MUST be made by hand in the installation's issuer for any of
  them.
- **FR-006**: A leave request MUST be answered at most once, MUST lapse when nobody answers it
  within its open time, and a code that names no open request MUST be answered exactly as a code
  that was never issued. Attempts to answer by code MUST be limited for each client address.
- **FR-007**: The service MUST be able to learn the outcome of its request: given, with the
  person's subject and display name and the leave's bound; declined; or lapsed. Only the service
  that asked MUST be able to learn it.
- **FR-008**: Only a person MUST be able to give a leave. A deploy token, a registered machine and
  a token under a leave MUST each be refused.
- **FR-045**: A person MUST be able to give a leave only to a service of an organization they are
  a member of at that moment, in a project they may read, or to a service the installation's
  operator has named as the installation's own. Anyone else who opens the address or enters the code MUST be told the
  request is not open to them, shown nothing of it, and the request MUST stay open. Leaving the
  service's organization afterwards MUST NOT end a leave already given.
- **FR-009**: Giving a leave MUST change nothing else about the person: it claims no invitation,
  creates no membership and alters no role.

**A token under a leave**

- **FR-010**: The service a leave was given to MUST be able to obtain a token under it at any time
  until the leave ends, proving only its own workload identity. It MUST present and hold nothing
  of the person's: no sign-in, no token of theirs, no secret.
- **FR-011**: No other service, and nothing that is not the service the leave was given to, MUST
  be able to obtain a token under a leave, whatever it presents.
- **FR-012**: A token under a leave MUST name the person as its subject and the service as acting
  for them, MUST carry the leave it was issued under, what the leave allows and its reference, and
  MUST live no longer than a person's own token does. Where services are known by their
  certificates it MUST be admitted only from the service it names, by the control plane and by every
  service.
- **FR-013**: The control plane MUST admit a token under a leave wherever it admits the person's
  own token, with the person's membership and role as they are at that request, narrowed by the
  leave: nothing outside the organizations the leave reaches, and under a read-only leave no route
  that changes anything, with a refusal that says the leave is read only.
- **FR-014**: A token under a leave MUST never carry a platform administrator's standing: it
  reaches only organizations the person is a member of, whoever the person is.
- **FR-015**: A token under a leave MUST NOT give, list, end or read the counts of any leave, and
  MUST NOT sign anyone in.

**On a service's routes**

- **FR-016**: A route that authenticates with the installation's issuer MUST admit a token under
  a leave as it admits the person's own token, with nothing added to the service's descriptor or
  code. The handler MUST read the person as the principal.
- **FR-017**: The handler MUST be able to read, beside the principal, whether a service is acting
  for the person, which service, the leave's reference and what the leave allows. With a person's
  own token it MUST read that no service is acting.
- **FR-018**: A route's author MUST be able to state, where the route is declared, that it refuses
  a service acting for a person; such a route MUST refuse a token under a leave and admit the
  person's own.
- **FR-019**: Under a read-only leave a service MUST admit the token only on a request to a GET
  route (by GET or by HEAD, FR-046), or on a route or gRPC method its author marked as only
  reading (FR-044). Every other route, gRPC method, socket and MCP tool MUST refuse it, saying
  that the leave is read only, and no handler runs.
- **FR-047**: A leave that reaches named organizations MUST open no route of a service of any
  other organization.
- **FR-048**: A stream a route answers under a leave MUST be ended no later than the life of the
  token that opened it.
- **FR-020**: A route that a person's token opens MUST be opened by a token under their leave
  whichever project the acting service is in, with no grant to the acting service. A route that
  admits by calling workload MUST be unaffected by a token under a leave attached to the call.
- **FR-021**: FR-016 to FR-020, FR-047 and FR-048 MUST hold for a service written in Scala, Java,
  Kotlin, Python, TypeScript, Go and Rust. A gRPC method exists only in the languages that have
  gRPC endpoints.
- **FR-022**: Every SDK MUST let a service ask for a leave, learn its outcome, take a token under
  it, make a call to another service or to the control plane under it, and end it.

**Ending**

- **FR-023**: The service a leave was given to MUST be able to end it. The person who gave it MUST
  be able to end it. It MUST end by itself at its bound. It MUST end when its service is deleted
  or is applied without the declaration that it acts for people.
- **FR-024**: Once a leave has ended, no token MUST be issued under it, and a token already issued
  MUST stop being admitted no later than the token's own life.
- **FR-025**: A person MUST be able to list every leave they have given that has not ended, and
  those that ended recently, each with its service, what it allows, where it reaches, its
  reference, when it was given, its bound, and if ended, how and when. A person MUST see no leave
  another person gave.
- **FR-026**: An ended leave MUST be kept, with how it ended (by the service, by the person, at
  its bound, with its service, or by a refusal of the capability) and when. A service that asks
  for a token under an ended leave MUST be told how it ended.
- **FR-027**: Removing a person from an organization, limiting them to named projects, or changing
  their role MUST take effect on the next request made under their leave, as it does for their own
  token.

**The record**

- **FR-028**: The actor the control plane records for a thing done under a leave MUST carry the
  person, the acting service and the leave's reference, and every reader of a history (the command
  line, the console, the protocol library) MUST show the acting service where there is one.
- **FR-029**: Giving, declining and ending a leave MUST each be recorded with the person, the
  service, the reference and when.
- **FR-030**: For each leave the control plane MUST keep, for each of its readings made under that
  leave, how many times it was answered and how many times refused. The counts MUST be current
  within ten seconds of a read, MUST be readable by the service the leave was given to and by the
  person who gave it and by nobody else, and MUST be kept after the leave has ended for as long as
  the ended leave is.
- **FR-031**: An event a service's handler records while handling a request made under a leave
  MUST be attributed to the person, with the acting service and the reference beside them, and the
  request's trace MUST carry the acting service and the leave.

**Declaring and refusing**

- **FR-032**: A service MUST say in its descriptor that it acts for people. A service that does
  not MUST be refused a leave request. Declaring it MUST need nothing made by hand in the
  installation's issuer or anywhere else, and the report of the service MUST say that it acts for
  people.
- **FR-033**: An installation's operator MUST be able to refuse acting for people for the whole
  installation. Then a descriptor that declares it MUST be refused, naming the setting; a leave
  request MUST be refused; and every leave that stands MUST be ended.
- **FR-034**: An owner of an organization MUST be able to refuse acting for people for that
  organization, and to admit it again. While it is refused, no token under a leave MUST open
  anything of that organization on the control plane, from the next request; none MUST be admitted
  by a route of a service of that organization, within two minutes and with no restart; and a
  service of that organization MUST be refused a leave request, and every leave its services hold
  MUST be ended. Only an owner MUST be able to
  change it, and the change MUST be in the organization's history.

**On a developer's machine and in tests**

- **FR-035**: `ankka local up` MUST give a project's services people who give leave, named in the
  project's local file, with no identity provider set up by the developer. A leave a service asks
  for MUST be answerable (given, declined) and endable from the command line and the local
  console, and a token under it MUST be admitted by the project's other services as a deployed one
  is, read-only rule included.
- **FR-036**: The test kit in every language MUST be able to call a route as a person with a token
  of their own, and as a service acting for a person under a leave with a stated reference; and
  MUST be able to give, decline and end the leaves the service under test asks for.

**A route says what it does**

- **FR-037**: A route's author MUST be able to mark a route, and a gRPC method, as only reading,
  in every language, where the route is declared. In every language whose services have an OpenAPI
  document the author MUST also be able to mark a route as answering for its caller. A mark stated
  for an endpoint MUST apply to every route in it.
- **FR-038**: The service's OpenAPI document MUST say of each route whether it is marked as only
  reading and whether it is marked as answering for its caller, and MUST say neither of a route
  with neither mark.
- **FR-044**: A mark that a route only reads MUST be what FR-019 reads; no tag or other text in a
  route's description MUST have that effect.

**HEAD**

- **FR-046**: A request with the method HEAD to a route whose method is GET MUST be answered with
  the status and headers the GET would be answered with and no body, MUST run the route's handler
  as a GET does, and MUST be decided by the route's ACL as a GET is, in every language and with
  no change to a service. A route that answers as a stream and a socket route MUST NOT answer
  HEAD, and a path with no GET route MUST answer HEAD as it does today.

**Who may read**

- **FR-039**: The control plane MUST answer, to anyone who may read a project, whether a person
  named by subject may read that project: yes or no, by their membership as it is at that
  moment. A platform administrator's standing is not part of the answer: a subject does not say it. Asked of a project the asker may not read, it MUST
  answer as for a project that never existed. It MUST be askable under a read-only leave, and
  MUST record and count nothing against the person asked about.

**When a status began**

- **FR-040**: The status of a service MUST say since when the service has been in its lifecycle
  state, as the control plane recorded the transition into it. A report restating the same state
  MUST NOT change it. A service whose state was last recorded before this feature MUST say no time
  until its state next changes. The command line and the console MUST show it.

**Members of named projects**

- **FR-041**: An owner MUST be able to invite a person as a member of named projects of the
  organization, to limit an existing member to named projects, and to remove the limit. An owner
  MUST NOT be limited; a deploy token is limited only as a project token already is.
- **FR-042**: A member of named projects MUST do in those projects what any member does, MUST be
  answered for every other project of the organization as for a project that never existed, and
  MUST be refused the organization's members, invitations, tokens, settings, grants, quotas and
  the making of a project. A deleted project MUST be taken out of every member's named projects.
- **FR-043**: The listing of an organization's members MUST show, for each member, the projects
  they are limited to, or that they are not limited; the command line and the console MUST show
  it and let an owner change it.

### Key Entities

- **Leave**: a person's recorded permission for one named service to act as them. Says the person,
  the service, what it allows (read only), where it reaches, the service's reference, when it was
  given, its bound, and, once ended, how and when. Carries its read counts.
- **Leave request**: what a service asks before a leave exists: the same terms, an address and a
  code for the person, and an open time. Ends given, declined or lapsed.
- **Token under a leave**: a short-lived token whose subject is the person and which names the
  acting service, the leave, what it allows and its reference.
- **Acting service**: the service a leave was given to, as a route, a history and a trace name it.
- **Read count**: for one leave and one reading of the control plane, how many times it was
  answered and how many times refused.
- **Member of named projects**: a member of an organization whose membership reaches only the
  projects named.
- **Route marks**: "only reads" and "answers for its caller", stated by a route's author and
  written in the route's description.
- **Status time**: since when a service has been in its lifecycle state.

## Success Criteria *(mandatory)*

### Measurable Outcomes

- **SC-001**: A service holding a read-only leave reads, on the control plane, exactly what the
  person may read: in a suite that asks every reading of the control plane under a leave and with
  the person's own token, the two are answered alike on every one, and every route that changes
  anything is refused under the leave.
- **SC-002**: From a person giving a leave to the service's first read under it takes under five
  seconds, and the person answers one question on one page.
- **SC-003**: After a leave ends, by any of its ends, a new token is refused at once and no token
  issued under it is admitted anywhere more than six minutes later.
- **SC-004**: After a person is removed from an organization, the very next read of it under their
  leave is refused.
- **SC-005**: A service acting for a person through an hour-long purpose never holds a credential
  of the person's and never asks the person for anything after the leave is given.
- **SC-006**: No service obtains a token for a person who gave it no leave: every attempt in the
  suite (another service's identity, an ended leave, a leave of another person, a forged
  reference) is refused.
- **SC-007**: A route's handler, in each of the seven languages (Scala, Java, Kotlin, Python,
  TypeScript, Go, Rust), tells a person from a service
  acting for that person with one read, and the same scenarios pass in every language.
- **SC-008**: A leave's counts agree with what the acting service read: after a scripted run of
  reads the counts equal the script's, within ten seconds of the last read.
- **SC-009**: A developer with Docker and no identity provider of their own makes a call under a
  leave between two services on their machine by following one page, in under ten minutes.
- **SC-010**: An organization that refuses acting for people is opened by no token under a leave
  from the next control plane request, and on its services' routes within two minutes.
- **SC-011**: A member limited to one project sees and reaches nothing of any other project of the
  organization, on any route of the control plane, their own token and a token under their leave
  alike.
- **SC-012**: A reader of a service's OpenAPI document tells which routes only read and which
  answer for their caller without reading a tag or a summary.
- **SC-013**: A reader of a service's status says how long the service has been in its state
  without reading its history.

## Assumptions

- **A token under a leave lives five minutes**, as a person's own does, and a leave request stays
  open ten minutes. The installation's bound on a leave is eight hours unless its operator sets
  another.
- **Acting for people is admitted by default**, by an installation and by an organization: a
  person's own answer to a question that names the service is the guard, and the refusals are for
  an operator or an owner who wants none of it. Which services may ask a person at all is
  narrower (FR-045).
- **The person who answers is whoever is signed in where the question is shown.** The platform
  does not know whom the service meant; the service is told who gave the leave and decides. A
  service that must bind a leave to a seat or a voice does so itself (the smith's claim code is
  the smith's).
- **An ended leave, with its counts, is kept ninety days** after it ended, and a person's list
  shows those ended in that time.
- **A service the installation names as its own** is named by project and service in the
  installation's settings, by its operator; naming it gives it nothing but that anyone signed in
  may give it leave.
- **A leave is given to a service**, by project and name, not to an instance, a generation or an
  image. A service deleted and applied again under the same name holds none of the old leaves.
- **A handler cannot tell a HEAD from a GET**: it is run as for a GET and its body is dropped.
  The service's OpenAPI document does not list HEAD beside GET.
- **The console is where a browser answers.** The control plane serves no page of its own. A
  person lists and ends their leaves in the console and from the command line.
- **Only a service of the installation can hold a leave.** A registered machine, a web-hosted
  program and anything outside the installation are left out. A web-hosted service is told
  nothing new about its callers in this feature.
- **Reads of a service's routes are not counted by the control plane.** They are in the service's
  traces with the acting service and the leave; the counts of FR-030 are of the control plane's
  own readings.
- **Changing anything under a leave is a later feature.** The leave, the token and the record all
  say what a leave allows so that it is an addition and not a change. FR-028's history is
  exercised here by the leave's own events (FR-029) and by a service's attributed events
  (FR-031), since no change to a service, project or organization can be made under a read-only
  leave.
- **"Only reads" is the author's statement.** The platform does not verify that a marked handler
  changes nothing, as it does not verify what an ACL's author meant.
- **A member of named projects is a member in the organization's count of members**; quotas,
  invitations by verified email and the last-owner rule are unchanged.
- **The status time is the control plane's**, taken when it recorded the transition, not the
  cluster's own clock for when an instance became ready.
- **An installation that trusts another installation's issuer** gives and admits leaves of its
  own; a leave does not travel between installations.
