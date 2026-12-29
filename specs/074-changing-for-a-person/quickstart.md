# Quickstart: proving a leave that allows changes

A run guide for checking the feature end to end. Shapes are in [contracts/](contracts/).

## Offline, in about a minute each

```bash
sbt 'http/testOnly *ActingRulesSuite *OlderReleaseActingSuite *RouteMarksSuite'
sbt -Dankka.cluster.tests=off 'controlPlane/testOnly *LeaveChangingFeatures *LeaveEndingFeatures *LeaveDeclaringFeatures *LeaveRecordFeatures *LeaveGivingFeatures *LeaveChangesSuite *LeaveContractSuite *LeaveSettingsSuite'
sbt 'sidecar/testOnly *ConformanceSuite *LeaveLanguagesFeatures'
just features
```

Expected: every scenario of `features/leaves/changing.feature` runs or names where it runs; the
rule table refuses every combination but "named, and the route reads or is marked".

## On a laptop (Docker only)

1. A project with two services: `smith` (declares `actsForPeople`) and `core`, which has
   `POST /changes` marked as changing for a person and `POST /settings` unmarked; `local.json`
   names the person `ada`.
2. `ankka local up`, then make `smith` ask for a leave that allows changes at `core`.
3. `ankka local leaves give <code> --as ada`: the terms say `changes at core of <project>`.
4. Through `smith`: `POST /changes` is answered and the handler saw `ada`, `smith`, the
   reference and `allowsChanges`; `POST /settings` is 403 `this route is not marked as changing
   for a person`; a marked route of a third service is 403 `the leave does not name this
   service`.
5. `ankka local leaves end <leave>`; within two minutes the token `smith` holds is challenged.

## On a cluster

```bash
caffeinate -i sbt 'set controlPlane / Test / logBuffered := false' 'controlPlane/testOnly *LeavesClusterFeatures'
gh workflow run cluster --ref 074-changing-for-a-person -f suite=LeavesClusterFeatures
```

Expected: the gRPC, socket and MCP scenario; an organization's refusal closing a named service
within 120 seconds while a read-only leave still reads; the `0.23.0` sample refusing the token on
every route; change counts equal to a scripted run within 60 seconds.

## Each language

Each SDK's own commands from `CLAUDE.md`, ending in its conformance run; the new cases are named
in [contracts/sdks.md](contracts/sdks.md).

## The console

`just test-console`: a request that allows changes is shown with its services under its own
heading; the list shows "Changes at"; an owner refuses and admits leaves that allow changes.
