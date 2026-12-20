# Review: Managed databases, a project database the cloud provider makes (071)

**Verdict:** Request changes
**What it does:** Adds a second database backend. The operator asks the installation's cloud provider for a database host, a database and a login through three new `CloudResource` kinds, and carries 041's backups, restore, switch, replicas and rehearsal over to it, for a project's own host and, by a platform administrator, for the shared one.
**Should it exist:** yes, because it reuses 044's request seam and 041's commands, gives the operator no new grant, and leaves the CloudNativePG path alone. The design holds; the blocking findings are four gaps in it, three in code and one in process.
**Read:** In full: `spec.md`, `plan.md`, `tasks.md`, `research.md`, `data-model.md`, the four contracts; the main-source diff of `operator`, `controlplane`, `cli`, `crd` and `core`; the credential model; the docs and rule-file diffs; the scripted provider's fulfilment code; the offline suites for recovery, refusals, project settings and the shared restore. In part: `controlplane-api`, the console, the kustomize overlays (repeated blocks), `ManagedDatabaseSteps.scala` (audit and shared-host steps), `PostgresInCluster.scala` and the remaining suites (test names only). Not read line by line: `ankka.g8/` and `marketplace/` (rendered), JSON fixtures. Opened outside the diff: `CloudProvisioning`, `ObjectStorage.withheld`, `Provisioning`'s caller, `CnpgRendering.credentialSecret`, 041's `ProjectReconciler.restores` and `backups`, `core`'s `Names.Project`. Needs another reviewer: the attack review below.
**Size:** 181 files, +16,796 -407. About 4,100 added lines are product code, 7,900 tests and features, 2,100 rendered skills, 2,000 specs. It is too large for one review to be relied on; a split by `tasks.md`'s phases (US1 and US2, then US3 and US4, then US5 to US7) would have been accepted. With the design signed and the stories interlocking, splitting it now is not asked for.

## Blocking

- `crd/src/main/scala/ankka/crd/Databases.scala:32` — issue (blocking): the digest that separates two database names is 7 hex digits, 28 bits, and on the shared host that name is the isolation boundary. When the joined name is cut at 47 characters, the rest of a service's name is free for its author to choose, and project ids are the member's to choose too. I built a second project and service with the same database name as a given long one in 53 seconds with a Python script. The second `database` request is then for a database that exists; the contract's answer is `Recovered`, and the login issued is a member of the first one's owner, so one tenant reads and writes another's database. SC-003 says 100% of such attempts are refused. `DatabasesSuite` checks only that two chosen pairs differ. The names are permanent once made, so this has to change before a release.
  Suggestion: lengthen the digest to at least 128 bits (26 characters of base32 fit in `MaxName`, with 28 left for the readable part). As a second line of defence, have the provider contract require a `database` to be recorded against its request's `subject`, and answer `Failed` when it exists for another; `docs/platform/cloud-provider.md`, `contracts/provider.md` and `ScriptedDatabases.database` would say and do so.
  Resolved: the digest is 130 bits and, since the attack review, in every name; the contract and the scripted provider refuse a role or database not marked with the request's subject, 043a06b and the contract commit after it.

- `operator/src/main/scala/ankka/operator/ServiceReconciler.scala:251`, `operator/src/main/scala/ankka/operator/ProjectReconciler.scala:119` — issue (blocking): a managed project is recognised only while a cloud provider is configured. With `databaseBackend: cluster` and `cloudProvider: none`, which both processes accept at start, both functions return `None` before anything is observed. The service pass falls through to `decideDatabasePlan` and makes an empty CloudNativePG database for every managed project. Once that cluster is there the project pass reports `backend: cluster` (`ProjectReconciler.scala:323`), and `backendOf` believes the reported backend first, so putting the provider back does not undo it. FR-001 says a database stays where it was made "whichever way the setting is changed", and the new entry in `.claude/rules/kubernetes.md` names this failure as the one being prevented. `ManagedDatabaseRenderingSuite:415` covers the backend turning back, but only with the provider still named.
  Suggestion: read `status.database.backend` and the project's `database` requests whether or not `settings.cloud` is set. When they say managed and there is no provider, hold the service with a `Failed` plan naming `ANKKA_CLOUD_PROVIDER`, render nothing of CNPG's, and keep the reported backend. Test both passes with `cloud = None`. `RenderingUnchangedSuite` should still pass, since an installation that never had a provider has neither record.
  Resolved: both passes observe whether or not a provider is named; a managed project is held, naming `ANKKA_CLOUD_PROVIDER`, and its report kept, 6ba5149.

- `operator/src/main/scala/ankka/operator/ManagedRecovery.scala:135` — issue (blocking): once a restore is `Verified`, nothing asks for its host again. This branch renders only the databases, and the service pass renders a host request only for the first line (`ServiceReconciler.scala:268`). After a switch the restore is the live database, and an owner who then asks for replicas or a longer retention window is answered `200` and nothing is applied. The same holds for `databaseSharedReplicas` and the retention floor after the shared host is switched. The in-cluster path does keep this current: 041's `restores` renders the cluster from `spec.database` on every pass. This breaks FR-021, FR-023 and FR-028 for exactly the projects that have recovered. The status hides it: `ManagedBackups.database` always describes `ankka-db` (`ProjectReconciler.scala:175`, `ManagedBackups.scala:85`), the host the services left, while `data-model.md` says `cluster` is the line the project database is on.
  Suggestion: go on emitting the restore's `EnsureCloudResource` while it is `InUse`, through `like` as now, and take the database status from the line in use. `ManagedRecoverySuite`'s "checked restore's databases" case pins the present behaviour for a verified restore; add one for `InUse` with changed replicas and retention.
  Resolved: a restore in use is asked the project's replicas and retention each pass, and the project's status is of the host every service is on, 6ba5149.

- `Description` — issue (blocking): there is no `attack-review` report. `REVIEW.md` (Security) requires one on the pull request for a change that adds endpoints, a credential or caller-supplied values, and calls a missing one "Request changes". This change adds five routes, a password credential and a host shared by tenants, and `tasks.md` has no task for it. No pull request exists yet, so this is due when it opens, not evidence of something skipped.
  Suggestion: run `attack-review` with `.claude/attack-playbook.md`, put its report on the pull request with an answer to each finding, and add the name-collision question to the playbook if it is not there.
  Resolved: `attack-review` was run on 8e399ab with the playbook; its report and an answer to each finding are on the pull request, and the playbook gains ANKKA-8 to ANKKA-10.

## Should fix

- `controlplane/src/main/scala/ankka/controlplane/api/InstallationDatabaseEndpoint.scala:58` — issue (non-blocking): a project whose status cannot be read is dropped without a word. `reported` turns any failure into `None` and `onSharedHost` filters it out, so a failed read during a switch leaves that project on the host being abandoned, in neither `switched` nor `notSwitched`. During a restore it gets no entry, and a later switch tells the administrator its "first database was made after the restore was asked for", which is false. The contract promises "those not, with why". Suggestion: let a read failure fail the request before anything is recorded, for `restores` and `switch` both. `ProjectEndpoint.hostFacts` has the same shape: a failed read there makes a provisioned project look unprovisioned, and the "cannot be moved" refusal is skipped.
  Resolved: an unreadable status is a `503` naming the project for a restore, a switch and a project's database setting, and nothing is moved, fc416fa.

- `controlplane/src/main/scala/ankka/controlplane/api/InstallationDatabaseEndpoint.scala:233` — issue (non-blocking): one project's failed check stops the recovery of every project. The view is `Failed` when any project's is, and line 142 then refuses the switch. A `Failed` restore is final, so a project that always fails (too many databases for the report, for one) blocks every restore of the shared host. Suggestion: allow the switch when at least one project is verified, and name the failed ones in `notSwitched`, which the response already has room for.
  Resolved: the restore is `Verified` when some project's is, and a failed one is named in `notSwitched` and stays, fc416fa.

- `docs/operate/recovery.md:156` — issue (non-blocking): after the shared host is switched, a project's first database is still made on the host everyone left. It is documented, but the platform can then no longer restore that project: `POST /installation/database/restores` restores `record.line`, the line the others are on, where the new project has no database. The sentence before it tells the administrator to delete the old host "once nothing names it", and new projects go on naming it. Suggestion: place new databases on the shared host's current line, or refuse or hold first databases on an abandoned shared host. If it stays, `docs/reference/limitations.md` must say that such a project cannot be restored.
  Resolved: the limitations page and the recovery page say that such a project is not restored and what to do instead, 8e399ab.

- `operator/src/main/scala/ankka/operator/Rendering.scala:303`, `operator/src/main/scala/ankka/operator/ServiceReconciler.scala:136` — issue (non-blocking): a service that is already running is held and reported by the state of its host's latest request. Any change of replicas or retention raises the request's generation, so until the provider answers every service on the host says "waiting for its database host" and takes no new descriptor, pause or resume; on the shared host that is the whole installation. If the provider refuses the change, they are all reported `Failed` while serving normally, until somebody changes it back. Suggestion: once a service has a login in place, use the host's last outputs (`ManagedBackups.facts` already reads them that way) and report the refused change on the project's status only.
  Resolved: a service with its login is served by the host's last outputs while a change is applied or refused, which the provider contract now keeps, 6ba5149.

- `operator/src/main/scala/ankka/operator/ManagedDatabases.scala:407` — issue (non-blocking): a service on its first line reads `ANKKA_DB_HOST` and `ANKKA_DB_PORT` from `<service>-db`, which is created once and never overwritten. The contract lets a provider write a host's outputs again, and `changesForServices` wakes every service when `host` changes, but that pass changes nothing the pod reads. The authority ConfigMap does follow. Suggestion: render both as literals on every line, as a switched service already has them, or say in `contracts/provider.md` that `host` and `port` never change once reported, and answer a change with a failure.
  Resolved: the provider contract says `host` and `port` never change once reported.

- `controlplane/src/test/scala/ankka/controlplane/ManagedDatabaseSteps.scala:2357` — issue (non-blocking): the step "the audit of the installation and the audit of each project record who switched" reads `services history`, and no project history records the switch. FR-027 says it MUST be recorded in each project's. The scenario passes while what it says is false. Suggestion: record it on the project, or change FR-027, the contract and the scenario to say each service's.
  Resolved: each project switched records `database-switched` in its history, and the step reads it, fc416fa.

## Nits

- `operator/src/main/scala/ankka/operator/Executor.scala:98` — nitpick (non-blocking): the new methods were put between `observeCloudResource` and its doc comment, which now sits above `observeCloudResources`. Move it back.
  Resolved: moved back, 6ba5149.
- `operator/src/main/scala/ankka/operator/CloudRequests.scala:135` — nitpick (non-blocking): a provider must report `serverName` and nothing reads it. Add it to `optionalOutputs`, or say in the contract that it is for a person.
  Left: nit; it is for a person comparing a certificate, and the contract says when it is empty.

## Questions

- `operator/src/main/scala/ankka/operator/ManagedRecovery.scala:386` — question: what clears up after a scheduled rehearsal? Each leaves two `CloudResource`s, a ConfigMap and a login Secret, and the operator may delete none of them. A daily schedule adds about 1,400 objects a year, and `observeCloudResources` lists the project namespace's requests on every service pass. A stated bound, or an owner that expires, would settle it.
  Answered: nothing does, because neither process may delete them; the limitations page now says what stays and how much, 8e399ab.
- `operator/src/main/scala/ankka/operator/ManagedRecovery.scala:243` — question: is a restore meant to fail for good if the operator is away for more than an hour after asking for the verify login? The request keeps its first `expiresAt`, the Job is gone after its own hour, and a new Job would run with an ended login. Asking again with a later expiry when none has been read would avoid making a second billed host.
  Answered: yes. The login ends when it says whatever becomes of the operator, so such a restore fails saying it could not be read, and is asked for again.

## Praise

- `models/cloud/database-credential.qnt:1` — praise: the model found a real fault before the code was written (a login named by its generation alone breaks the one in the Secret after a restart), and the faulty arrangement is kept as a `violates` instance, so the check is shown to be able to fail.
- `operator/src/main/scala/ankka/operator/CloudRequests.scala:191` — praise: only `HostPurpose.Rehearsal` has a removal, so the operator cannot express a request to remove any other host.
- `operator/src/main/scala/ankka/operator/ManagedBackups.scala:29` — praise: a report older than fifteen minutes becomes a failure, so a provider that died after saying "on" does not leave a project shown as backed up.
- `docs/reference/limitations.md` — praise: it names the password, the network, `verify-ca`, and that only a stand-in has proved the backend.

## Checks applied

**General groups:** correctness, design and scope, error handling, concurrency and state, security, data and compatibility, performance, tests, observability, API, documentation, commit hygiene. Dependencies skipped: none added. No DDL in the change.
**Languages:** `pr-review-scala` (types, errors, serialization, tests, API), `pr-review-typescript` (types, nullability, tests) for the console. Python: the shard table in `.github/cluster-suites.py` only, read without its skill.
**Project rules:** `CLAUDE.md`, `REVIEW.md`, `.claude/rules/testing.md`, the new section of `.claude/rules/kubernetes.md`, the opening of `.claude/attack-playbook.md`, the pull request template.
**Documentation in every language:** no finding. The change adds no SDK surface: a descriptor and a service's code are the same on both backends, the changed pages declare no `languages`, and the only new samples are CLI commands. The limitations page has the differences SC-010 asks for; the one missing is under Should fix.
**Models:** a plan with a model check, marked regions, and digests that match.
**Enforced by tooling, not reviewed:** formatting, unused code and warnings (`-Werror`), header style of commits.
**Run here:** `docs check` (118 pages, no problems); `.github/features-check.sh` (0 findings); `models/check.py` (3 models, 0 problems); `.github/ci-coverage.py` (every file claimed); the collision search.
**Not run:** any sbt suite, container or k3s suite, by instruction. Every code finding but the collision is from reading. T072, the full cluster run, is still open, and SC-009's half against a real account waits on `ankka-gcp`.

## Second round

**Verdict:** Approve with comments. Nothing blocks the merge. The first three under Should fix are expected before it: two are statements the contract and the docs make that do not hold, the third is a half-finished switch reported as none.
**What it does:** Answers the first review and the attack review: a 130-bit digest in every database name, a managed project held when its provider is taken away, a restore in use kept as any host is, a shared switch that survives one project's failure, a stricter provider contract, and one hand-asked rehearsal a day for a member.
**Should it exist:** yes, because each change answers a recorded finding or a decision in `spec.md`'s Clarifications.
**Read:** In full: the range's diff of `operator`, `crd`, `controlplane`, `controlplane-api`, `models`, `docs`, `.claude` and the specs, tests included. Opened outside it: `ManagedRecovery.restore`, `ManagedDatabases.pass`, `ProjectReconciler.managed`, `DatabaseHostRules`, the database and switch routes, `SharedHostEntity`, `ServiceEntity.switchDatabase`, the operator's grant, the scripted provider's sweep. Skimmed: `marketplace/` and `ankka.g8/` (rendered), the lock files (#29, already on `main`).
**Size:** 43 hand-written files, +1,114 -203. Large for one review; it is a list of separate answers and needs no split.

### The first round's resolutions

| Finding | Holds? |
|---|---|
| The name's digest | Yes. 130 bits, always there, behind `__`, 55 characters at most. |
| A managed project with no provider | Yes. Both passes observe first; the operator's grant to list requests does not depend on a provider, and a missing type reads as none. |
| A restore in use is not asked for again | Yes, for a project's own host and for the shared one. Class and location stay as made. |
| No attack review | Yes for the report. "Are on the pull request" is not true until there is one; the report and the six answers are due when it opens. |
| A status that cannot be read | In part. The first read refuses; later reads in the same switch, and one case in `ProjectEndpoint`, do not behave (Should fix 3 and 4). |
| One project's failure stops every switch | Yes. |
| A first database after the shared switch | Yes, as a stated limit. |
| A running service held by its host's change | Yes. The provider contract now keeps the outputs in `Waiting` and `Failed`. |
| `host` and `port` never change | Yes, by contract. |
| The switch in the project's history | Yes. The step now reads the project's own history. |
| The misplaced doc comment; `serverName` | Yes; left, with a reason that stands. |
| Both questions | Answered. |

### The attack review's six findings

| Finding | Answered? |
|---|---|
| 1. A name that is already a role | Yes. No name is wholly a member's, and an unmarked role is refused. One nit below on a database with no role. |
| 2. One tenant uses up or blocks the host | In part. `template0` and the closed `template1` and `postgres` answer the blocking half. The connection limit does not bind the tenant it is for (Should fix 1). |
| 3. Objects planted in `template1` | Yes: Postgres 15 or newer, `template0`, and no connection to `template1`. |
| 4. Issuing again does not shut out the old holder | (a) sessions: yes. (c) a second issue: yes, and modelled. (b) grants the login made: no, and nothing says so (Should fix 2). |
| 5. A copy brings ended logins back | Yes. They end before the host is first `Ready`, so a failed check and a rehearsal are covered. |
| 6. A member's rehearsals are billed | Yes, as the person decided. The schedule's own are told apart by having no requester, and are dropped from the kept list before one asked by hand is. |

### Should fix

1. `specs/071-managed-databases/contracts/provider.md:40`, `docs/platform/cloud-provider.md:259`, `docs/reference/limitations.md:115`, `operator/src/test/scala/ankka/operator/cloud/PostgresInCluster.scala:260` — issue (non-blocking): the connection limit is one the service can lift. It is set on the database, and every login acts as the database's owner; Postgres lets a database's owner change it, so `ALTER DATABASE "<name>" CONNECTION LIMIT -1` from the service's own session undoes it. The docs say it is there "so that one service cannot take all the host has". It stops an accident and not the tenant of the attack review's finding 2. From Postgres's documented ownership rule, not run here.
   Suggestion: also ask for a limit on each login (`CREATE ROLE … CONNECTION LIMIT n`), which Postgres counts against the role that logged in, whatever `SET role` says, and which a service's login has no right to change. Have `ScriptedDatabasesClusterSuite` run the `ALTER DATABASE` as the service and show that the limit still holds; today it only reads `datconnlimit`.
   Resolved: each login has a limit too, which the suite shows a service cannot lift; the contract and the provider page ask for it.

2. `specs/071-managed-databases/contracts/provider.md:61`, `docs/platform/databases.md:212`, `.claude/attack-playbook.md:150` — issue (non-blocking): part (b) of the attack review's finding 4 has no answer. A leaked login acts as the owner, so it can run `GRANT CONNECT ON DATABASE … TO PUBLIC` and grant on the tables; issuing again takes neither back, and on the shared host another tenant's login can then read the data. The clarification, the contract, the limitations page and `research.md` do not mention it. The proposed playbook question said "ends the sessions it opened and the grants it made"; the committed one has lost the second half without a word. `REVIEW.md` asks for an answer to every finding.
   Suggestion: have a raised generation revoke `CONNECT` on the database from `PUBLIC` and from every role but the owner and its logins, which closes the way in whatever was granted inside. Otherwise say in `databases.md` and on the limitations page that a holder's grants outlive the login. Restore the playbook's words either way.
   Resolved: `databases.md` and the limitations page say that issuing again undoes nothing its holder did, and what to look for; the playbook asks it again.

3. `controlplane/src/main/scala/ankka/controlplane/api/InstallationDatabaseEndpoint.scala:187`, `:213`, `:124` — issue (non-blocking): a `503` can come after something was moved. `reported` now throws, and `provisionedServices` calls it again for each project inside the loop that switches, and again after `SharedHostEntity.switched` is recorded; a restore calls it in `find(name)` after the restore is recorded. One failed read there leaves some projects switched, or the whole switch without the projects' history, and answers "ask again". `docs/reference/control-plane-api.md:1073` promises "nothing is moved". Asking again finishes the moves, but after line 213 the record's line is already the new one, so each project's history would say it was switched from the restore to the restore; a repeated restore meets "in progress". The new test fails the first read only.
   Suggestion: read every project's status once, before anything is written, and pass those statuses to `provisionedServices` and `view`. Test it with a reader that fails from its second read of a project.
   Resolved: every status is read once, before anything is written; a reader that answers once only is a test.

4. `controlplane/src/main/scala/ankka/controlplane/api/ProjectEndpoint.scala:517` — issue (non-blocking) (if-minor): the refusal is skipped when the installation's backend has been turned back to `cluster`. Projects already managed stay managed (FR-001), but `databases.managed` is then false, so an unreadable status is read as a project in the cluster. A member's `PUT …/database` in that moment passes `DatabaseHostRules` as unmanaged and records replicas or a longer retention, which are an owner's to ask and are billed.
   Suggestion: refuse on an unreadable status whatever the setting says, as `ServiceEndpoint.scala:236` now does, or at least wherever a cloud provider is named.
   Resolved: refused wherever a cloud provider is named, whatever the backend setting says.

5. `features/databases-managed/rehearsals.feature:2` — issue (non-blocking) (if-minor): the living features do not say the new rule. FR-030 gained a MUST, a member's second rehearsal in 24 hours is refused, and the feature still opens "Any member rehearses a restore" with no scenario for it. `.claude/rules/testing.md` says every spec's acceptance scenarios live in the living features. `ProjectDatabaseSettingsSuite` does hold the behaviour.
   Suggestion: add one scenario for the member refused and the owner not, named from `spec.md`.
   Resolved: a scenario in `rehearsals.feature`, named from `spec.md`, run over the routes by `ProjectDatabaseSettingsSuite`.

### Nits

- `operator/src/test/scala/ankka/operator/cloud/ScriptedDatabases.scala:397` — nitpick (non-blocking): the stand-in checks only the role. A database that is there with no role of the name is answered `Recovered`, where the contract says `Failed`. The digest makes it unlikely; checking the database's owner would make the reference match its contract.
   Resolved: a database with no role of its name is refused.
- `specs/071-managed-databases/contracts/provider.md:21` — nitpick (non-blocking): "every login the copy carried", read literally, includes the provider's own administrator and the cloud's. The stand-in leaves out superusers; say "every login made for a service or a verification".
   Resolved: the contract says which logins.

### Questions

- `Description` — question: what is the answer to the attack review's note that any member chooses a project's location, and so where an owner's billed host is made for good? The other notes were fixed or documented; this one is in neither the spec nor the limitations page. It is a note and not one of the six; one line in the pull request would settle it.
   Answered: it stays any member's, as it is for buckets, and the pull request says so for the person who reads it.

### Praise

- `models/cloud/database-credential.qnt` — praise: the fix for a second issue inside the grace was modelled with both tempting shortcuts as instances that fail, and one of them shows how the obvious fix would cut off running instances.
- `operator/src/main/scala/ankka/operator/ManagedRecovery.scala:143` — praise: a restore in use takes its `fromHost` from the request already there, so keeping it current cannot ask for it to be made from something else.

### Checks applied

**General groups:** correctness, design, error handling, concurrency, security, data and compatibility (the new event's fields default), tests, observability, API, documentation, commit hygiene. Performance: an installation with no provider now makes up to three more API reads in a service's pass, which is the cost of the fix. Dependencies: only `main`'s own bump.
**Languages:** `pr-review-scala`. No hand-written TypeScript changed.
**Project rules:** `CLAUDE.md`, `REVIEW.md`, `.claude/rules/models.md`, parts of `testing.md` and `kubernetes.md`, the playbook.
**Documentation in every language:** no finding. No SDK surface changed, so there is no sample to show in seven languages; the changed pages describe the operator, the provider and the HTTP API, and the rendered skills changed with them.
**Models:** the two digests that moved are explained in `research.md`, and the model changed with them; no `violates` instance was removed or weakened.
**Run here:** `models/check.py` (3 models, 0 problems), `.github/features-check.sh` (0 findings), `docs check` (118 pages, no problems), `.github/ci-coverage.py` (every file claimed).
**Not run:** sbt, containers and k3s, by instruction. Findings are from reading. T072 is open until the cluster run in CI ends.
