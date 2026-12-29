# Contract: the token under a leave that allows changes

As `specs/073-acting-for-a-person/contracts/token.md`, with these differences.

| Claim | Value |
|---|---|
| `exp` | `iat + 60` seconds |
| `ankka_leave.allows` | `"change"` |
| `ankka_leave.services` | `["<project>/<service>", …]`, one to ten; absent under `read` |
| `ankka_leave.organizations` | always absent |

## Who verifies what (additions)

| Verifier | Checks | On failure |
|---|---|---|
| `LeaveTokens` (`http`) | under `change`: `services` is present, not empty, each entry `<project>/<service>` | no `VerifiedLeave`; the request goes on as if it carried an unknown bearer |
| `ActingRules` | the rules of [runtime.md](runtime.md) | 403 with the rule's words |
| the control plane's ACL | as for any leave; then `ActingRules` refuses it everywhere | 403 `a leave that allows changes opens nothing of the control plane` |

## What an older party does with it

| Party | Does |
|---|---|
| a service's runtime of `0.23.0` | verifies it, then refuses every route: 403 `this service does not know what a leave that allows 'change' allows` |
| a service's runtime before `0.23.0` | challenges it, as it does any token under a leave |
| a control plane of `0.23.0` | never issues one: `POST /leaves` answers `only a read-only leave can be asked for` |
| a command line or console of `0.23.0` | lists the leave with `allows` printed as `change`, and without its services |
