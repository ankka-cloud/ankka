# Data Model: A service acts for a person

What exists, who writes it, and what each state means. Decisions are in [research.md](research.md);
routes and wire shapes are in [contracts/](contracts/).

## Settings (control plane)

| Variable | Config | Values | Default |
|---|---|---|---|
| `ANKKA_ACTING_FOR_PEOPLE` | `ankka.controlplane.leaves.acting` | `admitted`, `refused` | `admitted` |
| `ANKKA_LEAVE_BOUND` | `ankka.controlplane.leaves.bound` | 5 minutes to 24 hours | `8h` |
| `ANKKA_ACTING_OWN_SERVICES` | `ankka.controlplane.leaves.own-services` | `project/service,…` | empty |
| `ANKKA_CONSOLE_URL` | `ankka.controlplane.console-url` | a URL or empty | from `consoleAuthority`, by the console component |

Constants: a leave request stays open 10 minutes; a token lives 5 minutes; an ended leave and its
counts are kept 90 days. R14.

## The leave (`LeaveEntity`, component id `leave`)

Id: lower-case hex SHA-256 of the code. The code is in no event.

| Field | Meaning |
|---|---|
| `service` | `project`, `name`, and the `organization` the project was in when asked |
| `terms.allows` | `read` (the only value accepted; the field exists so `change` is an addition) |
| `terms.organizations` | absent = all the person's organizations; else the ids named |
| `terms.reference` | the service's own word, 1 to 200 characters, shown to the person |
| `terms.lasts` | asked length, or absent = the installation's bound |
| `askedAt`, `openUntil` | when asked; `askedAt + 10 minutes` |
| `person` | once given or declined: `subject`, `display`, and `issuer` (the URL of the issuer that signed the person in) |
| `givenAt`, `bound` | once given: when, and `givenAt + lasts` |
| `ended` | once ended: `how`, `by` (an actor), `at` |

### States

| State | Means | Reached by | Then |
|---|---|---|---|
| `asked` | open for an answer | `ask`, by the service | `given`, `declined`, `lapsed` |
| `given` | tokens are issued under it | `give`, by a person who may (FR-045) | `ended` |
| `declined` | the person said no | `decline`, by a person who may | final |
| `lapsed` | nobody answered within the open time | the timer, or any read after `openUntil` | final |
| `ended` | no token is issued | `end` by the service or the person; the timer at `bound` or any read after it; `LeaveLifecycle` with its service; the start-up pass of a refusing installation | final |

`how` of an end: `service`, `person`, `bound`, `with-service`, `refused`.

Rules the fold holds: an answer to a leave that is not `asked` is refused as a code never
issued; `give` after `openUntil` is a lapse; `end` on an ended leave changes nothing and answers
how it ended; a leave past its `bound` reads as ended `bound` before the timer has said so.

### Events

`LeaveAsked`, `LeaveGiven`, `LeaveDeclined`, `LeaveLapsed`, `LeaveEnded`. Each carries `actor`
and `at` as every control plane event does. None carries a code, a token or an email address.

### Around it

| Thing | Kind | Holds | Written by |
|---|---|---|---|
| `LeaveRows` | view | one row per leave: id, person subject, service, terms, state, times | the leave's events |
| `LeaveIndex` | per-node `RuntimeExtension` | given leaves by id: person, display, service, terms, bound; ended ids | cold replay, live follow, write-through on give and end |
| `leave_reads` | table made by code | `leave_id, reading, answered, refused, first_at, last_at`, primary key `(leave_id, reading)` | one upsert per read under a leave |
| `LeaveLifecycle` | consumer | nothing | ends a service's leaves on `ServiceDeleted` and on an apply without the declaration |
| timer | `ankka_timers`, one per leave | due at `openUntil`, then at `bound` | the entity's effects |

## The token (never stored)

See [contracts/token.md](contracts/token.md). Signed with `MachineKeys`; five minutes; carries the
person, the acting service, the leave's id, reference, what it allows, the organizations it
reaches and the person's issuer.

## Organization (additions)

| Field | Meaning | Events | Commands (wire names) |
|---|---|---|---|
| `actingRefused: Boolean = false` | the organization refuses acting for people | `ActingRefused`, `ActingAdmitted` | `refuse-acting`, `admit-acting` (owner) |
| `Member.projects: Option[Set[String]] = None` | the member's named projects; `None` = every project | `MemberLimited`, `MemberLimitRemoved`; `MemberInvited.projects`, `InvitationClaimed.projects` | `limit-member`, `unlimit-member`, `invite-to-projects` |
| `Invitation.projects` | the same, before it is claimed | | |

`role-of` answers `MembershipAnswer(role, exists, disabled, projects, actingRefused)`.
Releasing a project (on its deletion) removes it from every member's and invitation's set. An
owner has no set: limiting an owner is refused, and a role change to owner clears it.

## Service (additions)

| Field | Where | Meaning |
|---|---|---|
| `actsForPeople: Boolean = false` | `ServiceSpec`, `ServiceStatus` | the declaration; read only by the control plane |
| `since: Option[Instant]` | `Service` state, `ServiceStatus`, `ServiceRows` | when the lifecycle word last changed; `None` for a state folded from an older journal |
| `at: Option[Instant] = None` | `ServiceObserved` | the entity's clock when it recorded the observation |

## Actor and attribution (additions)

| Type | Field | Carried as |
|---|---|---|
| `Actor` (control plane) | `acting: Option[ActingRecord]` (`project`, `service`, `reference`, `leave`) | command metadata `ankka.actor.acting.*`; wire `HistoryActor.acting` |
| `Principal` (`http`) | `acting: Option[Acting]` (`project`, `service`, `leave`, `reference`, `allows`) | protocol `Principal.acting = 8` |
| `JournalRecord` (runtime) | `acting: Option[String]` | metadata `ankka-attribution-acting`; protocol event and command messages |
| span | attributes `acting`, `leave` | exported as `ankka.acting`, `ankka.leave` |

## Route (additions)

| Field | On | Stated by | Read by |
|---|---|---|---|
| `onlyReads` | `Route`, `StreamRoute`, `DeclaredMethod`; protocol `Route`, `Endpoint` | the author, by scope, option or annotation | the admitter (FR-019); the document (`x-ankka-reads`) |
| `refusesActing` | the same | the same | the admitter (FR-018) |
| `answersForCaller` | `Description` | `described`, or an annotation | the document (`x-ankka-answers-for-caller`) |

## In the cluster

| Object | Field or key | Written by | Read by |
|---|---|---|---|
| `AnkkaProject.spec.acting` | `organization`, `refused` | the control plane (`Projection.projectSpecOf`) | the operator |
| ConfigMap `ankka-project` | `acting.json` | the operator (`ProjectConfig`) | each instance (`ActingFile`), within 2 minutes, no restart |
| ConfigMap `ankka-platform` | `actingForPeople`, `leaveBound`, `actingOwnServices` | the installer | kustomize replacements onto the control plane |

## On a developer's machine

`local.json` gains `people: [{ "subject", "name", "email"? }]`. The desk holds, in memory:
people, leave requests, leaves, read counts (none locally: there is no control plane to read),
and one signing key. Nothing is written to `.ankka/local/`. See [contracts/local.md](contracts/local.md).
