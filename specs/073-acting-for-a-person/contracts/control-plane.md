# Contract: the control plane's routes, settings, command line and console

Path variables are written as the code names them (`ControlPlaneRoutesReferenceSuite`).
"Service" means the caller is read from the client certificate (`Caller.Service`); "person" means
a token of the installation's issuer whose principal has no `acting` and is not a deploy token or
a machine. A token under a leave is refused on every `/leaves` route (FR-015): the endpoint is
declared refusing acting services.

## `/leaves` (one endpoint, `LeaveEndpoint`)

| Route | Caller | Body → answer | Refusals |
|---|---|---|---|
| `POST /leaves` | service | `{allows, organizations?, reference, lasts?}` → 201 `{code, address?, openUntil}` | 403 the installation refuses acting for people; 403 `service '<n>' does not declare that it acts for people`; 403 `organization '<id>' refuses acting for people`; 400 `only a read-only leave can be asked for`; 400 `a leave lasts at most <bound>`; 400 a missing or over-long reference; 400 an entry of `organizations` that is not shaped as an organization's id, or more than 100 of them; 429 over 30 requests a minute of one service on one instance |
| `GET /leaves/requests/{code}` | the service that asked | → `{state: open\|given\|declined\|lapsed, leave?, person?: {subject, display}, bound?}` | 404 for any other caller or code |
| `GET /leaves/answer/{code}` | person | → `{service, project, organization, allows, organizations?, reference, until, openUntil}` | 404 `no leave request is open to you under that code`, the same answer for a code never issued, answered, lapsed, or of a service this person may not give leave (FR-045, FR-006), with nothing of the request shown; 429 over the limit |
| `POST /leaves/answer/{code}/give` | person | → 200 the leave (`LeaveView`) | the same 404; 403 for a deploy token or a machine |
| `POST /leaves/answer/{code}/decline` | person | → 204 | the same |
| `GET /leaves` | person | → `[LeaveView]`: standing, and ended within 90 days | |
| `POST /leaves/{leaveId}/token` | the service it was given to | → `{token, expiresAt}` | 404 `no such leave` for any other caller; 409 `the leave was ended by the person` (or `by the service`, `at its bound`, `with its service`, `by a refusal of acting for people`); 429 |
| `POST /leaves/{leaveId}/end` | the service it was given to, or the person who gave it | → 204 (again: 204) | 404 for anyone else |
| `GET /leaves/{leaveId}/reads` | the same two | → `{leave, readings: [{reading, answered, refused, first, last}]}`; past 1,000 different readings the rest are counted together as `other` | 404 for anyone else |

`LeaveView`: `id, service {project, name}, allows, organizations?, reference, person {subject,
display}, givenAt, bound, ended? {how, at}`.

Outside a cluster (`Caller.Local`) the service routes take the service's identity from the
header `asCaller` writes, as `ErasureRoutes` does.

## On existing endpoints

| Route | Caller | Does |
|---|---|---|
| `PUT /organizations/{organizationId}/acting` | owner | `{admitted: Boolean}`; recorded in the organization's history; 403 for a member |
| `PUT /organizations/{organizationId}/members/{subject}/projects` | owner | `{projects: [id]}` limits the member; 409 `an owner is a member of every project`; 404 a project the organization does not have |
| `DELETE /organizations/{organizationId}/members/{subject}/projects` | owner | removes the limit |
| `POST /organizations/{organizationId}/members` | owner | `Invite` gains `projects?` |
| `GET /organizations/{organizationId}/members` | owner or member, not a limited member | `MemberSummary` gains `projects?` |
| `GET /projects/{projectId}/readers/{subject}` | anyone who may read the project | → `{subject, mayRead}`; 404 `no such project` otherwise |
| `PUT /services/{project}/{name}` | member | refuses a descriptor declaring `actsForPeople` on an installation that refuses it: 400 naming `ANKKA_ACTING_FOR_PEOPLE` |
| `GET /installation` | as today | gains `actingForPeople`, `leaveBound` |

`ServiceStatus` gains `since?` and `actsForPeople`; `HistoryActor` gains `acting?`.

## What a principal with `acting` is answered

- Every GET (and HEAD) route: as the person would be, within the organizations the leave
  reaches and that admit acting for people. Outside the reach: as for a thing that never
  existed. An organization that refuses: 403 `organization '<id>' refuses acting for people`.
- Every other route: 403 `the leave is read only` (the admitter, before the handler).
- Never as a platform administrator. No invitation is claimed.
- Each answer and refusal is counted in `leave_reads` before it is written.

## What a member of named projects is answered

- A project in their set: as any member.
- Any other project of the organization: `no such project '<id>'`.
- Organization routes (members, invitations, tokens, machines, grants, quota, rename, delete,
  acting, making a project): 403, the words a project token is given.
- `GET /organizations/{id}`, `GET /projects`, `whoami`: the organization, with their projects
  only: `projects` and `usage` are counted over them, and `quota` is left out, set or not.

## Command line

```text
ankka leaves give <code> [--yes]        # prints the terms, asks, gives
ankka leaves decline <code>
ankka leaves list [-o json]
ankka leaves end <leave>
ankka leaves reads <leave> [-o json]
ankka organizations acting admit|refuse <organization>
ankka organizations members limit <organization> <subject> --project <id> [--project <id>…]
ankka organizations members unlimit <organization> <subject>
ankka organizations members add <organization> --email <address> [--project <id>…]
ankka projects readers <subject> -p <project>      # prints yes or no; exit 0 either way
ankka services get        # gains "since" and "acts for people"
ankka services history    # BY gains "via <service> of <project> (<reference>)"
```

`leaves` joins `Main.builtIn`. `docs/reference/cli.md` is regenerated.

## Console

| Page | Does |
|---|---|
| `/leaves` | the person's leaves, each with its service, terms, reference, bound and counts; an end button |
| `/leaves/answer` | a field for the code, or `?code=`; then the terms and two buttons; signs in first when needed and returns to the same code |
| organization members | each member's projects; limit and unlimit for an owner; the invitation form gains projects |
| organization | acting for people: admitted or refused, with the change for an owner |
| service, service history | `since`, "acts for people"; the acting service beside the actor |

Every new route is exercised through the console or listed in `notThroughTheConsole`
(`console/e2e/parity.ts`): the three service-only routes (`POST /leaves`,
`GET /leaves/requests/{code}`, `POST /leaves/{leaveId}/token`) are listed.

## Settings

As in [data-model.md](../data-model.md). A value outside those listed stops the control plane at
start, naming the key and the variable.
