# Contract: the surface in each language

One meaning, seven spellings; names may be adjusted to each SDK's conventions in the build, what
each does may not. Each row is backed by a conformance case against that language's reference
service.

## The mark

| Language | Changes for a person |
|---|---|
| Scala | `changingForPerson { … }`; `changesForPerson` on the endpoint |
| Java | `@ChangesForPerson` (method or class) |
| Kotlin | the annotation; `changingForPerson { }` in `routes { }` |
| Python | `@post(…, changes_for_person=True)`; `changes_for_person = True` on the class |
| TypeScript | `RouteOptions.changesForPerson`; `static readonly changesForPerson` |
| Go | `.ChangesForPerson()`; `EndpointChangesForPerson()` |
| Rust | `.changing_for_person()` |
| gRPC (Scala, Java, Kotlin) | `changingForPerson { unary(…) }` / `changingForPerson(Runnable)` |

In the OpenAPI document in Scala, Java and Kotlin, the languages that have one.

## Reading what the leave allows

`Acting` gains `services` and a boolean beside the string: Scala `acting.allowsChanges`; Java
`acting().allowsChanges()`; Kotlin the Java type; Python `acting.allows_changes`; TypeScript
`acting.allowsChanges`; Go `Acting.AllowsChanges()`; Rust `acting.allows_changes()`.

## `Leaves`

| Language | Asking | Counts |
|---|---|---|
| Scala | `leaves.ask(LeaveTerms.changing(Seq(ServiceRef(project, name)), reference, lasts))` | `leaves.changes(leave)` |
| Java, Kotlin | `LeaveTerms.changing(List.of(…), reference)` | `leaves().changes(leave)` |
| Python | `self.leaves.ask(changes_at=[("project", "name")], reference=…)` | `self.leaves.changes(leave)` |
| TypeScript | `this.leaves.ask({ changesAt: [{ project, name }], reference })` | `this.leaves.changes(leave)` |
| Go | `ankka.AskLeave(ctx, ankka.LeaveTerms{ChangesAt: …, Reference: …})` | `ankka.LeaveChanges(ctx, leave)` |
| Rust | `ctx.leaves()?.ask(LeaveTerms::changing(services, reference))` | `.changes(leave)` |

The outcome of a given leave says `allows` and `services` in each.

## Test kits

| Kit | A service acting under a leave that allows changes |
|---|---|
| Scala `AnkkaTestKit` | `asActing(person, project, service, reference, changesAt = Seq(…))` |
| Java, Kotlin | the same, as an overload |
| Python | `Principal(…, acting=Acting(…, allows="change", services=[…]))`; `acting_headers(…, changes_at=[…])` |
| TypeScript | `actingHeaders({ …, changesAt })` |
| Go | `testkit.ActingHeader(…, testkit.ChangesAt(…))` |
| Rust | `acting_header(…).changes_at(…)` |

Each kit's server knows its own name, so naming the service under test is admitted on a marked
route and naming another is refused. `kit.leaves` gives, declines and ends such leaves as it does
read-only ones.

## Conformance cases (all seven references)

`http.change-opens-marked`, `http.change-refuses-unmarked`, `http.change-refuses-unnamed`,
`http.change-opens-get-when-named`, `http.read-only-refuses-marked`,
`http.acting-allows-changes`, `leave.ask-change-and-call`, `leave.changes`. Each reference's
`/private` endpoint gains one marked and one unmarked POST route.
