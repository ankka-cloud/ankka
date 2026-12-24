# Contract: protocol 1.25

Additive. A sidecar on 1.25 accepts a process on any earlier minor; what each side must refuse is
below.

## `client.proto`: six calls on `Client`

| Call | Request | Reply |
|---|---|---|
| `AskLeave` | `allows, organizations[], reference, optional lasts_seconds` | `code, optional address, open_until` or `Error` |
| `LeaveOutcome` | `code` | `state` (`OPEN`, `GIVEN`, `DECLINED`, `LAPSED`), `leave`, `person {subject, display}`, `bound` or `Error` |
| `LeaveToken` | `leave` | `token, expires_at` or `Error` (its message says how an ended leave ended) |
| `EndLeave` | `leave` | empty or `Error` |
| `LeaveReads` | `leave` | `readings[] {reading, answered, refused}` or `Error` |
| `ControlPlaneRead` | `leave, path` | `status, content_type, body` or `Error` |

Refused from an entity's handlers and a workflow's command handlers, as `Request` is. An older
sidecar answers `UNIMPLEMENTED`, and each SDK reports the runtime as too old, naming 1.25.

## `endpoint.proto`

`Principal.acting = 8`: `Acting {project = 1, service = 2, leave = 3, reference = 4, allows = 5}`.
An older SDK reads no acting service: it sees the person and cannot tell. That is why a route
that must refuse acting services says so in discovery, where the sidecar enforces it.

## `discovery.proto`

`Route.only_reads = 9`, `Route.refuses_acting = 10`; `Endpoint.only_reads = 6`,
`Endpoint.refuses_acting = 7` (an endpoint's value is each route's unless the route states its
own). Each SDK refuses to declare either to a runtime older than 1.25 (`ACTING_SINCE = 25`),
naming the version: an older runtime would read the mark as absent.

## `event_sourced.proto`

One optional `acting` string beside `attribution` on the event and on the command.

## Unchanged

`Route.method` gains no `HEAD`: the sidecar hands a HEAD to the process as its GET. A call to
another service under a leave is the existing `Request` with an `Authorization` header the SDK
sets. No message for a gRPC endpoint exists, so no mark for one.

## Where the version is stated

`Compatibility.scala`, `WireProtocol.Version`, `protocol/README.md` (and its history line for
1.25), each SDK's constant, `docs/reference/sidecar-protocol.md`, the `service.json` of the Go
and Rust examples, and the pinning tests; the proto copies in each SDK are refreshed by its
script.
