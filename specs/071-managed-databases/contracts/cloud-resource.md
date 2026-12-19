# Contract: three more kinds of `CloudResource`

Extends `specs/044-cloud-provider/contracts/cloud-resource.md`. The resource, its names' rules, the
string-only `parameters` and `outputs`, and the phases are as there; this page adds three kinds, one
phase and the request names of [data-model.md](../data-model.md). `docs/platform/cloud-provider.md`
says the same to a provider's author.

## `database-host` — a Postgres the cloud runs

| Parameter | Meaning |
|---|---|
| `purpose` | `shared`, `project`, `restore` or `rehearsal` |
| `location` | the installation's or the project's location string, verbatim |
| `class` | the installation's or the project's word for its size; empty for the provider's smallest |
| `replicas` | how many replicas are asked, decimal; `"0"` for a primary alone |
| `synchronous` | `"true"` or `"false"` |
| `retentionDays` | how far back it must be restorable, decimal |
| `kmsKey` | the installation's wrapping key, or empty for the cloud's own encryption |
| `fromHost` | `restore` and `rehearsal` only: the `hostId` output of the host to make it from |
| `moment` | `restore` and `rehearsal` only: RFC 3339, the moment to make it at |
| `expiresAt` | `rehearsal` only: RFC 3339, after which the provider removes it unasked |
| `remove` | `rehearsal` only: `"true"` asks for its removal; absent or `"false"` otherwise |

| Output | Meaning |
|---|---|
| `hostId` | what the provider knows the host as; given to other requests, shown to nobody as an address |
| `host`, `port` | where a service connects, on the installation's private network only |
| `authority` | PEM of what the host's certificate is checked against |
| `serverName` | the name the certificate is checked for; empty when `host` is that name |
| `verification` | `verify-full` or `verify-ca`: what a client can check of this host |
| `encryptedWith` | the wrapping key in use, or empty |
| `instances`, `readyInstances`, `synchronous` | what was made and is ready, primary included |
| `backups` | `on` or `failing` |
| `backupDetail` | why, when `failing`; nothing secret |
| `lastBaseBackup`, `firstRestorable`, `lastRestorable` | RFC 3339; empty until known |
| `archiveLagSeconds` | decimal, or empty where the cloud does not say |
| `reachedMoment` | `restore` and `rehearsal` only: the moment the host was made at |
| `reportedAt` | RFC 3339: when the provider last wrote these outputs |

A provider writes the outputs again at least every 5 minutes and when it learns of a change, without
the request's generation changing. The operator reads a `reportedAt` older than 15 minutes as a
provider that has stopped reporting.

## `database` — one service's database on a host

| Parameter | Meaning |
|---|---|
| `host` | a `database-host` request's `hostId` |
| `name` | the database's name, and its owning role's |

| Output | Meaning |
|---|---|
| `database`, `owner` | the names as made (the parameter, echoed) |

`Ready` means: the database exists, a role of that name that cannot log in owns it, and `CONNECT` on
it is granted to nothing but that role and its members. `Recovered` when it was already there. On a
host whose purpose is `restore` or `rehearsal`, also: every login the copy carried for this database
has been ended.

## `database-credential` — a login to one database, written once

| Parameter | Meaning |
|---|---|
| `host` | a `database-host` request's `hostId` |
| `database` | a `database` request's output; for `access: read`, a comma-separated list |
| `access` | `own` (a service's login) or `read` (the platform's, to verify a restore) |
| `secretName` | the Secret to write, in the request's namespace |
| `expiresAt` | `access: read` only: RFC 3339, after which the provider ends the login |

`spec.credentialGeneration`, `status.credentialGeneration` and `status.credentialReportedAt` exactly
as a `bucket-credential`. The Secret's entries are `ANKKA_DB_USER` and `ANKKA_DB_PASSWORD`.

| Output | Meaning |
|---|---|
| `secretName` | the Secret that holds it (the parameter, echoed) |

## The phase `Removed`

| `status.phase` | Meaning | What the operator does |
|---|---|---|
| `Removed` | a `database-host` of purpose `rehearsal` is gone, as asked or because it expired | records the rehearsal as ended; asks nothing more of the request |

## Failures a provider must report, with these details

| Situation | `phase` | `detail` |
|---|---|---|
| `remove` or `expiresAt` on a host whose purpose is not `rehearsal` | `Failed` | `only a database host made for a rehearsal is removed` |
| `fromHost` names no host this provider made, or `moment` cannot be reached | `Failed` | the reason, with the earliest and latest moments that can |
| a `class` the provider does not know | `Failed` | the class, and the provider's reason |
| `access: read` on a host whose purpose is `shared` or `project` | `Failed` | `a read login is made only on a restore or a rehearsal` |

Everything in 044's table still holds, in particular `made in another account or location`.
