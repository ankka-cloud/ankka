# Quickstart: seeing managed databases work

Details are in [contracts/](contracts/) and [data-model.md](data-model.md); this page is what to run.

## 1. Offline: the requests, the settings, the refusals

```bash
sbt 'crd/testOnly *CloudResourceCodecSuite *DatabasesSuite'
sbt 'operator/testOnly *CloudRequestsSuite *ManagedDatabasesSuite *ManagedDatabaseRenderingSuite *SettingsSuite *RenderingUnchangedSuite *RenderingGoldenSuite *ScriptedCloudProviderSuite'
sbt 'controlPlane/testOnly *ProjectDatabaseSettingsSuite *CloudProviderNeededSuite'
sbt 'cli/testOnly *DatabaseCommandSuite'
```

Expected: nine kinds, each with only its contract's keys; a `Rehearsal` purpose is the only one that
renders `remove`; an installation with no cloud provider renders what it rendered before.

## 2. The model

```bash
just models
```

Expected: `models/cloud/database-credential.qnt` holds its four invariants.

## 3. On k3s, against the scripted cloud provider

```bash
caffeinate -i sbt 'set controlPlane / Test / logBuffered := false' 'controlPlane/testOnly *ManagedDatabaseClusterFeatures'
caffeinate -i sbt 'controlPlane/testOnly *ManagedDatabaseClusterFeatures' -Dankka.features.only=restoring.feature
```

Expected: every scenario of `features/databases-managed/` but the one named `ranElsewhere`; the
scripted provider's removals by purpose are `rehearsal: n`, every other purpose zero; `reached` zero.

## 4. The living features and the docs

```bash
just features
just docs-reference && just docs
```

## 5. By hand, on kind

Set `databaseBackend: managed` and `cloudProvider: gcp` in the local overlay's
`platform-configmap.yaml`, then `just deploy` and apply the shopping cart:

```bash
kubectl get cloudresources -A        # platform.database-host, cart-database, cart-database-credential; no status
ankka services get cart -p shop      # database: waiting … then: no cloud provider for gcp has answered
```

Nothing answers on kind: that is the absent feature, seen by hand.

## 6. Against Cloud SQL

From `ankka-gcp`, once it implements the three kinds:

```bash
ANKKA_CLOUD_PROVIDER=gcp ANKKA_CLOUD_ACCOUNT=… ANKKA_CLOUD_LOCATION=… \
  sbt -Dankka.cloud.external=$HOME/.kube/gke.yaml 'controlPlane/testOnly *ManagedDatabaseClusterFeatures'
```

This repository does not run it green.
