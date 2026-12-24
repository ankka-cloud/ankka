# Contract: the desk, on a developer's machine and in tests

## What the desk is

`LeaveDesk`: in memory, one signing key made at start, no persistence. It answers the
service-facing routes of [control-plane.md](control-plane.md) with the same bodies and refusals
(`POST /leaves`, `GET /leaves/requests/{code}`, `POST /leaves/{leaveId}/token`,
`POST /leaves/{leaveId}/end`, `GET /leaves/{leaveId}/reads`, which is always empty), serves
`/.well-known/jwks.json` and `/.well-known/openid-configuration` as an issuer, and has control
routes of its own, guarded by the local caller token:

| Route | Does |
|---|---|
| `GET /_ankka/desk/requests` | open leave requests, with their codes and terms |
| `POST /_ankka/desk/requests/{code}/give` `{subject}` | gives it as that person |
| `POST /_ankka/desk/requests/{code}/decline` `{subject}` | declines it |
| `GET /_ankka/desk/leaves` | leaves, standing and ended |
| `POST /_ankka/desk/leaves/{leaveId}/end` | ends it, as the person |
| `POST /_ankka/desk/tokens` `{subject}` | a person's own token, audience `local` |

A control plane read under a leave (`acting(leave).controlPlane`, `ControlPlaneRead`) is refused
with `a local project has no control plane`.

It has no organizations: every leave reaches everything, and FR-045 is not applied (every
person named may give every service leave). `LeaveContractSuite` runs the shared routes against
the desk and the control plane.

## `ankka local up`

- `local.json` gains `"people": [{"subject": "ada", "name": "Ada", "email": "ada@example.com"}]`.
- The plan adds the container `ankka-desk` when a service's descriptor declares
  `actsForPeople` or `people` is not empty. Image: the sidecar's. Published on a chosen port.
- Every service is given: `ANKKA_CONTROLPLANE_URL`, `ANKKA_MACHINE_ISSUER`,
  `ANKKA_MACHINE_JWKS_URL` (the desk); and `ANKKA_AUTH_ISSUERS` gains `local`
  (`ANKKA_AUTH_LOCAL_ISSUER`, `_JWKS_URL`, `_AUDIENCE=local`) unless the project's values
  already name an issuer `local`. For a process-hosted service these go to the sidecar.
- With no `people` named the desk still starts for a service that declares `actsForPeople`;
  `give --as` names a person the file does not and is refused, saying so.

```text
ankka local leaves list
ankka local leaves give <code> --as <subject>
ankka local leaves decline <code> --as <subject>
ankka local leaves end <leave>
ankka local token --as <subject>
```

The local console gains a panel, "Leaves", over the desk's control routes: requests with give
and decline for each person, leaves with end.

## In a test

| Host | How |
|---|---|
| `AnkkaTestKit` (Scala, Java, Kotlin) | the desk in the kit's JVM; `testKit.leaves` |
| a sidecar started by a process kit | `ANKKA_LEAVES_DESK=local`; the kit calls `/_ankka/desk/…` on the sidecar's address with its local caller token |

A route is called as a person or as an acting service with the local principal header
([runtime.md](runtime.md)); no issuer is listed and no token is signed.
