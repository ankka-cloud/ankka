# Contract: what a member and an installer read

## `GET /services/{project}/{name}`, `ankka services get`, `get_service`

```json
{
  "edge": {
    "rateLimit": { "requests": 300, "per": "minute" },
    "rules": [
      { "path": "/login", "methods": ["POST"], "rateLimit": { "requests": 10, "per": "minute" } },
      { "path": "/admin", "allowFrom": ["203.0.113.0/24"] }
    ],
    "state": "holding"
  }
}
```

`default: true` appears when the limit is the installation's; `reason` when `state` is `rejected`
or `not exposed`. `state` is one of `holding`, `pending`, `rejected`, `not exposed`.

```text
protection   holding
             300 requests a minute for each client address
             /login  POST  10 requests a minute
             /admin  admits 203.0.113.0/24
```

```text
protection   holding
             1200 requests a minute for each client address (the installation's default)
```

```text
protection   rejected: <the gateway's reason>
             the rules below do not hold; requests under a closed path are refused meanwhile
             …
```

In the list, a service whose protection is not `holding` is marked as a hostname that is not
serving is.

## `GET /installation`, `ankka installation`, `installation_status`

```json
{ "requestLimits": { "default": { "requests": 1200, "per": "minute" },
                     "ceiling": { "requests": 12000, "per": "minute" } } }
```

```text
limits     1200 requests a minute by default, 12000 at most, for each client address
```

Absent from an older control plane; the CLI then prints `not stated`.

## Platform values an installer states (`ankka-platform`)

| Key | Meaning | Unstated |
|---|---|---|
| `requestLimitDefault` | requests a minute for each client address, for a service that states none | 1200 |
| `requestLimitCeiling` | the most a descriptor may state, as requests a minute | 12000 |
| `trustedRanges` | comma-separated ranges the closed paths of the platform's hostnames answer | none: closed to all but own addresses |
| `ownAddresses` | comma-separated addresses the installation's clusters reach its hostnames from | none |
| `deniedRanges` | comma-separated ranges refused at every hostname | none |
