---
title: Databases
description: How the platform provisions a Postgres database for every service, in the cluster or managed in a cloud account, why each has its own, how data survives deletion, and how to bring your own instead.
kind: guide
related: [deploy/deploy-a-service.md, platform/install-cloud.md, platform/cloud-provider.md, operate/recovery.md, concepts/consistency.md]
---

# Databases

Every deployed service gets a Postgres database of its own, provisioned by the platform when the service
is first applied. The descriptor says nothing about it. The platform creates the database, generates its
credential, applies the runtime's schema before the service's first instance starts, and hands the
connection details to the service's containers. The database holds the service's journal, snapshots,
durable state, view tables, projection offsets and timers.

An installation makes its project databases in one of two places, its **database backend**. In the
cluster, which is how ankka ships, the platform runs Postgres itself with
[CloudNativePG](https://cloudnative-pg.io/), a Kubernetes operator for Postgres. Managed, the
installation's cloud provider makes them in its cloud account, on a Postgres the cloud runs, and
[Managed databases](#managed-databases) says what differs. A descriptor and a service's code are the
same on both. Everything else on this page that names CloudNativePG, a certificate or a network policy is
about a database in the cluster.

## What is provisioned

Per project, in the project's namespace `ankka-<project>`:

- **One Postgres cluster**, named `ankka-db`, created with the project's first service. It is a single
  Postgres instance with 1Gi of storage. Every service in the project has a database in it.
- **A database authority**: a root certificate and the cert-manager `Issuer` `ankka-database` over it,
  from which each service's client certificate is issued. The cluster accepts it as its client
  authority, and its `pg_hba` admits the members of the role `ankka_tls` by certificate and nothing else.

Per service:

- **A database and a login role**, both named after the service, owned by that role. The role has no
  password and is a member of `ankka_tls`.
- **A client certificate**, `<service>-database`, whose common name is the role. Postgres's certificate
  authentication matches the common name to the role, so the certificate logs in as this service and no
  other. It is valid for a day and renewed every eight hours.
- **A credential Secret**, `<service>-db`, holding where the database is — `ANKKA_DB_HOST`,
  `ANKKA_DB_PORT`, `ANKKA_DB_NAME` and `ANKKA_DB_USER` — and nothing secret, because there is no password.
- **A schema step** in every instance: an init container that applies the runtime's schema before the
  service starts. It is safe to repeat, and it runs under a lock so several instances starting together
  do not race.

The service's container receives the credential Secret's variables, which are the same ones the runtime
reads on a laptop, and four more that tell it to connect over TLS with its certificate:

| Variable | Value |
|---|---|
| `ANKKA_DB_SSL_MODE` | `verify-full`: the server's certificate and name are verified before anything is sent |
| `ANKKA_DB_SSL_ROOT_CERT` | the cluster's server authority, `/var/run/secrets/ankka/database-ca/ca.crt` |
| `ANKKA_DB_SSL_CERT` and `ANKKA_DB_SSL_KEY` | the service's client certificate, under `/var/run/secrets/ankka/database/` |

The key is read when a connection is opened, so a renewed certificate reaches the next connection the pool
opens without a restart. For a Python service all of this goes to the sidecar, which owns the journal; your
process never sees the database.

## A database accepts only its project

A network policy admits connections to a project's Postgres only from that project's ankka workloads, the
database's own instances and the database operator. A workload of another project cannot open a connection
at all, and a workload of this project that is not the service cannot log in as it: it holds no certificate
with the service's name.

`ankka services get` reports what happened on its `database` line:

| Phrase | Meaning |
|---|---|
| `waiting for database` | provisioning is in progress |
| `provisioned` | the platform created the database and it is ready |
| `recovered existing data` | the service was re-applied after deletion and found its old database |
| `supplied` | the descriptor declares its own database, and the platform provisioned none |
| `provisioned (managed)`, `recovered existing data (managed)` | the same two, in the installation's cloud account |
| `waiting for its database host: …` | the cloud is making the Postgres the database will be on, and says how far it has got |

## One database per service

Each service must have its own database, and this is a correctness requirement, not a convention. The
runtime's timer table has no service column: each service's timer sweeper deletes rows whose component
id it does not recognise, so two services sharing a database delete each other's timers. View tables and
projection offsets are named from component ids alone and collide in the same way.

The platform enforces the separation. Each service's database revokes Postgres's default `CONNECT`
privilege from `PUBLIC`, so one service's certificate cannot connect to another service's database, even
in the same project's Postgres cluster.

## Data is never destroyed by the platform

Deleting a service deletes its instances, never its database. The platform's operator is not permitted to
delete databases, database roles, Postgres clusters or Secrets; that is a restriction the Kubernetes API
server enforces on the operator's own account, not a promise in its code.

Re-applying the descriptor of a deleted service, under the same name in the same project, reconnects it
to its existing database, and `services get` reports `recovered existing data`. A service name is
therefore a handle on its data. To start a service over with an empty database, the database has to be
removed by someone with the rights to do so, outside ankka.

## Backups, replicas and restoring

When the installation names a backup target, every project database archives every write as it is made
and takes a base backup every day, into a bucket the platform keeps for the project,
`platform.backups.<project>`. A service asks for none of it, and none can turn it off. The project's
backups are kept 30 days unless the installation keeps them longer or the project asks for longer.

A project asks for replicas of its database with `ankka projects database set <project> --replicas 2`.
Each replica follows the primary and takes its place, with no one doing anything, if the primary is
lost; the services connect to the new primary on their own, with no redeploy. `--synchronous` makes
every write wait until a replica holds it, so no acknowledged write is lost with the primary, at the
cost of every write waiting for a replica. A project that asks for nothing has a primary alone.

A project database can be restored to any moment inside its retention window, into a new cluster
beside the current one, and services are switched to it one at a time. A restore can be rehearsed, into
a namespace of its own where it changes nothing, and a project can be set to rehearse daily or weekly.
[Backups and recovery](../operate/recovery.md) is the procedure for each.

A restore takes back a service's journal, its states, its read positions and its timers. It does not
take back the broker. Messages published from events the restore lost are still on their topics, and a
topic-sourced view or consumer anywhere on the platform reads a message published again as a new one.
A message published from a journal event carries an id made from the cluster its event was written on,
its source and its position, so a reader that deduplicates by `ce-id` sees a message published again
with the id it carried before.

A database a service supplies is its owner's to back up, as `services get` says: `supplied; its owner's
to back up`.

## Managed databases

On an installation whose database backend is managed, the operator provisions a service's database by
asking the installation's [cloud provider](cloud-provider.md) for it. The operator holds no client,
credential or permission of the cloud's. A cloud provider has to implement the three database requests
before an installation can use this backend; one that does not is reported on the status of the first
service deployed, as `kind database-host is not implemented by` and its version.

### Settings

Five keys of the installation's `ankka-platform` ConfigMap, which its overlay copies to the operator and
the control plane:

| Key | Variable | Meaning |
|---|---|---|
| `databaseBackend` | `ANKKA_DATABASE_BACKEND` | `cluster`, as shipped, or `managed`, which needs `cloudProvider` |
| `databaseClass` | `ANKKA_DATABASE_CLASS` | the shared database host's size, in a word the cloud provider knows; empty for its smallest |
| `databaseSharedReplicas` | `ANKKA_DATABASE_SHARED_REPLICAS` | the shared database host's replicas: `0` as shipped |
| `databaseSharedSynchronous` | `ANKKA_DATABASE_SHARED_SYNCHRONOUS` | whether every write there waits for a replica: `false` as shipped |
| `databaseOwnHosts` | `ANKKA_DATABASE_OWN_HOSTS` | `allowed`, as shipped, or `refused`: whether a project may have a database host of its own |

A value that is none of these, or `managed` with no cloud provider named, stops the operator and the
control plane at start, naming the setting. The retention window and a rehearsal's time to live are the
installation's `ANKKA_BACKUP_RETENTION_DAYS` and `ANKKA_REHEARSAL_TTL_HOURS`, whether or not it names a
backup target.

`databaseBackend` says where a project's *first* database is made. A project database already made stays
where it is, whichever way the setting is changed, so one installation can hold both kinds.

### Database hosts

A **database host** is a Postgres the cloud runs, holding project databases. An installation has one
**shared database host**, asked for when the first project that has none of its own needs a database. An
owner of a project's organization may ask for a host of the project's own, and its class, before the
project's first service is deployed:

```bash
ankka projects database set bank --host own --class large --replicas 1 --synchronous
ankka projects database get bank
```

| | On the shared database host | On a host of its own |
|---|---|---|
| Size, replicas, retention window | the installation's | the project's, asked by an owner |
| Backups | taken by the cloud | taken by the cloud |
| Restore, switch, rehearsal | a platform administrator's, for every project on it | the project's own |
| Location | the installation's | the project's, when it names one |

What is billed in the cloud account is an owner's to ask for: a member who is not one is refused a host, a
class, replicas and a longer retention window. Once a project has a database, its host and class do not
change, and a request to change them is refused: `a project database cannot be moved`. A project that
names a location of its own must have a host of its own, since its data would otherwise be in the shared
host's location; until it does, its services are given no database and its status says why. A class and a
location are read when a host is made: one set afterwards changes no host that is there, and a restore is
made where its project's host is.

Making a host takes the cloud minutes. A service deployed meanwhile reports `waiting for its database
host` with what the cloud provider says, and starts when its database is there.

### How a service logs in

With a password. A managed Postgres does not know a service by a certificate of the installation's own
authority, so each service has a **database credential**: a login that reaches that service's database and
no other, on any host. The cloud provider generates it and writes it once, into the Secret
`<service>-db-login`; neither it nor the operator can read it back, and no person is shown it. A
descriptor cannot name that Secret.

The service checks the host's certificate, against the authority the cloud provider reported, before it
sends anything. `ANKKA_DB_SSL_MODE` is what a client can check of that host: `verify-full`, the certificate and
the name on it, or `verify-ca`, the certificate alone. A host whose certificate does not verify is not
connected to, and the service reports `the certificate of the database did not verify`.

| Secret or ConfigMap | Written by | Holds |
|---|---|---|
| `<service>-db` | the operator, once | `ANKKA_DB_HOST`, `ANKKA_DB_PORT`, `ANKKA_DB_NAME`, `ANKKA_DB_LINE` |
| `<service>-db-login` | the cloud provider, once, and again when a credential is issued again | `ANKKA_DB_USER`, `ANKKA_DB_PASSWORD` |
| `ankka-db-authority-ankka-db` | the operator | `ca.crt`, what the host's certificate is checked against |

Any member may have a credential issued again, for a leak or a rotation policy:

```bash
ankka services database reissue cart -p shop
```

The service's page in the console has the same. The service is restarted onto the new credential once the cloud provider has it in place. The old one
goes on working until the installation's rotation grace (`cloudRotationGrace`, an hour as shipped) has passed
since then, and is refused afterwards, its open connections ended with it. Set a grace longer than your slowest
rolling update.

Issuing again shuts out the old credential and does not undo what was done with it. Whoever held a leaked one
could act as the service in its database: change data, add functions and triggers, or grant others access. Look
for these, or restore to a moment before the leak, as after any access to a database.

### What the network refuses, and what it does not

A database host has an address on the installation's private network only. Unlike a database in the
cluster, it is not behind the project's network policy: on a shared host, a workload of another project can
open a connection, and what refuses it is the login.

### Backups and replicas

The cloud backs every host up from its making, with an archive that reaches any moment of the retention
window. No backup target is needed and no backup bucket is made. `ankka projects status` says of a managed
project what it says of any other, from what the cloud provider last reported, and names the host. A
cloud provider that has reported nothing for fifteen minutes is itself a failure there: `the cloud provider
last reported at` and when.

How a replica is kept is the cloud's, and some clouds keep one however many are asked for. The status
says both numbers when they differ. The cloud promotes a replica when the primary is lost, and the
services reconnect on their own.

### Restoring

A project with a database host of its own is restored, switched and rehearsed with the same commands as
one in the cluster. A restore is a new host beside the current one; a switched service is given a
credential of its own there, and every login the copy carried is refused. A rehearsal's host is
removed by the cloud provider when the rehearsal ends, or a day after it was asked for at the latest, and it
is the only host the platform ever has removed. Each rehearsal is billed as a database host is, so a member
who is not an owner may ask for one a day; an owner, and the project's schedule, are not limited.

The shared database host is restored as a whole, by a platform administrator, for every project on it.
[Backups and recovery](../operate/recovery.md#restore-the-shared-database-host) has the procedure.

## A database provisioned before certificates

A service provisioned when the platform still generated passwords moves to certificate authentication on
its next deployment, on its own: the operator issues its certificate, re-applies its role without a
password and adds it to `ankka_tls`. Its old credential Secret is left in place, since nothing the platform
does deletes a Secret, and the password in it no longer logs in. Services not yet redeployed keep logging
in by password in the meantime, so a project moves one service at a time.

## Provisioning takes a minute

A project's first service waits for its Postgres cluster to be created, which takes from twenty seconds
to a minute or more depending on the cluster. Later services in the same project need only a database in
the existing cluster.

Two provisioning errors are transient and clear on their own, and the platform reports them as
`waiting for database`, not as a failure:

- `role "<service>" does not exist`: the database and its role are created together and reconciled
  independently, and the database can be processed first.
- `secrets "<service>-db" is forbidden`: CloudNativePG adds a newly referenced credential Secret to the
  secrets it may read on its own next pass, twenty to forty seconds later.

An error that persists is reported as it is.

## Bring your own database

A descriptor that declares any `ANKKA_DB_` variable in its `env` is bringing its own database, and the
platform provisions nothing for it. `services get` reports `supplied`. Declare all five, taking the
password from a Secret:

```json title="service.json"
{
  "name": "orders",
  "service": {
    "image": "registry.example.com/acme/orders:1.4.2",
    "env": [
      { "name": "ANKKA_DB_HOST", "value": "orders-db.example.internal" },
      { "name": "ANKKA_DB_PORT", "value": "5432" },
      { "name": "ANKKA_DB_NAME", "value": "orders" },
      { "name": "ANKKA_DB_USER", "value": "orders" },
      { "name": "ANKKA_DB_PASSWORD", "secretKeyRef": { "name": "orders-db", "key": "password" } }
    ]
  }
}
```

The check is by variable name, so a value taken from a Secret counts. The supplied database must already
hold the runtime's schema, from the `ankka/ddl` directory of the `ankka-runtime` artifact at the version
the service runs. `sbt schema` in a service created from the template extracts it.

To connect to a supplied database over TLS, declare `ANKKA_DB_SSL_MODE` (`require`, `verify-ca` or
`verify-full`) and `ANKKA_DB_SSL_ROOT_CERT`, the path of the authority to verify the server with; add
`ANKKA_DB_SSL_CERT` and `ANKKA_DB_SSL_KEY` to authenticate with a client certificate instead of a password.
The files are yours to mount. With no `ANKKA_DB_SSL_MODE` the connection is plain, and its password
crosses the network unencrypted.

Use this for an existing database with data to keep, or a durability profile the platform's databases do
not offer, such as a managed service's. The platform neither backs up nor restores a supplied database.
Isolation between services is then whatever the database's owner configured. The platform does not verify it, and the rule that no two
services share a database still holds.
