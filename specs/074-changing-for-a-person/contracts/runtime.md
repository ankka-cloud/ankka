# Contract: what a service's runtime does (`http`, `auth-oidc`, `grpc`, `runtime`)

Additions to `specs/073-acting-for-a-person/contracts/runtime.md`. Everything holds for an
embedded service, behind the sidecar, and for the control plane.

## The principal

```scala
final case class Acting(project: String, service: String, leave: String, reference: String,
                        allows: String, services: Vector[ServiceRef] = Vector.empty):
  def readOnly: Boolean      = allows == Acting.Read
  def allowsChanges: Boolean = allows == Acting.Change
```

## The admitter's rules for `allows == "change"`

The first that refuses answers; no handler runs on a refusal.

| # | When | Answer (403; gRPC `PERMISSION_DENIED`) |
|---|---|---|
| 1 | this is the control plane | `a leave that allows changes opens nothing of the control plane` |
| 2 | this service is not among the leave's services, or does not know which service it is | `the leave does not name this service` |
| 3 | the route or method refuses acting services | `this route admits no service acting for a person` |
| 4 | `acting.json` says the organization refuses acting for people | `this organization refuses acting for people` |
| 5 | `acting.json` says it refuses leaves that allow changes | `this organization refuses leaves that allow changes` |
| 6 | the route does not read and is not marked as changing for a person, or opens a socket | `this route is not marked as changing for a person` |

`allows == "read"`: as today. Any other word: `this service does not know what a leave that
allows '<word>' allows`, on every route.

With a `VerifiedLeave` on the request, `allows` and `services` are the leave's, whatever the
principal says.

## Marks

| Scala | Applies to |
|---|---|
| `changingForPerson { post(…) … }`; `override def changesForPerson = true` on an endpoint | `Route`, `StreamRoute`; gRPC `DeclaredMethod` |

Refused at start, naming the route and both marks: `changesForPerson` with `onlyReads`;
`changesForPerson` with `refusesActing`.

OpenAPI: `x-ankka-changes-for-person: true` when marked; absent otherwise.

## `acting.json`

`{"organization": "<id>", "refused": false, "changesRefused": false}`; a missing key is `false`.

## Streams

A stream admitted under a leave that allows changes ends at the token's `exp`, one minute at most
(the existing rule; nothing new).

## Change counts

Counted per leave in the instance, cumulative since start:

| Counted as | When |
|---|---|
| refused | a rule above refused; or a marked route answered the principal 401, 403, 404 or 409 (gRPC: the statuses those map to) |
| answered | a marked route answered the principal below 400 (gRPC `OK`) |
| nothing | a 5xx; any request to a route that reads; any request under a read-only leave |

Reported every `ankka.leaves.changes-report-interval` (10 s) when something moved, and once more
on a graceful stop: `POST /leaves/changes` on the control plane, as the service itself. A report
that fails is sent again, whole, at the next interval. With no control plane address the instance
counts nothing and logs so once.

## The local principal header (tests only)

`asActing(person, project, service, reference, changesAt = Seq(ServiceRef(project, name)))`
gives `allows = "change"` and those services. The server's own name comes from its settings
(`ankka.service.project`, `ankka.service.name`; the kit sets `local` and the service's name).

## `Leaves` (`ankka.sdk`)

```scala
LeaveTerms.changing(services: Seq[ServiceRef], reference: String, lasts: Option[Duration] = None)
// LeaveOutcome.Given gains: allows: String, services: Vector[ServiceRef]
trait Leaves:
  …
  def changes(leave: String): LeaveChangeCounts   // per named service: answered, refused
```

`acting(leave).controlPlane` under a leave that allows changes fails with `LeaveRefused` before
any request is made.
