# Data Model: A leave that allows changes

What is added to what feature 073 made (`specs/073-acting-for-a-person/data-model.md`). Decisions
are in [research.md](research.md); routes and wire shapes are in [contracts/](contracts/).

## Settings (control plane)

| Variable | Config | Values | Default |
|---|---|---|---|
| `ANKKA_CHANGING_FOR_PEOPLE` | `ankka.controlplane.leaves.changing` | `admitted`, `refused` | `admitted`; `refused` whenever `ANKKA_ACTING_FOR_PEOPLE` is |
| `ANKKA_CHANGE_LEAVE_BOUND` | `ankka.controlplane.leaves.change-bound` | 1 minute to the bound on a leave | `1h`, or the bound on a leave when that is shorter |

A change bound set longer than the bound on a leave stops the control plane at start, naming both.

Constants: a token under a leave that allows changes lives 1 minute; a leave names at most 10
services; an instance reports its change counts every 10 seconds; the index keeps an ended leave's
named services 10 minutes for late reports. R3, R9, R10.

## The leave (additions)

| Field | Meaning |
|---|---|
| `terms.allows` | `read` or `change` |
| `terms.services` | under `change`: one to ten `{project, name}`, no repeats; empty under `read` |
| `terms.organizations` | under `change`: always absent |
| `ended.of` | `changes` when the leave ended by a refusal of leaves that allow changes; else absent. `ended.how` stays `refused` |

States, events and the timer are unchanged. `LeaveAsked.terms` carries `services`; a `0.23.0`
event reads as `read` with none.

| Thing | Addition |
|---|---|
| `LeaveRows` | `services` |
| `LeaveIndex` | `services` for a given leave; an ended leave's entry kept 10 minutes for change reports |
| `leave_changes` (new table, made by code) | `leave_id, project, service, instance, answered, refused, first_at, last_at`; primary key `(leave_id, project, service, instance)`; one writer per row; greater value kept; at most 100 instances for a leave and service, the rest together as `other`; swept with the leave |
| `LeaveLifecycle` | also ends an organization's services' leaves that allow changes on `ChangeLeavesRefused` |
| start-up pass | ends every leave that allows changes on an installation that refuses them |

## The token (never stored)

`ankka_leave.allows = "change"`, `ankka_leave.services = ["<project>/<service>", …]`,
`exp = iat + 60`. See [contracts/token.md](contracts/token.md).

## Organization (additions)

| Field | Events | Commands (wire names) |
|---|---|---|
| `changesRefused: Boolean = false` | `ChangeLeavesRefused`, `ChangeLeavesAdmitted` | `refuse-change-leaves`, `admit-change-leaves` (owner) |

`MembershipAnswer` gains `changesRefused`.

## Principal and route (additions)

| Type | Field |
|---|---|
| `Acting` (`http`) | `services: Vector[ServiceRef] = Vector.empty`; `allowsChanges` |
| `VerifiedLeave` | the same services |
| `Route`, `StreamRoute`, `DeclaredMethod`; protocol `Route`, `Endpoint` | `changesForPerson` |
| `RouteFacts` | `changesForPerson` |
| `ActingStanding` | `self: Option[ServiceRef]`, `changesRefused`, `controlPlane` |

## In a named service's memory

`ChangeCounts`: leave id → `(answered, refused, first, last)`, cumulative since the instance
started, with the instance's random id. Never persisted by the service.

## In the cluster

| Object | Field or key | Written by | Read by |
|---|---|---|---|
| `AnkkaProject.spec.acting` | `changesRefused` | the control plane | the operator |
| ConfigMap `ankka-project`, `acting.json` | `changesRefused` | the operator | each instance, within 2 minutes, no restart |
| ConfigMap `ankka-platform` | `changingForPeople`, `changeLeaveBound` | the installer | kustomize replacements onto the control plane |

## On a developer's machine

The desk holds `services` on a leave and a map of change counts, in memory. `local.json` is
unchanged.
