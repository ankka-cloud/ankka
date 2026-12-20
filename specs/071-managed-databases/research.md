# Research: Managed Databases

Decisions for [plan.md](plan.md), numbered. The spec's ten clarifications are not repeated here;
each decision below is one the spec left to the plan. Code named here was read on `main` at
`49a7cb7`'s contemporaries (ankka 0.21.0 plus what followed), 2026-12-19.

## R1. Three kinds and one phase, added to `v1alpha1`

**Decision**: `CloudKinds.all` (`crd/.../CloudResource.scala`) and the `enum` in
`kustomization/components/crd/cloudresource.yaml` gain `database-host`, `database` and
`database-credential`; `CloudKinds.phases` and its `enum` gain `Removed`. The API version stays
`ankka.cloud/v1alpha1`.

**Rationale**: the schema is closed but the change is additive. A provider written to 0.21.0 answers
a kind it does not know `Failed` with `kind <kind> is not implemented by <providerVersion>`, which
is 044's own rule and exactly the report FR-004 asks for. A new version would force every provider
to move for no change to the six kinds.

**Alternatives**: a second resource (`CloudDatabase`): a second grant, a second informer, a second
contract page, for what is one more request. `v1alpha2`: nothing in the six kinds changes.

## R2. Five installation settings, said once in `PlatformVariables`

**Decision**:

| ConfigMap key | Variable | Values | As shipped |
|---|---|---|---|
| `databaseBackend` | `ANKKA_DATABASE_BACKEND` | `cluster`, `managed` | `cluster` |
| `databaseClass` | `ANKKA_DATABASE_CLASS` | the installation's word for the shared host's size, or empty for the provider's smallest | empty |
| `databaseSharedReplicas` | `ANKKA_DATABASE_SHARED_REPLICAS` | 0 or more | `0` |
| `databaseSharedSynchronous` | `ANKKA_DATABASE_SHARED_SYNCHRONOUS` | `true`, `false` | `false` |
| `databaseOwnHosts` | `ANKKA_DATABASE_OWN_HOSTS` | `allowed`, `refused` | `allowed` |

Read by the operator (`Settings`, a `ManagedDatabaseSettings` beside `GcsSettings`) and the control
plane. `Settings.withBackend`'s sibling refuses at start: an unknown value; `managed` with no
`ANKKA_CLOUD_PROVIDER`. The retention floor is the existing `ANKKA_BACKUP_RETENTION_DAYS`, and the
rehearsal time to live the existing `ANKKA_REHEARSAL_TTL_HOURS`: both are read whether or not a
backup target is named, because on a managed host they do not depend on one (FR-022).

**Rationale**: the object store's backend switch (`objectStoreBackend`, 039) is the precedent, down
to where a bad combination stops the process. The words `cluster` and `managed` are the glossary's.

**Alternatives**: a project-level backend. Rejected: the clarification says the installation names
the backend and a project names only its host.

## R3. Which backend a project is on is read from what exists, never from the setting alone

**Decision**: for a project, in this order: what `AnkkaProject.status.database.backend` last
reported; else `cluster` when a CNPG `Cluster ankka-db` exists in its namespace; else `managed` when
a `database` request exists for any of its services; else the installation's setting. The same
function decides a project's host: the status, else a `<project>.database-host` request existing
(own), else `spec.database.host`, else shared. `ManagedDatabases.backendOf` and `hostOf`, pure, in
the operator beside `ObjectStorage.takesCloudPath`, which does the same for buckets.

**Rationale**: FR-001 says a project database stays where it was made whichever way the setting
moves. The setting can be changed by one edit of a ConfigMap; a `Cluster` and a `CloudResource` the
operator cannot delete are the durable record. A status can be lost with the resource; the objects
it summarises cannot be lost without the data.

**Alternatives**: the control plane records it on the `Project` entity. It would then have to learn
of the first provisioning from the operator's status anyway, and a restore of the control plane's
database (041 R19) would hold an older answer than the cluster.

## R4. What a project asks: two fields on `spec.database`, and the project's location

**Decision**: `ProjectDatabaseSpec` gains `host: Option[String]` (`shared` or `own`) and
`hostClass: Option[String]`. The project's location is the existing `AnkkaProject.spec.bucketLocation`:
the glossary already calls it the project's location, and it now places the project's database host
as it places its buckets. The field is not renamed. `PUT /projects/{id}/database` carries both; the
control plane refuses, before it writes anything:

- `host: own` on an installation with no cloud provider (`CloudProviderNeeded.problem`, which this
  feature is the first main source to call) or whose backend is `cluster` (a host of its own needs
  the managed backend), or whose `databaseOwnHosts` is `refused`;
- `host`, `hostClass`, `replicas`, `synchronous` or `retentionDays` from a member who is not an
  owner, when the project's backend is managed or `host: own` is asked;
- any change of `host` or `hostClass` once `status.database.backend` is reported (FR-017);
- `replicas`, `synchronous` or `retentionDays` on a project whose host is shared (FR-021, FR-028).

A project whose `bucketLocation` differs from the installation's `ANKKA_CLOUD_LOCATION` and whose
host is not `own` is not refused at the setting (the location may be set first and the host next);
the operator holds its first database with `Failed("a project in a location of its own needs a
database host of its own")`, on the project's status and on each waiting service's.

**Rationale**: every one of these is a rule about who may spend or where data lives, and the control
plane is where 041 already checks owner against member for a restore.

## R5. Names

**Decision**, in `crd` beside `Buckets` and `Recovery` so both halves derive the same ones:

| Thing | Name |
|---|---|
| the shared host's request | `platform.database-host`, in the operator's namespace, `Requester.Platform("database")` |
| a project's own host's request | `<project>.database-host` |
| a restore's host's request | `<project>.database-host-r<yyyymmddhhmm>`; the line of history is `ankka-db-r<…>` as in 041 |
| a rehearsal's host's request | `<project>.database-host-x<yyyymmddhhmm>` |
| a service's database request on a host | `<service>-database`, and `<service>-database-r<…>` on a restore |
| a service's credential request on a host | `<service>-database-credential`, and `-r<…>` on a restore |
| the database and its owning role | `Databases.name(project, service)`: the first 27 characters of `<project>_<service>` with `-` as `_`, then `__` and 26 characters (130 bits) of a digest of the two, always (seven at first, and only where two could collide; see *Found during implementation*) |
| where the service reads the non-secret half | Secret `<service>-db`, as today, written by the operator: `ANKKA_DB_HOST`, `ANKKA_DB_PORT`, `ANKKA_DB_NAME` |
| where the service reads the secret half | Secret `<service>-db-login` (and `<service>-db-login-r<…>`), written by the provider: `ANKKA_DB_USER`, `ANKKA_DB_PASSWORD` |
| the host's authority | ConfigMap `ankka-db-authority-<host line>` in the project's namespace, written by the operator from the fulfilment |

`-db-login` and `-db-login-r…` join the platform's reserved Secret name forms (`ProjectSecrets`,
`ReservedSecretNamesSuite`), so no descriptor's `secretKeyRef` can name one.

**Rationale**: a shared host holds every project's databases, so a database's name carries its
project. Postgres cuts an identifier at 63 bytes silently; the derivation never produces one that
long. The user is in the provider's Secret, not the operator's, because of R7.

## R6. The fulfilment of a database host says how to connect and how to check

**Decision**: outputs `host` (a name or an address), `port`, `authority` (PEM, one string),
`serverName` (what the certificate is checked for, empty when `host` is it) and `verification`
(`verify-full` or `verify-ca`). The operator renders `ANKKA_DB_SSL_MODE` from `verification`,
`ANKKA_DB_SSL_ROOT_CERT` as the mounted ConfigMap's path, and refuses any other value of
`verification` with `Failed`. No `ANKKA_DB_SSL_CERT` or `_KEY` is rendered and no client certificate
is issued for a managed database.

**Rationale**: FR "checks the certificate before it sends anything" is `verify-ca` at the least.
Whether a managed product's server certificate carries a name a client can check is the product's:
the provider says which it achieved, and the limitations page says what `verify-ca` does not prove.

**Verify first** (in `ankka-gcp`, not here): which of the two Cloud SQL gives over a private address,
and the lifetime of its server authority (a rotated authority is a changed output, which the
operator re-renders into the ConfigMap; the runtime reads the root when a connection opens).

## R7. A credential issued again: the provider's to arrange, and how the scripted one does it

**Decision**: the contract states only the outcome (FR-013). Its page gives the arrangement the
scripted provider uses, as the recommended one: the database is owned by a role that cannot log in
(`Databases.name`), and each credential generation is a login role of its own,
`<owner>_g<generation>`, a member of the owner with `ALTER ROLE … SET role = <owner>`, so every
session acts as the owner and everything the schema step creates is the owner's. Raising the
generation makes the next login role and writes its name and password; ending a credential is
`NOLOGIN` on the old one after the grace, derived from `credentialReportedAt`. That is why
`ANKKA_DB_USER` is in the provider's Secret.

**Rationale**: a Postgres role has one password, so "the old one works through the grace" cannot be
one role. Two alternating roles would work too; a role per generation needs no memory of which is
live.

**Alternatives**: changing the password in place and restarting within the grace. The old
credential then stops at the change, not after the grace, and a slow rollout is an outage.

## R8. Issuing again from the platform's side

**Decision**: as 039 did for a storage credential. `AnkkaService.spec.databaseCredentialGeneration`
(Int, 0), `POST /projects/{project}/services/{service}/database/credential` (a member), CLI
`ankka services database reissue <service> -p <project>`, MCP tool beside
`reissue_storage_credential`. The operator renders `spec.credentialGeneration = generation + 1`,
and stamps the pod template with the generation the fulfilment says is in place, which is what
restarts the service. Refused with a reason on a provisioned database in the cluster (it has no
credential) and on a supplied one.

## R9. A database host's fulfilment is kept current, and a stale one is said to be stale

**Decision**: a provider re-reports a `database-host`'s outputs at least every 5 minutes and on any
change it learns of: `backups` (`on`, `failing`), `backupDetail`, `lastBaseBackup`,
`firstRestorable`, `lastRestorable`, `archiveLagSeconds` (may be empty where the cloud does not say),
`instances`, `readyInstances`, `synchronous`, and `reportedAt`. The project reconciler maps them
onto the existing `LineStatus` and `ProjectDatabaseStatus` (the `cluster` field carries the host's
line), so `GET /projects/{id}/status`, the console's Database section and the five `ankka.backups.*`
gauges need no new shape. A `reportedAt` older than 15 minutes makes the line `Failing` with `the
cloud provider last reported at <time>`.

**Rationale**: 041 reads these from CNPG and from `psql` in the primary's pod; a managed host has no
pod, and the operator has no cloud client. The staleness rule is the answer to "could this pass
while the thing it checks is false": a provider that died after reporting `on` would otherwise show
a backed up project for ever.

**Alternatives**: the operator connects and reads `pg_stat_archiver`. It would need a credential it
may not read, and a managed product does not expose its archiver there.

## R10. A restore is a database host request, verified by a Job the operator renders

**Decision**: a `RestoreEntry` on a managed project with a host of its own renders a
`database-host` request with `purpose: restore`, `fromHost` (the output `hostId` of the line it is
made from) and `moment`. `RestoreStatus` moves as in 041: `Restoring` while the request waits,
`Failed` with the provider's detail, then verification, then `Verified`.

Verification cannot be 041's `psql` over `pods/exec`: there is no pod. The operator renders, per
restore, a `database-credential` request with `access: read` for the project (a role that may read
every database of the project on that host and write nothing, and that the provider ends at the
request's `expiresAt`, an hour after it is written), and a Job `ankka-db-verify-<line>`
from the image `SchemaInit` already uses, which runs 041's `DatabaseQueries` per service and writes
the counts as its termination message, which the operator reads from the pod it may already `get`.
The Job has `ttlSecondsAfterFinished`, so nothing is deleted by the operator. A rehearsal is the
same in the rehearsal namespace of 041 R15.

On a restore's host every service's `database` request is rendered when the restore is verified
(041's trap: "a restore gets no `Database` objects" does not hold here, because the provider must
be asked to end the logins the copy carried). A provider fulfilling a `database` request on a host
whose purpose is `restore` or `rehearsal` ends every login the copy carried for that database
before it reports; the switched service's `database-credential` request then makes the only login
that works there (FR-024).

**Rationale**: the counts are ankka's schema (journal, states, read positions, timers). Putting them
in the provider would put ankka's tables in every provider.

**Refusal of a moment**: the control plane checks the moment against `firstRestorable` and
`lastRestorable` as the operator last reported them from the fulfilment, which is how "before its
database host was made" is refused with the moments that can be reached.

## R11. A switch names the host's line, and the pod reads that host's two Secrets

**Decision**: `AnkkaService.spec.databaseCluster` keeps its name and meaning (the line the service is
on). For a managed line the pod template takes literal `ANKKA_DB_HOST`, `ANKKA_DB_PORT` and
`ANKKA_DB_LINE` (as `ZeroTrust.Database.switched` does today), `envFrom` the `-db-login` Secret of
that line, and the authority ConfigMap of that line. `decideDatabasePlan` waits on the line's
`database` and `database-credential` requests instead of on a cluster's ready instance.

## R12. Removal is asked on the request, bounded by an expiry, and refused for every other purpose

**Decision**: a `database-host` request has two more parameters, legal only with `purpose:
rehearsal`: `expiresAt` (RFC 3339, set when the request is first written, the rehearsal's start plus
the time to live) and `remove` (`"true"` once the rehearsal has ended). A provider removes the host
when `remove` is `"true"` or `expiresAt` has passed, and reports `phase: Removed`. A request of any
other purpose that carries either is `Failed` with `only a database host made for a rehearsal is
removed`, and nothing is removed. `CloudRequests.databaseHost` takes the purpose as a sealed type
whose `Rehearsal` case alone has the two fields, so the operator cannot render the refused shape;
the provider's refusal is for a request written by hand.

**Rationale**: the expiry is on the request so that a provider removes the host even if the operator
never runs again, which is 041's "removed when its time to live passes" without the operator
holding a delete. `Removed` is a phase of its own because `Ready` would say the host is there.

## R13. Replicas

**Decision**: parameters `replicas` and `synchronous` on a `database-host` request; outputs
`instances`, `readyInstances`, `synchronous`. `ProjectDatabaseStatus` gains `replicasAsked` so the
status can say "3 were asked for and 1 was made" from the two numbers. Nothing in the contract says
how a replica is kept; a provider whose cloud gives one standby however many are asked reports 2
instances.

## R14. The network

**Decision**: the operator renders nothing for the network of a managed database: no
`NetworkPolicy` (the host is not a pod) and, since the operator renders no egress policy today, no
egress rule. "No address outside the installation's network" is a rule on the provider (contract:
a host is made with a private address only) proven in `ankka-gcp`'s suite; here the scripted
provider's host is a ClusterIP Service, which has none. The limitations page says a workload of
another project can open a connection to a shared host and is refused by the login.

## R15. The scripted cloud provider, with a real Postgres behind it

**Decision**: `ScriptedFulfilment` gains the three kinds over a `ScriptedDatabases`, in two modes as
`ScriptedStore` has: `MadeUp` (offline suites: names and outputs only) and `InCluster` (k3s suites).
`InCluster` uses the suite's own administrator client, never the provider's token, to run one plain
`postgres:17-alpine` Deployment and Service per host in a namespace `scripted-cloud`, with a server
certificate from an authority the suite makes, and runs SQL in it with `pods/exec`. It:

- makes owner roles, generation logins and databases as R7 says, and revokes `CONNECT` from `PUBLIC`;
- reports backup facts from a script (`on` by default; a step makes them `failing`; a step stops
  the reports, for R9's staleness);
- restores **to a mark**: a step `marks` a host, which keeps a `pg_dumpall` of it under the time of
  the mark; a restore or rehearsal to a moment loads the latest mark at or before it into a new
  host. It does not replay an archive, and says so;
- loses a primary by deleting the pod of a two-pod host whose second pod it promotes;
- removes a rehearsal's Deployment and Service and nothing else, and counts every removal by purpose;
- still reaches nothing outside the cluster (`reached` stays zero).

**Rationale**: FR-015. A service has to connect, be refused, be restored and be switched for the
scenarios to mean anything. Restoring to a mark is honest about what a test double can do; restore
to any moment is the cloud's, and is proven where there is a cloud (FR-032, SC-009).

## R16. Where each scenario is tested

| Feature file | Suite | Notes |
|---|---|---|
| `provisioning.feature`, `credential.feature`, `hosts.feature` | `ManagedDatabaseClusterFeatures` (controlplane tests, k3s, `GherkinSuite("../features/databases-managed")`), sharded per file in `cluster-suites.py` | "has no address outside the installation's network" is `ranElsewhere`: `ankka-gcp`'s external run; here `ManagedDatabaseRenderingSuite` asserts the request asks for a private address |
| `backups.feature` | the same suite; the 5 minute bounds run with the reconciler's period shortened as `BackupsClusterFeatures` does | the metric is read from the control plane's gauge |
| `restoring.feature`, `rehearsals.feature` | the same suite, over marks (R15) | the message id scenario reuses 041's steps |
| `replicas.feature` | the same suite; the lost primary through the scripted host | |
| `shared-host.feature` | the same suite, over marks; the routes' refusals in `SharedHostRestoreSuite` (offline) | R20 |
| every refusal at a setting | `ProjectDatabaseSettingsSuite` (controlplane, offline, `AnkkaTestKit`) | owner against member, shared against own, moved after provisioning |
| `kinds.feature` outline rows | `CloudRequestsSuite` | parameter keys per kind, location verbatim |
| `absent.feature` outline row | `CloudProviderNeededSuite` and `ProjectDatabaseSettingsSuite` | |
| `providers.feature` 3 | `CloudRequestsSuite`, `SettingsSuite` | nine kinds |
| nothing changes without a provider | `RenderingUnchangedSuite`, `RenderingGoldenSuite` | FR-031 |

`ManagedDatabaseClusterFeatures` takes `-Dankka.cloud.external=<kubeconfig>` as
`CloudProviderClusterFeatures` does, already forwarded in `Test / javaOptions`; in that mode the
steps that mark a host and script a failure are `ranOutside`, named as such.

## R17. The model

**Decision**: one Quint model, `models/cloud/database-credential.qnt`, of the operator, the provider
and a service's instances around one database and its credential generations, with a provider that
can restart between any two steps and passes that can be late or repeated. It must never show: an
instance starting with a login that has been ended; a login still accepted after the grace has
passed since the report that replaced it; two reports for one generation naming different logins; a
host of a purpose other than rehearsal removed. The code it mirrors is marked `// model:start` in
`ManagedDatabases.decide` and `ScriptedFulfilment`'s credential path.

**Rationale**: `.claude/rules/models.md`: the operator and a provider, a resource one writes and the
other answers, a Secret neither can read, and passes that can be late. "A credential issued twice"
is the rule's own example.

## R18. Erasure, the broker and the line of history

**Decision**: nothing new. 042's replay is the service's own, against its own tables, on its first
start on a line; 041's `ankka_line` row (R16 there) is written by the service on its first start on
a database, which a restore's host is; `GET /divergence` (R17 there) asks the broker and does not
touch the database's kind. The steps of `after-a-restore.feature` are reused for the one scenario
this feature adds.

## R19. Documentation

`docs/platform/databases.md`: a "Managed databases" section (the settings, hosts, the login and why
there is one, backups, replicas, restore, rehearsal, the shared host's restore by an administrator).
`docs/platform/cloud-provider.md`: nine kinds, `Removed`, the kept-current rule, the one removal.
`docs/platform/install-gke.md`: the private network prerequisite. `docs/operate/recovery.md`: the
managed procedure beside the in-cluster one, and the shared host's. `docs/reference/configuration.md`
and the generated CLI and route pages. `docs/reference/limitations.md`: the password; the network;
`verify-ca` where that is all a product gives; the shared host's restore; replicas as the cloud
makes them; no move; no keyless login; restore to a mark is the tests', not the product's. The
`ankka-platform` and `ankka-deploy` skills' `pages:`.

## R20. The shared host's restore: the same machinery, asked by a platform administrator

**Decision** (clarified during analysis): `POST /installation/database/restores` (a platform
administrator) records a restore of the shared host on the control plane's installation record and
projects it as the same `RestoreEntry`, marked `shared: true`, onto every `AnkkaProject` whose
`status.database.host` is `shared`. The operator renders **one** host request for it,
`platform.database-host-r<minute>` (`purpose: restore`, `fromHost` the shared host's `hostId`),
whichever project's pass sees the entry first, and per project the verify login, the verify Job and
the services' `-database-r<minute>` requests exactly as R10. `GET /installation/database/restores`
gathers the projects' `RestoreStatus` into one report. `POST /installation/database/switch`
(`{ "to": "<restore>" | "shared" }`) sets `databaseCluster` on every service of every project that
carries the entry, project by project, each by the rolling update a switch already is; a project
created after the restore point has no database in the restore and is listed as not switched, with
the reason. Lines of history, the erasure replay and the credential for the restore are R10's and
R11's, unchanged. CLI: `ankka installation database restore --to <moment>`, `restores`, `switch --to
<restore>`, `switch --back`.

**Rationale**: a host restored in the cloud alone still holds each service's `ankka_line` row and
the logins of the moment, so the platform could not know a restore happened and a message id could
be carried twice. Going through the platform makes the shared host's restore the restore that is
already designed, asked once for many projects.

**Not here**: a rehearsal of the shared host; a restore never switched to serves as one.

## Verify first, gathered

1. That `ObjectStorage.takesCloudPath`'s "last reported, else what exists" shape carries over: does
   the project reconciler see `CloudResource`s of a project in one list call, or per name? (R3)
2. That the pod's termination message survives until the operator's next pass with
   `ttlSecondsAfterFinished` at an hour, and its size limit (4096 bytes) holds a project of 40
   services' counts; if not, the Job writes a ConfigMap it is granted by name. (R10)
3. That `ALTER ROLE … SET role` makes the schema step's objects the owner's under the runtime's
   r2dbc pool and under `psql`, and that a pooled connection opened before the grace ends is closed
   by `NOLOGIN` only at its next connect (so the restart, not the grace, is what moves a service). (R7)
4. That a 6 kB PEM in a `CloudResource` output is within the API server's and fabric8's limits for a
   status patch. (R6)
5. That `Requester.Platform` requests are reconciled by a pass that runs before any project's, so two
   projects' first services do not both find no shared host (hosts.feature, "asked for once"). (R5)
6. That 042's replay does run on the first start on a line with a login role that is not the owner. (R18)
7. Whether `CloudProviderNeeded.problem`'s wording fits a project's host as it fits a bucket. (R4)
8. Where the control plane keeps installation-level records today (041's restore hold), and whether
   a platform administrator is told apart from an owner there as R20 needs. (R20)

## Verified during implementation

Found while building, 2026-12-19 on, each beside what it bears on.

- **A login's name must be new each time one is made (R7, found by the model).** R7 and
  `contracts/provider.md` recommend `<owner>_g<n>`. A provider that writes the Secret and stops before
  it reports finds its request unanswered and makes the generation's login again; under the same name
  that changes the password of the login the Secret already holds, and every instance that starts
  afterwards is refused. `models/cloud/database-credential.qnt` shows it in four steps
  (`namedByGeneration`). The contract's table already says the right thing ("make a login", "end the
  login just made"), and allows another arrangement with the same outcome, so nothing in it changes:
  the scripted provider takes the next free name (`_g<n>`, then `_g<n>_2`), and the provider's page
  recommends that.
- **What ends a replaced login is a mark in the database, not a memory (R7).** After writing the
  Secret the scripted provider marks the login as the one the Secret holds; a grace after the report it
  ends every other. Told "already there" for a request it never answered, it does not know which login
  the Secret holds, so it clears the marks and ends nothing but the one it just made.
- **A database's name is at most 55 characters, digest included (R5)**, so that a login's suffix fits
  in Postgres's 63. Any name with a hyphen carries the digest too: `a-b` in `c` and `a` in `b-c`
  read the same once `-` is `_`, and on a shared host that would be one service given another's data.

- **Verify first 3: holds.** `ALTER ROLE … SET role` makes the session act as the owner from its first
  statement: a table a login makes through `psql` is the owner's, and the next generation's login
  reads it. `NOLOGIN` is felt at the next connect and not before. `ScriptedDatabasesClusterSuite`.
- **Verify first 4: holds.** A status whose `authority` output is over 6 kB is written and read back
  whole through fabric8 and k3s 1.35. The same suite.
- **Verify first 1: one list per namespace.** `Executor.observeCloudResources` reads a project's requests
  in one call, and the shared host, in another namespace, by name.
- **Verify first 2: packed.** With the names of each service's secrets in it, plain text leaves 4096
  bytes no room to grow, so the Job writes its report gzipped in base64, which holds forty services (`ManagedRecoverySuite`); no ConfigMap and no grant is
  needed. The operator records the outcome on the project's status, so the message need only last to its
  next pass.
- **Verify first 5: answered otherwise.** No pass runs before a project's. The shared host is rendered by
  the service pass of any project that needs it, and server-side apply of one name makes one request;
  `hosts.feature`, "asked for once", passes on k3s with two first services applied together.
- **Verify first 6: by verify first 3, not by a run of its own.** 042's replay makes its table as the
  session's role, which is the owner whatever the login; no k3s scenario starts a service with personal
  fields on a managed host.
- **Verify first 7: it fits.** "a database host of its own needs the cloud provider gcp, and the
  installation has none" (`ProjectDatabaseSettingsSuite`).
- **Verify first 8: nowhere that fitted.** 041's hold is a row written by a restore, not a record of who
  asked. The shared host's restores and switches are an entity, `SharedHostEntity`; a platform
  administrator is told from an owner by the check every installation route already makes.
- **External mode with no provider (T073, 2026-12-19).** Against an empty kind cluster with cert-manager
  and the resource types, and nothing answering:
  `ANKKA_CLOUD_PROVIDER=gcp ANKKA_CLOUD_ACCOUNT=… ANKKA_CLOUD_LOCATION=europe-west2 sbt
  -Dankka.cloud.external=<kubeconfig> 'controlPlane/testOnly *ManagedDatabaseClusterFeatures'`, held to
  the first scenario of `provisioning.feature`. The suite starts no k3s and no scripted provider; the
  operator writes `platform.database-host` and nothing more; the service is `UpdateInProgress` with "no
  cloud provider for gcp has answered", starts no instance, and the scenario fails there after three
  minutes, as it must. SC-009's other half, the suite green against a real account, waits on `ankka-gcp`.
- **Measured (2026-12-19).** SC-002: a service on a host that exists is ready 38 s (a laptop) and 47 s (a
  runner) after its host was let be made, within three minutes. SC-006: a backup failure is on the
  project's status in the second the fulfilment says so, within five minutes. SC-004's last clause: the
  old login is refused less than five minutes after the grace, which `credential.feature` asserts.

## Found during implementation

- **A location set after the first database.** The clarification and R4 hold back a project's *first*
  database when it names a location of its own without a host of its own. `contracts/operator.md` says it
  without "first". Built as the clarification says: a project already on the shared host that names a
  location later (for its buckets) keeps the database it has and its services go on, since stopping them
  would move nothing. `ManagedDatabaseRenderingSuite` holds both halves.
- **Class and location are asked once.** A provider refuses either changed on a host it made, so a
  request for a host that was made repeats what it was made with (`ManagedDatabases.keeping`), and a
  restore's or a rehearsal's host is of its origin's class and in its origin's location.
- **A project may name a location wherever databases are managed**, not only where buckets are in the
  cloud; the route refused it on an installation with Garage, which made R4's setting unreachable there.
- **`pg_isready` cannot wait for a managed host.** Given a certificate it cannot check it answers "no
  response", the same as a host that is down, so the schema step waited for ever and never said why.
  It asks `psql` alone, whose error names the certificate.

- **A project reaches the cluster before its first service.** The project's and the service's resources
  are written by two consumers, each at its own pace, so a service applied straight after its project
  named a location, or asked for its own host, could be placed on the shared host, for good. Seen on a
  fast runner by `hosts.feature`. Where databases are managed the projector writes the project first
  (`ManagedProjectFirstSuite`).
- **A read login is one a project on a host, not one a host.** A restore of the shared host is verified
  for every project on it at once. The scripted provider named the login by the host, so the second
  project's request set the first one's password again and its check was refused. The provider's page
  says to name it by the request's subject too; the contract says "one login" a request, which it is.
- **A managed service is told its line of history.** In the cluster the runtime reads the line from the
  host's name (`ankka-db-rw`); a managed host's name says nothing, so every message had a random id and
  one published again after a restore carried another. `<service>-db` holds `ANKKA_DB_LINE` beside the
  three R5 lists (and `data-model.md`'s table), and a switched pod's literal beats it, as with the host.
  Found by `restoring.feature`'s last scenario on k3s, and by nothing offline.
- **A database's name is a boundary, so its digest is long (the review).** Seven hexadecimal characters
  are found again in under a minute, and both names are a member's to choose: the second project would have
  been given the first one's database on the shared host. It is 130 bits, and always
  there, so no pair of names spells a role of the cloud's or the provider's either (the attack review).
- **Taking the cloud provider away moves nothing (the review).** What a project is on is read whether or
  not a provider is named; a managed one is held, saying so, and reported as it was.
- **A host in use is a host (the review).** A restore that services are on is asked the project's, or the
  installation's, replicas and retention from then on, and the project's status is of it.
- **A host being changed holds no running service (the review).** One with its login is served by the host's
  last outputs, which a provider keeps in a `Waiting` or a `Failed` answer.
- **One project's failed check does not stop the shared host's switch (the review).** The restore is
  `Verified` when some project's is; the failed ones are named in `notSwitched` and stay. A project whose
  status cannot be read stops both, since it can be neither moved nor reported.
- **Issuing again put off the end of the login before it (the attack review).** The scripted provider
  timed every replaced login by the newest report, so two in a row kept a leaked one alive. When a
  generation is written over one that was reported, each login that one replaced says when it ends,
  which no later report moves. The model has both shortcuts as instances that fail: `aReissuePutsItOff`,
  and `timedByTheLastReport`, which times the login just replaced too and cuts off instances that were
  never told of another.
- **The full cluster run, and two suites that failed in it (T072).** Run 50536334467 on 961d510 passed 125
  of 127 jobs; `ObjectStorageGcsClusterFeatures: move` and `SidecarClusterSuite`, arm64 only, failed on all
  three of its attempts. Run again alone on b696970, which changes one test, they passed 9 of 9 and 4 of 4.
  So on arm64 the move failed 3 of 12 here and 0 of 13 elsewhere, and the sidecar 3 of 7 here and 5 of 18
  elsewhere. `main` has had the move fail the same way on amd64 (run 50439942568, first attempt). The
  branch changes neither the mover nor the sidecar. **Why the mover's job failed is not known**: the suite
  waited out its bound without saying; it now stops at a failed move and prints the mover's report.

## Declined remediations

*(none)*

## Design finished

2026-12-19: analyze reported nothing above LOW. Round one found five findings above LOW: the shared
host's restore had no way to tell the platform (HIGH; decided by the person, R20); no case for a
kind a provider does not implement (FR-004), none for a second restore in progress, none for a
rehearsal schedule on the shared host, and no end for the read-only login (all MEDIUM; applied).
Round two: one LOW, that the plan's contracts say "login" for what the glossary calls a database
credential where they describe the Postgres role behind it; left as it is.
