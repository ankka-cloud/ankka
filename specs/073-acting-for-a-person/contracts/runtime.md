# Contract: what a service's runtime does (`http`, `auth-oidc`, `grpc`, `runtime`)

Everything here holds for an embedded service, behind the sidecar, and for the control plane,
which is an ankka application.

## The principal

```scala
final case class Acting(project: String, service: String, leave: String, reference: String, allows: String)
final case class Principal(…, issuer: Option[String], acting: Option[Acting] = None)
```

`acting` is `None` for a person's own token, a machine and a client key. Under
`Oidc.authenticate()` a token under a leave gives `subject` = the person, `issuer` = the name
the service lists the person's issuer under, `roles` empty, `acting` set. A custom
`Acl.Authenticate` reads `context.leave: Option[VerifiedLeave]` to do the same.

## The admitter's rules (after an `Allow` whose principal has `acting`)

| # | When | Answer |
|---|---|---|
| 1 | the route or method refuses acting services | 403 `this route admits no service acting for a person` |
| 2 | `allows == "read"` and the request is not to a plain GET route (by GET or HEAD) nor to a route or method marked as only reading; or it opens a socket | 403 `the leave is read only` (gRPC: `PERMISSION_DENIED` with the same message) |
| 3 | `acting.json` says the organization refuses | 403 `this organization refuses acting for people` |
| 4 | the leave names organizations and this service's is not among them, or is unknown | 403 `the leave does not reach this organization` |

A refusal is recorded as refused, never as failed, and no handler runs. The same function is
called from `grpc/Admission`.

## Marks

| Scala | Applies to |
|---|---|
| `onlyReading { post(…) … }`; `override def onlyReads = true` on an endpoint | `Route`, `StreamRoute`; gRPC `DeclaredMethod` |
| `refusingActingServices { … }`; `override def refusesActing = true` | the same |
| `described(_.answersForCaller) { … }`; in the endpoint's `description` | the description only |

OpenAPI: `x-ankka-reads: true` when `onlyReads`; `x-ankka-answers-for-caller: true` when
described so; neither key otherwise. A route tag or a summary never sets either.

## HEAD

A HEAD request matches a plain GET route. Admission, the handler and the span run as for the
GET (`context.method` is `HEAD`); the answer is written with the GET's status and headers,
`Content-Length` included, and no entity. Stream, SSE and socket routes do not match HEAD; a
path with no GET route answers 405 as today. Not listed in the OpenAPI document.

## Streams

An SSE or streamed answer admitted with `context.leave` is ended at the token's `exp`.

## `acting.json`

Beside the file `ANKKA_PROJECT_DECLARATIONS` names: `{"organization": "<id>", "refused":
false}`. Read as `grants.json` is (modification time, at most every
`ankka.grants.reload-interval`, last good value kept). Missing: not refused, organization
unknown.

## Attribution and tracing

- Metadata `ankka-attribution-acting`: `service:<project>/<service> <leave> <reference>`, set
  with `ankka-attribution` when the request's principal has `acting`; first one wins, as for
  attribution.
- `CommandContext.acting`, `EventContext.acting: Option[ActingAttribution]`;
  `JournalRecord.acting`, omitted when absent.
- The HTTP entry span: attributes `acting` (`<project>/<service>`) and `leave`.

## The answer observer

`HttpServer.withAnswerObserver(f: (RequestContext, RouteFacts, Int) => Unit)`: called on the
request's virtual thread after the handler produced its answer (or the admitter its refusal)
and before anything is written; an exception from it answers 503. Used by the control plane
for `leave_reads`; unset everywhere else.

## The local principal header (tests only)

`X-Ankka-Local-Principal: <token> <base64url JSON of a principal>`: honoured only with TLS off
and the process's local caller token, and only by an ACL that holds a `TokenAuthenticator`.
`AnkkaTestKit.asPerson(subject, name?, roles?, claims?, issuer?)` and
`asActing(person, project, service, reference, allows = "read")` return it.

## `Leaves` (`ankka.sdk`)

```scala
trait Leaves:
  def ask(terms: LeaveTerms): LeaveRequest
  def outcome(code: String): LeaveOutcome        // Open | Given(leave, person, bound) | Declined | Lapsed
  def token(leave: String): LeaveToken
  def end(leave: String): Unit
  def reads(leave: String): LeaveReadCounts
  def acting(leave: String): ActingClients       // .service(name), .service(project, name), .controlPlane
```

Failures are `LeaveRefused(reason)` (the control plane's words) and `LeavesUnavailable`. Offered
wherever `services` is.
