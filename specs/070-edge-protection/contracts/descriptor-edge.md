# Contract: the descriptor's `edge` object

Public. This is what `docs/reference/service-descriptor.md` documents and what
`DocumentationDescriptorsSuite` holds every example to.

```json
{
  "name": "shop",
  "service": {
    "image": "registry.example/shop:1.4.0",
    "edge": {
      "rateLimit": { "requests": 300, "per": "minute" },
      "rules": [
        { "path": "/login", "methods": ["POST"], "rateLimit": { "requests": 10, "per": "minute" } },
        { "path": "/admin", "allowFrom": ["203.0.113.0/24", "2001:db8::/32"] }
      ]
    }
  }
}
```

| Field | Type | Default | Meaning |
|---|---|---|---|
| `edge` | object | none | what holds at the gateway once the service is exposed; without it the installation's default request limit holds |
| `edge.rateLimit` | object | the installation's default | the request limit for each client address, for the whole service |
| `edge.rateLimit.requests` | whole number ≥ 1 | | how many requests |
| `edge.rateLimit.per` | `second`, `minute`, `hour` | | in what period |
| `edge.rules` | list, at most 16 | empty | path rules |
| `edge.rules[].path` | string starting with `/` | | a path prefix, matched by whole path element |
| `edge.rules[].methods` | list of HTTP methods | every method | the methods the rule's `rateLimit` counts; only beside a `rateLimit` |
| `edge.rules[].rateLimit` | object | none | a request limit for each client address, for requests under the path |
| `edge.rules[].allowFrom` | list of ranges, 1 to 32 | none | the only client addresses that may send a request under the path, whatever its method |

## Behaviour a reader may rely on

- The longest matching path decides which rule's limit counts a request; a rule that names the
  request's method is preferred to one for every method. A request a rule's limit counts is not
  counted by the service's limit.
- Every limit is at most the installation's ceiling (`ankka installation` shows it), as a rate and as
  the number of requests it lets an address send at once. Above it, `apply` is refused with the
  ceiling in the message.
- A limit is the most an address may send at once, given back evenly over `per`: at 300 a minute, 300
  at once and then five a second. In any one period an address is answered at most twice the limit.
- A request over a limit is answered `429` with `X-RateLimit-Limit`, `X-RateLimit-Remaining` and
  `X-RateLimit-Reset`; a gRPC call ends `UNAVAILABLE`. No instance sees either.
- A request from outside a path's `allowFrom` is answered `403`. No instance sees it. `allowFrom`
  is not authentication: the route's ACL still decides who the caller is.
- A rule's path is of letters, digits, `-`, `.`, `_`, `~` and `/`: the characters the gateway reads the
  same however a caller writes them. Any other is refused.
- A closed path is matched as the service's server would read the path: percent-encoded letters,
  doubled slashes, `..` and a `;parameter` after an element do not get past it. An encoded `;` (`%3b`)
  is part of the element's name, as it is to ankka's own server. Matching is case
  sensitive.
- The installation's denied ranges are refused whatever a service states.
- Calls between services of the installation are not affected.
- Each gateway proxy counts for itself, and counts each hostname of a service, its gRPC calls,
  each path rule and each method a path rule names apart: a limit of 10 for `POST` and `PUT` is 10 of
  each.
- A service that closes a path answers `500` at every path from the moment it is first exposed until
  the gateway has accepted its protection, a few seconds; its status is `pending` meanwhile.

## Refusals

`apply` answers 400 with `invalid descriptor: <problem>; <problem>…`. Each problem begins with the
field, as `data-model.md` lists them. The CLI and `apply_service` report the shape rules before
sending; the ceiling is the control plane's to check.
