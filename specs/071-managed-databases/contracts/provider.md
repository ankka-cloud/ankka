# Contract: what a provider must do for a database

Extends `specs/044-cloud-provider/contracts/provider.md`. Watching, the settings, "safe to repeat",
`observedGeneration` before any phase, `providerVersion`, the account-or-location refusal and the
grant are as there. **The grant does not change**: `cloudresources` read, their status written,
Secrets `create` and `patch`.

## `database-host`

- Find a host made for this subject and purpose before making one; `Recovered` when found.
- Make it with a private address only, in `location`, encrypted with `kmsKey` when one is named,
  with backups and an archive on for `retentionDays`, and with the replicas the cloud gives for what
  was asked. Report what was made, not what was asked.
- While it is being made, report `Waiting` with a detail a person can read. It may take many
  minutes; the acknowledgement bound is about `observedGeneration`, which is written at once.
- Keep the outputs current: at least every 5 minutes, and `reportedAt` every time.
- A change of `replicas`, `synchronous` or `retentionDays` is applied to the host. A change of
  `class`, `location`, `purpose`, `fromHost` or `moment` on a host already made is `Failed`: the
  platform refuses these before a provider sees them, and a provider must not resize or remake.
- `restore` and `rehearsal`: make the host from `fromHost` at `moment`, and report `reachedMoment`.
  **End every login the copy carried, each made for a service or a verification, before the host is
  first reported `Ready`**: a restore whose
  check fails and every rehearsal is asked for no `database`, and a login ended since the moment is
  live again in the copy.
- Run Postgres 15 or newer. Revoke `CONNECT` on `postgres` and `template1` from `PUBLIC` before the
  host is first reported `Ready`: a session held open in a template stops every other service's
  database from being made, and what is left in one is copied into them.
- `host` and `port` never change once reported. A change of the host's, applied or refused, keeps the
  outputs it last reported, in a `Waiting` and in a `Failed` answer.

## The one removal

A host whose purpose is `rehearsal` is removed when `remove` is `"true"` or `expiresAt` has passed,
whichever is first, and reported `Removed`. Derive the expiry from the request, never from memory: a
restart must still remove it. Remove nothing else, ever: not a host of another purpose, not a
database, not a role, not a Secret, not a backup. 044's "delete nothing" stands for everything else.

## `database`

Idempotent, in this order: the owner role (no login), marked with the request's `subject`; the
database, owned by it, made from `template0`, with a limit on its connections; `CONNECT` revoked from
`PUBLIC`. Each login has a limit on its connections as well: a service acts as its database's owner,
who may lift the database's, and no login may lift its own. On a `restore` or `rehearsal` host: end every login the copy carried that is a member of the
owner.

A role or a database that is already there under the name is this request's only when it is marked
with its subject. Otherwise it is `Failed`, and nothing about it is changed: it may be the cloud's, the
provider's own or another service's.

## `database-credential`

The table of 044 for a `bucket-credential`, with a login in place of a key:

| Secret `secretName` | What the provider does |
|---|---|
| absent | make a login for the spec's generation; `create` the Secret with `ANKKA_DB_USER` and `ANKKA_DB_PASSWORD`; report `Ready` with that generation |
| present (409) | end the login just made; report `Ready` with the generation the status held, or the spec's if none |

A raised generation: make the next login, `patch` the Secret, report, and end the previous login no
sooner than `ANKKA_CLOUD_ROTATION_GRACE` after that report and no later than 5 minutes after it has
passed. A login made and never written is ended at the next pass.

Ending a login ends its open sessions too. Issuing again puts nothing off: a login replaced by a
generation that was reported ends by that report's grace, whatever is reported after it. One replaced
by a generation that was never reported ends by the next report's, since no instance was told of it.

**The recommended arrangement**: a login role per generation, `<owner>_g<n>`, a member of the owner,
with `ALTER ROLE <owner>_g<n> SET role = <owner>` so that every session acts as the owner. Ending is
`NOLOGIN`. A provider may do otherwise if the outcome is the same.

`access: read`: one login that may connect to and read every database named and write nothing;
only on a `restore` or `rehearsal` host; ended at the request's `expiresAt`, derived from the
request and not from memory.

## The scripted cloud provider

`ScriptedFulfilment` fulfils the three kinds through `ScriptedDatabases`:

- `MadeUp`: outputs only (`host = <hostId>.scripted.invalid`), for offline suites.
- `InCluster`: a real Postgres per host in the namespace `scripted-cloud`, made with the suite's own
  administrator client; the arrangement above; backup facts from a script; **restore to a mark**
  (`mark(host)` keeps a dump under the time; a restore loads the latest mark at or before the
  moment); a primary lost on request; removals counted by purpose; `reached` still zero.

## Running the features against a real provider

`ManagedDatabaseClusterFeatures` with `-Dankka.cloud.external=<kubeconfig>`, as
`CloudProviderClusterFeatures`. Steps that mark a host or script a backup failure are `ranOutside`
there; a real provider's suite makes the moment by waiting and the failure by its own means.
