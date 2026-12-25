# Review: feat(073): a service acts for a person, on that person's leave (origin/main...073-acting-for-a-person, at 4771d34)

**Verdict:** Request changes
**What it does:** A service whose descriptor says so asks a person for a leave, is answered from the console or the CLI, and takes five-minute tokens the control plane signs, with which it reads the control plane and other services as that person. Routes say whether they only read or refuse acting services. The change also adds `HEAD` for `GET` routes, members limited to named projects, a may-read question, when a status began, and a stand-in for the control plane on a laptop and in the test kits, in all seven SDKs.
**Should it exist:** yes. Nothing on the platform lets a service read what a person may read without holding that person's own credential. The change reuses the machine-token keys and the one token verifier, and does not touch the identity provider.
**Read:**
- In full: `spec.md`, `plan.md`, `data-model.md`, the token, control-plane and runtime contracts; every file under `controlplane/src/main/.../leaves/`; the main-source diffs of `controlplane`, `controlplane-api`, `modules/http`, `modules/grpc`, `modules/auth-oidc`, `modules/runtime`, `modules/sdk`, `modules/mcp`, `modules/testkit`, `sidecar`, `crd`, `operator`, `modules/sdk-java`, `modules/agent-java` and the CLI's leaves, desk and local-console code; the `.proto` and kustomization diffs; the hand-written SDK code of Python, TypeScript, Go, Rust and Kotlin; the console's routes and client; `docs/build/acting-for-a-person.md` and `docs/platform/acting-for-people.md`.
- Skimmed: `tasks.md`, `research.md`, the features, the control plane, gRPC and sidecar suites (their cases, and the bodies of `ActingAdmissionSuite` and `ActingRulesSuite`), the console's end-to-end tests, the other `docs/` diffs, the integration kits of Python, TypeScript and Go, the rest of the CLI's local plan.
- Not read: the generated stubs under `sdks/`; the rendered copies under `ankka.g8/` and `marketplace/`; `quickstart.md` and the protocol, SDK and local contracts beyond a grep; the Rust integration kit and `testkit/leaves.rs`; `TestLeaves.java`; the unit-kit changes; the console's fake control plane and schemas; most test bodies; the conformance cases' bodies.
- Opened outside the diff: `AclAnyOfSuite`, the router's path handling, `REVIEW.md`, the reviews of 070 to 072.
- Needs another reader: the adversarial security review `REVIEW.md` asks for (see Blocking).

**Size:** 719 files, +46,375 -1,772; about +34,600 -1,400 hand-written. That is far above the size where defects are found reliably. `plan.md` records that the person was offered a split and declined it. The split this review would accept: `HEAD`, a status's `since`, may-read and members of named projects each stand alone, and the leave follows them.

## Blocking

- `modules/grpc/src/main/scala/ankka/grpc/Admission.scala:168` — issue (blocking): in a gRPC `Acl.anyOf`, a method that refuses a service acting for a person is opened by any other member that admits it, so a read-only leave does not hold there.
  The first member that admits wins, and `ActingRefused` is consulted only when none does. With `Acl.anyOf(people, Acl.allowCallers(Callers.service("meetings", "smith")))`, `smith` sending a token under a read-only leave to a method not marked `onlyReading`, or to one marked `refusingActingServices`, is refused by `people` and then admitted by its certificate. The same is true of an organization's refusal and of the leave's reach. The method runs with no principal, so nothing records that it was asked in the person's name.
  HTTP decides the opposite (`modules/http/src/main/scala/ankka/http/Admission.scala:69`) and says why: a read-only leave "would otherwise be no bar". It breaks FR-018 and FR-019. It also contradicts `.claude/rules/runtime.md` ("its refusal is final") and `docs/build/acting-for-a-person.md:746` ("refuses here too"). `ActingRulesSuite:136` holds HTTP to it in both orders; `ActingAdmissionSuite` has no `anyOf` case. This was confirmed by reading and not by a run.
  Suggestion: in the `AnyOf` branch, decide the members as HTTP does and answer the first `ActingRefused` before looking for one that admits. Add the case to `ActingAdmissionSuite` in both orders, with the workload asking as itself still admitted.
  Resolved: the gRPC `anyOf` answers a refusal of an acting service before it looks for a member that admits, in both orders, with the workload asking as itself still admitted; `ActingAdmissionSuite` was seen red without it, e43e628
- `specs/073-acting-for-a-person/` — issue (blocking): there is no `attack-review` report, and `REVIEW.md` (Security) makes a missing one "Request changes".
  The change adds endpoints, a credential, a descriptor field, ACL rules and caller-supplied values. No file of the feature mentions the skill and `tasks.md` has no task for it.
  Suggestion: run `attack-review` on this range with `.claude/attack-playbook.md`, keep its report beside this one, and answer every finding in it on the pull request. The playbook is unchanged by this branch. It should gain the question the first finding raises: where one ACL admits by two credentials, can a request refused under one be admitted under the other?
  Resolved: the attack review ran on this range; its report, with an answer under every finding, is `attack-review.md`, and the playbook gained ANKKA-13 and ANKKA-14, 29908d4

## Should fix

- `modules/http/src/main/scala/ankka/http/Admission.scala:78` — issue (non-blocking): the test kits can show a route admitting what a cluster refuses.
  The finality rule is skipped when `context.leave` is empty. `asActing` sets the local principal and leaves `context.leave` empty, so an `anyOf(people, allowCallers(…))` route asked with both the acting header and a caller header is admitted in a test and refused on the platform. `asActing` promises that "the route answers it as it would in a cluster", and the other kits and the documentation say the same.
  Suggestion: drop the `context.leave.isEmpty` guard. `ActingForbidden` is only ever produced for an acting principal, so its presence is the condition. If the laziness matters, key the guard on a leave or a local acting principal.
  Resolved: the rule holds for whatever acts, a leave's token or a test kit's local principal; the case is in `ActingRulesSuite`, e43e628
- `docs/build/acting-for-a-person.md:39` — issue (non-blocking): neither the page nor its Scala sample tells a service to check who gave the leave.
  An edge case in the spec (`spec.md:470`) says the service "learns who that was and decides whether that is the person it meant". The page never says it. The Scala `AssistantEndpoint` discards the person (`LeaveOutcome.Given(leave, _, _)`), sits under `Acl.AllowAll`, and answers `GET /orders/{leave}` with a person's orders to whoever holds the id. Samples are copied, and this one makes a service that reads one person's data for another.
  Suggestion: add a short paragraph on comparing the subject with the person the conversation belongs to, and on answering what is read to that person alone. Have the sample authenticate its caller and compare `person.subject`, in each of the seven tabs.
  Resolved: the page says to compare the person who gave the leave with who asks, and in all seven languages the sample admits only signed-in callers and reads under a leave only for whoever gave it, with a test that refuses another person, 4c85b93 and 6c4338d
- `controlplane/src/main/scala/ankka/controlplane/leaves/LeaveReads.scala:61` — issue (non-blocking): an acting service chooses how many rows a leave has in `leave_reads`.
  The key is the method and the raw path, up to 500 characters, and a `404` counts as refused. A loop over invented project names therefore writes a row for each request. Tokens are limited per leave but reads under one are not. The rows are kept for ninety days after the leave ends, and `GET /leaves/{id}/reads` answers them all with no page.
  Suggestion: cap the distinct readings of one leave, and count what is past the cap under one row such as `other`. Say the cap on `docs/platform/acting-for-people.md`.
  Resolved: a leave lists at most 1,000 different readings and counts the rest as `other`; documented, 46e36ec
- `controlplane/src/main/scala/ankka/controlplane/leaves/LeaveEndpoint.scala:48` — issue (non-blocking): asking for a leave has no limit, while taking a token and entering a code each have one.
  Each `POST /leaves` makes an entity, a timer and a listing row. One service in a retry loop fills the journal and the timer table of every organization's control plane.
  Suggestion: hold it per service with the limiter `issued` and `answers` already use.
  Resolved: a service asks for at most 30 leaves a minute on one instance, then `429`; documented, 46e36ec
- `modules/sdk/src/main/scala/ankka/sdk/Leaves.scala:96`, `modules/sdk-java/src/main/java/ankka/javasdk/leaves/LeaveToken.java:6`, `sdks/go/leaves.go:82` — issue (non-blocking): printing a token prints the credential.
  The page says "never log it". The Python type leaves the value out of its `repr` and the Rust type out of its `Debug`. The Scala case class, the Java record (and so Kotlin) and the Go struct write it whole in a log line or an exception message. A TypeScript token object does as well.
  Suggestion: override `toString` in Scala and Java, give the Go type `String` and `GoString`, and give the TypeScript object an inspection that hides `value`. Hold each with one test.
  Resolved: the token prints without its value in Scala, Java, Kotlin, Go and TypeScript, each held by a test, 8b1c541, bbea767 and 396bbe8
- `docs/build/grpc-endpoints.md` — todo (non-blocking): the gRPC page does not mention the marks, and no page shows one.
  A read-only leave opens no gRPC method without `onlyReading`, so an author on this page needs to know it exists. The acting page has one sentence, and `java-sdk.md` one line. `principal()` on a Java `GrpcEndpoint` is new too.
  Suggestion: a short section with a Scala, Java and Kotlin tab, and an omission note for the other four that `limitations.md` already backs.
  Resolved: a section on the marks, and the page's Scala and Java samples mark `GetCart`; the page's existing omission note covers Kotlin, which uses the Java class, and the other four, 6c4338d
- `specs/073-acting-for-a-person/tasks.md:246` — todo (non-blocking): T095, the cluster suites, is not done.
  The delay before a new key signs and the wait before a leave's first token exist because of a second control plane instance, and `LeavesClusterFeatures` is the only suite that runs two. Nothing on this branch shows them passing. T107 is open too, and is the run in progress.
  Suggestion: run the suites T095 names before the pull request leaves draft, and link the run.
- `specs/073-acting-for-a-person/spec.md:712` — issue (non-blocking): SC-003 is not what was built.
  It says no token is admitted "anywhere more than five minutes" after a leave ends. A service admits one for its five minutes and a minute of clock difference, and both pages and `limitations.md` say six. FR-039 has the same drift: it asks for the answer the person's own token would get, and a platform administrator is answered `false`, as `control-plane-api.md:1012` says.
  Suggestion: correct both in the spec, since the documentation is right.
  Resolved: the person chose to correct the spec; SC-003 says six minutes and FR-039 leaves administrator standing out, 5953028

## Nits

- `controlplane/src/main/scala/ankka/controlplane/leaves/LeaveEndpoint.scala:251` — nitpick (non-blocking): two doc comments are stacked on `refuses`; the first belongs to `declares`.
  Resolved: each comment is on its own method, 46e36ec
- `kustomization/overlays/cloud/kustomization.yaml:913`, `kustomization/overlays/local/kustomization.yaml:649` — nitpick (non-blocking): the acting replacements were inserted between the comment on request limits and the block it describes, so it now introduces the wrong one.
  Resolved: the comment is back above its block in both overlays, 3881602
- `controlplane/src/main/scala/ankka/controlplane/leaves/LeaveRows.scala:39` — nitpick (non-blocking): `standingOf` has no index to use, and it runs on every apply of a service that does not declare acting, which is nearly all of them. An index or a check that the service ever had a leave would do.
  Left: nit
- `cli/src/main/scala/ankka/cli/console/ConsoleServer.scala:268` — nitpick (non-blocking): a desk's answer with an empty body becomes `200` whatever its status was. Keep the status and only fill in the body.
  Resolved: the desk's status is kept, 5227942
- `sdks/go/leaves.go:113` — nitpick (non-blocking): an internal fault of the runtime is a `*LeaveRefusedError` in Go. Python and TypeScript say it is not a refusal, with a comment giving the reason. The Rust crate makes it `Refused` as well, but documents that.
  Resolved: an internal fault is an error of its own in Go, bbea767

## Questions

- `controlplane/src/main/scala/ankka/controlplane/auth/Authorization.scala:270` — question: is a listing allowed to trail? `GET /organizations` and `GET /projects` decide an organization's refusal and a member's limit from a view's rows, while every other route asks the entity. FR-027, FR-034, SC-004 and SC-010 say the next request. If the view's delay is accepted, as it is for membership, the spec should say so; if not, the refusal and the limit need the entity here.
  Answered: not allowed to trail; both listings now ask the entity for the refusal and the limit, 46e36ec
- `controlplane/src/main/scala/ankka/controlplane/leaves/LeaveEndpoint.scala:228` — question: may a member limited to `shop` give a leave to a service of `lab`? `mayGive` asks only for a role in the organization, which is FR-045 to the letter. But the terms shown name a project that FR-042 and SC-011 say is, to them, as if it never existed. Checking the limit here would settle it, or a line in the spec saying the code is an exception.
  Answered: no, the person decided; such a code reads as one that is not open, FR-045 says so and a scenario holds it, 5953028 and 46e36ec
- `specs/073-acting-for-a-person/contracts/runtime.md:71` — question: should a read the admitter refused be counted? The contract says the observer sees "the admitter its refusal" and `control-plane.md:51` that "each answer and refusal is counted". The observer finds the leave through the principal, which a refused request does not have, so a `403` for "the leave is read only" counts nowhere. FR-030 speaks of readings only, so correcting the contract may be all it needs.
  Answered: yes, it is counted; the observer now finds the leave on the request, so a read the admitter refused counts as refused, 46e36ec

## Praise

- `modules/http/src/main/scala/ankka/http/Admission.scala:58` — praise: the comment names the attack the ordering rule stops, and `ActingRulesSuite` proves it in both orders and with the workload asking as itself. The same care carried to gRPC closes the first finding.
- `controlplane/src/test/scala/ankka/controlplane/JournalFollowerSuite.scala:36` — praise: writing the leave index found that a node stopped hearing of deploy-token revocations after some ten seconds. The fix covers both indexes, and the suite waits long enough to fail without it.
- `controlplane/src/test/scala/ankka/controlplane/leaves/LeaveContractSuite.scala:19` — praise: one contract runs against the stand-in and the real control plane, so a test kit that drifts from the platform goes red.
- `sdks/python/src/ankka/leaves.py:228` — praise: the Python, TypeScript, Go and Rust SDKs each refuse an empty list of organizations before it is sent, because the protocol would read it as all of them.
- `cli/src/main/scala/ankka/cli/console/ConsoleServer.scala` — praise: the local console keeps the desk's secret in its own process, and takes a change only as JSON, so a page of another origin cannot give a leave.

## Out of scope

- note: `docs/build/calling-services.md:3` says "in any of the six languages"; there are seven. It was so before this change, and one word fixes it.
  Resolved: seven, 6c4338d

## Checks applied

**General checklist:** applied: correctness, design and scope, error handling, concurrency, security (a review, not a substitute for `attack-review`), data (one new table made by code, no DDL file), performance, tests, observability, API and compatibility, documentation, commit hygiene. Skipped: dependencies, as none was added. All thirty-two commit headers are Conventional Commits. There is no pull request, so no description, template or CI result was checked.
**Languages:** `pr-review-scala`, `-typescript`, `-python`, `-go` and `-rust` (bundled), on the main sources. `pr-review-java` and `pr-review-kotlin` were not loaded; those diffs were read with the general checklist, and are thin facades over the Scala SDK.
**Every language in the documentation:** held to `REVIEW.md`. The four tab sets of `acting-for-a-person.md` and the new one in `testing.md:1504` show Scala, Java, Kotlin, Python, TypeScript, Rust and Go, in that order. What a language lacks (the answers-for-caller mark, gRPC marks) is in `limitations.md` with its reason. No page, sample or limitations entry is missing for a supported language. The tabs were counted by a script; `docs check` was not run.
**Model check:** `plan.md` says there is no protocol and why, which `models.md` accepts.
**Project rules:** `CLAUDE.md`, `REVIEW.md`, `testing.md`, `models.md`, the 073 sections of `control-plane.md` and `runtime.md`, the attack playbook. Formatting and unused code are left to scalafmt, `-Werror`, mypy, `tsc` and rustfmt.
**Tests:** not run. The branch's full `sbt test` is in progress in this worktree, and the task forbids others.
