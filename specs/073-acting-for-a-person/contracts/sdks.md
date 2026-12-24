# Contract: the surface in each language

One meaning, seven spellings. Each row is backed by a conformance case run against that
language's reference service (R21). Names follow each SDK's own conventions and may be adjusted
to them in the build; what each does may not.

## Reading the acting service

| Language | Read |
|---|---|
| Scala | `principal.acting: Option[Acting]` |
| Java | `principal().get().acting(): Optional<Acting>` (`Principal` keeps its seven-component constructor) |
| Kotlin | the Java type; `principal.actingOrNull` |
| Python | `self.request.principal.acting` (`Acting \| None`) |
| TypeScript | `request.principal?.acting` (`Acting \| null`) |
| Go | `req.Principal.Acting` (`*Acting`) |
| Rust | `request.principal().and_then(\|p\| p.acting())` |

`Acting`: project, service, leave, reference, allows.

## Marks

| Language | Only reads | Refuses acting services | Answers for its caller |
|---|---|---|---|
| Scala | `onlyReading { … }`, `onlyReads` on the endpoint | `refusingActingServices { … }`, `refusesActing` | `described(_.answersForCaller)` |
| Java | `@OnlyReads` (method or class) | `@RefusesActingServices` | `@AnswersForCaller` |
| Kotlin | the annotations; `onlyReading { }` in `routes { }` | `refusingActingServices { }` | `described({ answersForCaller() })` |
| Python | `@get(…, only_reads=True)`; `only_reads = True` on the class | `refuses_acting=True` | none: no document |
| TypeScript | `RouteOptions.onlyReads`; `static readonly onlyReads` | `refusesActing` | none |
| Go | `.OnlyReads()`; `EndpointOnlyReads()` | `.RefusesActing()` | none |
| Rust | `.only_reads()` | `.refusing_acting()` | none |
| gRPC (Scala, Java, Kotlin) | `onlyReading { unary(…) }` / `onlyReading(Runnable)` | the same shape | none |

## `Leaves`

| Language | Reached as | Calls |
|---|---|---|
| Scala | `clients.leaves`, `leaves` in contexts | `ask`, `outcome`, `token`, `end`, `reads`, `acting(leave).service(…)`, `.controlPlane.get(path)` |
| Java, Kotlin | `leaves()` | the same, `Optional` and records |
| Python | `self.leaves` | `ask`, `outcome`, `token`, `end`, `reads`, `acting(leave).service(name, project=…)`, `.control_plane.get(path)` |
| TypeScript | `this.leaves` | camel case of the same |
| Go | `ankka.AskLeave(ctx, …)`, `LeaveOutcome`, `LeaveToken`, `EndLeave`, `LeaveReads`, `CallServiceUnder(ctx, leave, …)`, `ReadControlPlane(ctx, leave, path)` | |
| Rust | `ctx.leaves()?` | `ask`, `outcome`, `token`, `end`, `reads`, `acting(leave).service(…)`, `.control_plane().get(path)` |

## Test kits

| Kit | A person | A service acting for a person | Answering leaves |
|---|---|---|---|
| Scala `AnkkaTestKit` | `asPerson(subject, …)` header | `asActing(person, project, service, reference)` header | `testKit.leaves.next()`, `.give(code, person)`, `.decline(code)`, `.end(leave)` |
| Java, Kotlin | the same, as `Map.Entry` | the same | `testKit.leaves()` |
| Python | `EndpointTestKit` `principal=Principal(…, acting=…)`; integration `person_headers`, `acting_headers` | | `kit.leaves` |
| TypeScript | `RequestOptions.principal`; integration `personHeaders`, `actingHeaders` | | `kit.leaves` |
| Go | `Request.Principal`; `testkit.PersonHeader`, `ActingHeader` | | `kit.Leaves()`; unit `AnswerLeave` |
| Rust | `TestRequest::principal(…)`, `.caller(…)` (both settable from now); `person_header`, `acting_header` | | `kit.leaves()`; `ScriptedLeaves` |

The four process kits start the sidecar with `ANKKA_LEAVES_DESK=local`.

## Conformance cases (all seven references)

`http.acting-principal`, `http.acting-none-for-a-person`, `http.acting-refused-by-route`,
`http.read-only-get`, `http.read-only-head`, `http.read-only-refuses-post`,
`http.only-reads-opens-post`, `http.read-only-refuses-socket`, `http.head-as-get`,
`http.head-no-get-route`, `leave.ask-and-outcome`, `leave.token`, `leave.call-under`,
`leave.end`, `leave.attribution`. Each reference's `/private` endpoint gains the routes they
drive; `ConformanceTarget` gains a desk.
