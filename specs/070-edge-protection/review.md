# Review: feat(070): protection at the gateway (origin/main...070-edge-protection, e39812d7)

**Verdict:** Request changes
**What it does:** The installation's gateway starts refusing requests. Every route gets a request limit for each client address. The sign-in host and the telemetry store answer only trusted ranges outside their public paths. A descriptor's new `edge` object states a service's own limits and closed paths, which the operator renders as Envoy Gateway policies and extra routes. Reading a service says whether the gateway accepted them.
**Should it exist:** yes. The administration console and master realm were open to the internet and nothing limited an address. The mechanism uses the one place outside traffic already passes, follows the path every descriptor field takes, and adds no dependency.
**Read:** in full: the operator's `Edge*.scala`, `Action`, `Executor`, `Rendering`, `ServiceReconciler`, `Labels`, `Names` and `Settings` diffs; every main-source diff in `controlplane-api`, `controlplane`, `crd`, `core` and `cli`; every kustomization, `docs/`, rule-file, glossary and model diff; `spec.md`, `plan.md`, `tasks.md`, `research.md`; `EdgeRenderingSuite`, `EdgeReconcilerSuite`, `EdgeProtectionClusterFeatures`, `EdgePlatformClusterFeatures`, and the `RemoteOverlaySuite`, `StatusIngestSuite` and `EventCompatibilitySuite` diffs. In part: `EdgeProofsClusterSuite`, `data-model.md`, `contracts/gateway-objects.md`, the feature files. Skimmed: `golden/edge.txt`, `EdgeClients`, `EdgeCeilingSuite`, `EdgeRulesSuite`, `EdgeReconcilerClusterSuite`, and the rendered copies under `marketplace/` and `ankka.g8/`. Outside the diff: `Rendering.httpRoute`, the rest of `ServiceReconciler`, `docs/deploy/web-hosting.md`, `kustomization/kind.yaml`, `.claude/attack-playbook.md`, and Envoy Gateway v1.9.5's route and authorization translators. Not reviewed, needs its own reviewer: the attack review (first blocking finding).
**Size:** 167 files, +11489 -169. About 7,400 added lines are left without the specs, the rendered copies and the golden file, and more than a third of those are tests. That is far above the size where defect-finding falls off. The plan names the split: its phase 2 (the installation's side) is shippable alone. One pull request is acceptable here because the descriptor half rests on the same policies and proofs, but the person merging should know the size.

## Blocking

- `specs/070-edge-protection/` — issue (blocking): there is no `attack-review` report, and `REVIEW.md` (Security) makes its absence "Request changes". The change adds a descriptor field, changes what an anonymous caller can reach on the sign-in host, and gives the operator write access to the gateway's policies. A search of the tree finds the skill named only in `REVIEW.md` and the playbook.
  Suggestion: run `attack-review` on this range, keep its report, and answer every finding in it. If one is being written beside this review, this is settled when it lands.
  Resolved: run by a reviewer with a fresh context; its report is `attack-review.md`, every finding answered, d51fbd9

- `docs/deploy/protect.md:78` and `docs/reference/limitations.md:276` — issue (blocking): a closed path is open to the internet through a web-hosted service's mount, and no page says so.
  A web-hosted service that mounts `cart` at `/api/cart` passes a browser's `GET /api/cart/admin/x` to `cart` as `/admin/x` (`docs/deploy/web-hosting.md:67`). That request arrives at another hostname, is judged by the mounting service's rules, and reaches `cart` from inside the cluster. `cart`'s `allowFrom` on `/admin` never sees it, while `ankka services get cart` says `holding`. The page says line 78 "closes everything under its path … to every address outside the ranges it names". The only exception it gives is "calls between services", which does not tell a reader that the internet is the caller. This is the outcome the spec calls the worst one (User Story 5), and it goes against SC-006.
  `REVIEW.md` makes a limitations page left behind "Request changes", and the playbook's ANKKA-7 asks for the same.
  Suggestion: say it in `protect.md` beside line 85, in `limitations.md`, and in `docs/deploy/web-hosting.md`'s mounts section: "A mount is another way in. A path closed on a mounted service is open under the mount; close it on the web-hosted service too, as `/api/cart/admin`." Refusing or warning about the combination would be better still, but is a design decision and not needed here.
  Resolved: said in `protect.md`, `limitations.md` and the mounts section of `web-hosting.md`, with what to close, e852804

## Should fix

- `docs/deploy/protect.md:82` — issue (non-blocking): the page overstates how a path is matched for a program that is not ankka's own server, in two ways a web-hosted service can meet.
  - Case. "Matching is case sensitive" is true of the gateway. A web-hosted program whose router ignores case (Express does by default) serves `/ADMIN` as `/admin`, so the path is not closed. `limitations.md:276` names only `%3b`.
  - A limit and `;`. A path rule's limit is an `HTTPRoute`, which Envoy matches with `path_separated_prefix`; a closed path is a regular expression that allows for `;`. I ran Envoy 1.39.6 with both matchers as Envoy Gateway writes them: `/login` met the limited route and `/login;x=1` went past it to the general one. A server that drops path parameters (Tomcat, for one) then serves `/login`, at the service's limit in place of the rule's. FR-025 says a rule's path, not only a closed one, matches as the server reads it. ankka's own server does not drop parameters. Nor is the platform's sign-in limit affected: Keycloak 26.7.4 answers a path with `;` `400`.

  Suggestion: state both in `limitations.md`'s spelling entry, and say in `protect.md` that a web-hosted program must read paths as the gateway does.
  Resolved: both spellings stated in `protect.md` and `limitations.md`, e852804; characters the gateway does not decode are refused in a rule, 246b54a

- `docs/deploy/upgrading.md:119` — issue (non-blocking): the upgrade steps miss what an installation with its own overlay must change. `install-cloud.md:12` tells an installer to copy the overlay. A copy made before this release has no replacements for `ankka-keycloak-sign-in`, `ankka-keycloak-closed` and `ankka-controlplane-token`, so their hostnames stay `auth.BASE_DOMAIN` and `api.BASE_DOMAIN`, which are not valid hostnames. It also has none for the five new values, so setting `trustedRanges` as the page says reaches nothing. Once the replacements are copied, a ConfigMap without `deniedRanges` fails the render, and the page does not list that key.
  Suggestion: tell the reader to take the new `replacements` from `kustomization/overlays/cloud/kustomization.yaml`, and to state all five keys, empty ones included.
  Resolved: the new `replacements`, all five keys and a check of the render, e852804

- `docs/platform/networking.md:111` — issue (non-blocking): a bucket reachable from the internet is now held to the default request limit, and its owner cannot raise it. The `<service>-storage` route is on the same Gateway, so `ankka-default-limit` counts it. `edge` covers only the service's own hostnames (`Labels.EdgeKey` says so on purpose). An office behind one address that loads a page of images from a public bucket can meet 1,200 a minute with nothing a member can state.
  Suggestion: say so here and in `limitations.md`.
  Resolved: said in `networking.md` and `limitations.md`, e852804

- `.claude/attack-playbook.md:17,66,87` — issue (non-blocking): three statements are now false: "There is nothing in front of it: the gateway routes and does nothing else", "no authentication, rate limit or header policy at the gateway", and "Nothing limits a service's callers but the service". The next attack review reads this file first and is told it overrules the skill.
  Suggestion: say what the gateway now refuses, and what a change still may not lean on: a limit is per address, per proxy and per hostname, and mounts and in-cluster calls bypass all of it.
  Resolved: the three rewritten, with what a change may not lean on, e852804

- `specs/070-edge-protection/tasks.md:82,172` — todo: T025 (every documented sign-in from outside the trusted ranges, FR-018) and T064 (the whole cluster workflow, and the quickstart by hand on a local platform) are unticked. Every existing k3s suite now runs on Envoy Gateway v1.9.5 behind new policies, and SC-005 rests on that run. T064 itself says to read the result before the pull request is marked ready. Expected before merge.
  Resolved: every suite of the cluster workflow has passed on both architectures, 117 of 119 jobs in run 50508296429 (six of them on its retry) and `EdgeProtectionClusterFeatures` in run 50536041696. It ran past the 90 minute limit in the first, its control plane reading pods through a kubeconfig no runner has: tests only, 1ec28a2, 57fce7d. The quickstart was walked by hand on a throwaway local platform

- `operator/src/main/scala/ankka/operator/ServiceReconciler.scala:81` — issue (non-blocking) (if-minor): leftovers can be orphaned. The policies are read, and so pruned, only when the spec states `edge` or the last status reported some. If a pass writes the policies and then fails before its status is written (a later action throws, or the operator restarts), and the member's next apply drops `edge`, no later pass looks. The `BackendTrafficPolicy` `<service>` stays on the route and goes on limiting, while the member is shown the installation's default as `holding`. This is from reading; I did not reproduce it.
  Suggestion: also observe when an owned policy is known to exist, which `EdgeReconciler`'s labelled informer already knows; or write `status.edge: pending` before the first policy. A test: no `edge` in the spec or the status, a policy in the view, and a prune asked for.
  Resolved: the operator looks until it has seen a service with nothing at the gateway, whatever its status says (`EdgeMemory`), with the test asked for, ace8553; the first form failed every pass in a cluster without Envoy Gateway, found by the cluster workflow and fixed with a test, ad6d945

- `docs/platform/install-local.md:172` and `kustomization/overlays/local/platform-configmap.yaml:64` — issue (non-blocking) (if-minor): "its ports are your own machine's" is given as the reason to trust every address, but `kustomization/kind.yaml` states no `listenAddress`, and kind's default is `0.0.0.0`. Anyone on the same network reaches the administration console, whose password the page gives as `admin`. The exposure is older than this change; the claim is new.
  Suggestion: add `listenAddress: "127.0.0.1"` to the mappings in `kind.yaml`, or correct the sentence.
  Resolved: the sentence and the comment corrected, with how to bind loopback, e852804. `kind.yaml` itself is unchanged: existing clusters would not take it

## Nits

- `cli/src/main/scala/ankka/cli/Output.scala:610` — nitpick (non-blocking): the `!` for protection that does not hold goes on the derived hostname only. Custom hostnames are just as unprotected, and unmarked.
  Resolved: custom hostnames marked as well, with a test, a671668
- `controlplane/src/test/scala/ankka/controlplane/EdgePlatformClusterFeatures.scala:360` — nitpick (non-blocking): the sign-in limit is exercised at the token endpoint alone. The `login-actions` forms, where passwords are posted, are held only by `RemoteOverlaySuite`'s assertion of the match. One more case would cover FR-012.
  Resolved: a case for the sign-in forms, dc4635f
- `docs/platform/networking.md:66` — nitpick (non-blocking): "not gateways, their own listeners or certificates, nor how the gateway's proxies run" is hard to parse.
  Resolved: reworded, e852804
- `.claude/rules/kubernetes.md:555`, `kustomization/components/keycloak/kustomization.yaml:2` — nitpick (non-blocking): edited lines left unwrapped beside wrapped ones.
  Resolved: wrapped, e852804
- `specs/070-edge-protection/contracts/gateway-objects.md` — nitpick (non-blocking): it names the rules `admit-0` and `close-0`; the code writes `admit-<id>` and `close-<id>`.
  Resolved: the contract says `admit-<id>` and `close-<id>`, 274bc45

## Questions

- `controlplane-api/src/main/scala/ankka/controlplane/api/EdgeRules.scala:207` — question: is the ceiling meant to bound what an address may send at once? It is compared as a rate, as FR-026 says, so under a ceiling of 12,000 a minute `720000` per `hour` is accepted. The build then found that a limit is a bucket spent at once, so that descriptor lets one address send 720,000 requests in a burst, 60 times what the ceiling allows per minute. If that is accepted, `protect.md:53` ("the most any descriptor may state") should say it bounds the rate and not the burst. If not, `requests` needs a bound of its own.
  Answered: no; the person decided it bounds both, so `requests` alone is held to it too (FR-026, the spec's Clarifications), 274bc45
- Description — question: will the pull request say, as `.claude/rules/models.md` asks, that the regions `closedpath.order` and `closedpath.report` are new and the model was read beside them? `python3 models/check.py --mirrors` is clean.
  Answered: yes, under "How it is tested"

## Praise

- `operator/src/main/scala/ankka/operator/EdgeRendering.scala:84` — praise: a first exposure is held with no backend until the gateway accepts these exact rules, told by a digest and not by any acceptance. The model found that "policy first" is not enough, the design changed before the code was written, and the model keeps the failing designs as checks that must fail.
- `controlplane/src/test/scala/ankka/controlplane/EdgeProtectionClusterFeatures.scala:914` — praise: the suite hammers the hostname from before the exposure, with the gateway's controller stopped, then asserts that a `403` was seen, that no answer was the service's, and that an admitted address is served. It cannot pass with the path open or with nothing running.
- `controlplane/src/test/scala/ankka/controlplane/RemoteOverlaySuite.scala` — praise: the overlays are rendered with values that differ from the shipped literals, so a missing replacement cannot pass.

## Out of scope

- note: kind publishing the local platform on every interface with known credentials is older than this change; file it if it is not fixed with the sentence above.

## Checks applied

**General checklist:** every group applied. Data and migrations: no DDL; the event, descriptor and CRD changes are additive optional fields, pinned by `EventCompatibilitySuite` and `CrdSchemaSuite`. Dependencies: one bump, Envoy Gateway v1.9.1 to v1.9.5, pinned by tag, with its Kubernetes floor documented.
**Language skill:** `pr-review-scala` (bundled): all groups. The TypeScript skill was not loaded; the one file is a ten-line change to a test process, read as it is.
**Project rules:** `CLAUDE.md`, `REVIEW.md`, `testing.md` and `models.md` in full; the gateway entries of `kubernetes.md`; the attack playbook as `REVIEW.md` names it.
**Every language:** held. The feature is the descriptor's and no SDK changes, so `service.json` is the whole sample and no language tab is missing. No SDK is left out on the limitations page.
**Left to tooling:** formatting, unused code and warnings (`-Werror`, scalafmt), documentation shape.
**Tests run**, offline, on JDK 21 with `-Dankka.cluster.tests=off`, all green:
- `scalafmtCheckAll`
- the operator's edge, names, settings, CRD, manifest and rendering suites; `EdgeRulesSuite`, `DescriptorSuite`; core's range and variable suites; `crd/test`; three CLI suites
- 286 control plane tests, among them `EdgeCeilingSuite`, `RemoteOverlaySuite`, `StatusIngestSuite` and `EventCompatibilitySuite`
- `just features` (0 findings), `models/check.py --mirrors`, `docs check` (119 pages, no problems), `cluster-suites.py`, `ci-coverage.py`

**Probes:** single throwaway containers, since removed. Keycloak 26.7.4 refuses `;` in a path. Envoy 1.39.6 with the closed-path expression refuses raw non-ASCII bytes over HTTP/1 and HTTP/2, so they do not get past a closed path.
**Not run:** the k3s suites and the full model search, as asked or for time. Their results are taken from `research.md` and the commit messages, not confirmed here.


## Second round

**Verdict:** Approve with comments. Nothing blocks. The two should-fix findings are sentences in `docs/`, expected before merge.
**Range:** e39812d...b27dd06, ten commits that answer the findings above and those of `attack-review.md`.
**What it does:** the ceiling also bounds how many requests a limit lets an address send at once; a path rule holds only characters the gateway decodes; a connection with no request is closed after a minute; a descriptor's labels cannot take the keys the gateway's policies choose by; the operator finds a policy no status reported; the pages say what stays open.
**Read:** in full: every source, test, feature, kustomization, `docs/`, rule-file and playbook hunk, the spec and contract hunks, both reports, and `EdgeRules`, `EdgeRendering`, `EdgeStatus`, `Labels`, `EdgeReconciler` and `ServiceReconciler` whole. Outside the diff: `Executor.observeEdge` and its reads, every use of a descriptor's labels in the operator, the sign-in suite's counting helpers. Not read line by line: the rendered copies under `marketplace/` and `ankka.g8/`, which `docs check` holds to their sources.
**Size:** 29 files, +275 -65 without the specs and the rendered copies.

### Blocking

None.

### Should fix

- `docs/deploy/upgrading.md:135` — issue (non-blocking): the check the page gives reports a correct render as a broken one. It says `kubectl kustomize <overlay> | grep BASE_DOMAIN` prints nothing. On the shipped `kustomization/overlays/cloud` it prints four lines: three environment variables named `ANKKA_BASE_DOMAIN` and one broker setting that reads it. An installer who did everything right is told the replacements are missing, and learns to disregard the check.
  Suggestion: `grep -w BASE_DOMAIN`. I ran both cases: nothing on the shipped overlay, and the three unreplaced hostnames (`auth.` twice, `api.` once) with the new targets taken out. Then `just docs-sync` for the rendered copies.
  Resolved: `grep -w`; the shipped overlay prints nothing, 11cdb40
- `docs/deploy/protect.md:97`, `docs/reference/limitations.md:278`, `docs/deploy/web-hosting.md:72` — issue (non-blocking): attack finding 2 asked for limits to be named as well as closed paths, and is marked resolved, but all three entries speak of closing alone. With `shop` mounted at `/api/shop`, a limit of 10 on `/login` and the service's own `rateLimit` do not hold at `/api/shop/login`; the mounting service's limit, or the installation's default, does. "Under that service's rules" implies it without telling a reader who protects a sign-in path with a limit.
  Suggestion: one sentence in each: "Its request limits do not follow it either: state them on the web-hosted service, under the mount."
  Resolved: request limits named on all three pages, 11cdb40

### Nits

- `docs/platform/networking.md:104` — nitpick (non-blocking): "closes a connection whose request has not arrived in full within ten seconds" is not so for a request with a body. The wait is for the headers, as `kustomization/components/gateway/clients.yaml` says, and an upload may take longer. Say "whose request headers have not arrived".
  Resolved: the headers, from the first byte, 11cdb40
- `docs/deploy/protect.md:92` — nitpick (non-blocking): "or close `/`" answers the case of a closed path, not that of `/login;x=1` and a limit. For a limit, the service's own `rateLimit` is what still holds.
  Resolved: a `rateLimit` for the whole service, 11cdb40
- `docs/deploy/protect.md:131` — nitpick (non-blocking): `ankka services list` now marks every hostname of such a service, custom ones included; the page says "the hostname".
  Resolved: every hostname, 11cdb40
- `specs/070-edge-protection/spec.md:465,473` — nitpick (non-blocking): the Clarifications cite FR-025 for the characters a path rule may hold, and FR-025 does not say it. FR-027 still refuses "characters a path cannot" hold, where `:` and `@` are characters a path can. Put the set in FR-027.
  Resolved: the characters are in FR-027, which the clarification now names, 11cdb40
- `operator/src/main/scala/ankka/operator/ServiceReconciler.scala:83` — nitpick (non-blocking): the new test drives `EdgeMemory` by itself. No offline suite would go red if the reconciler went back to reading by the last status. `ServiceReconcilerCloudSuite` builds a reconciler over a stub executor, so one case there could count the calls to `observeEdge`.
  Left: nit. That suite drives the cloud bucket part of a pass alone; a whole pass reads the cluster through the client, which only the k3s suites have
- `.claude/attack-playbook.md:71,93`, `docs/reference/limitations.md:277`, `docs/platform/install-local.md:126` — nitpick (non-blocking): edited lines left unwrapped beside wrapped ones.
  Resolved: wrapped, 11cdb40

### Questions

- `specs/070-edge-protection/sign-off.json` — question: will the design be signed off again? `gate.py check` holds the change for it: the spec, the plan, the tasks, two contracts and several scenarios changed after the sign-off. The answers recorded in the Clarifications are the person's, so a new signature (`/speckit-design --from sign-off`) settles it. Without one, a person merges.
  Answered: that is the person's to decide; the build asks for no signature, and the pull request says it is held

### Praise

- `controlplane/src/test/scala/ankka/controlplane/EdgeProofsClusterSuite.scala:219` — praise: the reason a path rule refuses `@` is held as a proof of the gateway's behaviour, with both readings side by side and a comment that says what a red line would allow. A later gateway release that decodes `%40` will say so itself.
- `.claude/attack-playbook.md:160` — praise: ANKKA-11 and ANKKA-12 turn the two techniques this branch met into questions for every later change, as `REVIEW.md` asks.

### The resolutions, one by one

**Of the first review**

| Finding | Holds |
|---|---|
| No attack review | yes: `attack-review.md`, every finding answered |
| A mount opens a closed path | yes, on all three pages, for closed paths; limits are the second should-fix above |
| Case and `;parameter` in a web-hosted program | yes |
| The upgrade steps for an overlay of one's own | in part: the replacements and the five keys are right (a missing `deniedRanges` does fail the render, run here); the check is the first should-fix above |
| A public bucket's limit | yes |
| The playbook's three stale statements | yes |
| T025 and T064 | Open at this round; resolved since, as noted above |
| Orphaned leftovers | yes: every service is looked at once by each operator process, forgotten as clear when it states protection, and looked at again until nothing is there. A failed read throws and records nothing, and one operator runs at a time |
| The local platform's ports | yes: the sentence and the comment are true, and `listenAddress` is the right setting |
| `!` on custom hostnames | yes, with a test; the page is a nit above |
| The sign-in forms' limit | yes: the test fails without the limit, and with one count shared with the token endpoint. Not run here |
| The wording of `networking.md`, wrapping, the contract's rule names | yes |
| The ceiling and a burst | yes: in code, tests, scenario, contract and pages. `51` an hour is refused under a ceiling of 50 a minute |
| The marked model regions in the pull request | waits for the pull request. No marked region changed in this round; the mirrors check is clean |

**Of the attack review**

| Finding | Holds |
|---|---|
| 1. Percent-encoded characters | yes: the set is RFC 3986's unreserved characters and `/`, checked by the command line and the control plane alike, with each refused character tested |
| 2. Mounts | in part, as above |
| 3. Silent connections | yes: `idleTimeout: 60s` counts a connection with no request in progress, so a stream or a WebSocket is not cut; held by an overlay assertion and a scenario that sends nothing. The missing bound for each address is in `limitations.md` |
| The installation's own addresses | yes. Declining the sign-in limit on the closed route is reasonable: only addresses the installer names reach it, and the page now says whose those are |
| Descriptor labels | yes: every object that carries a descriptor's labels gets them through `Labels.merged`, which drops the three keys |
| A service under another's path-rule name | declined with a sound reason: the same project and the same rights |
| The burst, IPv6, where a refusal is recorded | yes |
| Found nearby: the local ports | yes |

### Checks applied

**General checklist:** every group; no schema, dependency or workflow changed. **Language skill:** `pr-review-scala` (bundled), all groups. **Project rules:** `CLAUDE.md`, `REVIEW.md`, the gateway entries of `kubernetes.md`, the attack playbook.
**Every language:** held. `edge` is the descriptor's and no SDK changed, so no tab is missing and none is left out on the limitations page.
**Tests run**, offline, on JDK 21 with `-Dankka.cluster.tests=off`, all green: `scalafmtCheckAll`; `EdgeRulesSuite` and `DescriptorSuite`; the operator's edge and service rendering suites; `OutputSuite`; `EdgeCeilingSuite` and `RemoteOverlaySuite` (320 tests); `just features` (0 findings), `docs check` (119 pages, no problems), `models/check.py --mirrors`, `ci-coverage.py`.
**Not run:** the k3s suites, as asked. What the gateway does with `%40`, a silent connection and the sign-in forms is taken from `research.md` and the suites as written, and the log values in `protect.md` from the commit.
