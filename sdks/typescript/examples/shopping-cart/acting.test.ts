// Acting for a person: the marks and the leaves with no sidecar, then through the real one.
import { test, describe } from "node:test"
import assert from "node:assert/strict"
import { createServer } from "node:http"
import type { AddressInfo } from "node:net"
import { Ankka, ScriptedLeaves, ScriptedServices } from "ankka"
import { AnkkaTestKit, EndpointTestKit } from "ankka/testkit"
import { AccountOrdersEndpoint, HistoryEndpoint, MeetingsEndpoint, ReportsEndpoint } from "./acting.ts"

const slow = process.env.ANKKA_SLOW ? false : "set ANKKA_SLOW=1 to run the tests that need Docker"

describe("acting for a person, without a sidecar", () => {
  test("a handler reads the person, and the service acting for them", async () => {
    const kit = EndpointTestKit.of(HistoryEndpoint)
    const ada = { subject: "ada", name: null, email: null, emailVerified: false, roles: [] }
    const smith = { project: "meetings", service: "smith", leave: "leave-1", reference: "meeting-42", allows: "read" }
    assert.equal((await kit.get("/history/", { principal: ada })).text(), "ada's orders")
    assert.equal((await kit.get("/history/", { principal: { ...ada, acting: smith } })).text(), "ada's orders, read by smith for meeting-42")
  })

  test("the marks are declared, a route's own in place of its endpoint's", () => {
    const spec = Ankka.service().register(AccountOrdersEndpoint).register(ReportsEndpoint).spec()
    const marks = Object.fromEntries(spec.endpoints.flatMap((e) => e.routes.map((r) => [`${e.prefix}/${r.id}`, [r.onlyReads, r.refusesActing]])))
    assert.deepEqual(marks["/account-orders/search"], [true, undefined])
    assert.deepEqual(marks["/account-orders/card"], [undefined, true])
    assert.deepEqual(marks["/reports/run"], [undefined, undefined])
    assert.deepEqual(marks["/reports/schedule"], [false, undefined])
    assert.deepEqual(spec.endpoints.map((e) => e.onlyReads).sort(), [false, true])
  })

  test("the meeting asks, reads the orders under the leave, and is refused once it has ended", async () => {
    const services = new ScriptedServices().answer("orders", () => ScriptedServices.text("ada's orders"))
    const leaves = new ScriptedLeaves(services)
    const kit = EndpointTestKit.of(MeetingsEndpoint, undefined, undefined, { services, leaves })
    const code = (await kit.post("/meetings/meeting-42/leave")).text()
    assert.deepEqual(leaves.asked, [{ code, terms: { reference: "meeting-42" } }])
    assert.equal((await kit.get(`/meetings/leave/${code}`)).text(), "open")
    const leave = leaves.give(code, "ada")
    assert.equal((await kit.get(`/meetings/leave/${code}`)).text(), leave)
    assert.equal((await kit.get(`/meetings/orders/${leave}`)).text(), "ada's orders")
    assert.deepEqual(services.requests[0]!.headers, [["Authorization", `Bearer token-${leave}`]])
    leaves.withdraw(leave)
    const refused = await kit.get(`/meetings/orders/${leave}`)
    assert.deepEqual([refused.status, refused.text()], [409, "the leave was ended by the person"])
  })
})

describe("acting for a person, through the real sidecar", { skip: slow }, () => {
  // docs:start acting-kit
  test("the test kit is a person and an acting service in every language", async () => {
    const service = Ankka.service().register(HistoryEndpoint).register(AccountOrdersEndpoint)
    const kit = await AnkkaTestKit.start(service)
    try {
      const ada = kit.personHeaders("ada")
      const smith = kit.actingHeaders("ada", { project: "meetings", service: "smith", reference: "meeting-42" })
      assert.equal((await kit.http.get("/history/", ada)).text(), "ada's orders")
      assert.equal((await kit.http.get("/history/", smith)).text(), "ada's orders, read by smith for meeting-42")
      // The sidecar holds the acting service to the marks: a read-only leave places no order.
      assert.equal((await kit.http.post("/account-orders/search", "ink", smith)).text(), "orders with ink")
      assert.equal((await kit.http.post("/account-orders/", undefined, smith)).status, 403)
      assert.equal((await kit.http.get("/account-orders/card", smith)).status, 403)
      assert.equal((await kit.http.get("/account-orders/card", ada)).status, 200)
    } finally {
      await kit.stop()
    }
  })

  test("the test gives the leave the service asks for", async () => {
    const orders = await standInForOrders()
    const kit = await AnkkaTestKit.start(Ankka.service().register(MeetingsEndpoint), { env: orders.env })
    try {
      await kit.http.post("/meetings/meeting-42/leave")
      const asked = await kit.leaves.next()
      assert.equal(asked.reference, "meeting-42")
      const leave = await kit.leaves.give(asked.code, "ada")
      assert.equal((await kit.http.get(`/meetings/leave/${asked.code}`)).text(), leave)
      assert.equal((await kit.http.get(`/meetings/orders/${leave}`)).text(), "ada's orders")
    } finally {
      await kit.stop()
      await orders.stop()
    }
  })
  // docs:end acting-kit

  test("a declined request is learned, and a leave ended by the service or the person is refused", async () => {
    const kit = await AnkkaTestKit.start(Ankka.service().register(MeetingsEndpoint))
    try {
      const first = (await kit.http.post("/meetings/meeting-1/leave")).text()
      const second = (await kit.http.post("/meetings/meeting-2/leave")).text()
      // Each is answered with once, oldest first.
      assert.deepEqual([(await kit.leaves.next()).code, (await kit.leaves.next()).code], [first, second])
      await assert.rejects(kit.leaves.next(200), /asked for no leave within 200 ms/)
      await kit.leaves.decline(first)
      assert.equal((await kit.http.get(`/meetings/leave/${first}`)).text(), "declined")
      const leave = await kit.leaves.give(second, "ada")
      assert.equal((await kit.http.post(`/meetings/orders/${leave}/end`)).text(), "ended")
      const refused = await kit.http.get(`/meetings/orders/${leave}`)
      assert.deepEqual([refused.status, refused.text()], [409, "the leave was ended by the service"])
      await kit.http.post("/meetings/meeting-3/leave")
      const theirs = await kit.leaves.give((await kit.leaves.next()).code, "ada")
      await kit.leaves.end(theirs)
      assert.equal((await kit.http.get(`/meetings/orders/${theirs}`)).text(), "the leave was ended by the person")
      await assert.rejects(kit.leaves.give("no-such-code", "ada"), /404/)
    } finally {
      await kit.stop()
    }
  })
})

/** The orders service, on this machine: it answers whoever sends it a token under a leave. */
async function standInForOrders() {
  const server = createServer((request, response) => {
    const token = request.headers.authorization?.replace(/^Bearer /, "") ?? ""
    const claims = JSON.parse(Buffer.from(token.split(".")[1] ?? "", "base64url").toString("utf8") || "{}") as { sub?: string }
    response.writeHead(claims.sub ? 200 : 401, { "Content-Type": "text/plain" }).end(`${claims.sub ?? "nobody"}'s orders`)
  })
  await new Promise<void>((r) => server.listen(0, "0.0.0.0", () => r()))
  return {
    env: { JAVA_OPTS: `-Dankka.local-services.orders=http://host.docker.internal:${(server.address() as AddressInfo).port}` },
    stop: async () => {
      server.closeAllConnections()
      await new Promise<void>((r) => server.close(() => r()))
    },
  }
}
