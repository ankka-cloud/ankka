# Tasks: Managed Databases — A Project Database the Cloud Provider Makes

**Input**: Design documents from `/specs/071-managed-databases/`

**Prerequisites**: [plan.md](./plan.md), [spec.md](./spec.md), [research.md](./research.md),
[data-model.md](./data-model.md), [contracts/](./contracts/), [quickstart.md](./quickstart.md)

**Tests**: included, and first. Each acceptance scenario ends as a test that fails without the
feature; research's *Verify first, gathered* list turns each assumed fact into a case before code
relies on it. The scenarios are in `features/databases-managed/`; R16 says where each is run. A
"case" is a `test(...)` in the named suite, named for the scenario or the rule it holds.

## Format: `[ID] [P?] [Story] Description`

- **[P]**: can run in parallel — different files, no dependency on an incomplete task
- **[Story]**: US1 (a service gets a managed database), US2 (a credential reaches one database),
  US3 (a host of a project's own), US4 (backups are seen), US5 (restore and switch, a project's own
  host and the shared one), US6 (replicas), US7 (rehearsal and the one removal)

Paths are repository-relative. Abbreviations: `CRD`/`CRDT` = `crd/src/{main,test}/scala/ankka/crd`;
`CORE`/`CORET` = `modules/core/src/{main,test}/scala/ankka/core`; `API`/`APIT` =
`controlplane-api/src/{main,test}/scala/ankka/controlplane/api`; `CP`/`CPT` =
`controlplane/src/{main,test}/scala/ankka/controlplane`; `OP`/`OPT` =
`operator/src/{main,test}/scala/ankka/operator`; `CLI`/`CLIT` = `cli/src/{main,test}/scala/ankka/cli`;
`KUST` = `kustomization`; `DOCS` = `docs`; `FEAT` = `features/databases-managed`. "R*n*" is a section
of `research.md`; a contract is named by its file under `contracts/`.

Work in the worktree of branch `071-managed-databases`. Every `sbt` command takes
`-Dankka.cluster.tests=off` unless the task names a k3s suite; a k3s suite is run on demand with
`gh workflow run cluster --ref 071-managed-databases -f suite=<Name>`, or locally under
`caffeinate -i`. sbt's project ids are `crd`, `core`, `controlPlaneApi`, `controlPlane`,
`operator`, `cli`.

---

## Phase 1: Setup — the words, the names, the settings

- [X] T001 [P] In `CORE/PlatformVariables.scala` add the five `ANKKA_DATABASE_*` names of R2 and put them in `PlatformOnly`; cases in `CORET/PlatformVariablesSuite.scala` that a descriptor setting one is refused and that `PlatformDeclarationSuite` still finds one copy
- [ ] T002 [P] In `CRD/CloudResource.scala` add `database-host`, `database`, `database-credential` to `CloudKinds.all` and `Removed` to `CloudKinds.phases`; the same two `enum`s in `KUST/components/crd/cloudresource.yaml`; cases in `CRDT/CloudResourceCodecSuite.scala` and `OPT/CrdSchemaSuite.scala` that the Scala set and the YAML enum are equal (R1)
- [ ] T003 [P] Create `CRD/Databases.scala`: `name(project, service)` and every request, Secret and ConfigMap name of R5, per line; `CRDT/DatabasesSuite.scala` with cases for 63-byte safety, `-` to `_`, two projects' services of one name differing, and a digest suffix when cut
- [ ] T004 [P] In `CRD/AnkkaProject.scala` add `host`, `hostClass` to `ProjectDatabaseSpec` and `backend`, `host`, `replicasAsked` to `ProjectDatabaseStatus` (every `Option[Long]`/`Option[Int]` with `contentAs`); in `CRD/AnkkaService.scala` add `databaseCredentialGeneration` and `DatabaseStatus.managed`; the schemas in `KUST/components/crd/ankkaproject.yaml` and `ankkaservice.yaml`; codec round-trip cases
- [ ] T005 [P] Reserve the Secret name forms `<x>-db-login` and `<x>-db-login-r<digits>` in the platform's reserved names (`ProjectSecrets`) with cases in `ReservedSecretNamesSuite` that a `secretKeyRef` to either is refused
- [ ] T006 Add the five ConfigMap keys of R2 to `KUST/overlays/{local,cloud}/platform-configmap.yaml` with their shipped values, and the env that copies each to the operator and the control plane in `KUST/components/operator/operator.yaml` and `KUST/components/controlplane/deployment.yaml`; a case in `CPT/RemoteOverlaySuite.scala` that both processes are given all five

---

## Phase 2: Foundational — settings, the request renderers, the decision, the scripted provider

**⚠️ Blocks every story.**

- [ ] T007 Write `models/cloud/database-credential.qnt` (R17): the operator, the provider with a restart between any two steps, a service's instances, one database, credential generations, a rehearsal and a non-rehearsal host; the four invariants; register it for `just models`. Run it; record in research under *Verified during implementation* any order it found
- [ ] T008 [P] `OPT/SettingsSuite.scala`: red cases for `ManagedDatabaseSettings` — defaults; each bad value refused naming its setting; `managed` with no cloud provider refused; retention and rehearsal time to live read with no backup target
- [ ] T009 In `OP/Settings.scala` add `ManagedDatabaseSettings` and its reading and refusals until T008 is green (contracts/operator.md, Settings)
- [ ] T010 [P] `OPT/CloudRequestsSuite.scala`: red cases — each of the three kinds renders exactly its contract's parameter keys (contracts/cloud-resource.md); `location` verbatim; `HostPurpose.Rehearsal` alone renders `expiresAt` and `remove`; names and owners by data-model.md; `database-credential` generation is `databaseCredentialGeneration + 1`; extend the "no cloud request is in a cloud's own words" outline case to nine kinds
- [ ] T011 In `OP/CloudRequests.scala` add the `Keys` tables for the three kinds, `HostPurpose`, `databaseHost`, `database`, `databaseCredential` until T010 is green
- [ ] T012 [P] `OPT/ManagedDatabasesSuite.scala`: red cases for `backendOf` and `hostOf` in every order of R3 (status; a CNPG cluster exists; a database request exists; the setting), including the setting changed both ways after a database exists
- [ ] T013 [P] The same suite: red cases for `decide`, one per row of data-model.md's table "A service's database on a managed line", plus the location refusal of R4, "recovered" from the database request's fulfilment, and a provider's `kind database is not implemented by <version>` carried word for word (FR-004)
- [ ] T014 Create `OP/ManagedDatabases.scala`: `backendOf`, `hostOf`, `decide` (inside `// model:start` … `// model:end`) until T012 and T013 are green
- [ ] T015 [P] `OPT/cloud/ScriptedDatabases.scala`, mode `MadeUp`: hosts, databases and logins as records; outputs by contracts/provider.md; backup facts scriptable; removals counted by purpose; cases in `OPT/ScriptedCloudProviderSuite.scala` for each kind's fulfilment, the 409 table, a raised generation, the grace derived from `credentialReportedAt` across a simulated restart, the refusal to remove any purpose but rehearsal, and `Failed` for an unknown class
- [ ] T016 Extend `OPT/cloud/ScriptedFulfilment.scala` to dispatch the three kinds to `ScriptedDatabases` and to write `Removed`, until T015's cases are green
- [ ] T017 `ScriptedDatabases` mode `InCluster` (R15): a Postgres Deployment and Service per host in `scripted-cloud` made with the suite's administrator client, a suite authority and server certificate, SQL over `pods/exec`, the login-role-per-generation arrangement of R7, `mark(host)` and restore to a mark, a primary lost on request. Add verify-first cases 3 and 4 of research here (the owner of what a session creates under `SET role`; a 6 kB PEM in an output)
- [ ] T018 Create `CPT/ManagedDatabaseClusterFeatures.scala` (`GherkinSuite("../features/databases-managed")`, `LogCapturing`, external mode as `CloudProviderClusterFeatures`) and `CPT/ManagedDatabaseSteps.scala` with every step of the seven files pending, `ranElsewhere` naming the network scenario; `lazy val` for anything those maps read. Confirm `.github/cluster-suites.py` lists it, and add its `SHARDS` entry, one job per feature file

**Checkpoint**: nine kinds render, the decision is pure and tested, the scripted provider answers offline and in a cluster, the suite compiles with every step pending.

---

## Phase 3: User Story 1 — a service gets a managed database its existing code can use (P1) 🎯 MVP

**Independent test**: quickstart 3 with `-Dankka.features.only=provisioning.feature`.

- [ ] T019 [P] [US1] `OPT/ManagedDatabaseRenderingSuite.scala`: red cases — a service on a managed project renders the shared host request (once, from the platform's pass), its `database` and `database-credential` requests, the `<service>-db` Secret with host, port and name from the fulfilment, the authority ConfigMap, and a pod whose platform containers and schema step have the environment of contracts/operator.md (The pod) and no database client certificate
- [ ] T020 [P] [US1] `OPT/RenderingUnchangedSuite.scala` and `RenderingGoldenSuite`: cases that an installation with backend `cluster`, and one with no cloud provider, render byte for byte what they rendered before; and that a project with a CNPG cluster on a `managed` installation renders the CNPG path unchanged
- [ ] T021 [US1] In `OP/ProjectReconciler.scala` (and the platform's pass that runs before any project's — verify-first 5): render `platform.database-host` when a project on the shared host needs its first database
- [ ] T022 [US1] In `OP/Rendering.scala` add the managed branch beside `databaseActions`, entered by `ManagedDatabases.backendOf`: the two requests, the `-db` Secret, the authority ConfigMap, `ankka-schema`; the pod's env and volumes; `OP/SchemaInit.scala` taking the login Secret and authority for a managed line. T019 and T020 green
- [ ] T023 [US1] In `OP/ServiceReconciler.scala` route `decideDatabasePlan` through `ManagedDatabases.decide` for a managed project; report `managed`, the phases and "waiting for its database host: <detail>" on `AnkkaService.status.database`; set `AnkkaProject.status.database.backend` and `host` at the first provisioning and never after
- [ ] T024 [US1] `API`: `ServiceStatus`'s database line gains `managed`; `CLI` `services get` prints `provisioned (managed)`, `recovered existing data (managed)` and the host wait; cases in `CLIT` and the control plane's status view suite
- [ ] T025 [US1] Implement the steps of `FEAT/provisioning.feature` in `ManagedDatabaseSteps` and run the file on k3s until all eight scenarios are green (the cart with an unchanged descriptor; restart; a second service; apply again; delete and apply again; the wait said within 1 minute; a CNPG project stays; a supplied database asks nothing)
- [ ] T026 [US1] `absent.feature`'s new row and the nine-kind text of `kinds.feature` and `providers.feature`: `APIT/CloudProviderNeededSuite.scala` case for "a database host of its own"; `CloudProviderClusterFeatures`' `ranElsewhere` and step text updated so that suite still names every scenario

**Checkpoint**: MVP. A managed installation deploys an unchanged service on the shared host.

---

## Phase 4: User Story 2 — a credential reaches one database, and the operator touches no cloud (P1)

**Independent test**: `-Dankka.features.only=credential.feature`.

- [ ] T027 [P] [US2] `OPT/OperatorClusterSuite.scala` case: with the operator's and the provider's minted tokens, `get` of `<service>-db-login` is 403 for both; the operator's ClusterRole YAML is byte for byte what it was
- [ ] T028 [P] [US2] `CPT/ServiceDatabaseCredentialSuite.scala` (offline, `AnkkaTestKit`): red cases for `POST …/database/credential` — a member raises the generation; refused on an in-cluster provisioned database and on a supplied one, each with its reason
- [ ] T029 [US2] `API`, `CP/api/ServiceEndpoint.scala`, the `Service` entity and `CP/deploy/ServiceProjection.scala`: `databaseCredentialGeneration` and the route, until T028 is green; the additive event field keeps old journals readable (a case that an event without it reads as 0)
- [ ] T030 [US2] `OP/ManagedDatabases.scala` and `Rendering`: the pod template's annotation with the credential generation in place, so a new generation restarts the service only once the fulfilment reports it; a case in `ManagedDatabaseRenderingSuite` for each side of that
- [ ] T031 [P] [US2] `CLI`: `ankka services database reissue <service> -p <project>` and the client call; `CLIT/DatabaseCommandSuite.scala`; the MCP tool `reissue_database_credential` beside `reissue_storage_credential` with its suite
- [ ] T032 [US2] Implement the steps of `FEAT/credential.feature` and run it on k3s until green: the refusal outline (same project, another project, one host); the certificate checked before the credential is sent; a certificate that does not verify; neither process reads the Secret; issued again with the old login refused after the grace (grace set to 20s as `CloudProviderClusterFeatures` does); the operator holds no cloud client (the image's classpath is read); the timers of two services on one host
- [ ] T033 [US2] Mark the mirrored code and confirm `just models` passes with the markers in place (R17)

---

## Phase 5: User Story 3 — a project asks for a database host of its own (P1)

**Independent test**: `-Dankka.features.only=hosts.feature`, and `ProjectDatabaseSettingsSuite`.

- [ ] T034 [P] [US3] `CPT/ProjectDatabaseSettingsSuite.scala` (offline): one red case per row of contracts/control-plane.md's refusal table, in its order, plus: `rehearsalSchedule` refused on the shared host; an owner sets `host: own` and a class before any database; `GET` reports `backend` and `hostInUse`
- [ ] T035 [US3] `API/backups.scala` (`ProjectDatabase` + `host`, `hostClass`, `backend`, `hostInUse`), `CP/api/ProjectEndpoint.scala` (the refusals, calling `CloudProviderNeeded.problem`; verify-first 7), the `Project` entity's additive fields and `ProjectProjection`, until T034 is green
- [ ] T036 [P] [US3] `CLI`: `projects database set --host --class`, `projects database get` printing backend and host, `ankka installation` printing the database line; `API`/`CP` `GET /installation` + `database`; suites
- [ ] T037 [US3] `OP`: render `<project>.database-host` (`purpose: project`, the project's class, location from `bucketLocation`, the wrapping key) and place the project's databases on it; hold a project in a location of its own without `host: own` with the words of R4 on the project's and each waiting service's status; cases in `ManagedDatabaseRenderingSuite`
- [ ] T038 [US3] `AnkkaProject.status.database` and the control plane's `ProjectStatus`: the host named and whether it is shared; the provider's `Failed` detail for a host on the project's status, word for word
- [ ] T039 [US3] Implement the steps of `FEAT/hosts.feature` and run it on k3s until green, including two projects' first services applied at the same moment producing one shared host request, and the wrapping key named on the request and echoed by the fulfilment

---

## Phase 6: User Story 4 — a managed project database is backed up, and a failure is seen (P1)

**Independent test**: `-Dankka.features.only=backups.feature`.

- [ ] T040 [P] [US4] `OPT/ManagedBackupStatusSuite.scala`: red cases mapping a host's outputs onto `LineStatus` and `ProjectDatabaseStatus` (R9): `on`, `failing` with its detail, empty lag, and a `reportedAt` older than 15 minutes becoming `Failing` with "the cloud provider last reported at <time>"
- [ ] T041 [US4] `OP/ProjectReconciler.scala`: read each managed line's host fulfilment into `status.backups.lines[]` and `status.database` until T040 is green; a project on the shared host reports the shared host's facts
- [ ] T042 [US4] `CP/BackupViews.scala` and `ProjectStatus.backedUp`: a managed project is backed up when every line says `on`, whatever `ANKKA_BACKUP_TARGET` is, and the five `ankka.backups.*` gauges are fed from managed lines; no backup bucket request is rendered for a managed project (a rendering case)
- [ ] T043 [US4] Retention: `retentionDays` on the host request is the larger of the floor and the project's; the refusal on the shared host is T034's; a rendering case
- [ ] T044 [US4] Implement the steps of `FEAT/backups.feature` and run it on k3s until green, with the scripted provider made to report a failure and the status and gauge read within the shortened bound

---

## Phase 7: User Story 5 — an owner restores a project with a host of its own and switches a service (P1)

**Independent test**: `-Dankka.features.only=restoring.feature`.

- [ ] T045 [P] [US5] `OPT/ManagedRecoverySuite.scala`: red cases — a `RestoreEntry` renders the `restore` host request with `fromHost` and `moment`; `RestoreStatus` phases from the request and the Job; the verify login request (`access: read`, `expiresAt` an hour on) and the Job's shape; every service's `-database-r<minute>` rendered only once verified; nothing rendered for a project on the shared host
- [ ] T046 [P] [US5] `CPT/ManagedRestoreRefusalSuite.scala` (offline): restore, switch and rehearsal refused on the shared host with both sentences of FR-026; a moment outside the reported window refused with the earliest and latest; a member who is not an owner refused as in 041; a second restore refused while one is in progress
- [ ] T047 [US5] Create `OP/ManagedRecovery.scala`: the restore host, the verify login and Job (image and queries from `SchemaInit` and `DatabaseQueries`; counts read from the pod's termination message — verify-first 2; `ttlSecondsAfterFinished`), the restore's database requests, until T045 is green
- [ ] T048 [US5] `CP/api/ProjectEndpoint.scala` and `ServiceEndpoint.scala`: the refusals of T046
- [ ] T049 [US5] The switch on a managed line (R11): `<service>-database-credential-r<minute>`, the pod's literal host, port and line, the line's login Secret and authority; `decideDatabasePlan` waiting on that line's two requests; switching back; cases in `ManagedDatabaseRenderingSuite`
- [ ] T050 [US5] The scripted provider ends every login a restore's copy carried when it fulfils a `database` request there (contracts/provider.md); a case in `ScriptedCloudProviderSuite`
- [ ] T051 [US5] Hosts kept and listed: `status.clusters` names each host line and when each service left; no removal is asked of a restore or of a host every service left (asserted on the scripted provider's removal counts)
- [ ] T052 [US5] Implement the steps of `FEAT/restoring.feature` over marks and run it on k3s until green; reuse `after-a-restore.feature`'s steps for the message id scenario; confirm 042's replay runs on the first start on the restore (verify-first 6)

- [ ] T053 [P] [US5] `CPT/SharedHostRestoreSuite.scala` (offline, `AnkkaTestKit`): red cases for the three routes of contracts/control-plane.md (The shared host's restore) — a platform administrator restores, the entry is projected onto every project on the shared host and no other; an owner and a member refused; one in progress refuses a second; switch sets `databaseCluster` on every service of those projects and reports a project made after the restore point as not switched; switch back; the installation's and each project's audit (verify-first 8)
- [ ] T054 [US5] `API`, `CP/api` (an `InstallationDatabaseEndpoint` beside the installation's), the installation record and the projections, until T053 is green; `RestoreEntry.shared` in `CRD/AnkkaProject.scala` and its schema
- [ ] T055 [US5] `OP/ManagedRecovery.scala`: a `shared` entry renders `platform.database-host-r<minute>` once for the installation, and per project the verify login, Job and database requests; cases in `ManagedRecoverySuite` that two projects' passes produce one host request
- [ ] T056 [P] [US5] `CLI`: `ankka installation database restore|restores|switch`; `CLIT/DatabaseCommandSuite.scala`
- [ ] T057 [US5] Implement the steps of `FEAT/shared-host.feature` over marks and run it on k3s until green

---

## Phase 8: User Story 6 — replicas (P2)

- [ ] T058 [P] [US6] Rendering cases: `replicas` and `synchronous` on a project's own host request from `spec.database`; on the shared host's from the installation's settings; `replicasAsked` on the status beside what the fulfilment says was made
- [ ] T059 [US6] `OP`: those renders and the status until T058 is green; the owner-only rule and the shared-host refusal are T034's
- [ ] T060 [US6] Implement the steps of `FEAT/replicas.feature` and run it on k3s until green: a lost primary of the scripted host while a loop writes, every acknowledged write present, no instance replaced by a member; "3 were asked for and 1 was made" on the status

---

## Phase 9: User Story 7 — rehearsal, and the one removal (P2)

- [ ] T061 [P] [US7] `ManagedRecoverySuite`: red cases — a `RehearsalEntry` renders the `rehearsal` host request with `expiresAt` = start + the time to live; the verify Job in the rehearsal namespace; `remove: "true"` rendered once the report is kept; `Removed` ends the rehearsal; a scheduled rehearsal renders the same
- [ ] T062 [US7] `OP/ManagedRecovery.scala`: the rehearsal until T061 is green
- [ ] T063 [US7] `ScriptedCloudProviderSuite`: the outline of `rehearsals.feature` as cases — a request written by hand with `remove` on each of `project`, `restore`, `shared` is `Failed` with the contract's detail and removes nothing; an expired rehearsal is removed with no `remove` asked, after a simulated restart
- [ ] T064 [US7] Implement the steps of `FEAT/rehearsals.feature` and run it on k3s until green; the suite's last assertion is the removal counts: `rehearsal` equals the rehearsals run, every other purpose zero

---

## Phase 10: Polish — documentation, the whole, the hand-over

- [ ] T065 [P] `DOCS/platform/databases.md`: the "Managed databases" section of R19; `languages` and samples unchanged (no SDK surface)
- [ ] T066 [P] `DOCS/platform/cloud-provider.md`: nine kinds, the three tables, `Removed`, the kept-current rule, the one removal; front matter's "six" becomes "nine"
- [ ] T067 [P] `DOCS/operate/recovery.md` (the managed procedure and the shared host's restore by a platform administrator, FR-027) and `DOCS/platform/install-gke.md` (the private network prerequisite)
- [ ] T068 [P] `DOCS/reference/limitations.md`: every line of R19's list; `DOCS/reference/configuration.md`: the five variables; `just docs-reference` for the CLI and route pages
- [ ] T069 [P] The `ankka-platform` and `ankka-deploy` skills' `pages:` and text in `tools/docs/skill/`; `just docs-sync`; the console's Database section shows `managed` and the host (`console/`), with its Playwright case
- [ ] T070 `.claude/rules/kubernetes.md`: the traps this build found, dated; `research.md` *Verified during implementation* with each verify-first item's outcome and the measured times of SC-002, SC-004 and SC-006
- [ ] T071 `just features`, `just models`, `sbt scalafmtAll scalafmtSbt`, then `sbt -Dankka.cluster.tests=off buildAll`
- [ ] T072 `gh workflow run cluster --ref 071-managed-databases` (every suite) green: `ManagedDatabaseClusterFeatures`' shards, and unchanged `CloudProviderClusterFeatures`, `ObjectStorageGcsClusterFeatures`, `OperatorClusterSuite`, the 041 suites and `EndToEndClusterSuite`
- [ ] T073 Run `ManagedDatabaseClusterFeatures` once by hand in external mode against kind with `cloudProvider: gcp`, `databaseBackend: managed` and no provider deployed, to prove the mode starts and reports the absence; record the command and outcome in research. Note in the pull request that SC-009's second half waits on `ankka-gcp`

---

## Dependencies

- Phase 1 → Phase 2 → every story. T007 (the model) before T014 and T016.
- US1 before US2, US3, US4. US3 before US5, US6, US7 (they need a host of a project's own). US4 before
  US5 (the refusal of a moment reads the reported window). US5 before US7.
- Within a story: the red cases, then the code, then the feature file on k3s.

## Parallel examples

- Phase 1: T001–T005 together.
- Phase 2: T008, T010, T012, T013, T015 (the red suites) together; then T009, T011, T014, T016.
- After US3: US4 and US6 by two people; US5 then US7 by a third.

## Implementation strategy

MVP is Phases 1 to 3: a managed installation deploys an unchanged service on the shared host. Then
US2 (the credential's containment and re-issue), which is what makes the MVP safe to run. US3 and
US4 make it worth running; US5 to US7 are the parity you asked for and are the larger half. Nothing
here is usable on a real cloud until `ankka-gcp` implements the three kinds; the documentation says
so until SC-009 holds.
