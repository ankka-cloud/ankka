# Review: feat(074): changing something for a person (origin/main...074-changing-for-a-person, at 18950e6)

**Verdict:** Request changes
**What it does:** A person can give a service a second kind of leave, one that allows changes at one to ten named
services. Its token lives a minute, it opens only the routes and gRPC methods an author marked as changing for a person,
the installation and each organization can refuse it apart from read-only leaves, and each named service reports how
often it answered and refused.
**Should it exist:** yes. 073 left acting services able only to read. This extends the same leave, token, rule and
desk instead of adding a second mechanism, and it is closed by default: no route opens until its author marks it.
**Read:** the hand-written diff of the platform, sidecar, CLI, console, testkits, seven SDKs and samples; `spec.md`,
`plan.md`, `tasks.md`, `data-model.md`, most of `contracts/` and `research.md`; the prose and tab structure of the changed
docs pages. Opened outside the diff: `RouteFacts`, `GrpcStatus`, the leave index and its callers. Skimmed: generated
protocol stubs and the rendered marketplace skills (outputs), version churn from `docs sync`. Not read in full:
`contracts/protocol.md`, `contracts/sdks.md`, `quickstart.md`, the cluster suites' step code, and the smaller test files.
Security needs the review named under Blocking.
**Size:** 526 files, of which 480 hand-written, +14,802 -1,414. Far past the size at which reading finds defects
reliably. Protocol and platform, then the SDKs, then the console and CLI would have been three reviewable changes, and
the commits already follow those lines. No split is asked for now, since the languages must ship together.

## Blocking

- `specs/074-changing-for-a-person/attack-review.md` (absent) — issue (blocking): the change carries no `attack-review`
  report, and `tasks.md` has no task for one. `REVIEW.md` (Security) requires it of any change to an endpoint, an ACL, a
  credential or a caller-supplied value, and says a missing report is "Request changes". This change has all four: three
  new control plane routes, new rules in `ActingRules`, a new kind of token, and `services` and change counts supplied by
  callers. 070, 072 and 073 each carry one.
  Suggestion: run `attack-review` with `.claude/attack-playbook.md` over this range, answer every finding, and add any
  technique the playbook lacks under a new id (the diff does not touch the playbook).
  Resolved: `attack-review.md` written by a reviewer with a fresh context: nothing blocks, two to fix before release and six notes, each answered there; both of the two fixed (db382ef, 4fd88ea), and the playbook gained ANKKA-15 and ANKKA-16, dd5ed42

## Should fix

- `modules/http/src/main/scala/ankka/http/ChangeCounts.scala:45` — issue (non-blocking): a `GET` inside an endpoint or
  scope marked as changing for a person is counted as a change. `answered` asks only `route.changesForPerson`, and
  `HttpServer.observing` guards on the same thing; neither asks `route.reads`. A marked `GET` is accepted at start
  (`RouteMarksSuite.scala:56` pins `GET /orders/feed` as marked), so marking a whole endpoint makes every read by the
  acting service show to the person as a change made for them. FR-028 says a request a read-only leave would open is not
  counted, and `contracts/runtime.md:62` counts "any request to a route that reads" as nothing. Found by reading; not run.
  Suggestion: `if route.changesForPerson && !route.reads then`, the same condition in `observing`, and a case in
  `ChangeCountsSuite` with a `GET` in a marked endpoint, whose `GET`s today are all unmarked. The sidecar's routes
  go through the same server, so this fixes every language.
  Resolved: a `GET` a mark reaches counts nothing, in `ChangeCounts.counted`, asked by both places; the new case in `ChangeCountsSuite` was seen to fail without it, 94f7c80
- `docs/deploy/upgrading.md:151` — issue (non-blocking): published API from 0.23.0 breaks at compile time, and neither the
  upgrade page nor any commit says so.
  - Scala: `LeaveOutcome.Given` goes from three fields to five, so `case LeaveOutcome.Given(leave, person, _)` no longer
    compiles; this branch had to rewrite its own `AssistantEndpoint.scala` for it. `trait Leaves` gains an abstract
    method. The testkit's `asActing` replaces its `allows: String` parameter with `changesAt`.
  - Java: a record pattern over `Given` breaks, although the old constructor is kept; `Leaves` gains an abstract method.
  - Rust: `LeaveOutcome::Given` gains fields, so a pattern without `..` breaks, and `acting_header` returns
    `ActingHeader` where it returned a pair.
  - Go: `LeaveStanding` and `Acting` now hold slices and can no longer be compared with `==`.

  Why it matters: the page tells a developer the upgrade opens nothing and asks nothing of a service, and the first thing
  they meet is a compile error. It is not marked blocking because no pull request exists yet to carry the declaration.
  Suggestion: a short "what to change in your code" list under the new heading, and `!` with a `BREAKING CHANGE:` footer
  on the pull request's title and body, as `CLAUDE.md` asks. `#[non_exhaustive]` on the Rust variant would spare the next one.
  Resolved: the upgrade page lists what to change per language, and the pull request carries `!` and `BREAKING CHANGE:`; `#[non_exhaustive]` left out, since it would stop a test building the value, ae3528f
- `modules/sdk/src/main/scala/ankka/sdk/Leaves.scala:37` — issue (non-blocking): the doc of `token` still says "It lives
  five minutes". Under a leave that allows changes it lives one, and every other SDK's doc was updated.
  Suggestion: "It lives five minutes, or one under a leave that allows changes".
  Resolved: said so, 94f7c80

## Nits

- `modules/grpc/src/main/scala/ankka/grpc/Admission.scala:234` — nitpick (non-blocking): `changed` was inserted between
  `ActingRefused`'s doc comment and the object, so the comment now documents nothing and the object has none. Move
  `changed` above it.
  Resolved: moved, 94f7c80
- `docs/build/acting-for-a-person.md:503` — nitpick (non-blocking): the list of refusal reasons reads "or … or … or"
  since the last was appended; also, three rewrapped lines on this page run well past the rest.
  Resolved: the list reads as one; the long lines left, 331c2dd
- `samples/shopping-cart-java/src/test/java/shoppingcart/javasdk/AssistantEndpoint.java:93` — nitpick (non-blocking): the
  same sample answers a failed order `409` in Java, Kotlin (`Acting.kt:143`) and TypeScript (`acting.ts:123`), while
  Scala, Python and Go pass the orders service's status on. The tabs should show one behaviour; passing it on is better.
  Resolved: Java, Kotlin and TypeScript pass the status on, 331c2dd

## Questions

- `controlplane/src/main/scala/ankka/controlplane/leaves/LeaveEndpoint.scala:147` — question: can a true report be lost
  when it reaches a control plane node that has not yet followed a leave just given on another? The entry is dropped, the
  answer is `204`, and the reporter marks the total as taken, so it is sent again only if another request moves it.
  Readiness covers a node that is starting, not one a moment behind. The window is small, since a report is up to ten
  seconds after the change. A test with a lagging index, or a look at the leave entity before dropping an unknown id
  (rather than one known not to name the caller), would settle it. If it is accepted, the limitations entry on counts
  should name it beside the instance that stops without warning.
  Answered: not by the lag itself. The first token under a leave is withheld until four journal polls after it was given (`LeaveEndpoint.unheard`), so every node has followed the leave before anything can be changed under it, let alone reported. Only a node whose follower has stopped would drop one, and that node also refuses the leave's tokens.

## Praise

- `controlplane/src/main/scala/ankka/controlplane/leaves/LeaveChanges.scala:75` — praise: totals are reported whole and
  merged by the greater, so a repeated or late report changes nothing. Rows per leave are capped at a hundred instances
  because an instance names itself, and rows are written in one order so that two reports cannot deadlock.
- `.claude/rules/runtime.md` — praise: `OlderReleaseActingSuite` holds a frozen copy of the released rule and calls
  nothing of the branch, so it can fail for the right reason, and the rule file says never to update the copy.
- `modules/http/src/main/scala/ankka/http/ActingRules.scala:10` — praise: "not named" is answered before anything about
  the route or its organization, so a service the leave does not name reveals nothing of itself.
- `docs/build/acting-for-a-person.md:854` — praise: each of the three new samples (mark, ask, test) is shown in all seven
  languages, in `REVIEW.md`'s order and from tested source. Every SDK also refuses to declare the mark to an older runtime,
  naming the version, instead of letting the services be dropped in silence.

## Checks applied

- **General groups applied:** correctness, design and scope, error handling, concurrency, security, data and
  migrations, performance, tests, observability, API and compatibility, documentation, commit hygiene. **Skipped:**
  dependencies (none new found) and the PR template (no pull request yet).
- **Language skills:** Scala, Java, Kotlin, Python, TypeScript, Rust and Go, by reading, on the hand-written code.
- **Project rules:** `CLAUDE.md`, `REVIEW.md`, and `testing.md` and `models.md` in full; the start of `grpc.md`; this
  diff's changes to eight rule files. The plan's Model check is not empty.
- **Every language:** the new regions are complete, all seven SDK reference pages mention the feature, and the
  gRPC-in-three-languages gap is in `limitations.md`. No page, sample or limitations entry was found missing a language.
- **Tooling owns, not reviewed:** scalafmt, `-Werror`, and the SDKs' formatters and linters.
- **Run here:** `docs check` (121 pages, no problems) and `.github/features-check.sh` (0 findings).
- **Not run:** the sbt, SDK, console and cluster suites, being long, or needing Docker or an sbt server. The results in
  `research.md` are the author's and were not reproduced.

## Second round

The fixes, `18950e6...34fc485`: 38 files, +733 -66, about 300 lines of it hand-written code and tests.

**Verdict:** Approve with comments
**What it does:** Answers the first round and the attack review: a streamed request under a leave is read no further once
its token is over, a report of changes is folded and written as one statement, a marked `GET` counts nothing, and the
upgrade page, limitations and three samples are corrected.
**Read:** every hand-written line of the range, and around it `Binding`, `Streams`, `HttpServer`'s admission and dispatch,
`Database`, `SqlFragment`, `LeaveEndpoint`, `ChangeReporter`, and the suites the new tests sit in. The rendered skills
were skimmed as outputs.
**Languages:** no sample is missing from any language, so nothing blocks under `REVIEW.md`. Streamed request bodies and
gRPC endpoints exist only in Scala, Java and Kotlin, and no process reads one through the sidecar.

### Blocking

None. The comments under Should fix are expected before merge, or an answer to each.

### Should fix

- `modules/grpc/src/main/scala/ankka/grpc/Binding.scala:179` — issue (non-blocking): the fix for attack finding 1 leaves a
  gRPC method that takes *one* request open to the same thing. A call is admitted on its headers (`startCall`), and the
  handler runs at `onHalfClose`; nothing asks `over` between. A sender can open unary calls on a marked method with a
  good token, hold back the message, and send it after the leave has ended: the change is applied. Only the connection's
  age ends the wait (2 minutes, ±10%, and 5 seconds' grace), so a change can land some two minutes past the two that SC-003 and
  the limitations page promise. No limit on calls open at once is set. Plain HTTP routes are bounded by the
  10-second body timeout. Found by reading; not run.
  Suggestion: in the `Unary` and `ServerStream` handlers, before `run`, close with the same `UNAUTHENTICATED` when
  `context.leave.exists(_.over(Instant.now()))`, and add a test that sends the one message late.
  Resolved: both kinds ask again when the request arrives, and a late one ends `UNAUTHENTICATED` unrun; tested for each, and seen to fail without it, a2194f7
- `cli/src/main/scala/ankka/cli/LeavesCommand.scala:39` — issue (non-blocking): only ASCII blanks are folded. Java's `\s`
  does not match a no-break space, an em space or an ideographic space (checked: U+00A0, U+2003 and U+3000 all stay), and
  `LeaveTerms.unprintable` refuses none of them, being space separators. Eighty of those still push `reaches: …` to the
  start of a wrapped row, which is what the note was about. A browser folds only ASCII blanks too, so "a browser folds
  them itself" does not hold for these either.
  Suggestion: `replaceAll("[\\s\\p{Z}]+", " ")`, with U+3000 or U+2003 in the test; the same fold where the console shows
  the reference.
  Resolved: `[\s\p{Z}]+` in the command line, tested with four kinds of blank; the console's answer page folds its own, fefe48b
- `controlplane/src/main/scala/ankka/controlplane/leaves/LeaveEndpoint.scala:154` — issue (non-blocking): the lock waits
  without a limit, and does not hold what its comment says when it matters. `record` gives up after 10 seconds and
  releases the turn while its statement still runs and still holds its connection, so on a slow database the next report
  takes another connection. Meanwhile up to 600 reports a minute can arrive and queue, long after their callers have gone.
  No test covers the lock: `LeaveChangesSuite`, which the resolution names, calls `record` directly.
  Suggestion: `tryLock` for a second or two, then `503`, which the reporter already answers by sending the whole total
  again; keep the turn until the statement's future completes, not until the wait ends. Test it with a `LeaveChanges`
  that blocks and records how many are inside at once.
  Resolved: a report waits two seconds for its turn and is then answered as unavailable, which the reporter sends again; the database ends the statement before the node gives up on it. `TurnsSuite` holds one at a time, the bound and the release, e5888d6
- `controlplane/src/main/scala/ankka/controlplane/leaves/LeaveChanges.scala:167` — issue (non-blocking, if-minor): the SQL
  text now differs with the number of leaves in a report. The journal's pool keeps up to 5,000 prepared statements a
  connection (`statement-cache-size`, Pekko's default), so each size up to 1,000 is a new prepared statement on every
  connection it reaches, of up to 5,000 parameters. The statement it replaces was one text. A sender needs that
  many distinct leaves naming its service, so it is slow to reach. Read, not measured.
  Suggestion: one fixed text with the entries in one parameter, such as `jsonb_to_recordset($1::jsonb)`; it also removes
  the `VALUES` building.
  Resolved: one text, the entries in one JSON parameter; not measured, e5888d6
- `modules/grpc/src/main/scala/ankka/grpc/Admission.scala:235` and `modules/http/src/main/scala/ankka/http/HttpServer.scala:1160`
  — issue (non-blocking): a streamed request cut by its token's end counts as *refused*, since `401` and
  `UNAUTHENTICATED` do, although the parts before the cut were applied. A service can therefore change things as it
  streams, let the token run out, and the person reads "0 made, 1 refused". Before the fix such a request counted as made.
  Suggestion: count a cut request as answered, since its handler had begun; or say on the limitations page that a refused
  one may have changed something, which today only says what was changed stays changed.
  Resolved: said on the limitations page, that a request cut short counts as refused though what it had changed stays changed, fc59ddf
- `samples/shopping-cart-java/src/test/scala/ankka/javasdk/testkit/ActingSamplesSuite.scala:101` — issue (non-blocking):
  the tests of the changed samples pass with the old code. Java's and Kotlin's (`ActingSamplesTest.kt:107`) have the
  orders service answer `409`, which is what the samples said for every failure before; TypeScript's `acting.test.ts`
  has no failed order at all. Python's answers `404` and does show it.
  Suggestion: answer `404` in Java and Kotlin, add the case to TypeScript, and assert the text as well.
  Resolved: Java and Kotlin answer `404` and assert the text; TypeScript has the case, 68ab409
- `docs/build/acting-for-a-person.md:836` — issue (non-blocking): the page tells an author that an *answered* stream ends
  with the token, and not that a request they read as a stream fails part way. The author of such a route has to know that
  its reads can fail with `401` (`UNAUTHENTICATED` in gRPC) after some parts were applied; only the limitations page says so.
  Not blocking: no language's sample or page is behind another's, and the limitation is written.
  Suggestion: one sentence there, with the advice to apply an upload whole at its end or to make each part safe to repeat.
  Resolved: said there, with the advice, fc59ddf

### Nits

- `modules/http/src/test/scala/ankka/http/LeaveBodySuite.scala:91` and
  `modules/grpc/src/test/scala/ankka/grpc/ActingAdmissionSuite.scala:273` — nitpick (non-blocking): the token has one to two seconds
  left when signed, and the first part must be admitted and read within them; a slow runner fails both for no fault. It
  cannot pass falsely. Four or five seconds left and a later second part would cost little.
  Resolved: four to five seconds left, and the late part at six, a2194f7
- `modules/grpc/src/test/scala/ankka/grpc/ActingAdmissionSuite.scala:259` — nitpick (non-blocking): the two-way method goes
  through the same `inboundOf`, and no test sends it a late part. Removing it from `BidiStream` leaves everything green.
  Resolved: a two-way call's late part has its own test, a2194f7
- `controlplane/src/test/scala/ankka/controlplane/leaves/LeaveChangesSuite.scala:100` — nitpick (non-blocking): the totals
  asserted are the same when each entry is its own statement, as before. The test proves the fold, not the one statement;
  the thousand leaves are checked at the first and the last only.
  Resolved: each of the thousand leaves is checked. That it is one statement is still read from the code, not proved by a test, e5888d6
- `specs/074-changing-for-a-person/contracts/runtime.md:49` — nitpick (non-blocking): "Streams … the existing rule; nothing
  new" is no longer so; the contract should state how a request being sent ends.
  Left: nit. `contracts/` is part of the signed design; `docs/build/acting-for-a-person.md` says how such a request ends.
- `docs/deploy/upgrading.md:169` — nitpick (non-blocking): the row for Java and Kotlin speaks of a record pattern, which
  Kotlin does not have; a Kotlin author has only the `Leaves` implementation to change.
  Resolved: the row is split, fc59ddf

### Questions

- `controlplane/src/main/scala/ankka/controlplane/leaves/LeaveEndpoint.scala:150` — question: is a node whose follower has
  fallen behind, or stopped, seen by anything? The first round's answer holds for ordinary lag. Its last clause does not:
  a token is issued from the leave's entity and not from the node's index (`:115`), and a token that allows changes is
  never used at the control plane, so such a node goes on issuing them while it drops their reports with `204`. If its
  readiness covers a stopped follower, that settles it; otherwise answer `503` for a leave the index does not know, or
  name it in the limitations.
  Answered: the clause was wrong: such a node does go on issuing them. A follower does not stop, it is run again from where it was within thirty seconds (`JournalFollower`), so what is lost is what is reported while a node cannot read its journal. No readiness check was found or added for it; the limitations page names it, fc59ddf

### Whether each resolution holds

`review.md`, first round:

| Finding | Holds |
|---|---|
| No attack review | Yes. The report is there, every finding is answered, and the playbook has ANKKA-15 and ANKKA-16. |
| A marked `GET` counted | Yes. One condition, asked by both places; the new case fails without it. |
| Breaks not on the upgrade page | Yes for the page. The `!` and `BREAKING CHANGE:` wait for the pull request; no commit carries them yet. |
| `Leaves.token` says five minutes | Yes. |
| Misplaced comment | Yes. |
| List of refusal reasons | Yes. |
| Samples answer `409` for all | Yes in the code and on the page; the tests do not show it (above). |
| Can a true report be lost | In the main; one clause is wrong (Questions). |

`attack-review.md`:

| Finding | Holds |
|---|---|
| 1. A request still being sent | In part. HTTP streams, client streams and two-way calls: yes. gRPC methods that take one request: no (above). |
| 2. One report, a thousand statements | Yes for the fan-out and the order rows are locked in. The turn is weaker than said, and untested (above). |
| Whose the services are | Yes, in the limitations. |
| A reference imitates a line | In part: ASCII blanks only (above). |
| No file of refusals | Yes, in the limitations. |
| A service known by its name | Yes, in the limitations. |
| A count is the service's word | Yes, in the limitations. |
| Least bound `1m` | Yes; `LeaveSettings.ShortestChangeBound` is one minute. |

### Praise

- `modules/http/src/main/scala/ankka/http/LeaveBody.scala:17` — praise: the token is asked about after the read, where the
  waiting is, so a read that blocked past the end hands on nothing; and the end of the body is always told.
- `controlplane/src/main/scala/ankka/controlplane/leaves/LeaveChanges.scala:93` — praise: folding is what makes the one
  statement legal, since PostgreSQL refuses to update a row twice in one `ON CONFLICT`. Taking the fold out turns the
  Postgres suite red, and `ORDER BY` keeps two nodes locking rows in one order.

### Checks applied

- **General groups:** correctness, error handling, concurrency, security, data, performance, tests, compatibility,
  documentation, commit hygiene. **Skipped:** dependencies (none changed) and the pull request template (none yet).
- **Language skills:** Scala in full; the one changed line each of Java, Kotlin and TypeScript by reading.
- **Run here:** `docs check` (121 pages, no problems), and the folding expression against six characters in a JVM.
- **Not run:** every sbt and SDK suite, since an sbt server this review did not start may be using this worktree. That a test fails
  without its fix was judged by reading.
