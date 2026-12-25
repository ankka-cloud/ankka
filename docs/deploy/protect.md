---
title: Limit and close a service at the gateway
description: Give an exposed service a request limit for each client address, limit one path more tightly than the rest, close a path to all but named address ranges, and read whether the gateway holds what the descriptor states.
kind: guide
related: [deploy/expose.md, reference/service-descriptor.md, platform/networking.md, build/http-endpoints.md, reference/limitations.md]
---

# Limit and close a service at the gateway

The installation's gateway can refuse a request before it reaches any instance of an exposed service:
because one client address has sent too many, or because the address is not one the service admits to that
path. A descriptor states both in its `edge` object. Admitting an address range is not authentication: it
says where a request may come from and never who sent it, and the endpoint's ACL still decides who the
caller is. See [HTTP endpoints](../build/http-endpoints.md).

```json title="service.json"
{
  "name": "shop",
  "service": {
    "image": "registry.example.com/acme/shop:1.4.0",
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

```bash
ankka services apply -f service.json
ankka services get shop
```

```text
protection  holding
            300 requests a minute for each client address
            /login  POST  10 requests a minute
            /admin        admits 203.0.113.0/24, 2001:db8::/32
```

A change holds within a minute of the apply and restarts no instance. The object may be stated before the
service is exposed, and holds once it is. Every rule holds at the service's derived hostname and at each of
its [custom hostnames](custom-hostnames.md), for HTTP requests and for gRPC calls, whose path is
`/<package>.<Service>/<Method>`.

## Every exposed service has a limit already

A service that states nothing is held to the installation's default request limit, 1,200 requests a minute
for each client address unless the installation says otherwise. `ankka installation` prints the default and
the ceiling, the most any descriptor may state, as a rate and as what an address may send at once:

```text
limits     1200 requests a minute by default, 12000 at most, for each client address
```

A limit is what one address may send at once. It is given back evenly over the period, so at 300 a minute an
address may send 300 together and then five a second, and in any one minute is answered at most twice the
limit. Nothing bans an address: it is answered again as the limit is given back.

Many people can share one address: an office, a mobile carrier, a company's servers. Raise the limit of a
service whose callers are other people's servers.

## Limit a path more tightly than the rest

A path rule with a `rateLimit` counts the requests under its `path` apart from the rest of the service. A
request it counts is not counted by the service's own limit. With `methods`, it counts those methods only,
and a request with another method is counted as if the rule were not there. A rule for `GET` holds `HEAD`
to the same limit, because a `HEAD` runs the same handler, unless another rule of the same path names `HEAD`. Each
method has a count of its own, so ten a minute for `GET` is ten `GET` and ten `HEAD`.

A path is matched by whole elements: `/login` covers `/login` and `/login/reset`, and not `/logins`. Where
several rules cover a request the longest path decides, and a rule that names the request's method is
preferred to one for every method.

## Close a path to all but named addresses

A path rule with `allowFrom` closes everything under its path, whatever the method, to every address outside
the ranges it names. Each is an IPv4 or IPv6 range such as `203.0.113.0/24`, or one address. `"path": "/"`
closes the whole service.

A rule's path is of letters, digits, `-`, `.`, `_`, `~` and `/`. Another character, such as the `:` of
`/v1/items:export`, is refused: a caller can write it as `%3A`, which the service reads as the same path and the
gateway does not. Close or limit the path above it, `/v1`, or name the route without the character.

A closed path is matched as the service's server reads the path, so a percent-encoded letter, a doubled
slash, `..` or a `;parameter` after an element does not get past it.

That is how ankka's own server reads a path. A web-hosted program may read one more loosely, and what it
treats as the same path the gateway does not: matching is case sensitive, so a program whose router ignores
case serves `/ADMIN` to anyone while `/admin` is closed, and a program that drops a `;parameter` serves
`/login;x=1` outside the limit of a rule for `/login`, at the service's own. Make such a program read paths
strictly; failing that, close `/`, and state a `rateLimit` for the whole service that suits its strictest path.

Calls between services of the installation do not pass the gateway, so a closed path is still open to them,
as far as its ACL admits.

**A mount is another way in.** A [web-hosted service](web-hosting.md) that mounts this service passes requests
from the internet to it, at the web-hosted service's own hostname and under that service's rules. A path
closed here is open there: with `shop` mounted at `/api/shop` and `/admin` closed on `shop`, a browser still
reaches `/api/shop/admin`, and `ankka services get shop` says `holding`. Close it on the web-hosted service as
well, with a rule for `/api/shop/admin`. An ACL cannot tell the two ways in apart, since both are the
internet to it; one that asks for a token holds at both. This service's request limits do not follow it under
the mount either: state them on the web-hosted service, for `/api/shop/login` as for `/login`.

When a service is first exposed with a closed path, the gateway answers `500` at every path of it until it
has accepted the rule, a few seconds, so the path is never open for a moment. A path closed on a service
that is already exposed stays as it was until the gateway accepts the rule.

## What a caller sees

| Refusal | HTTP | gRPC |
|---|---|---|
| over a limit | `429`, with `X-RateLimit-Limit`, `X-RateLimit-Remaining` and `X-RateLimit-Reset`, the seconds until there is something to spend again | `UNAVAILABLE` |
| an address that is not admitted | `403` with the body `RBAC: access denied` | `PERMISSION_DENIED` |

No instance sees either, so neither appears in the service's logs or traces. The record of a refusal is the
gateway proxy's access log, which whoever runs the installation can read. A `429` there with
`local_rate_limited` as its `response_code_details`, or a `403` with `rbac_access_denied` in it, is the
gateway's own; with `via_upstream` it is the service's answer.

## Read whether it holds

`ankka services get` says what the gateway made of what the descriptor states:

- `holding`: the gateway has accepted all of it.
- `pending`: it has not answered yet, which is normal for a few seconds after an apply. Do not take a path to
  be closed until it says `holding`.
- `rejected: <reason>`: the gateway refused it, and says why. Requests under a closed path reach no instance
  meanwhile.
- `not exposed`: it holds once the service is exposed.

`ankka services list` marks every hostname of a service whose protection is `pending` or `rejected` with `!`.

## What it does not do

A limit slows one address and does not stop a caller who changes address: close the path, or have its ACL
ask for a token. Each of the gateway's proxies counts for itself, and counts each hostname of a service, its
gRPC calls, each path rule and each method a rule names apart. Nothing inspects what a request carries. The
whole list is on [Limitations](../reference/limitations.md#networking-and-security).
