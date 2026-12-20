# Implementation Plan: Managed Databases — A Project Database the Cloud Provider Makes

**Branch**: `071-managed-databases` | **Date**: 2026-12-19 | **Spec**: [spec.md](spec.md)

**Input**: Feature specification from `/specs/071-managed-databases/spec.md`, clarified 2026-12-19.

## Summary

An installation names a database backend. On `managed`, the operator provisions a service's
database by writing three new kinds of cloud request (`database-host`, `database`,
`database-credential`) and reading their fulfilments, as it provisions a bucket on Google Cloud
Storage; it gains no cloud client and no grant. One shared database host serves every project that
asked for none of its own; an owner may ask for a host of the project's own, with a class, before
its first database exists. A service logs in with a login the provider writes once into a Secret
nobody reads back, issued again with the rotation grace. A host's fulfilment is kept current with
the cloud's backup facts and replicas, which the project's status and gauges report through the
shapes feature 041 made. A project with a host of its own restores, switches and rehearses with
041's commands: a restore is a host made from another at a moment, verified by a Job; a rehearsal's
host is the one thing a provider removes. The shared host is restored the same way by a platform
administrator, and every project on it is switched together. The scripted cloud provider fulfils the three kinds with
a real Postgres behind it, and `features/databases-managed/` runs against it on k3s and, from
`ankka-gcp`, against Cloud SQL.

## Technical Context

**Language/Version**: Scala 3 on the JVM, as the rest of the tree. No new library (the operator
still depends on `crd` only and compiles `PlatformVariables` in).

**Primary Dependencies**: `crd` (the kinds, the names, the project's two new fields); the operator
(settings, rendering, observing, deciding); `controlplane-api`, `controlplane`, `cli` and the MCP
server (the project's database settings, the credential's re-issue); kustomize (the ConfigMap keys);
Quint for the model.

**Storage**: the cluster's API server (`CloudResource`s, two Secrets and a ConfigMap per service
line). One additive field on the `Project` and `Service` entities' events for the settings; no DDL.

**Testing**: munit offline suites in `crd`, `operator`, `controlplane-api`, `controlplane`, `cli`;
`RenderingUnchangedSuite` and `RenderingGoldenSuite`; a new k3s `ManagedDatabaseClusterFeatures`
(`GherkinSuite("../features/databases-managed")`), sharded; `just features`; `just models`.

**Target Platform**: Kubernetes; k3s in tests, kind locally, GKE with Cloud SQL through `ankka-gcp`.

**Project Type**: platform (CRD, operator, control plane, CLI, kustomization, docs, a model).

**Performance Goals**: SC-002 (a service ready within 3 minutes on an existing host; the wait said
within 1 minute); SC-004 (a replaced login refused within 5 minutes of the grace passing); SC-006
(a backup failure on the status within 5 minutes of the provider learning of it).

**Constraints**: no cloud client and no product name anywhere in this repository but the docs; the
operator's ClusterRole unchanged; neither process may `get` or `list` a Secret; an installation with
no cloud provider renders byte for byte what it renders today; a project database made in the
cluster is never touched by this feature's code paths; every new test switch forwarded in
`Test / javaOptions`.

**Scale/Scope**: one shared host per installation; per service two requests and one more pair per
restore line; per project with a host of its own one host request and one per restore or rehearsal.
Five settings, three kinds, one phase, two project fields, one service field, one route, one CLI
command, one MCP tool, one suite, one model.

## Constitution Check

*GATE: Must pass before Phase 0 research. Re-check after Phase 1 design.*

`.specify/memory/constitution.md` is the unfilled template. The repository's standing rules
(`CLAUDE.md`, `.claude/rules/kubernetes.md`, `secrets.md`, `control-plane.md`, `testing.md`,
`models.md`) are the gates:

| Gate | Pre-research | Post-design |
|---|---|---|
| Effects inert, one executor | pass: the new requests are `EnsureCloudResource`; the verify Job, the authority ConfigMap and the `-db` Secret are `Action`s | pass |
| The operator depends on `crd` only; platform variables said once | pass | pass: five names in `PlatformVariables`; names in `crd` (R2, R5) |
| No `get` on Secrets for either process; nothing deleted by the operator | pass by design | pass: "recovered" is read from the fulfilment, the login from a Secret the provider creates; the Job ends by `ttlSecondsAfterFinished`; the one removal is the provider's (R12) |
| A wire name is a versioning boundary | n/a | pass: kinds, parameter keys and output keys are declared strings in `CloudRequests.Keys`; `databaseCluster` keeps its name (R11) |
| A new platform Secret name is reserved | n/a | pass: `-db-login` forms in `ProjectSecrets` and `ReservedSecretNamesSuite` (R5) |
| A test switch is forwarded to the forked JVM | n/a | pass: `ankka.cloud.external` already is; no new switch |
| A plan with several parties and delay carries a model | pass: yes (below) | pass: R17 |
| Every acceptance scenario ends as a test that fails without the feature | n/a | pass with one named exception: "a database host has no address outside the installation's network" is `ankka-gcp`'s to prove (R14, R16) |
| Could this check pass while the thing it checks is false? | | restore is to a mark here and is said to be (R15); a provider that stops reporting turns a line `Failing` (R9); removals are counted by purpose, and the suite asserts the count of every other purpose is zero |

## Model check

Yes. The operator, a provider and a service's instances act on one request and one Secret that none
of them can change together, and a pass or a provider's restart can be late or repeated. What must
never happen is stated in R17, and `models/cloud/database-credential.qnt` is written before the
credential path's code.

## Project Structure

### Documentation (this feature)

```text
specs/071-managed-databases/
├── plan.md
├── research.md          # R1–R20, verify-first list
├── data-model.md        # settings, the three requests, names, the project's and service's fields, statuses
├── quickstart.md
├── contracts/
│   ├── cloud-resource.md    # the three kinds, parameters and outputs; the phase `Removed`
│   ├── provider.md          # what a provider must do for them; the one removal; the scripted provider
│   ├── operator.md          # settings, backendOf and hostOf, rendering, deciding, statuses
│   └── control-plane.md     # the settings route, the re-issue route, the shared host's restore, the CLI, the refusals
└── tasks.md
```

### Source Code (repository root)

```text
modules/core/src/main/scala/ankka/core/PlatformVariables.scala   # + five ANKKA_DATABASE_* names
crd/src/main/scala/ankka/crd/
├── CloudResource.scala      # CloudKinds.all + three; phases + Removed
├── Databases.scala          # NEW: name(project, service); request, Secret and ConfigMap names per line
├── AnkkaProject.scala       # ProjectDatabaseSpec + host, hostClass; ProjectDatabaseStatus + backend, host, replicasAsked
└── AnkkaService.scala       # + databaseCredentialGeneration; DatabaseStatus + managed
kustomization/components/crd/{cloudresource,ankkaproject,ankkaservice}.yaml
kustomization/components/{operator,controlplane}/…               # five env defaults from the ConfigMap
kustomization/overlays/{local,cloud}/platform-configmap.yaml     # five keys

operator/src/main/scala/ankka/operator/
├── Settings.scala           # ManagedDatabaseSettings; the start refusals
├── CloudRequests.scala      # Keys for three kinds; databaseHost, database, databaseCredential; HostPurpose
├── ManagedDatabases.scala   # NEW: backendOf, hostOf, decide (the plan), the actions; // model:start
├── ManagedRecovery.scala    # NEW: restore, verify Job, rehearsal, removal asked
├── Rendering.scala          # the managed branch beside databaseActions; pod env and volumes per line
├── ProjectReconciler.scala  # the shared host's pass; a host's facts onto LineStatus and ProjectDatabaseStatus
├── ServiceReconciler.scala  # decideDatabasePlan's managed branch
└── SchemaInit.scala         # the login Secret and authority for a managed line
operator/src/test/scala/ankka/operator/cloud/
├── ScriptedDatabases.scala  # NEW: MadeUp and InCluster
└── ScriptedFulfilment.scala # the three kinds; removal by purpose

controlplane-api/…/backups.scala, …/CloudProviderNeeded.scala    # ProjectDatabase + host, hostClass, backend
controlplane/…/api/ProjectEndpoint.scala                         # PUT database: the refusals of R4
controlplane/…/api/ServiceEndpoint.scala                         # POST …/database/credential
controlplane/…/deploy/ServiceProjection.scala, ProjectProjection # the fields onto the resources
cli/…/Main.scala, ControlPlaneClient.scala                       # projects database set --host --class; services database reissue
controlplane/src/test/…/ManagedDatabaseClusterFeatures.scala     # NEW, with ManagedDatabaseSteps.scala
models/cloud/database-credential.qnt                             # NEW
.github/cluster-suites.py                                        # SHARDS for the new suite
docs/platform/{databases,cloud-provider,install-gke}.md, docs/operate/recovery.md, docs/reference/{configuration,limitations}.md
```

**Structure Decision**: the managed path is beside the CNPG path, never inside it. `Rendering`'s
`databaseActions` is entered only when `ManagedDatabases.backendOf` says `cluster`, and is not
edited; `RenderingUnchangedSuite` holds that.

## Complexity Tracking

| Addition | Why needed | Simpler alternative rejected because |
|---|---|---|
| A phase `Removed` and two rehearsal-only parameters | a rehearsal's host must not stay billed (clarified) | leaving removal to an administrator makes a scheduled rehearsal cost a host a day |
| A verify Job and a read-only login | 041's verification is `psql` in a pod that does not exist here (R10) | counts in the provider put ankka's schema in every provider |
| A login role per credential generation | one role has one password (R7) | changing it in place ends the old login at once, not after the grace |
| Restore to a mark in the scripted provider | a test double has no archive (R15) | no restore scenario would run without a cloud |

## Operational consequences

- A managed installation needs a private path from the cluster to the cloud's database network
  before the first host is asked for; nothing in the platform arranges it.
- A host takes minutes to make. The first service of the first project waits that long once.
- The provider's cloud identity needs power over database hosts, including removal; the contract
  limits what it removes, the cloud's permission does not.
- Rehearsals on managed hosts are billed while they run; any member may start one, as in 041.
