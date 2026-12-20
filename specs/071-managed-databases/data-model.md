# Data Model: Managed Databases

What exists, who writes it, and what each state means. Decisions are in [research.md](research.md);
keys and wire shapes are in [contracts/](contracts/).

## Settings (operator and control plane)

`ANKKA_DATABASE_BACKEND` (`cluster` | `managed`), `ANKKA_DATABASE_CLASS`,
`ANKKA_DATABASE_SHARED_REPLICAS`, `ANKKA_DATABASE_SHARED_SYNCHRONOUS`, `ANKKA_DATABASE_OWN_HOSTS`
(`allowed` | `refused`). Reused: `ANKKA_BACKUP_RETENTION_DAYS` (the floor),
`ANKKA_REHEARSAL_TTL_HOURS`, the six `ANKKA_CLOUD_*`. R2.

## In the cloud account (made by the provider, never by the platform)

| Thing | Made for | Removed by |
|---|---|---|
| the shared database host | the installation, at the first database of a project with no host of its own | nobody in the platform |
| a project's own host | a project whose `spec.database.host` is `own` | nobody in the platform |
| a restore's host | a `RestoreEntry` of a project with a host of its own | nobody in the platform; listed with its age, as in 041 |
| a rehearsal's host | a `RehearsalEntry` | the provider, when asked or at `expiresAt` |
| a database and its owner role | one service on one host | nobody |
| a login role per credential generation | one service on one host | never removed; ended (`NOLOGIN`) after the grace |
| a read-only login | one project on one restore or rehearsal host, for verification | ended by the provider at the request's `expiresAt` |

## In the cluster

### `CloudResource`s (operator writes `spec`, provider writes `status`)

| Name | Kind | Namespace | Owner |
|---|---|---|---|
| `platform.database-host` | `database-host`, `purpose: shared` | the operator's | none (the platform's) |
| `platform.database-host-r<minute>` | `database-host`, `purpose: restore`, from the shared host | the operator's | none (the platform's) |
| `<project>.database-host` | `database-host`, `purpose: project` | the project's | the `AnkkaProject` |
| `<project>.database-host-r<minute>` | `database-host`, `purpose: restore` | the project's | the `AnkkaProject` |
| `<project>.database-host-x<minute>` | `database-host`, `purpose: rehearsal` | the project's | the `AnkkaProject` |
| `<service>-database[-r<minute>]` | `database` | the project's | the `AnkkaService` |
| `<service>-database-credential[-r<minute>]` | `database-credential` | the project's | the `AnkkaService` |
| `<project>.database-verify-<line>` | `database-credential`, `access: read` | the project's, or its rehearsal namespace | the `AnkkaProject` |

### Per service line

| Object | Written by | Holds |
|---|---|---|
| Secret `<service>-db` | the operator, by create | `ANKKA_DB_HOST`, `ANKKA_DB_PORT`, `ANKKA_DB_NAME` of the line the service is on by default |
| Secret `<service>-db-login[-r<minute>]` | the provider, by create; patched on a raised generation | `ANKKA_DB_USER`, `ANKKA_DB_PASSWORD` |
| ConfigMap `ankka-db-authority-<line>` | the operator, from the host's fulfilment | `ca.crt` |
| Job `ankka-db-verify-<line>` | the operator | runs the counts; ends itself |

### `AnkkaProject.spec.database` (control plane)

```
replicas, synchronous, retentionDays, rehearsalSchedule    # as in 041
host:      shared | own | absent (shared)
hostClass: string | absent (the installation's, or the provider's smallest)
```

`spec.bucketLocation` is the project's location and now also places its host. `rehearsals` is
unchanged; a `RestoreEntry` gains `shared: Boolean = false` (R20).

### `AnkkaProject.status.database` (operator)

```
backend:        cluster | managed          # set at the first provisioning, never changed
host:           shared | own               # managed only
cluster:        the line the project database is on (ankka-db, or a restore's)
instances, readyInstances, primary, synchronous, writesWaitingOn   # as in 041; from the fulfilment when managed
replicasAsked:  int
```

`status.backups.lines[]`, `status.clusters`, `status.restores`, `status.rehearsals` keep 041's
shapes; a managed line's facts come from the host's fulfilment (R9).

### `AnkkaService`

`spec.databaseCredentialGeneration: Int = 0`; `spec.databaseCluster` as in 041.
`status.database.managed: Boolean`.

## States

### A service's database on a managed line (`ManagedDatabases.decide`)

| Observed | Plan | The report says |
|---|---|---|
| project needs a host of its own and has none asked (R4) | `Failed` | a project in a location of its own needs a database host of its own |
| host request not acknowledged within the bound | `Waiting` | no cloud provider for `<provider>` has answered |
| host `Waiting` | `Waiting` | waiting for its database host: `<detail>` |
| host `Failed` | `Failed` | the provider's detail |
| host ready; database request `Waiting` | `Waiting` | waiting for database |
| database ready; credential not at the asked generation | `Waiting` | waiting for its database credential |
| all three ready | `Ready(recovered = database.recovered)` | provisioned, or recovered; managed |

### A restore's host

`Restoring` (request waits) → verification Job → `Verified` → `InUse` at the first switch; `Failed`
from the request or the Job. Never removed.

### A rehearsal's host

request `Ready` → verification Job → report kept → `remove: "true"` → `Removed`. `expiresAt` passed
at any point → `Removed` by the provider.

### A credential generation

asked (spec `n`) → login made → Secret created or patched → reported (`credentialGeneration = n`,
`credentialReportedAt`) → the service restarted → generation `n-1` ended once the grace has passed
since the report.
