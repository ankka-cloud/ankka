# Data Model: Protection at the Gateway

Nothing here is stored in a new table. The descriptor travels in the events that already carry it,
the resource carries it to the operator, and the gateway's objects are rendered from the resource.

## The descriptor (`controlplane-api`, `descriptors.scala`)

```text
ServiceSpec
  edge: Option[EdgeSpec] = None

EdgeSpec
  rateLimit: Option[RequestLimit] = None
  rules:     Vector[EdgeRule]     = Vector.empty

RequestLimit
  requests: Int
  per:      String            // "second" | "minute" | "hour", checked by problems, not by the codec

EdgeRule
  path:      String
  methods:   Option[Vector[String]] = None
  rateLimit: Option[RequestLimit]   = None
  allowFrom: Option[Vector[String]] = None
```

`methods` and `allowFrom` are `Option`s defaulting to `None` because the shared codec reads an
absent field and its default alike: only an `Option` whose default is `None` lets `[]` be told from
absent, and an empty list is a refusal (FR-027). `per` is a string so that an unknown period is a
refusal naming the field and not a decoding error. A descriptor without `edge` encodes as it did,
so its digest is unchanged.

### Rules (`EdgeSpec.problems`, run by the CLI and by the control plane)

| Rule | Refusal begins |
|---|---|
| at most 16 rules | `edge.rules: 17 path rules; a service has at most 16` |
| `path` starts with `/`, holds only letters, digits, `-`, `.`, `_`, `~` and `/`, no `..` and no `//` | `edge.rules[i].path: …` |
| `requests` ≥ 1 | `edge.rateLimit.requests: …`, `edge.rules[i].rateLimit.requests: …` |
| `per` is one of the three | `edge.rateLimit.per: 'day' is not a period; it is second, minute or hour` |
| a rule states a `rateLimit` or an `allowFrom` | `edge.rules[i]: states neither a rateLimit nor allowFrom` |
| `methods` only beside a `rateLimit`, not empty, each one of the nine HTTP methods, upper case | `edge.rules[i].methods: …` |
| `allowFrom` not empty, at most 32, each an IPv4 or IPv6 address or range in CIDR form | `edge.rules[i].allowFrom: 'office' is not a range` |
| no two rules with the same `path` whose methods overlap (no methods overlaps everything) | `edge.rules[j]: '/login' already has a path rule (edge.rules[i])` |
| one path is closed by at most one rule, whichever methods they name | `edge.rules[j].allowFrom: '/admin' is already closed by edge.rules[i]` |
| an `edge` object states a `rateLimit` or at least one rule | `edge: states nothing` |

Paths are compared after removing one trailing `/`; `/login` and `/login/` are one path.

### The ceiling (`EdgeRules.ceilingProblems(spec, ceilingPerMinute)`, run by the control plane only)

Every `RequestLimit` in the object: `requests × 60 ≤ ceilingPerMinute × seconds(per)`, in `Long`, and
`requests ≤ ceilingPerMinute`, since the whole of a limit may be sent at once.
Refusal: `edge.rateLimit of 20000 requests a minute is over the installation's ceiling of 12000
requests a minute`.

## The installation's settings

| Platform value (`ankka-platform`) | Reaches | As | Shipped | Local |
|---|---|---|---|---|
| `requestLimitDefault` | Gateway policy `ankka-default-limit`; control plane | two `limit.requests`; `ANKKA_REQUEST_LIMIT_DEFAULT` | `"1200"` | `"60000"` |
| `requestLimitCeiling` | control plane | `ANKKA_REQUEST_LIMIT_CEILING` | `"12000"` | `"60000"` |
| `trustedRanges` | operator | `ANKKA_TRUSTED_RANGES` | `""` | `"0.0.0.0/0,::/0"` |
| `ownAddresses` | operator | `ANKKA_OWN_ADDRESSES` | `""` | `""` |
| `deniedRanges` | operator | `ANKKA_DENIED_RANGES` | `""` | `""` |

`EdgeSettings(defaultPerMinute: Int, ceilingPerMinute: Int)` in the control plane;
`EdgeAddresses(trusted, own, denied: Vector[String])` in the operator's `Settings`. Each refuses a
bad value at start, naming its variable. The five names are constants in `PlatformVariables`, none
of them a service's to set.

## The resource (`crd`, `AnkkaService.scala` and `ankkaservice.yaml`)

```text
AnkkaServiceSpec
  edge: Option[EdgeResource] = None          // NON_ABSENT

EdgeResource
  rateLimit: Option[LimitResource] = None
  rules:     List[EdgeRuleResource] = Nil    // NON_EMPTY

LimitResource       requests: Int, per: String
EdgeRuleResource    path: String, methods: List[String] = Nil, rateLimit: Option[LimitResource] = None,
                    allowFrom: List[String] = Nil

AnkkaServiceStatus
  edge: Option[String] = None                // "accepted" | "pending" | "rejected: <reason>"; None unless
                                             // the service is exposed and states protection
```

The projection copies the descriptor's object whole, exposed or not, as custom hostnames are
copied. The schema declares every level; `CrdSchemaSuite` holds the nested object field for field.

## What the operator renders (per exposed service that states protection)

| Object | Name | When | Holds |
|---|---|---|---|
| `SecurityPolicy` | `<service>-edge` | any `allowFrom` | `targetSelectors` on the service's routes; denied ranges, then each closed path longest first (R5) |
| `BackendTrafficPolicy` | `<service>` | `edge.rateLimit`, or a rule on `/` for every method with a `rateLimit`, whose figure is used | targets the service's route; two per-address rules |
| `HTTPRoute` | `<service>-edge-<id>` | each other rule with a `rateLimit` | hostnames and parents of the service's route; path and method matches; HTTP and gRPC backends |
| `BackendTrafficPolicy` | `<service>-edge-<id>` | each such rule | targets that route |

All carry the owner reference and the service's labels. A service that states no protection, or is
not exposed, renders none of them and a `Remove…` for each kind, read first and owner-checked, as
the route is. Order within a pass: policies, then routes; removal: routes, then policies. While a service that
closes a path has no route with a backend and its `SecurityPolicy` is not accepted, all its routes
are written with no `backendRefs` (R6).

## What the operator fills in (installation-wide)

`SecurityPolicy` objects labelled `ankka.cloud/edge-admits`, in any namespace:

| Label value | Shipped by | Rules written |
|---|---|---|
| `all` | `gateway` component (`ankka-denied`, on the Gateway, default allow) | `Deny` each denied range |
| `trusted` | `keycloak` (`ankka-keycloak-closed`), `telemetry-store` (`grafana`), an installation's own | `Deny` each denied range; `Allow` trusted ranges and own addresses |

## What a member reads (`controlplane-api`)

```text
ServiceStatus
  edge: Option[EdgeStatus] = None

EdgeStatus
  rateLimit: RequestLimit              // the service's, or the installation's default
  default:   Boolean = false           // true when rateLimit is the installation's
  rules:     Vector[EdgeRule] = Vector.empty
  state:     String = "pending"        // "holding" | "pending" | "rejected" | "not exposed"
  reason:    Option[String] = None

Installation
  requestLimits: Option[InstallationRequestLimits] = None

InstallationRequestLimits
  default: RequestLimit
  ceiling: RequestLimit
```

| Service | `state` |
|---|---|
| not exposed | `not exposed` |
| exposed, states nothing | `holding`, with `default: true` (the Gateway's policy holds without the operator) |
| exposed, states protection, `status.edge` absent or `pending` | `pending` (shown as waiting for the gateway) |
| `status.edge` is `accepted` | `holding` |
| `status.edge` is `rejected: r` | `rejected`, `reason` r |

## Events

`ServiceObserved` (the observation the status ingest persists) gains `edge: Option[String] = None`.
No other event changes: the descriptor is already carried whole by the apply event, and an older
journal reads as no protection.
