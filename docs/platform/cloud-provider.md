---
title: The cloud provider
description: How an installation names its one cloud account, the provider process that makes buckets, databases, identities and keys there so the operator never holds that power, the nine cloud requests, and how a credential is written once.
kind: guide
related: [platform/object-storage.md, platform/databases.md, platform/install-cloud.md, platform/secrets.md, reference/configuration.md]
---

# The cloud provider

Some of what the platform gives a service lives in a cloud account rather than in the cluster: a
bucket in the cloud's object store, a database on a Postgres the cloud runs, an identity the cloud
knows the service as, a key the cloud keeps.
Making those needs power over the cloud account, close to an owner's, and the operator is never given
it. Instead the installation runs a **cloud provider**: a process of its own, in its own namespace,
under its own identity, that does what the operator asks and nothing else.

The operator asks by writing a **cloud request**, a `CloudResource` in the project's namespace, and the
provider answers by writing the request's status. When the answer is a credential, the provider writes
it into a Secret the service's instances read, and neither process can read it back. The platform knows
a provider only by name; everything a request asks is in the platform's words, never a cloud's, so a
provider for another cloud answers the same requests.

An installation without a provider writes no cloud request at all, and is served entirely from inside
the cluster, as it always was.

## Naming the installation's cloud

The installation names its cloud once, in the `ankka-platform` ConfigMap of its overlay, and the
overlay copies each value to the operator, the control plane and the provider:

| Key | Variable | Meaning |
|---|---|---|
| `cloudProvider` | `ANKKA_CLOUD_PROVIDER` | `none`, or the name of a provider the platform knows: `gcp` |
| `cloudAccount` | `ANKKA_CLOUD_ACCOUNT` | the one cloud account the installation's cloud resources are made in |
| `cloudLocation` | `ANKKA_CLOUD_LOCATION` | where they are made, in the installation's own words, which the provider interprets |
| `cloudKmsKey` | `ANKKA_CLOUD_KMS_KEY` | the one key the installation wraps with, or empty |
| `cloudAcknowledgementBound` | `ANKKA_CLOUD_ACKNOWLEDGEMENT_BOUND` | how long a request may go unanswered before a service says so: `2m` |
| `cloudRotationGrace` | `ANKKA_CLOUD_ROTATION_GRACE` | how long a replaced credential goes on working: `1h` |

```yaml title="platform-configmap.yaml"
data:
  cloudProvider: gcp
  cloudAccount: acme-production
  cloudLocation: europe-west2
  cloudKmsKey: ""
  cloudAcknowledgementBound: 2m
  cloudRotationGrace: 1h
```

A provider name the platform does not know stops the operator and the control plane at start, naming
the ones it does; so does a provider named without its account or location. The variables are the
platform's: a descriptor that sets one is refused.

There is one account per installation. A project names no account of its own; a brand that needs an
account of its own, in another jurisdiction or with its own billing, is a second installation.

`ankka installation` shows what the installation names, to any member; the key's name only to an owner
of an organization:

```text
$ ankka installation
platform   0.20.1
provider   gcp
account    acme-production
location   europe-west2
```

## Installing a provider

The `cloud-provider` component of the overlay ships everything a provider needs from the platform but
its workload: the namespace `ankka-cloud-provider`, the ServiceAccount `ankka-cloud-provider`, the one
grant every provider runs under, and the ConfigMap `ankka-cloud` with the settings above. A provider's
own install adds only its Deployment in that namespace, reading `ankka-cloud` with `envFrom`, and, on a
cloud that binds Kubernetes identities to its own, the annotation that binds the ServiceAccount to the
provider's cloud identity.

Google Cloud's provider is `ankka-gcp`, its own project and image. It runs under Workload Identity and
is given no key file. Its cloud roles are owner-equivalent on the account, and that is exactly why the
operator does not hold them.

The grant every provider runs under:

| Resource | Verbs |
|---|---|
| `cloudresources` | `get`, `list`, `watch` |
| `cloudresources/status` | `get`, `update`, `patch` |
| `secrets` | `create`, `patch` |

The operator's grant is the other half: `get`, `list`, `watch`, `create` and `patch` on
`cloudresources`, and `get` on their status. Neither holds `delete` on a cloud request, neither holds
`get` or `list` on Secrets, and neither holds the other's verbs.

## A cloud request

```yaml
apiVersion: ankka.cloud/v1alpha1
kind: CloudResource
metadata:
  name: reports-bucket
  namespace: ankka-shop
  ownerReferences:
    - kind: AnkkaService
      name: reports
      controller: true
spec:
  provider: gcp
  kind: bucket
  subject: { project: shop, service: reports }
  parameters:
    purpose: service
    location: europe-west2
    versioning: "false"
    softDeleteDays: "0"
    corsOrigins: ""
    kmsKey: ""
    namePrefix: acme
    noncurrentVersionDays: ""
status:
  observedGeneration: 1
  phase: Ready
  account: acme-production
  location: europe-west2
  providerVersion: "ankka-gcp 0.1.0"
  outputs:
    bucket: acme-shop-reports-ae7cc739
    endpoint: https://storage.googleapis.com
    region: europe-west2
```

A request is named from what it is for and whom it serves: `<service>-<suffix>` for a service's and
`<project>.<suffix>` for a project's, so a project's can never share a name with any service's. It is
owned by the service or project it serves and goes with it; nothing in the cloud goes with it.

The platform's own workloads ask too. The keyring, on an installation that names a wrapping key and
erases personal data, asks for an `identity` for its ServiceAccount `ankka-keyring` and then a
`wrapping-key` naming that identity. Its requests are in its namespace, `ankka-keyring`, with the
subject `{ project: platform, service: keyring }`, named `keyring-identity` and
`keyring-wrapping-key`, and owned by nothing, since the keyring belongs to the installation. A
provider grants a wrapping key only to an identity it made for the same subject.

Every parameter and output is a string. A list is comma-separated, a boolean is `"true"` or `"false"`,
and a number is its decimal text.

## The nine kinds

| Kind | Asks | Answers |
|---|---|---|
| `identity` | `serviceAccount`: a cloud identity for this Kubernetes ServiceAccount | `identity`, and `serviceAccountAnnotations`: the annotations, as `key=value` pairs, that bind the ServiceAccount to it |
| `secret-access` | `identity`, `own` and `read`: which secrets the identity may keep and which it may only read | nothing |
| `secret-sync` | `secretName`, `entries` as `NAME=id`, `entryGeneration`: a Secret kept in step with secrets in the account | `entryGeneration`, the one kept |
| `bucket` | `purpose` (`service` or `backup`), `location`, `versioning`, `softDeleteDays`, `corsOrigins`, `kmsKey`, `namePrefix`, `noncurrentVersionDays` (empty for none); for a bucket a service names, `name` and `public` (`"true"` or `"false"`, absent meaning `"false"`) | `bucket`, `endpoint`, `region`; `publicUrl` when `public` is `"true"` |
| `bucket-credential` | `bucket` for one bucket or `buckets` for several (comma-separated, never both), `identity`, `secretName`, and a credential generation | `secretName` |
| `wrapping-key` | `identity`, `key`: that the identity may wrap with the installation's key | `key` |
| `database-host` | a Postgres the cloud runs; [its parameters and outputs](#a-database-host) | where it is, what its certificate is checked against, what was made, and its backups' facts |
| `database` | `host`, `name`: one service's database on a host, and the role of that name which owns it | `database`, `owner` |
| `database-credential` | `host`, `database`, `access` (`own` or `read`), `secretName`, `expiresAt` for `read`, and a credential generation | `secretName` |

A service with `provisionObjectStorage` on an installation whose object store is its cloud account's
asks for an `identity`, a `bucket` and, once both are answered, a `bucket-credential` naming what they
answered. A `backup` bucket is named so no service's bucket can share its name, and its credential is
granted only to its project's database.

A service can also name buckets of its own in its descriptor. Each is one `bucket` request, named
`<service>-bucket-<name>`, whose parameters carry the descriptor's `name` and whether the bucket is
`public`; the service's own bucket carries neither, and its request is exactly as it would be without
them. Once every bucket is answered, the service has one `bucket-credential` request: one credential,
granted on every bucket in `buckets`. When a later descriptor names another bucket, the same request
lists one more bucket at the same credential generation. The provider grants the credential it already
issued on the new bucket in place, and writes nothing new into the Secret.

A **public** bucket is readable by anyone, without a signature. A provider for Google Cloud sets public
access prevention to `inherited`, turns uniform bucket-level access on, and grants `allUsers` the
`roles/storage.objectViewer` role; versioning and soft delete are as every other bucket's. Every bucket
that is not public keeps public access prevention enforced. `publicUrl` is the base a reader fetches an
object from, without a trailing slash: `https://storage.googleapis.com/<bucket>`, or the base of a
content delivery network in front of the bucket when the provider is configured with one. The service
is given it as it is, so it never needs to know which.

A provider that does not implement named or public buckets answers such a request `Failed`, saying
what it does not implement. It never makes a private bucket for a request that asked for a public one.

A provider names a service's bucket `<namePrefix>-<project>-<service>-<digest>`, where `digest` is the
first eight lowercase hex characters of SHA-256 over `<project>.<service>` and is never shortened. Two
services whose project and name join to the same hyphenated text therefore get different buckets. The
whole name fits 63 characters of `[a-z0-9-]`: when it would not, the service's part is shortened from
the right, then the project's, each keeping at least one character. A bucket a service names is
`<namePrefix>-<project>-<service>-<digest>-<name>`, its digest over `<project>.<service>.<name>`; when
it would not fit, the service's part is shortened first, then the project's, then the name's. A name
another customer of the cloud already holds is `Failed`, naming the bucket; a provider never adopts it.

The operator copies `serviceAccountAnnotations` onto the service's Kubernetes ServiceAccount as they
are, so a provider says how its cloud binds a workload to an identity and the platform needs no
cloud's annotation keys.

## A database host

A `database-host` is asked for by an installation whose project databases are
[managed](databases.md#managed-databases). The shared one is asked for by the platform itself, in the
operator's namespace, as `platform.database-host`, and owned by nothing; a project's own is
`<project>.database-host`, owned by the project.

| Parameter | Meaning |
|---|---|
| `purpose` | `shared`, `project`, `restore` or `rehearsal` |
| `location` | where it is made, in the installation's or the project's words |
| `class` | how large it is, in a word of the installation's the provider knows; empty for the provider's smallest |
| `replicas`, `synchronous` | how many replicas are asked for, and whether a write waits for one |
| `retentionDays` | how far back it must be restorable |
| `kmsKey` | the installation's wrapping key, or empty for the cloud's own encryption |
| `fromHost`, `moment` | for a `restore` and a `rehearsal`: the `hostId` it is made from, and the moment, RFC 3339 |
| `expiresAt`, `remove` | for a `rehearsal` alone: when it is removed unasked, and `"true"` once it is asked to go |

| Output | Meaning |
|---|---|
| `hostId` | what the provider knows the host as; other requests name it, and nobody is shown it as an address |
| `host`, `port` | where a service connects, on the installation's private network only |
| `authority` | the PEM the host's certificate is checked against |
| `serverName` | the name on the certificate when it is not `host`, else empty |
| `verification` | `verify-full` or `verify-ca`: what a client can check of this host when it connects to `host` |
| `encryptedWith` | the wrapping key in use, or empty |
| `instances`, `readyInstances`, `synchronous` | what was made and what of it is ready, the primary included |
| `backups`, `backupDetail` | `on` or `failing`, and why |
| `lastBaseBackup`, `firstRestorable`, `lastRestorable`, `archiveLagSeconds` | the backups' facts; empty where the cloud does not say |
| `reachedMoment` | for a `restore` and a `rehearsal`: the moment it was made at |
| `reportedAt` | when the provider last wrote these outputs |

What a provider does for one:

- **Make it with a private address only**, encrypted, with backups and an archive on, and report what was
  made rather than what was asked. Report `Waiting` with a detail a member can read while it is being made.
- **Run Postgres 15 or newer, and close what no service may open**: revoke `CONNECT` on `postgres` and
  `template1` from `PUBLIC`. A session held open in a template stops every other service's database from being
  made.
- **End every login a copy carried, your own administrator's aside, before you first report it `Ready`**, on a host made from another. A
  login ended since the moment is live again in the copy, and a rehearsal, or a restore whose check fails,
  is never asked for a database there.
- **Never change `host` or `port`** once they are reported.
- **Keep the outputs current**: write them again at least every five minutes, and on any change it learns
  of, with the request's generation unchanged. The operator reads a `reportedAt` older than fifteen
  minutes as a provider that has stopped, and reports the project's backups as failing.
- **Apply a change** of `replicas`, `synchronous` or `retentionDays`; answer `Failed` to a change of
  anything else on a host already made. Keep the host's outputs in either answer, `Waiting` or `Failed`:
  services that have their login go on being served by them while the host is changed.
- **Refuse** a class it does not know, a `fromHost` it did not make, and a moment that cannot be reached,
  naming the earliest and latest that can.
- **Report `verify-full` only when the certificate names `host`**, since `host` is what a service
  connects to.

**The one thing a provider removes** is a host whose purpose is `rehearsal`, when `remove` is `"true"` or
`expiresAt` has passed, whichever is first; it then reports `Removed`. It works the expiry out from the
request and not from memory, so a restart still removes it. A request of any other purpose that carries
either parameter is `Failed` with `only a database host made for a rehearsal is removed`, and nothing is
removed.

## A database and its login

For a `database`, a provider makes a role that cannot log in and marks it with the request's `subject`, for
instance in a comment; makes the database, owned by that role, from `template0` and with a limit on its
connections, so that one service cannot take all the host has (give each login one too: a service acts as
the owner, who may lift the database's); and revokes `CONNECT` from `PUBLIC`. Each
step is safe to repeat. **A role or a database already there under the name is refused, unless it is marked
with the same subject**: it may be the cloud's, yours or another service's, and adopting it would give a
service its rights.

On a host whose purpose is `restore` or `rehearsal` it also ends every login the copy carried for that
database, before it answers. It tells a login the copy carried from one made on that host since, for instance by a comment on the role naming the
host it was made on.

A `database-credential` with `access: own` is a login to one database, written as any credential is, with
`ANKKA_DB_USER` and `ANKKA_DB_PASSWORD`. A role has one password, so a replaced credential can go on
working through the rotation grace only if it is another role. The arrangement that works:

- each login is a role of its own, a member of the owner, with `ALTER ROLE <login> SET role = <owner>`,
  so everything a session makes is the owner's and the next login can use it;
- each is **a name never used before**: `<owner>_g<generation>`, then `<owner>_g<generation>_2`. A provider
  that stops after it wrote the Secret and before it reported finds the request unanswered and makes a
  login again; under the same name that would change the password of the one the Secret already holds;
- a login written into the Secret is marked as such, for instance in the role's comment, and a grace after
  the report every other login is ended with `NOLOGIN`. A provider that was told the Secret is already
  there does not know which login it holds, and ends only the one it just made.

Ending a login is `NOLOGIN` **and** ending its sessions (`pg_terminate_backend`), since the first stops only the
next connection. Issuing again puts nothing off: a login replaced by a generation you reported ends a
grace after that report, whatever you have reported since. One replaced by a generation you never reported
ends a grace after the next report, because no instance was told of it. Nothing here needs a connection to a
service's own database as your administrator, where the service chooses what an unqualified name means.

A database's name is at most 55 characters, which leaves room for the suffix under Postgres's limit of 63.

A `database-credential` with `access: read` is the platform's, to verify a restore: one login that may read
every database `database` lists, connect to `postgres` to see which are there, and write nothing. It is made only on a `restore` or a `rehearsal`, skips a
listed database the host does not hold, and is ended when `expiresAt` passes. A restore of the shared host
is verified for every project on it at once, one request a project, so name the login by the request's
subject as well as its host: one login for them all has its password set again by each project's request,
and every check but the last is refused.

## The answer

A provider sets `observedGeneration` to the request's `metadata.generation` before it reports any phase,
and the operator acts on no answer whose `observedGeneration` is behind the request's. A provider
decides whether a request is answered from the request as the API server holds it at that moment,
not from the copy a watch event delivered: the operator applies a request more than once and a watch
resyncs, so a copy queued behind the provider's own answer still reads as unanswered, and a provider
that trusts it issues a credential twice for one request. The phase is one
of five:

| Phase | Meaning |
|---|---|
| `Waiting` | the provider is working, and `detail` says on what |
| `Ready` | done; `outputs` is the answer |
| `Recovered` | done, and the thing already existed for this subject; `recovered` is `true` |
| `Failed` | it cannot; `detail` says why, in words a member can read and with nothing secret in them |
| `Removed` | a database host made for a rehearsal is gone, as asked or because it expired; no other thing is ever reported so |

A provider refuses, with `Failed`, a kind it does not implement (naming the kind and its version), and a
request whose account or location is no longer the one its thing was made in (`made in another account
or location`): it never moves or remakes anything. It deletes nothing, in the cloud or in the cluster,
when a request is removed, and the only thing it ever removes is a rehearsal's database host.

The operator folds each answer into the status of the service or project that asked, under the part of
it the request is for: a bucket's answer is the service's object storage, and `ankka services get` shows
the provider's words without naming the request. While a request a service's instances need is not
answered, the service's instances are not started, and its status is `UpdateInProgress` with what the
provider said. A request nobody has acknowledged for the acknowledgement bound is reported as
`no provider for <provider> has answered`; the status recovers the moment a provider answers.

## A credential is written once

A provider never reads a Secret: its grant does not allow it. It offers a credential as a `create` of
the named Secret, with `ANKKA_S3_ACCESS_KEY` and `ANKKA_S3_SECRET_KEY` for a bucket, or
`ANKKA_DB_USER` and `ANKKA_DB_PASSWORD` for a database:

- the Secret was not there: the credential is in it, and the answer is `Ready`;
- the Secret was there: what is in it stays, the credential just made is in no Secret and is ended at
  once, and the answer is `Ready` naming the Secret.

A new credential is asked for by raising the request's credential generation. The provider makes one,
`patch`es it into the same Secret, reports the new generation in place with the time it did, and ends
the previous credential no sooner than the rotation grace after that report, counting from the status so
that a provider that restarts still ends it. The operator puts the generation on the service's pod
template, so its instances are replaced and start with the new credential. A member raises it with
`ankka services storage reissue <service>` or `ankka services database reissue <service>`.

## Testing a provider

The platform's own tests run a **scripted cloud provider** that answers every kind with made-up values
and made-up Secrets, reaches no cloud, and records every credential it issues and ends. Its database hosts
are real Postgres servers in the test cluster, so a service connects, is refused, is restored and is
switched; they are restored to a moment the test marked, where a cloud restores to any. It runs under
the same ServiceAccount and grant as any provider, so whatever it may do, every provider may.

The same scenarios run against a real provider: point the cloud provider suite at a cluster that runs
one, with the installation's settings in the environment.

```bash
ANKKA_CLOUD_PROVIDER=gcp ANKKA_CLOUD_ACCOUNT=acme-test ANKKA_CLOUD_LOCATION=europe-west2 \
  sbt -Dankka.cloud.external=$HOME/.kube/test-cluster.yaml \
  'controlPlane/testOnly *CloudProviderClusterFeatures'
```

`ManagedDatabaseClusterFeatures` runs the same way for the three database kinds. A step that reads the
scripted provider's records, or scripts a refusal, is skipped there.
