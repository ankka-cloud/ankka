# Review: feat(073): a service acts for a person, on that person's leave (origin/main...073-acting-for-a-person, at 816f586)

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
  Resolved: the gRPC `anyOf` answers a refusal of an acting service before it looks for a member that admits, in both orders, with the workload asking as itself still admitted; `ActingAdmissionSuite` was seen red without it, 418026c
- `specs/073-acting-for-a-person/` — issue (blocking): there is no `attack-review` report, and `REVIEW.md` (Security) makes a missing one "Request changes".
  The change adds endpoints, a credential, a descriptor field, ACL rules and caller-supplied values. No file of the feature mentions the skill and `tasks.md` has no task for it.
  Suggestion: run `attack-review` on this range with `.claude/attack-playbook.md`, keep its report beside this one, and answer every finding in it on the pull request. The playbook is unchanged by this branch. It should gain the question the first finding raises: where one ACL admits by two credentials, can a request refused under one be admitted under the other?
  Resolved: the attack review ran on this range; its report, with an answer under every finding, is `attack-review.md`, and the playbook gained ANKKA-13 and ANKKA-14, 9b1141f

## Should fix

- `modules/http/src/main/scala/ankka/http/Admission.scala:78` — issue (non-blocking): the test kits can show a route admitting what a cluster refuses.
  The finality rule is skipped when `context.leave` is empty. `asActing` sets the local principal and leaves `context.leave` empty, so an `anyOf(people, allowCallers(…))` route asked with both the acting header and a caller header is admitted in a test and refused on the platform. `asActing` promises that "the route answers it as it would in a cluster", and the other kits and the documentation say the same.
  Suggestion: drop the `context.leave.isEmpty` guard. `ActingForbidden` is only ever produced for an acting principal, so its presence is the condition. If the laziness matters, key the guard on a leave or a local acting principal.
  Resolved: the rule holds for whatever acts, a leave's token or a test kit's local principal; the case is in `ActingRulesSuite`, 418026c
- `docs/build/acting-for-a-person.md:39` — issue (non-blocking): neither the page nor its Scala sample tells a service to check who gave the leave.
  An edge case in the spec (`spec.md:470`) says the service "learns who that was and decides whether that is the person it meant". The page never says it. The Scala `AssistantEndpoint` discards the person (`LeaveOutcome.Given(leave, _, _)`), sits under `Acl.AllowAll`, and answers `GET /orders/{leave}` with a person's orders to whoever holds the id. Samples are copied, and this one makes a service that reads one person's data for another.
  Suggestion: add a short paragraph on comparing the subject with the person the conversation belongs to, and on answering what is read to that person alone. Have the sample authenticate its caller and compare `person.subject`, in each of the seven tabs.
  Resolved: the page says to compare the person who gave the leave with who asks, and in all seven languages the sample admits only signed-in callers and reads under a leave only for whoever gave it, with a test that refuses another person, 6edc051 and 8916901
- `controlplane/src/main/scala/ankka/controlplane/leaves/LeaveReads.scala:61` — issue (non-blocking): an acting service chooses how many rows a leave has in `leave_reads`.
  The key is the method and the raw path, up to 500 characters, and a `404` counts as refused. A loop over invented project names therefore writes a row for each request. Tokens are limited per leave but reads under one are not. The rows are kept for ninety days after the leave ends, and `GET /leaves/{id}/reads` answers them all with no page.
  Suggestion: cap the distinct readings of one leave, and count what is past the cap under one row such as `other`. Say the cap on `docs/platform/acting-for-people.md`.
  Resolved: a leave lists at most 1,000 different readings and counts the rest as `other`; documented, 1047d3c
- `controlplane/src/main/scala/ankka/controlplane/leaves/LeaveEndpoint.scala:48` — issue (non-blocking): asking for a leave has no limit, while taking a token and entering a code each have one.
  Each `POST /leaves` makes an entity, a timer and a listing row. One service in a retry loop fills the journal and the timer table of every organization's control plane.
  Suggestion: hold it per service with the limiter `issued` and `answers` already use.
  Resolved: a service asks for at most 30 leaves a minute on one instance, then `429`; documented, 1047d3c
- `modules/sdk/src/main/scala/ankka/sdk/Leaves.scala:96`, `modules/sdk-java/src/main/java/ankka/javasdk/leaves/LeaveToken.java:6`, `sdks/go/leaves.go:82` — issue (non-blocking): printing a token prints the credential.
  The page says "never log it". The Python type leaves the value out of its `repr` and the Rust type out of its `Debug`. The Scala case class, the Java record (and so Kotlin) and the Go struct write it whole in a log line or an exception message. A TypeScript token object does as well.
  Suggestion: override `toString` in Scala and Java, give the Go type `String` and `GoString`, and give the TypeScript object an inspection that hides `value`. Hold each with one test.
  Resolved: the token prints without its value in Scala, Java, Kotlin, Go and TypeScript, each held by a test, bd08ee6, a5b5150 and 3889439
- `docs/build/grpc-endpoints.md` — todo (non-blocking): the gRPC page does not mention the marks, and no page shows one.
  A read-only leave opens no gRPC method without `onlyReading`, so an author on this page needs to know it exists. The acting page has one sentence, and `java-sdk.md` one line. `principal()` on a Java `GrpcEndpoint` is new too.
  Suggestion: a short section with a Scala, Java and Kotlin tab, and an omission note for the other four that `limitations.md` already backs.
  Resolved: a section on the marks, and the page's Scala and Java samples mark `GetCart`; the page's existing omission note covers Kotlin, which uses the Java class, and the other four, 8916901
- `specs/073-acting-for-a-person/tasks.md:246` — todo (non-blocking): T095, the cluster suites, is not done.
  The delay before a new key signs and the wait before a leave's first token exist because of a second control plane instance, and `LeavesClusterFeatures` is the only suite that runs two. Nothing on this branch shows them passing. T107 is open too, and is the run in progress.
  Suggestion: run the suites T095 names before the pull request leaves draft, and link the run.
  Resolved: all four pass on amd64 and arm64: [LeavesClusterFeatures](https://github.com/ankka-cloud/ankka/actions/runs/51770073901) on 7741a77, once its check of the code limit was corrected there; [CrossProjectRouteGrantsFeatures](https://github.com/ankka-cloud/ankka/actions/runs/51757317911), [CrossProjectMachinesFeatures](https://github.com/ankka-cloud/ankka/actions/runs/51757321141) and [EndToEndClusterSuite](https://github.com/ankka-cloud/ankka/actions/runs/51757324327) on 0c8207b, 7741a77
- `specs/073-acting-for-a-person/spec.md:712` — issue (non-blocking): SC-003 is not what was built.
  It says no token is admitted "anywhere more than five minutes" after a leave ends. A service admits one for its five minutes and a minute of clock difference, and both pages and `limitations.md` say six. FR-039 has the same drift: it asks for the answer the person's own token would get, and a platform administrator is answered `false`, as `control-plane-api.md:1012` says.
  Suggestion: correct both in the spec, since the documentation is right.
  Resolved: the person chose to correct the spec; SC-003 says six minutes and FR-039 leaves administrator standing out, 14ce7aa

## Nits

- `controlplane/src/main/scala/ankka/controlplane/leaves/LeaveEndpoint.scala:251` — nitpick (non-blocking): two doc comments are stacked on `refuses`; the first belongs to `declares`.
  Resolved: each comment is on its own method, 1047d3c
- `kustomization/overlays/cloud/kustomization.yaml:913`, `kustomization/overlays/local/kustomization.yaml:649` — nitpick (non-blocking): the acting replacements were inserted between the comment on request limits and the block it describes, so it now introduces the wrong one.
  Resolved: the comment is back above its block in both overlays, 1b77279
- `controlplane/src/main/scala/ankka/controlplane/leaves/LeaveRows.scala:39` — nitpick (non-blocking): `standingOf` has no index to use, and it runs on every apply of a service that does not declare acting, which is nearly all of them. An index or a check that the service ever had a leave would do.
  Left: nit
- `cli/src/main/scala/ankka/cli/console/ConsoleServer.scala:268` — nitpick (non-blocking): a desk's answer with an empty body becomes `200` whatever its status was. Keep the status and only fill in the body.
  Resolved: the desk's status is kept, f646673
- `sdks/go/leaves.go:113` — nitpick (non-blocking): an internal fault of the runtime is a `*LeaveRefusedError` in Go. Python and TypeScript say it is not a refusal, with a comment giving the reason. The Rust crate makes it `Refused` as well, but documents that.
  Resolved: an internal fault is an error of its own in Go, a5b5150

## Questions

- `controlplane/src/main/scala/ankka/controlplane/auth/Authorization.scala:270` — question: is a listing allowed to trail? `GET /organizations` and `GET /projects` decide an organization's refusal and a member's limit from a view's rows, while every other route asks the entity. FR-027, FR-034, SC-004 and SC-010 say the next request. If the view's delay is accepted, as it is for membership, the spec should say so; if not, the refusal and the limit need the entity here.
  Answered: not allowed to trail; both listings now ask the entity for the refusal and the limit, 1047d3c
- `controlplane/src/main/scala/ankka/controlplane/leaves/LeaveEndpoint.scala:228` — question: may a member limited to `shop` give a leave to a service of `lab`? `mayGive` asks only for a role in the organization, which is FR-045 to the letter. But the terms shown name a project that FR-042 and SC-011 say is, to them, as if it never existed. Checking the limit here would settle it, or a line in the spec saying the code is an exception.
  Answered: no, the person decided; such a code reads as one that is not open, FR-045 says so and a scenario holds it, 14ce7aa and 1047d3c
- `specs/073-acting-for-a-person/contracts/runtime.md:71` — question: should a read the admitter refused be counted? The contract says the observer sees "the admitter its refusal" and `control-plane.md:51` that "each answer and refusal is counted". The observer finds the leave through the principal, which a refused request does not have, so a `403` for "the leave is read only" counts nowhere. FR-030 speaks of readings only, so correcting the contract may be all it needs.
  Answered: yes, it is counted; the observer now finds the leave on the request, so a read the admitter refused counts as refused, 1047d3c

## Praise

- `modules/http/src/main/scala/ankka/http/Admission.scala:58` — praise: the comment names the attack the ordering rule stops, and `ActingRulesSuite` proves it in both orders and with the workload asking as itself. The same care carried to gRPC closes the first finding.
- `controlplane/src/test/scala/ankka/controlplane/JournalFollowerSuite.scala:36` — praise: writing the leave index found that a node stopped hearing of deploy-token revocations after some ten seconds. The fix covers both indexes, and the suite waits long enough to fail without it.
- `controlplane/src/test/scala/ankka/controlplane/leaves/LeaveContractSuite.scala:19` — praise: one contract runs against the stand-in and the real control plane, so a test kit that drifts from the platform goes red.
- `sdks/python/src/ankka/leaves.py:228` — praise: the Python, TypeScript, Go and Rust SDKs each refuse an empty list of organizations before it is sent, because the protocol would read it as all of them.
- `cli/src/main/scala/ankka/cli/console/ConsoleServer.scala` — praise: the local console keeps the desk's secret in its own process, and takes a change only as JSON, so a page of another origin cannot give a leave.

## Out of scope

- note: `docs/build/calling-services.md:3` says "in any of the six languages"; there are seven. It was so before this change, and one word fixes it.
  Resolved: seven, 8916901

## Checks applied

**General checklist:** applied: correctness, design and scope, error handling, concurrency, security (a review, not a substitute for `attack-review`), data (one new table made by code, no DDL file), performance, tests, observability, API and compatibility, documentation, commit hygiene. Skipped: dependencies, as none was added. All thirty-two commit headers are Conventional Commits. There is no pull request, so no description, template or CI result was checked.
**Languages:** `pr-review-scala`, `-typescript`, `-python`, `-go` and `-rust` (bundled), on the main sources. `pr-review-java` and `pr-review-kotlin` were not loaded; those diffs were read with the general checklist, and are thin facades over the Scala SDK.
**Every language in the documentation:** held to `REVIEW.md`. The four tab sets of `acting-for-a-person.md` and the new one in `testing.md:1504` show Scala, Java, Kotlin, Python, TypeScript, Rust and Go, in that order. What a language lacks (the answers-for-caller mark, gRPC marks) is in `limitations.md` with its reason. No page, sample or limitations entry is missing for a supported language. The tabs were counted by a script; `docs check` was not run.
**Model check:** `plan.md` says there is no protocol and why, which `models.md` accepts.
**Project rules:** `CLAUDE.md`, `REVIEW.md`, `testing.md`, `models.md`, the 073 sections of `control-plane.md` and `runtime.md`, the attack playbook. Formatting and unused code are left to scalafmt, `-Werror`, mypy, `tsc` and rustfmt.
**Tests:** not run. The branch's full `sbt test` is in progress in this worktree, and the task forbids others.

## Second round

The fixes, 816f586...61952fd, read on 2026-12-25.

**Verdict:** Approve with comments. The five under Should fix are expected before the pull request is marked ready.
**What it does:** Thirteen commits answer the first round and the attack review. Both servers now read a leave only from the service its token names, and gRPC's `anyOf` refuses finally. An organization's refusal ends its own services' leaves. Asking, naming organizations and read counts are bounded, and no token prints its value. The console cannot be framed, and the assistant sample answers a person's data to that person alone, in all seven languages.
**Should it exist:** yes. Each commit answers a finding or a decision recorded in the spec's Clarifications.
**Read:**
- In full: the main-source diffs of `modules`, `controlplane`, `controlplane-api`, `cli`, `operator`, `console/package`, `kustomization` and the SDKs; the test and sample diffs; the diffs of the spec, contracts, research, features, rule files, playbook and hand-written `docs/`.
- Skimmed: the rest of `docs/build/acting-for-a-person.md` and the leaves section of `docs/reference/control-plane-api.md`.
- Not read: the rendered copies under `ankka.g8/` and `marketplace/`.
- Opened outside the diff: `CallerSource`, `ControlPlaneAcl`, `ActingRules.check`, `Authorization`, `EdgeRendering.route` and `limit`, `OrganizationEntity.create`, `.claude/rules/kubernetes.md`, `docs/reference/limitations.md`, `docs/platform/organizations.md`, `gate.py`.

**Size:** 144 files, +3,024 -1,223, of which about two thirds are rendered copies of the documentation. One commit for each group of findings; no split needed.

### Earlier findings

From `review.md`:

| Finding | Resolution holds? |
|---|---|
| gRPC `anyOf` admits a refused acting service (blocking) | Yes. The refusal is looked for before a member that admits, in both orders, and the test covers the workload asking as itself. |
| No `attack-review` report (blocking) | Yes. The report is there, every finding has an answer, and the playbook gained ANKKA-13 and ANKKA-14. |
| A test kit admits what a cluster refuses | Yes. `maybeActing` covers the local principal too, in HTTP and gRPC. |
| The page and sample do not check who gave the leave | Yes for the finding, in seven languages, each with a test that refuses another person. The issuer is a new finding below. |
| `leave_reads` has no bound | Yes. |
| Asking for a leave has no limit | Yes. The limit is taken before anything is read or written. The API reference does not say it (below). |
| Printing a token prints the credential | Yes, in Scala, Java, Kotlin, Go and TypeScript. |
| The gRPC page does not mention the marks | Yes. |
| T095, the cluster suites | Open. Four runs on `61952fd` were in progress when this was written, `LeavesClusterFeatures` among them. |
| SC-003 and FR-039 are not what was built | Yes. |
| Doc comments stacked on `refuses` | Yes. |
| Kustomization comments over the wrong block | Yes, in both overlays. |
| `standingOf` has no index | Left, as a nit. `standingIn` is a second such query, but runs only on a refusal. |
| A desk's empty answer becomes `200` | Yes. Only a `204` is changed, with the reason. |
| Go calls a runtime's fault a refusal | Yes. |
| Question: may a listing trail? | Yes. `visible` asks each organization, and the test no longer waits. |
| Question: a limited member and another project's service | In the code, yes. Not in the documentation (below). |
| Question: is a refused read counted? | Yes. |
| "six languages" | Yes. |

From `attack-review.md`, asking also whether the fix can be got round and whether it broke an ordinary use:

| Finding | Resolution holds? |
|---|---|
| 1. The consent page can be framed | Yes. The headers go on every answer the middleware passes on, beside a host's own policy. Nothing in the repository frames the console. |
| 2. An organization's refusal leaves its services' leaves standing | Yes. The token route and open codes refuse at once, and a second look catches a listing that trails. One narrow order is a question below. |
| 3. A token works for whoever receives it | Yes. Both servers compare it, no other code reads a leave from a bearer, and the gateway is refused. Only a server with no TLS skips it. A call by hand through a public hostname is now refused, which the page says. |
| 4. Unchecked text at consent | Yes: refused when asked, and escaped when printed. It is stricter than it needs to be in two places (nits). |
| 5. `HEAD` goes round a limit that names `GET` | **In part.** `HEAD` is now limited, but in a count of its own and not in "the same count", as the resolution and the page say. |
| Note: an ACL a service writes can skip the acting rules | **In part.** Only when its principal keeps the leave's subject. |
| Note: a leave outlives the account | Yes, documented. Ending one person's leaves for them is said not to be built. |
| Note: the audience is not applied | Yes, documented. |
| Note: the sample is open to everybody | Yes. |
| Note: whoever deploys inherits the leaves | Yes, documented for people and operators. |
| Note: `LeaveIndex` keeps ended leaves for good | Yes. An hour is far longer than a token under one lives. |
| Note: an ended leave's token where a certificate also admits | Yes. The answer is sound: the service gains nothing it could not do as itself. |
| Nearby: the local console does not check `Host` | Yes, on every context. `localhost`, `127.0.0.1` and `[::1]` are still served, with or without a port. |
| Not checked: the broker | Answered by reading, and the missing claim is held by a test. Not run against a broker, as it says. |

### Blocking

None.

### Should fix

- `operator/src/main/scala/ankka/operator/EdgeRendering.scala:222` — issue (non-blocking): `HEAD` is not counted "in one count" with `GET`.
  `counted` adds `HEAD` as a second match of the same `HTTPRoute`. `.claude/rules/kubernetes.md:543` records what the gateway does with that: "each hostname, each match and each method of one `HTTPRoute` counts apart". So a rule of 10 a minute for `GET` allows 10 `GET` and 10 `HEAD`, and the handler runs 20 times. The way round to the wider limit is closed, which was the main point.
  The claim is wrong in the doc comment, in `docs/deploy/protect.md:70`, in `research.md` ("`HEAD` is counted with `GET`") and in the resolution. `protect.md:140` and `docs/reference/limitations.md:317` say the opposite of it. The test looks at the matches and cannot see the count. This was read, and not run against a gateway.
  Suggestion: say that a rule for `GET` holds `HEAD` to the same limit, counted apart, in all four places.
  Resolved: the code, `protect.md`, `research.md` and the attack review's resolution say that each method has a count of its own under the same limit, d3a72d0 and 9a1a6a0
- `modules/http/src/main/scala/ankka/http/ActingRules.scala:64` — issue (non-blocking): an authenticator that gives the person another subject still skips every acting rule.
  `named` adds the acting service only when `l.subject == principal.subject`. A service that reads `context.leave` and answers `Principal("customer-17")`, its own id for the person, gets a principal with no `acting`. A read-only leave then opens a `POST`, a route that refuses acting services and an organization that refuses them. In gRPC and HTTP `anyOf` nothing is final either. The resolution says that the rules hold "whatever it built", and the test covers only the equal subject.
  Suggestion: drop the comparison. A request that carries a verified leave is made by its acting service, whoever the principal is, so naming it refuses more and never less. Add the case with a mapped subject.
  Resolved: the comparison is gone, and the case with a mapped subject is in `ActingRulesSuite`, 06bee1d
- `docs/platform/acting-for-people.md:26` and `docs/reference/control-plane-api.md:1086` — issue (non-blocking): the new rules are missing where a reader looks for them.
  - The page says you can give leave to a service of an organization you are a member of. A member of named projects can no longer do so for another project's service, and nothing under `docs/` says it. The reference says the same at `GET /leaves/answer/{code}`, and `docs/platform/organizations.md` lists what such a member cannot do without it.
  - The reference was not changed at all. `POST /leaves` lacks the `429` past thirty a minute, the `400` for an organization that is not an id or for more than a hundred, and the `403` when the organization refuses. `GET /leaves/{leaveId}/reads` lacks `other`.

  Suggestion: add both, then run `just docs-sync`.
  Resolved: both pages and the reference say what a member of named projects may give, and the reference has the new refusals and `other`, 9a1a6a0
- `docs/build/acting-for-a-person.md:38` — issue (non-blocking): the page compares two subjects and does not say that they must come from one issuer.
  A subject is unique only within its issuer. `LeavePerson` holds the subject in the installation's identity provider and names no issuer, while the sample's caller may come from any issuer the service lists. A service that signs its visitors in with its own issuer alone refuses everybody. One that lists both would take a visitor for whoever has the same subject at the other. The page says which issuer the *called* route must list, and nothing of the asking one.
  Suggestion: say that the asking service must sign people in with the installation's issuer, and compare `principal.issuer` as well when it lists more than one.
  Resolved: the page says which issuer to sign people in with, and to check the principal's issuer when there are several, 9a1a6a0
- `specs/073-acting-for-a-person/sign-off.json:3` — todo (non-blocking): the sign-off is of the design before the five decisions.
  It was signed at 07:59, and `spec.md`, `contracts/control-plane.md`, `contracts/token.md` and `tasks.md` no longer have the digests it records. The features changed as well. The merge policy is `gated`, so `gate.py` will hold the pull request with `design-changed`.
  Suggestion: a declared signer signs again once T095 and T107 are ticked, since `tasks.md` is part of the design.
  Answered: true, and only a signer can settle it. The pull request is held until the person runs `/speckit-design --from sign-off`; the build never signs

### Nits

- `docs/build/acting-for-a-person.md:492` — nitpick (non-blocking): "A service running an older release of the runtime does not compare them" describes a runtime that does not exist. `LeaveTokens` is new on this branch, so an older runtime admits no token under a leave, as `research.md` says. The sentence warns of a hole there is not. The resolution of attack finding 3 and the comment at `LeavesCommand.scala:17` ("one of an earlier release did not") have the same slip.
  Resolved: the sentence and the comment are gone, 9a1a6a0 and d3a72d0
- `controlplane-api/src/main/scala/ankka/controlplane/api/Leaves.scala:62` — nitpick (non-blocking): refusing every format character refuses text people write. The zero-width joiner is one, so a reference with 👩‍💻 in it is answered `400`, and the non-joiner that Persian spelling uses is refused too. The message speaks of "line break or control character", which does not help. Letting U+200C and U+200D through, in both copies and in `plain`, keeps the protection against turned text.
  Resolved: the joiner and the non-joiner are let through, in both copies and in the CLI, 06bee1d and d3a72d0
- `controlplane-api/src/main/scala/ankka/controlplane/api/Leaves.scala:59` — nitpick (non-blocking): creating an organization checks its name and not its id, so `acme:eu` can exist and cannot be named in a leave. The comment says that an id can hold nothing else. A line in the comment, or `:` and `@` in the pattern, would do; the comma has to stay out, since `ReachClaim` is split on it.
  Resolved: `:` and `@` are taken, the comma is not and the comment says why, 06bee1d and d3a72d0
- `controlplane/src/main/scala/ankka/controlplane/leaves/LeaveReads.scala:127` — nitpick (non-blocking): the overshoot is one row for each read in flight at the bound, not one for each of two nodes. It is still small.
  Resolved: the comment says so, d3a72d0

### Questions

- `controlplane/src/main/scala/ankka/controlplane/leaves/LeaveLifecycle.scala:92` — question: can a leave given while the refusal is being written stand again later? `openTo` asks the organization and then `give` is written, so a refusal can fall between the two. That leave's `givenAt` is after the refusal's `at`, and `withRefusal` skips it. It opens nothing while the organization refuses. If an owner admits acting again within the leave's bound, it works, and the spec says that admitting "brings none back". Clocks that differ between two instances widen the gap. In the same way, a request still open when the organization is admitted again can be given. If both are accepted, a line in the spec settles it; otherwise `give` could ask the organization again after it writes.
  Answered: it could, and no longer can while the refusal stands: the consumer ends every leave of an organization that still refuses, whatever time it was given, with a test, d3a72d0. A request still open when the organization admits acting again may be given: it is not a leave, and the person answers it while it is admitted

### Praise

- `controlplane/src/test/scala/ankka/controlplane/leaves/LeaveUsingFeatures.scala:236` — praise: the scenario sends the same token from the wrong service, from the gateway and from the right service, and checks the counts after each. It cannot pass because the token was bad.
- `controlplane/src/test/scala/ankka/controlplane/leaves/LeaveDeclaringFeatures.scala:149` — praise: answering the question about listings turned an `eventually` into an assertion made at once, so a listing that trails again goes red.
- `console/e2e/tests/leaves.spec.ts:124` — praise: a real browser frames the page from the console's own origin, where the cookie is certain to be sent, and is refused.
- `sdks/rust/examples/shopping-cart/tests/acting.rs` — praise: Rust gained a whole endpoint for the page, so its tab shows what the other six do.

### Checks applied

**General checklist:** applied: correctness, design and scope, error handling, concurrency, security, data (the `leave_reads` statement; no schema change), performance, tests, observability, API and compatibility, documentation, commit hygiene. Skipped: dependencies, as none was added. The thirteen headers are Conventional Commits.
**Languages:** `pr-review-scala` (bundled) on the Scala diff. The Java, Kotlin, Python, TypeScript, Go and Rust changes are small and were read with the general checklist; their skills were not loaded this round.
**Every language in the documentation:** held to `REVIEW.md`. The changed tab set of `acting-for-a-person.md` shows the check on who gave the leave in all seven languages. The gRPC section shows Scala and Java, with Kotlin under the page's omission note; the page's `languages` leave out the other four, as before this change. No supported language is missing a page, a sample or a limitations entry. A script compared the included samples on the three changed `docs/build` pages with their sources, and they agree. `docs check` was not run, and the rendered copies were not compared.
**Model check:** no marked region changed, and `plan.md` still says why there is no model. The question above is the one order a model would have searched.
**Project rules:** `CLAUDE.md`, `REVIEW.md`, `testing.md`, `kubernetes.md` (the gateway), the changed parts of `control-plane.md` and `console.md`, the playbook, the merge policy.
**Tests:** not run, as the task asks. T107 is in progress in this worktree.
