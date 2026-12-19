# Contract: the operator

## Settings

`ManagedDatabaseSettings(backend, sharedClass, sharedReplicas, sharedSynchronous, ownHosts)` from
the five variables of [research.md](../research.md) R2, on `Settings` beside `gcs`. Refused at
start, naming the setting: a value outside the table; `managed` with `ANKKA_CLOUD_PROVIDER` unset or
`none`.

## Which backend, which host

`ManagedDatabases.backendOf(project, observed, settings)` and `hostOf(project, observed)`, pure,
by the order of R3. Neither is ever answered from the setting alone once anything of the project
exists. `Rendering.databaseActions` (the CNPG path) runs only for `cluster` and is not changed.

## What is rendered

| When | Requests | Other actions |
|---|---|---|
| a project on the shared host needs its first database | `platform.database-host` (`purpose: shared`, the installation's class, replicas, retention, location, wrapping key) | |
| a project with `host: own` needs its first database | `<project>.database-host` (`purpose: project`, the project's class, replicas, synchronous, retention, location) | |
| a service on a managed line, host ready | `<service>-database`, `<service>-database-credential` (`access: own`, `secretName: <service>-db-login`, generation `databaseCredentialGeneration + 1`) | `<service>-db` Secret (create), `ankka-db-authority-<line>` ConfigMap, `ankka-schema` ConfigMap |
| a `RestoreEntry`, project's host own | `<project>.database-host-r<minute>` | when ready: the verify login and Job; when verified: every service's `-database-r<minute>` |
| a service switched to a restore | `<service>-database-credential-r<minute>` | pod env and volumes of that line |
| a `RestoreEntry` marked `shared` on a project on the shared host | `platform.database-host-r<minute>`, once for the installation | per project: the verify login and Job; when verified: every service's `-database-r<minute>` |
| a `RehearsalEntry` | `<project>.database-host-x<minute>` with `expiresAt` | the verify login and Job in the rehearsal namespace; then the same request with `remove: "true"` |

Nothing is rendered for a project whose `bucketLocation` differs from the installation's location
and whose host is not `own`; its services' plans are `Failed` with the words of R4.

`CloudRequests.databaseHost` takes `HostPurpose`: `Shared`, `Project`, `Restore(fromHost, moment)`,
`Rehearsal(fromHost, moment, expiresAt, remove)`. Only `Rehearsal` can carry the removal.

## The pod

On a managed line a platform container has: `envFrom` `<service>-db` and the line's `-db-login`;
`ANKKA_DB_SSL_MODE` from the host's `verification`; `ANKKA_DB_SSL_ROOT_CERT` at the mounted
authority ConfigMap; no `ANKKA_DB_SSL_CERT`, no `_KEY`, no database client certificate; a pod
template annotation with the credential generation in place. The schema step is `SchemaInit`'s
container with the same environment. On a switched line, literal `ANKKA_DB_HOST`, `ANKKA_DB_PORT`
and `ANKKA_DB_LINE`, as 041.

## Statuses

`AnkkaService.status.database`: phase and detail by the table in [data-model.md](../data-model.md);
`managed: true`. `AnkkaProject.status.database`: `backend`, `host`, and 041's fields from the host's
outputs, with `replicasAsked`. `status.backups.lines[]`: one per managed line, from the outputs;
`Failing` with `the cloud provider last reported at <time>` when `reportedAt` is older than 15
minutes. `status.backups.target` is unchanged and says nothing of managed lines; `backedUp` on the
control plane's `ProjectStatus` is true for a project whose every line reports `backups: on`,
whatever the target.

## The grant

Unchanged. The Job is created with the verbs the operator holds for the mover's Jobs (039).
