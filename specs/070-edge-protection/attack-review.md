# Attack review: feat(070): protection at the gateway

Against `.claude/attack-playbook.md`, on `origin/main...070-edge-protection` (e39812d7), 2026-12-19.

**Verdict:** fix before release. Nothing is shown to block the merge; finding 1 would block it if the one test it names goes red, so run that test before merging.
**Touched:** CALLER, INPUT, ENFORCE, IDENTITY (the sign-in host's routes), CONFIG, FAIL, LOGIC, VOLUME, NOTICE, SUPPLY (one pin), ANKKA-1 to 7. **Not touched:** SECRET: no credential is added, read or moved; INPUT-4 to 8 beyond paths and labels: no query, file, fetched URL or shown text.
**Model:** no model in this change. Two descriptions of existing agent tools gain a sentence (`cli/.../mcp/AnkkaTools.scala`), and no tool, input or access changes; the LLM groups were not read.

Findings that `review.md` already has are marked and not argued again.

## Blocks merge

None.

## Fix before release

### 1. A closed path that holds `@`, `:`, `+`, `=`, `,` or another reserved character can probably be opened by percent-encoding it

- **What:** A member closes `/@admin` or `/v1/items:export`. A stranger asks for `/%40admin` or `/v1/items%3Aexport`. ankka's own server reads those as the closed path; the gateway very likely does not.
  **Where:** `controlplane-api/.../EdgeRules.scala:137` (`isPathCharacter` accepts `!$&'()*+,=:@`); `operator/.../EdgeRendering.scala` `closed` and `route` (the path goes into the policy and the route as written); `modules/http/.../HttpServer.scala` `Router.handle` (`request.uri.path.toString`, which decodes and re-renders, then matches).
  **Question:** ENFORCE-1, INPUT-1, ANKKA-7.
  **Starts as:** nobody. **Gains:** requests under a closed path, at the mercy of the endpoint's ACL alone, while `ankka services get` says `holding`. The same spelling takes a request out of a path rule's limit and into the service's larger one.
  **Proof:** read, with the server's half tested. Pekko HTTP 1.4.0, the pinned release, gives `/%40admin` -> `/@admin`, `/v1/items%3Aexport` -> `/v1/items:export`, `/a%2Bb` -> `/a+b`, and the same for `! $ & ( ) , =`. `EdgeRulesSuite` asserts that `/@me,x=1:2` is an accepted path.
  **Condition:** that Envoy 1.39.6 leaves an encoded reserved character encoded. RFC 3986 normalisation decodes unreserved characters only, and this feature's own proof P5 saw exactly that split: `%61` was decoded and `%3b` was not. It was not run here, because no Envoy image is on this machine. To settle it, add `/%40admin/x` and `/v1/items%3Aexport` against policies on `/@admin` and `/v1/items:export` to `EdgeProofsClusterSuite`'s spellings. If either reaches the service, this blocks the merge.
  **Request that shows it:** `curl https://shop-acme.<base domain>/%40admin/x` from an address outside `allowFrom`.
  **Fix:** refuse those characters in `pathProblem`, as `%` and `;` are refused today, or render the closed path as an expression that takes either spelling of each. Refusing is smaller but loses `/v1/items:export`. `docs/reference/limitations.md:276` ("A closed path is never opened by a spelling") is false until then. Use the same test for a path holding `.`, `+`, `(` or `$`: the gateway compiles the path into a regular expression, and no test shows that those are escaped. An unescaped `+` would match nothing and leave the path open under its plain spelling.

  **Resolved**: confirmed on Envoy Gateway v1.9.5 (`/%40admin` and `/v1/items%3Aexport` answered 200 past closed paths), so it would have blocked the merge. A path rule now holds only the characters the gateway decodes, 246b54a; `EdgeRulesSuite` holds each refused character and `EdgeProofsClusterSuite` the gateway's two readings. The gateway does escape a path in its expression: `/x!$&'()*+,=y` closed was closed as written.

### 2. A mount opens a closed path to the internet

- **What:** A web-hosted service that mounts `cart` at `/api/cart` passes a stranger's `/api/cart/admin/x` to `cart` as `/admin/x`, past `cart`'s closed path.
  **Where:** `docs/deploy/web-hosting.md` (mounts), `docs/deploy/protect.md:78`. Already in `review.md`, as blocking.
  **Question:** ENFORCE-5, CALLER-4, ANKKA-7.
  **Starts as:** nobody. **Gains:** the closed path, at the endpoint's ACL alone. Path limits go the same way, which `review.md` does not say: a limit of 10 on `cart`'s `/login` does not hold at `/api/cart/login`, where the mounting service's own limit does.
  **Proof:** read.
  **Condition:** a project that closes a path on a service and also mounts it. That is an ordinary arrangement, and the project's own members make it, which is why this is not "blocks merge" here. `REVIEW.md` blocks on the missing limitation for its own reason, and that stands.
  **Fix:** as `review.md` says; name limits as well as closed paths.

  **Resolved**: said in `protect.md`, `limitations.md` and `web-hosting.md`, e852804.

### 3. One address can probably take every connection the gateway has, and silent connections are not closed after ten seconds

- **What:** Each proxy now holds at most 10,000 connections, with no share for one address. The ten-second wait that should clear idle ones probably starts only when the first byte of a request arrives.
  **Where:** `kustomization/components/gateway/clients.yaml` (`connectionLimit: 10000`, `requestHeadersReceivedTimeout: 10s`, and the comment "so a connection that says nothing is closed"); `docs/platform/networking.md` ("closes a connection that has sent no complete request within ten seconds"); FR-007.
  **Question:** VOLUME-1, ENFORCE-4, LOGIC-3.
  **Starts as:** nobody, with one machine. **Gains:** every hostname of the installation refuses new connections, the sign-in host and the control plane among them, for the price of 10,000 finished TLS handshakes and no requests. No request limit sees it, because nothing is requested.
  **Proof:** read. The test for FR-007 cannot fail on this: `EdgeProtectionClusterFeatures.scala:809` opens a socket and sends two header lines, so the timer has started.
  **Condition:** that Envoy arms the header timer at the first byte and otherwise leaves an idle connection to its one-hour default, as I understand its documentation; not run here. To settle it, repeat the scenario with a socket that connects and sends nothing, and again after a TLS handshake.
  **Fix:** set `timeout.http.idleTimeout` (a minute, say) beside the header wait, and change the test to a connection that sends nothing. An attacker can still reopen connections, so add the missing per-address bound to `limitations.md`, whose "nothing absorbs abuse" entry speaks of floods and not of a few thousand idle sockets.

  **Resolved**: confirmed (a silent connection was open after 120 s). `idleTimeout: 60s`, with a scenario that sends nothing, 0567f19; that connections have no bound for each address is in `limitations.md`, d51fbd9.

## Notes

- **The installation's own addresses are every tenant's.** `ownAddresses` is the cluster's egress address, and nothing restricts where a workload connects (`networking.md`, "What is not isolated"). So any deployed service passes the closed paths of the sign-in host and of a guarded route an installation adds itself. Once there, posts to the master realm's token endpoint and sign-in forms fall on `ankka-keycloak-closed`, which has the default 1,200 a minute and not the sign-in limit of 120. Research R7 says nothing of the platform's calls a closed path through the public name, so the exemption has no user inside the hub. The spec decided it (FR-013), and what stands behind it is still a password, so this is a note. Suggested: say on the install pages that `ownAddresses` admits every member's workloads and may be left empty, and put the sign-in limit on the closed route's posts as well. ENFORCE-3, IDENTITY-2. Proof: read.
  Resolved: the install page says these addresses are every deployed service's and to leave them empty unless needed, d51fbd9. The sign-in limit on the closed route is declined: those posts already come from addresses the installer named.
- **Descriptor labels can use the feature's own keys.** `Labels.merged` protects four identity keys and nothing refuses `ankka.cloud/*` in `service.labels` (`Labels.scala`, `ServiceSpec.problems`). A descriptor may put `ankka.cloud/edge: <other service>` on its route, which places that route under the other service's policy, or `ankka.cloud/edge-admits: all` on its own policy, which makes `EdgeReconciler` try to overwrite rules that `EdgeRendering` wrote. I found no gain beyond what a member who can deploy to the project already has: pruning checks the owner, and rewriting drops the policy's target, which the gateway's schema should refuse. Reserve the prefix at validation. ANKKA-2, ANKKA-3. Proof: read.
  Resolved: the operator drops the three keys from a descriptor's labels, with a test, 6533c85. The whole prefix is not refused: an installed service may carry one.
- **A service can take the name of another's path-rule objects.** `<service>-edge-<id>` is computable, and a service deployed under that name in the same project writes the same `HTTPRoute` and `BackendTrafficPolicy`, each forcing the other's fields. The same project and the same rights, so nothing is gained, but the result is a limit that flaps. Refuse the form as a service name. ANKKA-2. Proof: read.
  Declined: the same project and the same rights, nothing gained, and refusing a form of service name could refuse a service that is already deployed.
- **The ceiling bounds a rate and not a burst.** `720000` per `hour` passes a ceiling of 12,000 a minute and lets one address send 720,000 requests at once through proxies every tenant shares. `review.md` asks this as a question. As an attack it needs a member who wants it, on their own service. LOGIC-1, VOLUME-1.
  Resolved: it bounds both, 274bc45.
- **One IPv6 customer is not one address.** The limits are `Distinct` over `::/0`, so each address of a /64 has a bucket of its own, the sign-in limit included, and more than 10,000 of them push other addresses' counts out. `limitations.md` covers a caller "with more addresses than that" without saying that most IPv6 hosts are one. Say it, because it is the cheapest way past 120 sign-in attempts; Keycloak's lock per account is what remains. VOLUME-1.
  Resolved: said in `limitations.md`, d51fbd9.
- **Nobody is told where a refusal is recorded.** `protect.md` says a refusal is in no service log. No page tells a member or an installer that the proxy's access log has it, nor how to tell 429 and 403 at the gateway from the service's own there. The spec leaves alerts to the installation; the pages should at least name the record. NOTICE-1, NOTICE-4.
  Resolved: `protect.md` names the proxy's access log and the three values that tell whose answer it was, read from the pinned proxy, d51fbd9.
- **Also in `review.md`, judged as attacks, each a note:**
  - A path limit passed by `/login;x=1`, and `/ADMIN` in a program that ignores case: a web-hosted program's own reading. Document both.
  - An overlay copied before this release: the new routes keep invalid hostnames, which the API server should refuse, so an upgrade is expected to fail and not to open anything. If an installer drops the refused objects, the public route answers sign-in posts at 1,200 a minute.
  - Leftover policies after a failed pass: a limit may stay looser than the member is shown; nothing closed opens.
  - The playbook's three stale sentences (lines 17, 66, 87): correct them, or the next review starts from a false picture.
  Resolved: as under `review.md`.

## Found nearby

- The local platform's ports listen on every interface with published passwords (`kustomization/kind.yaml`). In `review.md`, older than this change; the new sentence "its ports are your own machine's" makes it worth fixing now.
  Resolved: the sentence corrected, e852804.

## Checked and found sound

- **The sign-in host is an allowlist** (CALLER-4): two public prefixes, everything else to a route whose policy denies by default. The rules come from the operator, and until it writes them, or with no ranges named, nobody is admitted.
- **The sign-in limit cannot be dodged by method** (IDENTITY, VOLUME-1). The limited route matches `POST` only, so `GET`, `HEAD` and `PUT` to the sign-in form would be counted at 1,200. Tested on Keycloak 26.7.4 with this repository's realm and one test user: the right password signs in by `POST` with a form body and by no other method, nor by query parameters. Neither shipped client allows a password at the token endpoint.
- **Nothing a caller sends changes whose address is judged** (CALLER-2, ENFORCE-2): no `clientIPDetection` is set, and `EdgeProofsClusterSuite` shows `X-Forwarded-For` not believed. The install page gives a check for a load balancer that hides addresses.
- **First exposure is never open** (ANKKA-5, FAIL-3): held with no backend until the gateway accepts these exact rules, by digest and generation. Changed ranges, a deleted policy and re-exposure all lead back to the wait or to a rewrite. The window on a service that already serves is documented and shown as `pending`.
- **A refused policy fails closed** (ENFORCE-4): 500 or 403, proved by the suite.
- **Denied ranges cannot be removed by a member** (CONFIG-1): they come first in every rendered authorization. A malformed list stops the operator's start.
- **No descriptor value becomes a name or a reference** (ANKKA-3): paths reach object names only as a digest, ranges are parsed before they are rendered, and one that does not parse admits nobody.
- **The ceiling is checked at apply and at rollback**, in `Long`, and a member cannot turn a limit off (FR-033).
- **Tenancy** (ANKKA-1, CALLER-5): no new route; `edge` is read and written behind the same project check as the rest of a service. Policies live in the project's namespace, owned by the resource, and pruning checks the owner.
- **The token route** (VOLUME-2): `/oauth/token` at 120 an address beside the limit per client id. A spelling that misses the exact match is still under the default limit and the per-client one.
- **Journals** (ANKKA-4): the new event field is the gateway's word. No address of a caller is stored; the ranges in a descriptor are the member's own statement.
- **Every language** (ANKKA-6): enforced at the gateway, with no difference by SDK or hosting except the mount of finding 2.
- **Supply** (SUPPLY-1): one pin moved within a minor line, by tag as before.

## Not checked

- Anything against a running gateway: no cluster was to be started and no Envoy image is here. The conditions of findings 1 and 3 rest on it, and so does whether the gateway escapes a path's characters in its expression.
- The k3s suites' results are taken from `research.md` and the commits. No sbt suite was run.
- Envoy Gateway's source, read by the code review and not by this one, and its release notes since v1.9.1.
- Whether the Gateway's denied ranges reach a custom hostname's listener. The suite proves the default limit there, by the same attachment, and not the denial.
- A cloud load balancer's treatment of the caller's address: the installation's own check.
