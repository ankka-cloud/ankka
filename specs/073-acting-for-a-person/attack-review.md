# Attack review: 073, acting for a person

Against `.claude/attack-playbook.md`, on `origin/main...816f586` (merge base `67e437a1`), 2026-12-25.
Line numbers are that commit's. Everything here was read and reasoned about; nothing was run, so no proof is
above `read`. The three commits after `816f586` (Go and TypeScript tokens, comments) were not reviewed.

**Verdict:** fix before release. Finding 1 is the closest to blocking: it needs one click from the person and a
base domain that browsers treat as one site.
**Touched:** CALLER, INPUT, ENFORCE, IDENTITY, SECRET, CONFIG, FAIL, LOGIC, VOLUME, NOTICE, ANKKA-1 to 11. **Not
touched:** SUPPLY (no new dependency, by `review.md`, not checked again here).
**Model:** no model in this change. The agent files only carry who is acting; the model questions were not asked.

Short paths: `cp/` is `controlplane/src/main/scala/ankka/controlplane/`, `http/` is
`modules/http/src/main/scala/ankka/http/`.

## Known already, from `review.md`

Not derived again: a gRPC `Acl.anyOf` admits a refused acting service by its certificate; the `LeaveReads` rows and
`POST /leaves` have no bound; tokens print their credential.

## Blocks merge

None.

## Fix before release

### 1. A service can frame the console's consent page and take the person's click

- **What:** the console sends neither `Content-Security-Policy: frame-ancestors` nor `X-Frame-Options`, and the
  page that gives a leave needs one click once its address holds the code.
- **Where:** `console/package/src/middleware.ts:46` (the only response header set is `cache-control`);
  `console/package/src/routes/leaves.answer.tsx` ("Give leave"); `cp/leaves/LeaveSettings.scala:26` (the address
  with `?code=`). A `git grep` for either header, or for a gateway filter that adds one, finds nothing outside `sdks/`.
- **Question:** LOGIC, CALLER; the playbook has no question on framing (see the proposals).
- **Starts as:** somebody who can deploy and expose a service that declares `actsForPeople`, in an organization the
  person is a member of. That bar is low: an owner may invite any email, and the invitation is claimed when the
  person's own token next asks about that organization (`cp/auth/Authorization.scala:195`), which a framed console
  page of it would do.
- **Request that shows it:** the service asks for a leave with no `organizations`, then serves the person a page of
  its own that frames `https://console.<base>/leaves/answer?code=<code>` transparently, with "Give leave" under a
  button of its own. Exposed services are `<service>-<project>.<base>`, so console and service are one site and the
  `SameSite=Lax` session cookie is sent in the frame. The form then posts from the console's own origin, so
  `crossSite` (`middleware.ts:18`) admits it.
- **Gains:** a leave the person never knowingly gave, reading everything they may read, in every organization they
  belong to, until its bound (8 hours by default, 24 at most). It crosses the organization boundary.
- **Proof:** read. **Sure:** high that the headers are absent and that one click gives; medium on the whole, since
  no browser was used.
- **Condition:** the person is signed in to the console, opens the attacker's page and clicks. A base domain on the
  Public Suffix List makes the two different sites, and the cookie is then not sent.
- **Fix:** send `frame-ancestors 'none'` and `X-Frame-Options: DENY` from the middleware on every page, with a test.
  The missing header predates this change; the page that makes it worth attacking does not. An embedding host that
  frames the console on purpose would need an option.
- **Resolved:** every page of the console is sent with `frame-ancestors 'none'` and `X-Frame-Options: DENY`, and a browser test frames the page and is refused, f6baf90

### 2. An organization's refusal leaves its own services' leaves standing, and they go on getting tokens

- **What:** when an owner refuses acting for people, the documentation says that the leaves held by the
  organization's services end. The code ends none, and tokens go on being issued under them.
- **Where:** `cp/leaves/LeaveEndpoint.scala:91-114` checks the installation's setting and the declaration, not
  `refuses(organization)`, which only `POST /leaves` asks (`:56`); `openTo` (`:216`) omits it too.
  `cp/leaves/LeaveLifecycle.scala:67` ends leaves only when the *installation* refuses.
  `cp/application/ActingTrigger.scala` only projects the setting again. The claim is in
  `docs/platform/acting-for-people.md:55` and `:69-71`.
- **Question:** IDENTITY-4, ANKKA-7, ANKKA-10.
- **Starts as:** a service of organization A, or a member who can deploy to it, holding a leave from someone who is
  also a member of B.
- **Request that shows it:** `PUT /organizations/A/acting {"admitted":false}` as A's owner; then, as the service,
  `POST /leaves/<id>/token` answers 200, and `GET /projects/<one of B's>` with that token is answered. A request
  already open can still be given.
- **Gains:** the owner's switch does not stop their own service. It keeps reading other organizations' data as the
  person, for up to the leave's bound, while the owner has been told that it ended.
- **Proof:** read. **Sure:** high. `LeaveEnd.Refused` has two uses, both on the installation's setting, and
  `features/leaves/declaring.feature` covers only *asking* after such a refusal.
- **Condition:** a leave that reaches past A. Within A, the refusal is enforced on the control plane and on routes.
- **Fix:** ask `refuses(leave.service.organization)` in the token route and in `openTo`, end the leaves from the
  organization's event, and add the scenario. If the behaviour is meant, correct the page instead.
- **Resolved:** the person decided that they end; the token route and an open code ask for the refusal at once and a consumer ends the leaves, with a scenario, 14ce7aa and 1047d3c

### 3. A token under a leave works for whoever receives it

- **What:** the token names the service that acts, and the connection's certificate names the service that calls.
  Nothing compares them. Every token has the same audience, `ankka`.
- **Where:** `http/LeaveTokens.scala:25` ("whichever workload sent it"); `cp/api/ControlPlaneAcl.scala:100`
  (`admitLeave` does not look at the caller); `cp/leaves/LeaveIndex.scala:52` (`admits`); `underLeave` in
  `modules/auth-oidc/src/main/scala/ankka/auth/oidc/Oidc.scala`. `research.md` R6 says that nothing compares the
  two, without discussing a recipient that replays the token.
- **Question:** CALLER-2, IDENTITY-3, SECRET-3, NOTICE-3.
- **Starts as:** any service that an acting service calls under a leave, in any project or organization.
- **Request that shows it:** the called service copies the `Authorization` header it received and sends it, over its
  own mutual TLS, to the control plane (`GET /projects/...`) or to another service that lists the issuer.
- **Gains:** for up to six minutes, renewed by each call it receives, it reads whatever the leave allows, anywhere
  the leave reaches. The read counts and traces name the acting service, not the thief.
- **Proof:** read. **Sure:** high on the missing comparison. The severity is a judgement: a person's own token can
  be replayed by a service they visit in the same way, but here the recipient is one the person never chose.
- **Condition:** an acting service calls the attacker's service.
- **Fix:** where the caller comes from a certificate, admit the token only when the caller is the service in `act`,
  on the control plane and in both servers. The runtime calls directly, not through the gateway, so the certificate
  is the acting service's own; check that for a process behind the sidecar and for tokens an application sends
  itself. Otherwise narrow the audience per call, or state the property in `docs/reference/limitations.md` and in
  `docs/build/acting-for-a-person.md`, which today says to send a token to "the platform's services".
- **Resolved:** the person decided that a token works only from the service it names; HTTP, gRPC and the control plane compare it with the caller's certificate, 418026c. An older runtime admits no token under a leave at all

### 4. The organizations in a leave request are unchecked text, printed to the terminal at consent

- **What:** `reference` is checked for length and control characters. `organizations` is checked only for being
  non-empty, and `ankka leaves give` prints it raw above its question.
- **Where:** `controlplane-api/src/main/scala/ankka/controlplane/api/Leaves.scala:31-46`;
  `cli/src/main/scala/ankka/cli/LeavesCommand.scala:14-27`; `ankka leaves list` prints it too.
- **Question:** INPUT-1, INPUT-8, IDENTITY-7, ANKKA-4, VOLUME-4.
- **Starts as:** a service in an organization the person is a member of.
- **Request that shows it:** `POST /leaves` with `"organizations": ["acme", "\u001b[2K\u001b[1A..."]`: the escape
  sequences redraw the lines that say who asks and what is reached.
- **Gains:** control of what the person reads before they answer, so consent to terms they were not shown. The
  granted reach is still the one stored: an entry that is no organization opens nothing, so the text can hide a wide
  list but not widen it. The number and size of entries are also unbounded, and are journaled.
- **Proof:** read. **Sure:** high that the text is not checked; medium on the effect, which depends on the terminal.
- **Condition:** the person answers with the CLI. The console escapes markup.
- **Fix:** hold each entry to the shape of an organization id, bound the count, and refuse Unicode format characters
  (bidirectional overrides) in `reference`, which `isControl` lets through. Print untrusted text through one
  function that escapes controls.
- **Resolved:** an entry is shaped like an organization id and there are at most 100, `reference` refuses format characters, the local desk holds the same rules, and the CLI writes such a character as its code, 1047d3c and f646673

### 5. `HEAD` goes round a request limit that names `GET`

- **What:** this change makes every `GET` route answer `HEAD` by running the same handler. An edge rule is rendered
  as one match for each method it names, so a rule for `GET` does not count `HEAD`.
- **Where:** `operator/src/main/scala/ankka/operator/EdgeRendering.scala:239-241`; `http/HttpServer.scala:993` and
  `:1538`; `docs/deploy/protect.md:69`, which says that other methods are not counted, but not that `HEAD` now does
  a `GET`'s work.
- **Question:** ENFORCE-1, ANKKA-11.
- **Starts as:** anybody who can reach an exposed service.
- **Request that shows it:** with the rule `{"path":"/search","methods":["GET"],"rateLimit":{"requests":10,"per":"minute"}}`,
  send `HEAD /search` repeatedly.
- **Gains:** the handler's work at the wider limit (the service's own, or the installation's default) instead of the
  rule's. No data: a `HEAD` has no body.
- **Proof:** read. **Sure:** high on the rendering; the gateway was not asked.
- **Condition:** a descriptor with such a rule. An address rule (`allowFrom`) covers every method and is unaffected.
- **Fix:** render `HEAD` beside `GET` in one shared count, or say in `protect.md` to name both.
- **Resolved:** a rule for `GET` holds `HEAD` to the same limit, each method counted apart, unless another rule of the path names it; documented, f646673 and 8916901

## Notes

- **An ACL that a service writes itself can skip every acting rule.** `http/ActingRules.scala:59-65` decides on
  `principal.acting`. An `Acl.Authenticate` or `AllowIf` that reads `context.leave` and builds a principal without
  `acting` admits a read-only leave to a `POST`, to a route that refuses acting services, and past the
  organization's refusal. The platform's own authenticators set it. Decide on `context.leave` as well as on the
  principal: this is the HTTP counterpart of the gRPC finding. (CALLER-1, FAIL-1; read, high)
  Resolved: an authenticator's principal takes the leave the request carries, so the rules hold whatever it built, 06bee1d for one that renames the person, 418026c. An `AllowIf` names no principal: it admits a request, not a person, as it does for any caller
- **A leave outlives the person's account.** A token is signed without asking the identity provider, so someone
  disabled in Keycloak is still acted for until the bound, 24 hours at most, unless they are also removed from the
  organizations. Their own token would last minutes. No page says so. Say it in
  `docs/platform/acting-for-people.md`, with what to do when somebody leaves; an administrator has no way to
  end one person's leaves that this review found. (IDENTITY-4; read, high)
  Resolved: the page for operators says so and what to do when somebody leaves, 8916901. Ending one person's leaves for them is not built
- **A service's configured audience is not applied to a token under a leave.** `underLeave` in `Oidc.scala` matches
  the issuer alone. A service that lists the installation's issuer with an audience of its own, to admit one
  client's users, also admits people through leaves. Roles are dropped, so role checks refuse. State it beside
  the issuer settings. (CALLER-2, CONFIG; read, high)
  Resolved: stated where the page says which issuer a route must list, 8916901
- **The assistant sample is open to everybody.** `samples/shopping-cart/.../AssistantEndpoint.scala` has
  `Acl.AllowAll`, answers a leave's id to whoever holds the code, and reads the person's orders for whoever holds
  the id. Both are hard to guess, so this is a lesson taught and not a hole here; the page should show the
  endpoint authenticating its visitor and comparing them with the person who gave the leave. (CALLER-1, CALLER-2;
  read, high)
  Resolved: in all seven languages, 6edc051
- **Whoever can deploy to a service inherits the leaves it holds.** Leaves belong to a project and a name, not to
  code. A new member of the project can apply another image and read as every person who gave one. It follows from
  the design. Say it where the person gives the leave, and say that a service named in
  `ANKKA_ACTING_OWN_SERVICES`, which anyone may give leave to, needs its project created first.
  (LOGIC, IDENTITY-7; read, high)
  Resolved: both are said on the page for people and operators, 8916901
- **`LeaveIndex` keeps its ended and asked leaves in memory for good**, on every node. It widens what the known
  unbounded `POST /leaves` costs. (VOLUME-4; read, medium)
  Resolved: an ended leave's id is kept for an hour, longer than any token under it, 1047d3c
- **A token whose leave has ended is not refused where the route also admits a service by certificate.** The request
  goes on as the service itself (`cp/erasure/ErasureRoutes.scala:48`), which it could always do, so nothing is
  gained. `contracts/token.md` says that such a request is refused on all of it. (CALLER-2; read, high)
  Answered: the control plane's own ACL refuses it as the contract says. On the one route that also admits services, the service asks as itself, which it could do without the token, and nothing is recorded in the person's name

## Found nearby

- **The local console does not check `Host`.** `cli/src/main/scala/ankka/cli/console/ConsoleServer.scala:264` refuses a
  cross-origin `POST` by its content type, which does not stop a page whose name is rebound to `127.0.0.1`. Such a
  page could answer leaves at the local desk and read what the console shows. A developer's machine only, and the
  server predates this change. Refuse a `Host` that is not loopback. (CALLER; read, medium)
  Resolved: any `Host` that is not loopback is answered 403, f646673

## Checked and found sound

- **CALLER-1, HTTP `anyOf`:** a refusal for acting is final there, nested lists included, unlike gRPC's. MCP's is too.
- **CALLER-2, control plane routes:** each goes through `Authorization`. A leave's principal has no roles or email,
  so it is no platform administrator and claims no invitation; the named reach and the member's limit are both
  applied; anything but a read is refused.
- **CALLER-2, taking a token:** the caller comes from the certificate and must be the leave's service; the body must
  be empty. A person, a deploy token or a machine is refused. A stranger's leave is answered as none.
- **CALLER-2, console forms:** a cross-site `POST` is refused by the cookie and by `crossSite`. Framing (finding 1)
  passes both, because the post is the console's own.
- **IDENTITY, the code:** 20^8 values, open ten minutes, twenty tries a minute for a person and 120 for an
  address, one answer for every code that is not open.
- **IDENTITY-3, the token:** RS256 only; key id, issuer, audience, expiry and type are checked; a machine's token
  and one under a leave are not taken for each other. New keys settle before use and old ones outlast their tokens.
- **IDENTITY-4, the person's end:** refused by the control plane within seconds and by routes at the token's end, as
  documented. A stream ends with its token; a socket is refused.
- **ENFORCE, marks:** a class's or method's marks are enforced by the server, for Java and Kotlin and for a process
  behind the sidecar. Forgetting one refuses.
- **SECRET-3, the runtime's client:** a control plane path must begin with `/`, no redirect is followed, and an
  `Authorization` given beside a leave is dropped. The control plane's address is fixed in a cluster.
- **CONFIG, the local desk:** refused in a cluster; published on loopback and the Docker gateway.
- **ANKKA-3:** `actsForPeople` reaches no Kubernetes resource. **INPUT:** the read counts' SQL is parameterised.
- **LOGIC, members of named projects:** other projects answer 404 and the organization's routes 403. A deleted
  project leaves an empty limit, never none. Only owners mint organization tokens, and an owner is never limited.

## Proposed for the playbook

- **ANKKA-13. Does one request carry two credentials?** A certificate and a bearer, or a token naming an actor and
  the caller sending it. Say which decides, whether a refusal of one can be admitted by the other in every server
  that has its own copy of the decision, and whether the two are compared when they name the same party. (The gRPC
  finding, finding 3 and the first note.)
- **ANKKA-14. Can the page or prompt where a person consents be framed, overlaid or redrawn by whoever asks?** Say
  what stops another site, a service on a sibling hostname, and text the asker supplied. (Findings 1 and 4.)

## Not checked

- Nothing was run: no test, browser, cluster or gateway.
- The SDK clients written by hand in Python, TypeScript, Go, Rust and Kotlin; the Java bridge was read for marks and
  principals only.
- Whether the broker refuses a token under a leave. Issuer, keys and audience are the ones its listener accepts
  (`kustomization/components/broker-external/kafka-listener.yaml`), so it rests on the missing `broker_user` claim.
  Test it: the validator's library was not read.
  Answered: it does. The validator (`JWTSignatureValidator.extractPrincipal`) refuses a token with no configured username claim and falls back to `sub` only when none is configured; `LeaveContractSuite` holds the token to carrying no `broker_user`, 1047d3c. Read, and not run against a broker
- The console beyond its leave, member and organization pages and its middleware; its test fakes.
- The test suites and kits, except by search; most documentation pages; the samples beyond two endpoints.
