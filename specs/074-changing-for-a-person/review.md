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
