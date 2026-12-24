# Quickstart: proving the feature

Runnable checks, in the order the work lands. Routes and shapes are in [contracts/](contracts/);
where each scenario is run is R21 of [research.md](research.md).

## Prerequisites

Docker; JDK 21 (`sbt -java-home <a JDK 21 home>` on a machine whose default is newer); `uv`,
Node 24, Go and cargo for the SDK runs. Every `sbt` command takes `-Dankka.cluster.tests=off`
unless it names the k3s suite. Long runs under `caffeinate -i`.

## 1. The words agree

```bash
just features          # 0 findings: the features, the glossary and this spec
```

## 2. The runtime's rules, with no control plane

```bash
sbt -Dankka.cluster.tests=off 'http/testOnly *PlatformTokensSuite *ActingRulesSuite *HeadSuite' \
    'authOidc/testOnly *OidcLeaveSuite' 'grpc/testOnly *ActingAdmissionSuite' \
    'testkit/testOnly *HeadFeatures *OpenApiFeatures' 'sidecar/testOnly *LeaveRoutesFeatures'
```

Expect: a token under a leave is admitted on a GET route with the person as principal and the
acting service beside it; refused on POST with `the leave is read only`; admitted on a POST
marked as only reading; refused where the route refuses acting services; HEAD answered with no
body. Break one rule (make `ActingRules` return allow for POST) and watch
`LeaveRoutesFeatures` go red.

## 3. The control plane

```bash
sbt -Dankka.cluster.tests=off 'controlPlane/testOnly *LeaveEntitySuite *LeaveGivingFeatures \
    *LeaveUsingFeatures *LeaveEndingFeatures *LeaveRecordFeatures *LeaveDeclaringFeatures \
    *ProjectMembersFeatures *MayReadFeatures *AuthorizationMatrixSuite *EventCompatibilitySuite \
    *LeaveContractSuite *ControlPlaneRoutesReferenceSuite'
```

By hand, against compose's Keycloak, the person's side (the service's side needs a certificate,
so it is driven by the suites above and by the cluster suite):

```bash
docker compose up -d
ANKKA_AUTH_ISSUER=http://localhost:8081/realms/ankka sbt controlPlane/run
ankka login                                   # dev / dev
ankka leaves list
ankka leaves give <a code a suite printed>    # shows the terms, asks
ankka leaves reads <leave>
ankka leaves end <leave>
```

In `LeaveEndingFeatures`, expect a token asked for after the person's `end` to be refused with
`the leave was ended by the person`.

## 4. Every language

```bash
sbt -Dankka.cluster.tests=off 'sidecar/testOnly *ConformanceSuite'                 # Scala
sbt -Dankka.cluster.tests=off 'sidecar/testOnly *ConformanceSuite' -Dankka.conformance.reference=java
just kotlin-conformance
(cd sdks/python && uv sync && uv run pytest -q && uv run mypy && uv run conformance)
(cd sdks/typescript && npm ci && npm run proto && npm run typecheck && npm test && npm run conformance)
(cd sdks/go && go vet ./... && go test ./... && (cd examples/shopping-cart && go run ./cmd/conformance))
(cd sdks/rust && cargo test --workspace && ./conformance.sh)
```

Expect the `leave.*`, `http.acting-*`, `http.read-only-*`, `http.only-reads-*` and `http.head-*`
cases to be listed as run, not skipped, in each. Read what each run says it ran.

## 5. On a laptop

```bash
ankka local up                       # a project with smith (actsForPeople) and orders; people: ada
ankka local leaves list              # after smith asked
ankka local leaves give <code> --as ada
curl -s -H "Authorization: Bearer $(ankka local token --as ada)" localhost:<orders>/orders
```

`sbt 'cli/testOnly *LocalPlanSuite *LocalCommandSuite'`, and
`sbt -Dankka.local.tests=on 'cli/testOnly *LocalUpSuite'` for the Docker case.

## 6. The console

```bash
just test-console        # type check, unit tests, Playwright against the fakes; parity passes
```

## 7. The cluster

```bash
gh workflow run cluster --ref 073-acting-for-a-person -f suite=LeavesClusterFeatures
```

Expect: a service asks by its certificate; a token read from another project's route with no
grant; an owner's refusal refused on a running instance within 120 seconds while the person's
own token is still served; a leave ended with its service.

## 8. Documentation

```bash
just docs-reference && just docs-sync && just docs
```
