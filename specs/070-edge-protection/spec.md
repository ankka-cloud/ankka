# Feature Specification: Protection at the Gateway — Request Limits and Closed Paths, for the Platform's Own Hostnames and for Every Exposed Service

**Feature Branch**: `070-edge-protection`

**Created**: 2026-12-19

**Status**: Draft

**Input**: The design treatment "Edge protection: limits and lock-down at the gateway, for the
platform and for tenants" (`design/edge-protection.md` in the private infrastructure repository,
2026-12-19), whose decision is: the gateway's three layers are what gets built: the lock-down of
the administrative routes, rate limits, and a tenant's own rules in `service.json`. An edge in
front of the gateway is an option for later and nothing is built for it.

## Context

Every public name of an installation resolves to its gateway, and the gateway does nothing but
route. The limitations page says so in as many words: "Nothing at the gateway but routing. There
is no authentication, rate limiting or header policy at the gateway."

What that leaves reachable from anywhere, as often as anyone likes:

| Name | What answers | What matters |
|---|---|---|
| `auth.<base domain>` | the identity provider, on one route with no path rule | its administration console and its master realm are routed to the internet; no password endpoint is limited per address |
| `api.<base domain>` | the control plane | the token route is limited per client id inside the control plane; nothing is limited per address |
| `grafana.<base domain>` | the telemetry store's dashboards, where an installation includes the telemetry store (the local platform does) | reachable from anywhere |
| `console.<base domain>` | the console | no limit |
| `<service>-<project>.<base domain>` and custom hostnames | members' services | the service's ACL decides who may call; nothing decides how often, and nothing can close a path to all but known addresses |

A sign-in host left like this is found and guessed at: one address can try passwords without end,
and an administration console on the internet is a second way in that nobody meant to offer. A
limit per address does not stop an actor who changes address, so the limit is the lesser half of
this feature. Closing what the public has no business reaching is the greater half, and it is
done as an allowlist of paths, never a list of forbidden ones, because a list of forbidden paths is
bypassed by the first spelling nobody thought of.

This feature puts three layers at the gateway, the one place every request from outside already
passes, so that they cover every hostname the gateway serves with no second front door:

1. **A default for every route.** Every exposed service, and every hostname of the platform's own,
   has a request limit per client address without anyone asking for one. An installation can name
   ranges that are refused everywhere, for an incident. The gateway bounds how many connections it
   holds and how long it waits for a request to arrive.
2. **The platform's own hostnames.** On the sign-in host only the paths the public needs are
   public, and everything else on that host answers the installation's trusted ranges and the
   installation's own addresses alone. Sign-in attempts and token requests are limited per address.
   The dashboards answer the trusted ranges alone.
3. **A member's own rules, in the descriptor.** A member does for a service what the platform does
   for its own hostnames: states how often an address may call the service or a path of it, and
   closes a path to all but named ranges. The rules hold on the derived hostname and on every
   custom hostname alike.

The decisions the design fixed, which this spec holds:

- **Nothing is put in front of the gateway.** No second load balancer, certificate or address.
  Content inspection, a ban that outlasts the offence, and absorption of abuse before it reaches the
  cluster are not part of this feature, and the limitations page says so.
- **Limits are counted by each gateway proxy for itself.** With several proxies an address can be
  answered up to that many times the limit. Nothing new runs in an installation to count exactly.
- **An address over a limit is refused until it slows.** There is no ban.
- **The installation supplies addresses and nothing else.** The limits on the platform's own
  hostnames are the platform's, the same on every installation at the same release; an
  installation states its trusted ranges, its own addresses, its denied ranges, and may change the
  default request limit and the ceiling, each once, as a platform value.
- **A member can tighten, and loosen within the installation's ceiling, but cannot switch the
  limit off.** A service that states nothing has the default.
- **Admitting a range is not authentication.** The service's ACL still decides who a caller is.
- **The gateway is Envoy Gateway.** The platform's components already assume it; with this feature
  the operator writes objects of its kinds, and the documentation stops implying that any Gateway
  API implementation will do.

The descriptor's new object, with the names this spec settles:

```json
{
  "service": {
    "name": "shop",
    "edge": {
      "rateLimit": { "requests": 300, "per": "minute" },
      "rules": [
        { "path": "/login", "methods": ["POST"], "rateLimit": { "requests": 10, "per": "minute" } },
        { "path": "/admin", "allowFrom": ["203.0.113.0/24"] }
      ]
    }
  }
}
```

| Field | Meaning |
|---|---|
| `edge.rateLimit` | the request limit per client address for the whole service, in place of the installation's default; `per` is `second`, `minute` or `hour` |
| `edge.rules[].path` | a path prefix, matched by whole path element as a route's is |
| `edge.rules[].methods` | optional; the rule's limit counts only requests with these methods |
| `edge.rules[].rateLimit` | a request limit per client address for requests under that path |
| `edge.rules[].allowFrom` | the ranges that may call under that path; any other address is refused |

## Clarifications

### Session 2026-12-19

- Q: ankka's own telemetry store component routes its dashboards to the internet with no
  protection; does this feature close that route to the installation's trusted ranges? → A: Yes, in
  this feature, by the same mechanism as the sign-in host's administrative paths (Trevor). The
  telemetry store is a component the local platform includes and another installation may; an
  installation that shows its telemetry some other way guards that itself, with the same trusted
  ranges.
- Q: What default request limit and what ceiling does ankka ship? → A: 1,200 requests a minute per
  client address per service by default, and a ceiling of 12,000 a minute; an installation can
  change both.
- Q: Do the descriptor's proposed names stand? → A: Yes: `service.edge.rateLimit` with `requests`
  and `per`, and `service.edge.rules[]` with `path`, `methods`, `rateLimit` and `allowFrom`.
- Q: Do the 19 glossary terms stand (client address, range, request limit, default request limit,
  limit ceiling, over the limit, protection, path rule, admitted ranges, closed path, not admitted,
  denied ranges, trusted ranges, own addresses, sign-in host, public path, issuer's administration,
  sign-in attempt, sign-in limit)? → A: All accepted. The glossary refuses the word "edge", which
  stands for a topology's declared connection, so the features and the documentation's prose say a
  service's "protection"; the descriptor's field keeps the name `edge`.
- Q: When are the treatment's six proofs on a local cluster made? → A: In the first phase of the
  build. The plan records what the gateway's documentation says for each and a fallback where the
  answer could go either way; the build proves all six before anything else and stops if one fails
  with no fallback.
- Q: What is the limit per address on the control plane's token route? → A: 120 a minute, the
  sign-in host's figure.
- Q: Does a local platform carry the shipped default of 1,200 a minute? → A: No. Every request
  there comes from the developer's machine, so the local platform states a default and a ceiling
  of 60,000 a minute; the mechanism is the same and is tested with low limits a test sets
  (FR-017).
- Q: How do an installation's address lists reach the gateway's policies? → A: The operator
  fills them in. An installation states trusted ranges, own addresses and denied ranges once, as
  platform values; the platform's components ship their policies closed and the operator writes
  the address rules into them and into every service's policy. The operator may therefore write
  the gateway's policy kinds, the installation-wide denied ranges included.
- Q: Analyze found FR-036 promised a closed path closed from the instant of an apply, which the
  design delivers only from first exposure and when the gateway refuses a rule. Narrow it? → A:
  Yes. A path closed on a service that is already exposed is shown as waiting until the gateway
  accepts it, and never as holding (FR-036).
- Q: The gateway's proofs showed that a limit is not a count for each minute: an address may send the
  whole limit at once, and it is given back steadily, so 200 posts over 12 seconds have 144 reach
  the issuer. Halve the figures, or say what it does? → A: Say what it does. The figures stay; a
  limit is the most an address may send at once, given back evenly over the period, so at most
  twice the limit in any one period (FR-002, SC-002). Found by the build's first phase.
- Q: The ceiling was compared as a rate alone, and an address may send a whole limit at once, so an
  hourly limit within the rate was a burst of sixty times the ceiling. What does the ceiling bound? →
  A: Both: a limit's rate, and its number of requests (FR-026). Found by the review.
- Q: The gateway compares a path after decoding letters, digits, `-`, `.`, `_` and `~` alone, and the
  service's server decodes every character, so `/%40admin` reached a closed `/@admin`. How is it
  closed? → A: A path rule may hold only those characters and `/` (FR-027). Found by the attack review.
- Q: The wait for a request begins at its first byte, so a connection that sends nothing was held for
  an hour. How long is one kept? → A: 60 seconds with no request in progress (FR-007). Found by the
  attack review.
- Q: The gateway sees policies and routes through watches of their own, so a policy written before
  its route can still be seen after it, and a path closed at first exposure would be open for a
  moment. How is a service that closes a path first exposed? → A: Its route is made with no backend,
  which the gateway answers with an error, and is given one when the gateway has accepted the
  policy (FR-036). Found by the build, before any code.
- Q: The gateway counts each path and method it matches apart, so a path rule's limit that names two
  methods is two allowances, and so are the sign-in host's token endpoint and its sign-in forms. One
  count, or say so? → A: Say so (FR-002, FR-012). Found by the build, before any code.
- Q: Are the installation's own addresses exempt from the sign-in limit? → A: No. They are
  admitted to the closed paths and held to the sign-in limit like any address; the gateway applies
  the strictest limit that matches, and nothing of the platform's own posts sign-in attempts
  through the public name (FR-013).

## User Scenarios & Testing *(mandatory)*

### User Story 1 - The sign-in host answers the public only what the public needs (Priority: P1)

A platform administrator installs or upgrades an installation and, having named the ranges their
staff work from, has a sign-in host whose administration console, master realm and every path
nobody thought of answer only those ranges and the installation's own addresses. Members go on
signing in from anywhere, through the console and the command line, and notice nothing. Someone
guessing passwords from one address gets a fixed number of attempts a minute and is refused the
rest. The dashboards answer the same trusted ranges and nobody else, and the control plane's token
route is limited per address beside its limit per client id.

**Why this priority**: The sign-in host is what an attacker finds first and what protects
everything else. An installation is not fit to wake for customers without this, and it needs
nothing from any member.

**Independent Test**: On a local platform whose trusted ranges are narrowed to one address, sign in
through the console and the command line from another address, then from that other address ask
the sign-in host for its administration console, its master realm and a set of paths written to
slip past a prefix; each is refused. Post more sign-in attempts in a minute than the limit and see
the excess refused.

**Acceptance Scenarios**:

- added `features/edge-protection/platform-hostnames.feature`: the sign-in host answers anyone on its public paths
- added `features/edge-protection/platform-hostnames.feature`: the sign-in host's closed paths refuse an address that is not trusted
- added `features/edge-protection/platform-hostnames.feature`: the sign-in host's closed paths answer a trusted address
- added `features/edge-protection/platform-hostnames.feature`: the sign-in host's closed paths answer the installation's own addresses
- added `features/edge-protection/platform-hostnames.feature`: no way of writing a path makes a closed path of the sign-in host public
- added `features/edge-protection/platform-hostnames.feature`: an address is allowed "120" sign-in attempts a minute and refused beyond them
- added `features/edge-protection/platform-hostnames.feature`: the installation's own addresses are held to the sign-in limit as anyone is
- added `features/edge-protection/platform-hostnames.feature`: the token route is limited for each address beside its limit for each client id
- added `features/edge-protection/platform-hostnames.feature`: the telemetry store refuses an address that is not trusted
- added `features/edge-protection/platform-hostnames.feature`: the telemetry store answers a trusted address
- added `features/edge-protection/platform-hostnames.feature`: an installation that names no trusted ranges closes its closed paths to everyone but itself
- added `features/edge-protection/platform-hostnames.feature`: a member outside the trusted ranges signs in through the console
- added `features/edge-protection/platform-hostnames.feature`: a member outside the trusted ranges signs in from the command line
- added `features/edge-protection/platform-hostnames.feature`: a local platform trusts the developer's machine
- added `features/edge-protection/platform-hostnames.feature`: a cluster without an issuer has no sign-in host and nothing left over for one

---

### User Story 2 - Every exposed service has a request limit nobody asked for (Priority: P2)

A member exposes a service and states nothing about protection. From that moment one address
cannot call it more often than the installation's default request limit: the excess is refused at
the gateway and never reaches an instance. Each service counts for itself, so the callers of one
member's service cannot spend another's allowance, and each address counts for itself, so one
noisy caller does not shut out the rest. In an incident a platform administrator names a range and
it is refused at every hostname of the installation.

**Why this priority**: It is the protection every member has without reading anything, and the
base the member's own rules are stated against.

**Independent Test**: Expose the sample service on a local platform whose default request limit is
set low, send more requests than the limit from one address and see the excess refused while a
second service, and a second address, are still answered.

**Acceptance Scenarios**:

- added `features/edge-protection/default-limit.feature`: an address is answered up to the default request limit and refused beyond it
- added `features/edge-protection/default-limit.feature`: a request refused as over the limit runs no handler and is told when to try again
- added `features/edge-protection/default-limit.feature`: an address over the limit at one service is answered by another service
- added `features/edge-protection/default-limit.feature`: one address over the limit leaves another address answered
- added `features/edge-protection/default-limit.feature`: an address over the limit is answered again once the minute has passed
- added `features/edge-protection/default-limit.feature`: the default request limit holds at a custom hostname
- added `features/edge-protection/default-limit.feature`: a gRPC call from outside is counted as a request is
- added `features/edge-protection/default-limit.feature`: a call between services of the installation is never counted
- added `features/edge-protection/default-limit.feature`: an address in the installation's denied ranges is refused at every hostname
- added `features/edge-protection/default-limit.feature`: an address outside the denied ranges is answered
- added `features/edge-protection/default-limit.feature`: the installation reports its default request limit and its limit ceiling
- added `features/edge-protection/default-limit.feature`: an installation that states no limits has the platform's
- added `features/edge-protection/default-limit.feature`: a local platform has a default request limit no developer's own use reaches
- added `features/edge-protection/default-limit.feature`: the gateway closes a connection that sends no complete request
- added `features/edge-protection/default-limit.feature`: the gateway closes a connection that sends nothing

---

### User Story 3 - A member states a service's own request limits (Priority: P3)

A member whose service has a sign-in form, or an API a server calls in bursts, writes the limits
that suit it in the descriptor: one for the whole service in place of the default, and tighter
ones for the paths that need them, optionally only for some methods. They apply the descriptor and
the limits hold within a minute, at every hostname of the service, with no instance restarted. A
limit above the installation's ceiling is refused when applied, with the ceiling in the message.

**Why this priority**: It is the feature proper for members, and it is useful only once the
default exists to state it against.

**Independent Test**: Apply a descriptor that gives the sample service a limit of its own and a
tighter one for posts to one path; send requests past each and see each limit hold for exactly the
requests it names; apply one above the ceiling and read the refusal.

**Acceptance Scenarios**:

- added `features/edge-protection/service-limits.feature`: a service that states a request limit is held to it in place of the default
- added `features/edge-protection/service-limits.feature`: a request limit above the installation's limit ceiling is refused when applied
- added `features/edge-protection/service-limits.feature`: a path rule's request limit above the limit ceiling is refused when applied
- added `features/edge-protection/service-limits.feature`: a path rule's request limit counts only the requests under its path
- added `features/edge-protection/service-limits.feature`: a path rule that names methods counts only requests with those methods
- added `features/edge-protection/service-limits.feature`: a path rule matches a path by whole elements
- added `features/edge-protection/service-limits.feature`: the path rule with the longest path decides
- added `features/edge-protection/service-limits.feature`: a request counted by a path rule is not counted against the service's request limit
- added `features/edge-protection/service-limits.feature`: a changed request limit holds within a minute and restarts no instance
- added `features/edge-protection/service-limits.feature`: a service's request limits hold at its custom hostnames
- added `features/edge-protection/service-limits.feature`: protection stated for a service that is not exposed holds once it is exposed
- added `features/edge-protection/service-limits.feature`: a service whose descriptor no longer states protection has the default again
- added `features/edge-protection/service-limits.feature`: an unexposed service leaves nothing of its protection at the gateway
- added `features/edge-protection/service-limits.feature`: a descriptor whose protection is malformed is refused when applied
- added `features/edge-protection/service-limits.feature`: a lowered limit ceiling leaves a service's request limit until its descriptor is next applied

---

### User Story 4 - A member closes a path to all but named ranges (Priority: P4)

A member whose service has an operators' area names, in the descriptor, the ranges that may call
under that path. Any other address is refused at the gateway and no handler runs; the rest of the
service answers anyone as before. An address inside the ranges still has to satisfy the service's
ACL: the ranges decide where a request may come from, never who sent it.

**Why this priority**: It is the second thing the platform does for its own hostnames, offered to
members; fewer services need it than need a limit.

**Independent Test**: Apply a descriptor closing one path of the sample service to a range that
holds the test's own address, call it and be answered; change the range to one that does not, call
it and be refused, by every spelling of the path that would reach the same handler; call another
path and be answered.

**Acceptance Scenarios**:

- added `features/edge-protection/admitted-ranges.feature`: an address inside the admitted ranges reaches a closed path
- added `features/edge-protection/admitted-ranges.feature`: an address outside the admitted ranges is refused at a closed path and no handler runs
- added `features/edge-protection/admitted-ranges.feature`: a path that is not closed answers any address
- added `features/edge-protection/admitted-ranges.feature`: an admitted address must still satisfy the ACL
- added `features/edge-protection/admitted-ranges.feature`: no way of writing a closed path gets past its path rule
- added `features/edge-protection/admitted-ranges.feature`: a path rule with admitted ranges and a request limit applies both
- added `features/edge-protection/admitted-ranges.feature`: a path rule for the whole service closes every path
- added `features/edge-protection/admitted-ranges.feature`: a closed path is closed at a custom hostname
- added `features/edge-protection/admitted-ranges.feature`: a call from another service of the installation is decided by the ACL alone
- added `features/edge-protection/admitted-ranges.feature`: an address in the denied ranges is refused where a path rule admits it
- added `features/edge-protection/admitted-ranges.feature`: a descriptor whose admitted ranges are malformed is refused when applied
- added `features/edge-protection/admitted-ranges.feature`: a range may be of either family of addresses

---

### User Story 5 - A member sees what holds at the gateway for a service (Priority: P5)

A member reads a service and is shown its hostnames as today, and beside them the request limit
that holds for it (its own or the installation's default), each path rule, and whether the
gateway has accepted them. Protection the gateway has refused is shown as not holding, with the
gateway's reason, and protection it has not yet accepted as waiting, so a member never believes a
path is closed when it is not.

**Why this priority**: Without it a rejected rule is silent, and a silent failure of a closed path
is the worst outcome this feature can have. It follows the rules it reports.

**Independent Test**: Apply a descriptor with a limit and a closed path, read the service and see
both shown as holding; make the gateway reject the policy and read the service again.

**Acceptance Scenarios**:

- added `features/edge-protection/status.feature`: a member is shown a service's request limit and path rules and that they hold
- added `features/edge-protection/status.feature`: a member is shown the default request limit of a service that states no protection
- added `features/edge-protection/status.feature`: a member is shown protection the gateway has refused, and why
- added `features/edge-protection/status.feature`: a closed path the gateway has refused answers nobody from outside
- added `features/edge-protection/status.feature`: a path closed on a service that is already exposed is shown as waiting until the gateway accepts it
- added `features/edge-protection/status.feature`: a path closed when a service is first exposed is never answered to an address outside its ranges
- added `features/edge-protection/status.feature`: a member is shown that the protection of a service that is not exposed holds nowhere yet

---

### Edge Cases

- **Many people behind one address.** An office, a mobile carrier or a server farm reaches the
  gateway from one address and shares one allowance. The default is high for this reason, and the
  documentation tells a member whose callers are servers to raise the service's limit.
- **An actor who changes address.** A limit per address does not stop them. Only closing a path
  does, which is why the administrative paths are closed and not merely limited.
- **More addresses than a proxy remembers.** A proxy remembers a bounded number of addresses; an
  actor with more than that outruns the limit. Stated in the limitations.
- **Several proxies.** Each counts for itself, so the effective limit is up to the limit times the
  number of proxies. Stated in the limitations.
- **Several hostnames, several methods.** The gateway counts each hostname of a service apart, its
  gRPC calls apart from its HTTP requests, and each method a path rule names apart, so a service with custom hostnames answers an address up to the
  limit at each. Stated in the limitations.
- **The installation calls its own public names.** A workload that reaches the sign-in host
  through the public name arrives from the installation's own addresses, all in one allowance; they
  are admitted to the closed paths, and share the sign-in limit, which nothing of the platform's
  own comes near: the control plane and the console reach the issuer inside the cluster. A remote cluster's control
  plane fetches the home cluster's keys the same way, so the home cluster's own addresses include
  every remote cluster's.
- **The gateway must see the caller's address.** Every limit and every admitted range is worthless
  if the gateway sees its load balancer's address in place of the caller's. The install
  pages give the check an installer runs before trusting any of this (FR-005), and say that an
  installation where the check fails is unprotected.
- **A long-lived request.** A stream of server-sent events, a socket or a streaming gRPC call is
  one request when it opens and is not counted again while it stays open.
- **An address both denied by the installation and admitted by a path rule** is refused: the
  installation's denied ranges win.
- **A path rule on a path the service does not serve** is accepted; it guards nothing.
- **A member closes `/` to a range that excludes themselves.** The service is unreachable from
  outside until they apply a corrected descriptor; applying goes through the control plane and is
  unaffected.
- **A web-hosted service** has the default and may state rules like any other; its mounts are paths
  of its hostname and a rule's path is matched against the path the caller sent.
- **A service on a remote cluster** is protected by that cluster's gateway. The ceiling is the
  installation's, checked by the control plane; the default a remote cluster's gateway applies is
  the one that cluster's own platform values state, and an installation keeps them the same.
- **An installation upgraded from a release without this feature** gains the default limit and the
  closed paths at the upgrade; a member's existing descriptors remain valid.
- **The local development stack without a cluster** (`ankka local up`) has no gateway and none of
  this; a descriptor's `edge` object is validated there and has no effect.

## Requirements *(mandatory)*

### Functional Requirements

**The default, for every hostname**

- **FR-001**: Every exposed service MUST have a request limit per client address from the moment
  it is exposed, without stating one: the installation's default request limit.
- **FR-002**: The default request limit MUST be counted for each service separately and for each
  client address separately. The gateway MAY count each hostname of a service, its HTTP requests
  and its gRPC calls, each path rule, and each method a path rule names apart; at any one of them an address is never answered
  more often than the limit at once. The limit is given back evenly over its period, so an
  address is never answered more than twice the limit in any one period.
- **FR-003**: A request over a limit MUST be refused at the gateway and reach no instance. An HTTP
  request MUST be told that it is over its limit and when it may try again; a gRPC call ends with
  a status that says the service is unavailable to it for now. An address over a limit MUST be
  answered again as the limit is given back, and have the whole of it once the period has passed; nothing bans it.
- **FR-004**: ankka MUST ship a default request limit of 1,200 requests a minute and a ceiling of
  12,000 a minute. An installation MUST be able to state both, in the same place it states its
  other platform values, and the ceiling MUST NOT be lower than the default.
- **FR-005**: The gateway MUST count and admit by the address of the caller as the gateway receives
  it. The platform's installation MUST keep the caller's address through whatever it places
  between the internet and the gateway's proxies, and a check an installer can run MUST show which
  address the gateway sees for a request from outside.
- **FR-006**: An installation MUST be able to state denied ranges. An address in them MUST be
  refused at every hostname the gateway serves, before any limit or admitted range is considered.
  The list is empty unless the installation states it.
- **FR-007**: The gateway MUST bound the number of connections it holds and how long it waits for a
  request to arrive on a connection, and close a connection that exceeds the wait, one on which
  nothing was ever sent included.
- **FR-008**: Calls between services of an installation, which do not pass the gateway, MUST NOT be
  counted or refused by anything in this feature.
- **FR-009**: The installation's report of itself MUST include its default request limit and its
  ceiling, so a member can read them before writing a descriptor.

**The platform's own hostnames**

- **FR-010**: On the sign-in host, only the installation's realm and the static resources its
  sign-in pages load MUST be public. Every other path on that host, known or not, MUST answer only
  the installation's trusted ranges and the installation's own addresses, and refuse any other
  address without reaching the identity provider.
- **FR-011**: The public paths of the sign-in host MUST be decided by an allowlist of path
  prefixes matched by whole path element. A path that is not exactly under a public prefix, however
  it is written, MUST NOT be served as public.
- **FR-012**: Posts to the sign-in host's token endpoint and sign-in forms, password reset included,
  MUST be limited to 120 a minute per client address. The token endpoint and the sign-in forms MAY
  be counted apart, 120 at each. The limit is the platform's and is the same on every installation
  at the same release.
- **FR-013**: The installation's own addresses MUST be admitted to the sign-in host's closed
  paths and MUST be held to its sign-in limit as any client address is: nothing is exempt from a
  limit.
- **FR-014**: The control plane's token route MUST be limited to 120 requests a minute per client
  address at the gateway, beside the control plane's own limit per client id, which is unchanged.
- **FR-015**: The telemetry store's hostname, wherever an installation includes the telemetry
  store, MUST answer only the installation's trusted ranges and its own addresses.
- **FR-016**: An installation MUST be able to state its trusted ranges and its own addresses as
  values, with nothing else to write. An installation that states no trusted ranges MUST have its
  closed paths closed to every address but its own: unstated never means open.
- **FR-017**: The local platform, as its documented command installs it, MUST treat the
  developer's machine as trusted, so the administration console and the dashboards work there as
  they do today, and MUST state a default request limit and a limit ceiling of 60,000 a minute,
  since every request there comes from one address. It MUST otherwise carry the same protections
  as any installation.
- **FR-018**: Every sign-in the platform documents (the console, the command line, a brokered
  sign-in, the dashboards' sign-in, a service verifying a token against the issuer's keys) MUST
  work unchanged from an address outside the trusted ranges.
- **FR-019**: Each protection of a platform hostname MUST live with the route it guards, so an
  installation without that route (a remote cluster has no identity provider, console or
  dashboards) has neither the route nor a dangling protection.

**A member's own rules**

- **FR-020**: A descriptor MAY state, under `service.edge`, a request limit for the whole service
  (`rateLimit`, with `requests` and `per`) and a list of path rules (`rules`), each with a `path`
  and at least one of a `rateLimit` and `allowFrom`, and optionally `methods` when it has a
  `rateLimit`. `per` is `second`, `minute` or `hour`.
- **FR-021**: A service-wide `rateLimit` MUST hold in place of the installation's default, for
  that service alone, per client address.
- **FR-022**: A rule's `path` MUST match as a prefix by whole path element. Where several rules
  match a request the longest path decides, and a rule that names methods is preferred to one that
  does not for a request with one of those methods.
- **FR-023**: A request counted by a rule's `rateLimit` MUST NOT be counted against the
  service-wide limit. A rule's `methods` restrict what its limit counts; a request under the path
  with another method is counted as if the rule were not there.
- **FR-024**: A rule's `allowFrom` MUST close every request under its path, whatever its method,
  to every address outside the named ranges: such a request is refused at the gateway as not
  admitted and no handler runs. IPv4 and IPv6 ranges are both accepted.
- **FR-025**: The gateway MUST match a rule's path against the path as the service's own server
  would read it. A request whose path, normalised that way, falls under a closed path MUST be
  closed; a request the gateway cannot normalise MUST be refused.
- **FR-026**: Every limit a descriptor states, service-wide or in a rule, MUST be at most the
  installation's ceiling, both as a rate and as the number of requests an address may send at once,
  whatever the limit's period. A descriptor asking for more MUST be refused when
  applied, with the ceiling in the message.
- **FR-027**: A descriptor MUST be refused when applied, naming the field and the reason, when: it
  has more than 16 rules; a rule has more than 32 ranges; a path does not start with `/` or holds
  anything but letters, digits, `-`, `.`, `_`, `~` and `/`, the characters the gateway reads the same
  however they are written; a limit's `requests` is not positive; `per` is not one of the three
  periods; a rule has neither `rateLimit` nor `allowFrom`; `methods` is stated without a
  `rateLimit`, is empty, or names an unknown method; `allowFrom` is empty or holds something that
  is not a range; two rules have the same path and overlapping methods; or the `edge` object states
  neither a limit nor a rule. The same rules MUST be
  applied by the command line before sending and by the control plane on receipt.
- **FR-028**: A member's rules MUST hold on the service's derived hostname and on every custom
  hostname it holds, for HTTP requests and for gRPC calls, whose path is the name of the service
  and method called.
- **FR-029**: A change to a service's `edge` object MUST take effect within 60 seconds of the apply
  without restarting any instance, and removing the object MUST return the service to the default.
- **FR-030**: A descriptor's `edge` object MUST be accepted for a service that is not exposed and
  take effect when it is exposed. Exposure itself stays a command and is not stated here.
- **FR-031**: A service's rules MUST be removed with the service, and stop holding when it is
  unexposed, leaving nothing at the gateway.
- **FR-032**: A ceiling lowered below a limit a service already holds MUST NOT change that service
  until its descriptor is next applied.
- **FR-033**: A member MUST NOT be able to state anything that removes the installation's denied
  ranges, exempts an address from them, or leaves the service with no limit.
- **FR-034**: The `edge` object MUST be available to a service in every language and every way of
  hosting, since it is the descriptor's and not the SDK's.

**What a member is shown**

- **FR-035**: Reading a service, through the command line, the control plane's routes and the
  tools an agent is given, MUST show the request limit that holds for it (its own or the default),
  each path rule, and whether the gateway has accepted them; when it has not, that they do not
  hold, and the gateway's reason.
- **FR-036**: A path closed in the descriptor a service is first exposed with MUST never be
  answered to an address outside its ranges: until the gateway has accepted the protection the
  service is answered for by the gateway with an error, at every path, and the member is shown
  that it is waiting. The path MUST stay closed until the service is unexposed or
  its descriptor opens it. Protection the gateway refuses MUST fail closed: no request under the
  service's closed paths reaches it from outside while the refusal stands. A path closed on a
  service that is already exposed stays as it was until the gateway accepts the rule; meanwhile
  the member is shown that it is waiting, and never that it holds.

**Honest documentation**

- **FR-037**: The limitations page MUST replace "nothing at the gateway but routing" with what the
  gateway now does and does not do: no ban, no content inspection, nothing absorbing abuse before
  the cluster, limits counted per proxy, a bound on the addresses a proxy remembers, nothing for the
  broker beyond its own caps, and no authentication at the gateway.
- **FR-038**: The descriptor reference MUST document the `edge` object, and the page that teaches it
  MUST say in its first paragraph that admitting a range is not authentication and that the ACL
  still decides who a caller is.
- **FR-039**: The installation documentation MUST say what an installer supplies (trusted ranges,
  the installation's own addresses, denied ranges, and optionally the default and the ceiling), how
  to check that the gateway sees callers' addresses, and that the gateway is Envoy Gateway at the
  release the platform pins.
- **FR-040**: The platform MUST pin a release of its gateway whose per-address limit remembers at
  least 10,000 addresses per proxy.

### Key Entities

- **Request limit**: a number of requests and a period (second, minute, hour), counted per client
  address. Held by the installation as a default and a ceiling, by a service for itself, and by a
  path rule for the requests it names.
- **Path rule**: a path prefix of one service with a request limit, admitted ranges, or both, and
  optionally the methods its limit counts. At most 16 per service.
- **Admitted ranges**: the address ranges that may call under a path rule's path. At most 32 per
  rule.
- **Trusted ranges**: the installation's statement of where its staff work from; what the closed
  paths of the platform's own hostnames answer.
- **The installation's own addresses**: the addresses the installation's clusters reach its public
  names from; admitted to the closed paths.
- **Denied ranges**: the installation's statement of addresses refused at every hostname.
- **Edge status**: for one service, whether the gateway has accepted its limits and its rules, and
  its reason when it has not.

## Success Criteria *(mandatory)*

### Measurable Outcomes

- **SC-001**: From an address outside an installation's trusted ranges, no request for the sign-in
  host's administration console, its master realm, or any of a published set of at least 20 path
  spellings written to pass as public is served: 0 answered.
- **SC-002**: One address posting 200 sign-in attempts at once to a gateway of one proxy has 120
  reach the identity provider, and beyond them only what two a second gave back while it posted.
- **SC-003**: A member who has never read about this feature exposes a service and it is limited:
  100% of exposed services have a request limit, with no descriptor naming one.
- **SC-004**: A member takes a service from the default to a limit of its own and one closed path
  by editing only the descriptor, and it holds within 60 seconds of one apply, with no instance
  restarted.
- **SC-005**: Every documented sign-in (console, command line, brokered sign-in, dashboards) and
  the platform's own end-to-end suites pass with the protections on, from an address outside the
  trusted ranges: no genuine request the platform itself makes is refused.
- **SC-006**: For every rule a member is shown as holding, a request from outside that the rule
  should refuse is refused; for every rule the gateway rejects, the member is shown so on the next
  read. No rule is reported as holding while it does not.
- **SC-007**: An installation is protected by supplying addresses alone: an installer writes at
  most four values (trusted ranges, own addresses, denied ranges, and optionally limits) and no
  policy of their own.
- **SC-008**: An address over its limit at one service is answered at every other service of the
  installation, and another address is answered at that service.

## Assumptions

- **The gateway is reached directly.** Nothing that terminates HTTP stands between the internet
  and the gateway's proxies; the caller's address is the address of the connection. An installation
  behind another proxy, where the caller is named in a forwarded header, is the later option this
  feature does not build, and is named as unsupported in the limitations.
- **The sign-in host's public paths** are the installation's realm and the identity provider's
  static resources. The build's first phase confirms, against the console, the command line's sign-in, the
  dashboards' sign-in and a brokered sign-in, that nothing genuine calls outside them.
- **16 rules a service and 32 ranges a rule** are caps of the same kind as five custom hostnames a
  service: enough for a real service, small enough that a descriptor cannot make a route of a
  thousand matches.
- **The console shows nothing new.** A member reads a service's protection through the command
  line, the control plane's routes and the agent tools; the console gains it when it gains the rest
  of a service's descriptor.
- **Alerts are the installation's.** Refusals are visible in the gateway's metrics and access log,
  which the platform's telemetry already collects; what to alert on is decided where an
  installation's alerts are kept.
- **The broker's listener** is not HTTP, is already capped by the broker, and is outside this
  feature.
- **One default for every kind of service.** A web-hosted service and an API have the same default;
  a member who needs another states it.
- **A ban, content inspection and an edge in front of the gateway** (a cloud provider's load
  balancer and rule sets, or a proxying network) are out of scope and unbuilt.
- **Depends on**: exposure and custom hostnames as they stand (the operator writes one route per
  exposed service); the platform values an installation already states; Envoy Gateway as the
  platform's gateway.
