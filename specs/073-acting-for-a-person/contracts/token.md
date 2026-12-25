# Contract: the token under a leave

Signed by the control plane (or, on a developer's machine and in tests, by the desk) with RS256,
header `{"alg":"RS256","kid":"<kid>","typ":"JWT"}`, keys at the issuer's
`/.well-known/jwks.json`.

| Claim | Value |
|---|---|
| `iss` | the platform's issuer: `https://api.<base>[:port]` (`MachineSettings.issuer`) |
| `aud` | `["ankka"]` |
| `typ` | `Bearer` |
| `iat`, `nbf`, `exp` | `exp = iat + 300` seconds |
| `jti` | random |
| `sub` | the person's subject, as the installation's issuer gave it |
| `name` | the person's display name |
| `act` | `{"sub": "service:<project>/<service>"}` (RFC 8693 §4.1) |
| `ankka_leave` | `{"id": "<leave id>", "reference": "<text>", "allows": "read", "organizations": ["<id>", …], "issuer": "<URL of the issuer the person signed in with>"}`; `organizations` absent when the leave reaches all |

It carries no email, no roles and no realm access.

## Who verifies what

| Verifier | Checks | On failure |
|---|---|---|
| `PlatformTokens.verify` (`http`, JDK only) | three parts; `iss`; RS256 and a held `kid` (an unknown one refetches, at most every 30 s); signature; `aud` holds `ankka`; `exp`/`nbf` with 60 s skew; `typ` | no `VerifiedLeave`; the request goes on as if it carried an unknown bearer |
| `LeaveTokens` (`http`) | `act.sub` decodes as a service; `ankka_leave` is whole; `sub` is not a machine's | the same |
| the server, HTTP and gRPC | the sender is the service `act.sub` names, as its certificate says; with no certificates (TLS off) nothing is compared | the same |
| `Oidc` (`auth-oidc`) | a listed issuer's URL equals `ankka_leave.issuer` | challenge: `error="invalid_token", error_description="issuer not accepted"` |
| the control plane's ACL | the same token checks; the leave is in `LeaveIndex`, given, not ended, not past its bound; the token's `act.sub` is the leave's service | 401, in the words of an expired token; 503 until the index is ready |
| `ActingRules` (the admitter; R6) | the four rules | 403 with the rule's words |

A machine token (`sub` = `machine:…`, no `act`) is unchanged and is still read only on a
request that came through the gateway.

## What an older party does with it

| Party | Does |
|---|---|
| a service's runtime before this release | `MachineTokens` answers "subject is not a machine"; `OidcVerifier` answers "issuer not accepted": the request is challenged |
| a control plane before this release | has no `/leaves`: the service's SDK reports it as too old |
| the broker, the keyring | read the same keys; neither accepts a subject that is not a machine's or a service's |
