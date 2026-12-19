# Contract: the control plane, the CLI and the MCP server

## A project's database settings

`GET` and `PUT /projects/{projectId}/database` (041) carry two more fields:

```json
{ "replicas": 1, "synchronous": false, "retentionDays": 90, "rehearsalSchedule": "weekly",
  "host": "own", "hostClass": "large" }
```

`GET` also reports, read only: `backend` (`cluster` or `managed`, absent before the first database)
and `hostInUse` (`shared` or `own`).

Refusals, each a `403` or `409` problem that says what and why, in this order:

| Asked | By | When | Refusal |
|---|---|---|---|
| `host: own` | anyone | the installation has no cloud provider | `CloudProviderNeeded.problem("a database host of its own", …)` |
| `host: own` | anyone | the backend is `cluster` | a database host of a project's own needs the managed database backend |
| `host: own` | anyone | `databaseOwnHosts` is `refused` | the installation allows only the shared database host |
| `host`, `hostClass`, `replicas`, `synchronous`, `retentionDays` | a member who is not an owner | the project is managed, or `host: own` is asked | only an owner of the organization may ask |
| a different `host` or `hostClass` | an owner | the project has a provisioned database | a project database cannot be moved |
| `replicas`, `synchronous`, `retentionDays` | an owner | the project is on the shared host | the shared database host runs the installation's; a project asks for its own on a database host of its own |

`rehearsalSchedule` keeps 041's rule (any member) and is refused on the shared host as a rehearsal is.

A rehearsal of a managed project asked by a member who is not an owner is refused with `409` within 24
hours of the last one asked by hand, with when the next may be asked: each makes a billed database host.
An owner, the schedule and a project in the cluster are not limited.

## Restore, switch, rehearsal

The routes of 041 are unchanged. On a managed project on the shared host, `POST …/restores`,
`POST …/rehearsals` and `POST …/switch` are refused with: a platform administrator restores the
shared database host, outside the platform; a project restores itself only on a database host of
its own. A moment outside what the operator last reported from the host is refused with the
earliest and latest moments.

## The shared host's restore (a platform administrator only)

| Route | Does |
|---|---|
| `POST /installation/database/restores` `{ "targetTime": … }` | records a restore of the shared host; refused outside the reported window with the earliest and latest moments; refused while one is in progress |
| `GET /installation/database/restores[/{name}]` | the restore's phase and, per project and service, what 041's restore report says |
| `POST /installation/database/switch` `{ "to": "<restore>" \| "shared" }` | switches every service of every project on the shared host, project by project; answers the projects switched and those not, with why |

Anyone else is refused with `403`. Each is recorded in the installation's audit, and a switch in
each project's.

## A database credential issued again

`POST /projects/{projectId}/services/{name}/database/credential`, any member, answers the
generation asked for. Refused: a provisioned database in the cluster (it has a certificate and no
credential); a supplied database (its owner's).

## CLI

```text
ankka projects database set <project> [--host shared|own] [--class <class>] [--replicas n] [--synchronous] [--retention-days n]
ankka projects database get <project>          # + backend, host
ankka services database reissue <service> -p <project>
ankka services get <service> -p <project>      # database: provisioned (managed) | recovered existing data (managed) | waiting for its database host: …
ankka installation                             # + database   managed, shared class <class>
ankka installation database restore --to <moment>
ankka installation database restores [<name>]
ankka installation database switch --to <restore> | --back
```

## MCP

`reissue_database_credential`, beside `reissue_storage_credential`, with the same shape.

## `GET /installation`

Adds `database: { backend, ownHosts }` for any member.
