# Attack review: 074, changing something for a person

Against `.claude/attack-playbook.md`, on `origin/main...18950e6`, 2026-12-29. Line numbers are that commit's.
Everything here was read and reasoned about; nothing was run, so no proof is above `read`. Commits after `18950e6`
were not reviewed.

**Verdict:** fix before release. Two findings; neither lets a service change something it was never given leave for.
**Touched:** CALLER, INPUT, ENFORCE, IDENTITY, SECRET, CONFIG, FAIL, LOGIC, VOLUME, NOTICE, ANKKA-1 to 11, 13 and 14.
**Not touched:** SUPPLY (`build.sbt`, `project/` and the npm, uv, Cargo and Go lock files are unchanged), ANKKA-12 (no
new waiting bound).
**Model:** no model in this change: nothing under `modules/agent` differs. MCP tools were read for one thing, that no
leave opens them.

Short paths: `cp/` is `controlplane/src/main/scala/ankka/controlplane/`, `http/` is
`modules/http/src/main/scala/ankka/http/`, `grpc/` is `modules/grpc/src/main/scala/ankka/grpc/`.

## Known already, from `review.md`

Not derived again: a `GET` in an endpoint marked for changes is counted as a change; breaks of the published API are
missing from the upgrade page; `Leaves.token` says five minutes; a misplaced comment in `grpc/Admission.scala`; the
wording of the list of refusals; three samples answer every failure alike; a report that reaches a control plane node
that has not yet heard of the leave is dropped and answered as taken (`cp/leaves/LeaveEndpoint.scala:147`).

From 073, and still so: `POST /leaves` has a rate and no overall bound; a leave outlives the person's account; whoever
can deploy to a service inherits its leaves. The last now covers changes too, and the page for operators says it.

## Blocks merge

None.

## Fix before release

### 1. A request that is still being sent goes on changing things after the leave has ended

- **What:** a token is checked when a request opens. An *answer* that streams is ended with the token; a *request*
  that streams is not. A marked route or method that acts on each part as it reads can be fed changes after the
  token, the leave and its bound are all over.
- **Where:** `http/HttpServer.scala:1266-1306` (`dispatchStreamedBody` hands the body over with no regard to
  `context.leave`; `remaining`, `:1378`, is used only for answers). `grpc/Binding.scala:212-224` (`ClientStream` has
  no bound; `answerWith`, `:343-346`, cuts only the answer of the other streaming kinds). `postStream`, `putStream`
  and every kind of gRPC method can be marked, and nothing at start refuses it.
- **Question:** IDENTITY-4, ENFORCE-4, ANKKA-7.
- **Starts as:** a service that holds a leave allowing changes at a service with such a route.
- **Request that shows it:** open `POST` on a marked `postStream` route that applies one line at a time, with a good
  token. The person ends the leave. Go on sending a line every few seconds: each is applied.
- **Gains:** changes made as the person for as long as the request is kept open, past "I end it", past the one-hour
  bound, and past a refusal by the installation or the organization. Over HTTP nothing found bounds the time: each
  read may wait 10 seconds (`ankka.http.body-timeout`), the server's idle timeout is per quiet minute, Pekko's
  request timeout starts at the request's *end*, and 5 GiB may be sent. Over gRPC the connection's age (2 minutes,
  ±10%, and 5 seconds' grace) ends it soon after. The change is counted once, when it ends.
- **Proof:** read. **Sure:** high that nothing bounds it; medium on how many services will have such a route.
- **Condition:** the named service's author marks a route or method that takes a stream and acts before its end. An
  upload that is applied whole at the end changes one thing, late.
- **Against the design:** the spec says that a request being handled when the leave ends is answered, and that "a
  change that takes long is followed by later requests". That holds for a request already received, and not for one
  whose sender decides how long it lasts. FR-022, SC-003 and `docs/reference/limitations.md:310-312` say two minutes.
- **Fix:** under a leave, fail the handler's next read once `leave.expiresAt` has passed: in the `InputStream` of
  `dispatchStreamedBody`, and in `Streams.Inbound` for client-streaming and two-way methods. Use one deadline for
  both halves of a call. Or refuse the mark at start on such routes, as a socket's is. Either way add a test that
  sends a part after the token's end and sees it unread.
- **Resolved:** a part that arrives once the token is over, with the minute for clocks, is not handed on: the HTTP read fails as `401`, the gRPC call ends `UNAUTHENTICATED`. Tested by `LeaveBodySuite` and `ActingAdmissionSuite`, each seen to fail without it, db382ef.

### 2. One report of changes can hold the control plane's database for a thousand statements

- **What:** a report may carry 1,000 entries, and may name the same leave in all of them. Each entry becomes its own
  `INSERT … ON CONFLICT` with two sub-selects, one after another in one transaction. The limit counts reports, not
  entries.
- **Where:** `cp/leaves/LeaveEndpoint.scala:142-151` (`named` is filtered, never folded; 600 reports a minute for a
  service on each node, `:378`); `cp/leaves/LeaveChanges.scala:44` and `:157-179`;
  `modules/runtime/src/main/scala/ankka/runtime/Database.scala:51-74`.
- **Question:** VOLUME-4, VOLUME-1.
- **Starts as:** somebody who can deploy one service, in any organization. The service names itself, and they give it
  the leave themselves.
- **Request that shows it:** `POST /leaves/changes` with 1,000 copies of one entry, some dozens at a time.
- **Gains:** up to 10,000 upserts a second on each control plane node. All of them write the same row, so the
  transactions queue on its lock, and each queued one keeps a connection. `Database()` uses the journal's own pool
  (`Database.scala:260-264`), which is 20 connections by Pekko's default with a 5-second wait for one, and nothing in
  the repository raises it. Twenty such reports at once leave none for the journal: other organizations' requests to
  the control plane fail. The 10-second wait in `record` frees the caller and does not stop the transaction.
- **Proof:** read. **Sure:** high on the fan-out and the shared pool; medium on how bad it is, since nothing was
  measured.
- **Condition:** none beyond being able to deploy. Services already running are not stopped by it.
- **Fix:** fold a report to one entry a leave before `record` (keep the greatest totals, as the upsert does). Write
  them as one statement. Take the rate from entries as well as reports; an honest instance sends one entry for each
  leave it saw in ten seconds. Let one report for each service be written at a time on a node.
- **Resolved:** a report is folded to one entry a leave and written as one statement, and one report of a service is written at a time on a node. The limits of 1,000 entries and 600 reports a minute stay as the contract gives them. Tested by `LeaveChangesSuite`; not measured, 4fd88ea.

## Notes

- **The person is not told whose the named services are.** The page and the command line say `orders of shop` and
  nothing more (`console/package/src/routes/leaves.answer.tsx:119-128`; `cli/src/main/scala/ankka/cli/LeavesCommand.scala:52`).
  Not said: which organization `shop` is in, that the person may not be a member there, or that nobody checked that it
  exists. Project ids are chosen by whoever makes the project, so `shop-orders` can look like the person's own. The
  gain is small: the token opens only what that service itself lets the person do. Never telling the *asking* service
  what exists is right; the *person* could be told the organization, or "not one of yours", on the answer page.
  (IDENTITY-7, ANKKA-14; read, high)
  Resolved: declined in code: what the answer page is told is a signed contract. Said in the limitations, dd5ed42.
- **A reference can still imitate a line of the terms.** Control and format characters are refused
  (`controlplane-api/src/main/scala/ankka/controlplane/api/Leaves.scala:66`), and runs of blanks are not. In
  200 characters, spaces can push `reaches: …` or `until: …` to the start of a wrapped terminal row under `for:`. The
  true `allows` lines stand above it, so it confuses and does not hide. Fold runs of blanks, and print the reference
  in quotes. (INPUT-8, ANKKA-14; read, medium)
  Resolved: runs of blanks are folded where the command line prints it; a browser folds them itself, 92ece24.
- **No file of refusals means no refusal.** `http/ActingFile.scala:24` starts from "refuses nothing"; a missing file
  (`:41-43`) or a first read that fails (`:50-55`) stays there, with at most a warning. The mount is optional
  (`operator/src/main/scala/ankka/operator/ProjectConfig.scala:120`). The rule is 073's; what it now lets through is
  changes, against an owner's refusal. No way for a caller to cause it was found, and the control plane still refuses
  tokens to that organization's *own* services. For a leave that allows changes, refuse with 503 where a file is
  configured and none was ever read, or state it in limitations. (ENFORCE-4, ANKKA-7; read, high)
  Resolved: declined in code: the rule is 073's and the contract keeps it. Said in the limitations, dd5ed42.
- **A leave names a service by its name, not by which one it is.** A service deleted and made again by somebody else
  in the project during the leave is opened by it. The spec decides this, and a deleted project's id is never reused
  (`ProjectEntity.create`), so it stays inside one project. The new service gets requests, not a token it can use.
  The pages do not say it. (LOGIC, ANKKA-10; read, high)
  Resolved: said in the limitations, dd5ed42.
- **A count is the named service's own word, in both directions.** It may report up to 2^53 for each instance name it
  invents, never lowered again, or report nothing. It can say so only of leaves that name it. The limitation at
  `docs/reference/limitations.md:308` says only that a count can be lower. Say that a count is what the service said,
  and that its journal is the record. (NOTICE-3, INPUT-6; read, high)
  Resolved: said in the limitations, dd5ed42.
- **The page for operators gives the wrong least bound.** `docs/platform/acting-for-people.md:123` says
  `ANKKA_CHANGE_LEAVE_BOUND` is from `5m`; `cp/leaves/LeaveSettings.scala` takes one minute. (CONFIG; read, high)
  Resolved: corrected to `1m`, dd5ed42.

## Found nearby

None.

## Checked and found sound

- **Who is given a token (CALLER-2, IDENTITY-2):** the caller comes from its certificate and must be the leave's
  service. The entity's standing, the installation's and the organization's refusals of either kind, and the
  service's declaration are asked on every token. It lives one minute, and never past the leave's bound.
- **Who may use it (ANKKA-13):** HTTP and gRPC compare the sender's certificate with the service in the token. A
  recipient cannot replay it, through the gateway or through an acting service's web mount either, since both are
  read as the gateway. A refusal is final in `anyOf` in both servers, nested lists included.
- **Order of the refusals (ENFORCE-5, ENFORCE-6):** `http/ActingRules.scala:166-177` is the one copy, used by both
  servers. "Not named" comes before anything about the route or the organization. A service that does not know its
  own name is named by no leave.
- **A handler's view (CALLER-2):** what the leave allows and where come from the verified token, over anything an
  authenticator of the service's own put in the principal.
- **A token without its services:** a token that allows changes and names no service, or an unreadable one, is not a
  leave and opens nothing. An older control plane node in a rolling update therefore fails closed.
- **The control plane:** a leave that allows changes opens none of its routes, reads and `/leaves` included.
- **Sockets and MCP (TOOL-7):** a socket is refused, whatever its endpoint is marked. An MCP endpoint's mark is
  `final` and false (`modules/mcp/src/main/scala/ankka/mcp/McpEndpoint.scala:73-76`), and the sidecar's MCP host is
  one of those, so no language can open a tool.
- **Marks (ENFORCE-5):** a mark beside `onlyReads` or `refusesActing` fails the start in HTTP, gRPC and the sidecar.
  Python, TypeScript and Rust refuse it as well, on a socket too. The sidecar enforces, not the process. An SDK
  refuses to declare the mark to a runtime before 1.26. An unmarked route stays closed.
- **Answers that stream:** server-sent events and gRPC answers end with the token.
- **Older services:** 0.23.0's rule refuses any `allows` that is not `read`, on every route.
- **What can be named:** both parts of a name are held to the platform's plain ASCII pattern, so no lookalike letter
  or escape; repeats are folded; ten at most; the control plane's project is refused. Neither the answer to the asking
  service nor a dropped report says whether a service or leave exists.
- **The consent page:** a leave that allows changes has a section and a list of its own, and the command line a line
  for each service. 073's framing headers stand.
- **Reports, apart from finding 2:** only for leaves that name the caller; counts and times are clamped; 100 instance
  names and one `other` row for each leave and service; parameterised SQL; removed with the leave. Counts are read by
  the giver and the acting service alone.
- **Refusals reaching services:** only an owner changes the organization's, and it is recorded. It is projected to
  each project's file and read within the interval, with no restart. The installation's ends leaves within a minute.
  An unknown value of either setting stops the control plane's start. ANKKA-3: only a boolean is rendered.

## Proposed for the playbook

Both added, dd5ed42.

- **ANKKA-15. What ends a request that is still arriving when the permission it opened with is withdrawn?** An answer
  that streams, a request that streams and a two-way call are three cases. Say what bounds each, over HTTP and gRPC,
  when the sender chooses how long it lasts. (Finding 1.)
- **ANKKA-16. Does a limit count requests where the work is in a list inside them?** Say what one accepted request
  costs in statements, whether its entries may repeat, and which connection pool it holds while it runs. The control
  plane's own tables share the journal's. (Finding 2.)

## Not checked

- Nothing was run: no test, server, database, browser or cluster. Finding 2 was not measured.
- The generated protocol code and the SDKs' test kits; the TypeScript, Python and Rust clients were read as diffs only,
  and TypeScript's in part.
- The test suites, except by search; no test was found that sends a request body or a client stream past the token's end.
- The gateway, and what it would add to finding 1; the case described calls the service directly.
- The end of `research.md`, the samples (out of scope) and most of the documentation outside the pages cited.
