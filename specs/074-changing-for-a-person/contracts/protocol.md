# Contract: protocol 1.26

Additive. A sidecar on 1.26 accepts a process on any earlier minor.

## `client.proto`

| Message or call | Change |
|---|---|
| `AskLeaveRequest` | `repeated ServiceRef services = 6`; `allows` may be `"change"` |
| `LeaveStanding` | gains `allows` and `repeated ServiceRef services`, at its next free numbers |
| `LeaveChanges` (new call) | `leave` → `services[] {project, name, answered, refused}` or `Error` |
| `ControlPlaneRead` | answers `Error` under a leave that allows changes |

`ServiceRef {string project = 1; string name = 2;}` (reused if `client.proto` has one).

## `endpoint.proto`

`Acting.services = 6` (repeated `ServiceRef`); `Acting.allows` may be `"change"`.

## `discovery.proto`

`Route.changes_for_person = 11` (optional), `Endpoint.changes_for_person = 8`. The sidecar refuses
a declaration whose route is effectively marked `changes_for_person` with `only_reads` or with
`refuses_acting`, naming the route and both.

## Gates (`CHANGING_SINCE = 26`)

| Who | Refuses | Why |
|---|---|---|
| each SDK | declaring `changes_for_person` to a runtime older than 1.26 | the route would never open and nothing would say why |
| each SDK | `ask` with `change` to a runtime older than 1.26 | the older sidecar drops `services` |
| each SDK | `LeaveChanges` on `UNIMPLEMENTED` | reports the runtime as too old, naming 1.26 |

## Where the version is stated

As 1.25 was (073's `contracts/protocol.md`): `Compatibility.scala`, `WireProtocol.Version`,
`protocol/README.md` and its history line, each SDK's constant, `docs/reference/
sidecar-protocol.md`, the examples' `service.json`, the pinning tests, and each SDK's proto copy.
