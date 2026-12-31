// A route's callers: what its handler reads, with no sidecar, and what its rule admits, through the real one.
import assert from "node:assert/strict"
import { test } from "node:test"
import { Acl, Ankka, Endpoint, InMemoryClientKeys, InMemorySecrets, get, s, type Caller } from "ankka"
import { AnkkaTestKit, EndpointTestKit } from "ankka/testkit"
import { CallersEndpoint } from "./conformance.ts"

const slow = process.env.ANKKA_SLOW ? false : "set ANKKA_SLOW=1 to run the tests that need Docker"

const orders: Caller = { kind: "service", project: "local", name: "orders" }
const billing: Caller = { kind: "service", project: "local", name: "billing" }

test("the handler reads the caller the platform established", async () => {
  const kit = EndpointTestKit.of(CallersEndpoint)
  assert.equal((await kit.get("/callers/whoami", { caller: orders })).text(), "service:local/orders")
  assert.equal((await kit.get("/callers/whoami", { caller: { kind: "gateway" } })).text(), "gateway")
  assert.equal((await kit.get("/callers/whoami", { caller: { kind: "machine", organization: "acme", name: "nightly" } })).text(), "machine:acme/nightly")
  // Outside a cluster every caller is the local machine.
  assert.equal((await kit.get("/callers/whoami")).text(), "local")
})

test("an endpoint reads the secrets and the client keys the test hands its kit", async () => {
  class Vault extends Endpoint {
    static readonly prefix = "/vault"
    static readonly acl = Acl.allowAll
    static readonly routes = {
      read: get("/", s.string, async (ep: Vault) => `${await ep.secrets.get("api-key")}, ${(await ep.clientKeys.list()).length} keys`),
    }
  }
  const secrets = new InMemorySecrets()
  await secrets.put("api-key", "k-1")
  const kit = EndpointTestKit.of(Vault, undefined, undefined, { secrets, clientKeys: new InMemoryClientKeys() })
  assert.equal((await kit.get("/vault/")).text(), "k-1, 0 keys")
})

// docs:start test-as-caller
test("the route's rule admits orders and refuses billing", { skip: slow, timeout: 300_000 }, async () => {
  const kit = await AnkkaTestKit.start(Ankka.service().register(CallersEndpoint))
  try {
    const as = (caller: Caller) => kit.http.get("/callers/whoami", kit.callerHeaders(caller))
    assert.equal((await as(orders)).text(), "service:local/orders")
    assert.equal((await as(billing)).status, 403)
    // Without the headers the caller is the local machine.
    assert.equal((await kit.http.get("/callers/whoami")).text(), "local")
  } finally {
    await kit.stop()
  }
})
// docs:end test-as-caller
