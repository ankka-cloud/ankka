# Quickstart: seeing protection at the gateway work

Prerequisites: Docker, `kind`, `kubectl`, `curl`, JDK 21 (`sbt -java-home <a JDK 21 home>` when the
machine's `java` is newer). The contracts are in `contracts/`; the scenarios in
`features/edge-protection/`.

## 1. Offline, in seconds

```bash
sbt 'controlPlaneApi/testOnly *DescriptorSuite *EdgeRulesSuite *DocumentationDescriptorsSuite'
sbt 'crd/testOnly *AnkkaServiceCodecSuite' 'operator/testOnly *EdgeRenderingSuite *RenderingGoldenSuite *RenderingUnchangedSuite *CrdSchemaSuite *OperatorManifestSuite'
sbt -Dankka.cluster.tests=off 'controlPlane/testOnly *ServiceProjectionSuite *StatusIngestSuite *EdgeSettingsSuite *InstallationFactsFeatures *RemoteOverlaySuite'
just features && just models
```

Expected: green; `RenderingUnchangedSuite` passes without repinning (a service that states nothing
renders what it rendered); `just models` reports `gateway/closedpath.qnt` with three `violates` and
two `holds`.

## 2. The gateway's own behaviour at the pinned release

```bash
caffeinate -i sbt 'controlPlane/testOnly *EdgeProofsClusterSuite'
```

Expected: P1, P2, P4, P5, P6, P7 of `research.md` R14, each a case. A failure here is a finding
about Envoy Gateway, read before anything else.

## 3. The scenarios, on k3s

```bash
caffeinate -i sbt 'set controlPlane / Test / logBuffered := false' \
  'controlPlane/testOnly *EdgeProtectionClusterFeatures *EdgePlatformClusterFeatures'
```

## 4. By hand, on a local platform

```bash
just deploy                             # the local platform; trusted ranges are every address
ankka login
ankka installation                      # limits: 60000 by default, 60000 at most
```

Apply the shopping cart with a limit and a closed path, expose it, and call it:

```bash
cat > /tmp/cart.json <<'JSON'
{ "name": "cart", "service": { "image": "sample-shopping-cart:latest",
  "edge": { "rateLimit": { "requests": 5, "per": "minute" },
            "rules": [ { "path": "/admin", "allowFrom": ["203.0.113.0/24"] } ] } } }
JSON
ankka services apply /tmp/cart.json -p checkout && ankka services expose cart -p checkout
ankka services get cart -p checkout     # protection: holding, 5 requests a minute, /admin admits …
H=https://cart-checkout.127.0.0.1.sslip.io:8443
for i in 1 2 3 4 5 6 7; do curl -sk -o /dev/null -w '%{http_code}\n' $H/carts/c1; done   # five answers, then 429
curl -sk -o /dev/null -w '%{http_code}\n' $H/admin/x                                     # 403
curl -sk -o /dev/null -w '%{http_code}\n' "$H/%61dmin/x"                                 # 403
```

Narrow the local platform's trusted ranges and see the issuer's administration close:

```bash
kubectl -n ankka-gateway patch configmap ankka-platform --type merge -p '{"data":{"trustedRanges":"203.0.113.0/24"}}'
just deploy                             # re-renders the operator's setting
A=https://auth.127.0.0.1.sslip.io:8443
curl -sk -o /dev/null -w '%{http_code}\n' $A/realms/ankka/.well-known/openid-configuration   # 200
curl -sk -o /dev/null -w '%{http_code}\n' $A/admin/                                          # 403
curl -sk -o /dev/null -w '%{http_code}\n' "$A/realms/ankka/../master/"                       # 403
```

A request refused where one should be answered is the thing to look for as much as the reverse:
`ankka login` and the console's sign-in must both still complete.

## 5. Documentation

```bash
just docs
```

Expected: the descriptor reference documents `edge`; `docs/deploy/protect.md` exists and is in the
nav and a skill; the limitations page no longer says "nothing at the gateway but routing".
