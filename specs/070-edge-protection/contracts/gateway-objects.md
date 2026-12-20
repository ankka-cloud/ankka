# Contract: the objects at the gateway

Internal to the platform, public to an installer who reads the cluster. Group
`gateway.envoyproxy.io/v1alpha1` unless said. Envoy Gateway v1.9.5.

## Shipped by the components

```yaml
# gateway component: the default for every route
kind: BackendTrafficPolicy
metadata: { name: ankka-default-limit, namespace: ankka-gateway }
spec:
  targetRefs: [{ group: gateway.networking.k8s.io, kind: Gateway, name: ankka }]
  rateLimit:
    local:
      rules:
        - clientSelectors: [{ sourceCIDR: { type: Distinct, value: 0.0.0.0/0 } }]
          limit: { requests: 1200, unit: Minute }        # replaced from requestLimitDefault
        - clientSelectors: [{ sourceCIDR: { type: Distinct, value: "::/0" } }]
          limit: { requests: 1200, unit: Minute }        # replaced from requestLimitDefault
---
# gateway component: the denied ranges; the operator writes spec.authorization.rules
kind: SecurityPolicy
metadata: { name: ankka-denied, namespace: ankka-gateway, labels: { ankka.cloud/edge-admits: all } }
spec:
  targetRefs: [{ group: gateway.networking.k8s.io, kind: Gateway, name: ankka }]
  authorization: { defaultAction: Allow }
---
# gateway component
kind: ClientTrafficPolicy
metadata: { name: ankka-clients, namespace: ankka-gateway }
spec:
  targetRefs: [{ group: gateway.networking.k8s.io, kind: Gateway, name: ankka }]
  connection: { connectionLimit: { value: 10000 } }
  timeout: { http: { requestHeadersReceivedTimeout: 10s, idleTimeout: 60s } }
  path: { escapedSlashesAction: UnescapeAndRedirect }
```

`EnvoyProxy ankka`: `spec.provider.kubernetes.envoyService.externalTrafficPolicy: Local`.

| Component | Object | Target | Content |
|---|---|---|---|
| `keycloak` | `HTTPRoute ankka-keycloak` | | `/realms/ankka/`, `/resources/` |
| `keycloak` | `HTTPRoute ankka-keycloak-sign-in` | | `POST` under `/realms/ankka/protocol/openid-connect/token`, `/realms/ankka/login-actions/` |
| `keycloak` | `BackendTrafficPolicy ankka-sign-in-limit` | `ankka-keycloak-sign-in` | 120 a minute per address, IPv4 and IPv6, counted apart for each of the two prefixes |
| `keycloak` | `HTTPRoute ankka-keycloak-closed` | | `/` |
| `keycloak` | `SecurityPolicy ankka-keycloak-closed`, label `trusted` | `ankka-keycloak-closed` | `defaultAction: Deny`, no rules |
| `controlplane` | `HTTPRoute ankka-controlplane-token` | | `POST`, `Exact /oauth/token` |
| `controlplane` | `BackendTrafficPolicy ankka-token-limit` | `ankka-controlplane-token` | 120 a minute per address |
| `telemetry-store` | `SecurityPolicy grafana`, label `trusted` | `grafana` | `defaultAction: Deny`, no rules |

No shipped `SecurityPolicy` states `rules`: that field is the operator's.

## Written by the operator into a labelled policy

```yaml
spec:
  authorization:
    rules:
      - { name: denied-0, action: Deny,  principal: { clientCIDRs: [<denied range>] } }      # one per range
      - { name: admitted, action: Allow, principal: { clientCIDRs: [<trusted…>, <own…>] } } # label trusted only,
                                                                                            # and only when not empty
```

Server-side apply, field manager `ankka-operator`, the `rules` field alone.

## Rendered by the operator for a service

For `edge: { rateLimit: 300/minute, rules: [ {path: /login, methods: [POST], rateLimit: 10/minute},
{path: /admin, allowFrom: [203.0.113.0/24]} ] }` on service `shop`, exposed, HTTP only, with denied
range `198.51.100.0/24`:

```yaml
kind: SecurityPolicy
metadata: { name: shop-edge }            # owner: the AnkkaService
spec:
  targetSelectors: [{ group: gateway.networking.k8s.io, kind: HTTPRoute, matchLabels: { <the service's label> } }]
  authorization:
    defaultAction: Allow
    rules:
      - { name: denied-0, action: Deny, principal: { clientCIDRs: [198.51.100.0/24] } }
      - { name: admit-<id>, action: Allow, operation: { path: { type: PathPrefix, value: /admin } },
          principal: { clientCIDRs: [203.0.113.0/24] } }
      - { name: close-<id>, action: Deny,  operation: { path: { type: PathPrefix, value: /admin } },
          principal: { clientCIDRs: [0.0.0.0/0, "::/0"] } }
---
kind: BackendTrafficPolicy
metadata: { name: shop }
spec:
  targetRefs: [{ group: gateway.networking.k8s.io, kind: HTTPRoute, name: shop }]
  rateLimit: { local: { rules: [ <IPv4 Distinct 300/Minute>, <IPv6 Distinct 300/Minute> ] } }
---
apiVersion: gateway.networking.k8s.io/v1
kind: HTTPRoute
metadata: { name: shop-edge-<id> }       # same labels, parents and hostnames as `shop`
spec:
  rules:
    - matches: [{ path: { type: PathPrefix, value: /login }, method: POST }]
      backendRefs: [{ name: shop, port: 9000 }]
---
kind: BackendTrafficPolicy
metadata: { name: shop-edge-<id> }
spec:
  targetRefs: [{ group: gateway.networking.k8s.io, kind: HTTPRoute, name: shop-edge-<id> }]
  rateLimit: { local: { rules: [ <IPv4 Distinct 10/Minute>, <IPv6 Distinct 10/Minute> ] } }
```

Units: `second` → `Second`, `minute` → `Minute`, `hour` → `Hour`.

## Order

Ensure: `SecurityPolicy`, `BackendTrafficPolicy` objects, the service's `HTTPRoute`, path-rule
`HTTPRoute`s. A service with a closed path whose route has no backend yet has every route written
without `backendRefs` until its `SecurityPolicy` is `Accepted` at its `metadata.generation`.
Remove: path-rule `HTTPRoute`s, the service's `HTTPRoute`, then policies. Held by
`models/gateway/closedpath.qnt` and `EdgeRenderingSuite`.

## The operator's role

`gateway.envoyproxy.io`: `securitypolicies`, `backendtrafficpolicies`: get, list, watch, create,
patch, delete. Nothing on `clienttrafficpolicies`, `envoyproxies`, gateways or gateway classes.
