// Acting for a person: the marks and the leaves with no sidecar, then through the real one.
import { test, describe } from "node:test"
import assert from "node:assert/strict"
import { createServer } from "node:http"
import type { AddressInfo } from "node:net"
import { Ankka, ScriptedLeaves, ScriptedServices } from "ankka"
import { AnkkaTestKit, EndpointTestKit } from "ankka/testkit"
import { AccountOrdersEndpoint, CustomerOrdersEndpoint, HistoryEndpoint, MeetingsEndpoint, ReorderEndpoint, ReportsEndpoint } from "./acting.ts"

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
    const person = (subject: string) => ({ principal: { subject, name: null, email: null, emailVerified: false, roles: [] } })
    const ada = person("ada")
    const code = (await kit.post("/meetings/meeting-42/leave", undefined, ada)).text()
    assert.deepEqual(leaves.asked, [{ code, terms: { reference: "meeting-42" } }])
    assert.equal((await kit.get(`/meetings/leave/${code}`, ada)).text(), "open")
    const leave = leaves.give(code, "ada")
    assert.equal((await kit.get(`/meetings/leave/${code}`, ada)).text(), "given")
    // Another person who learned the code reads nothing of hers, and ends nothing.
    assert.equal((await kit.get(`/meetings/orders/${code}`, person("bob"))).status, 403)
    assert.equal((await kit.post(`/meetings/orders/${code}/end`, undefined, person("bob"))).status, 403)
    assert.equal(services.requests.length, 0)
    assert.equal((await kit.get(`/meetings/orders/${code}`, ada)).text(), "ada's orders")
    assert.deepEqual(services.requests[0]!.headers, [["Authorization", `Bearer token-${leave}`]])
    leaves.withdraw(leave)
    const refused = await kit.get(`/meetings/orders/${code}`, ada)
    assert.deepEqual([refused.status, refused.text()], [409, "the leave was ended by the person"])
  })

  test("the reorder asks to change at the orders service, places the order there and reads the counts", async () => {
    const services = new ScriptedServices().answer("orders", () => ScriptedServices.text("placed for ada"), "shop")
    const leaves = new ScriptedLeaves(services)
    const kit = EndpointTestKit.of(ReorderEndpoint, undefined, undefined, { services, leaves })
    const ada = { principal: { subject: "ada", name: null, email: null, emailVerified: false, roles: [] } }
    const code = (await kit.post("/reorder/groceries/leave", undefined, ada)).text()
    const orders = { project: "shop", name: "orders" }
    assert.deepEqual(leaves.asked, [{ code, terms: { changesAt: [orders], reference: "groceries" } }])
    const leave = leaves.give(code, "ada")
    assert.equal((await kit.post(`/reorder/orders/${code}`, undefined, ada)).text(), "placed for ada")
    assert.deepEqual(services.requests.map((r) => [r.project, r.service, r.method, r.path]), [["shop", "orders", "POST", "/customer/orders"]])
    leaves.tell(leave, orders, { answered: 1n })
    assert.equal((await kit.get(`/reorder/orders/${code}/changes`, ada)).text(), "orders: 1 made, 0 refused")
    services.answer("orders", () => ScriptedServices.text("sold out", 404), "shop")
    const unplaced = await kit.post(`/reorder/orders/${code}`, undefined, ada)
    assert.deepEqual([unplaced.status, unplaced.text()], [404, "sold out"])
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
      const ada = kit.personHeaders("ada")
      await kit.http.post("/meetings/meeting-42/leave", undefined, ada)
      const asked = await kit.leaves.next()
      assert.equal(asked.reference, "meeting-42")
      await kit.leaves.give(asked.code, "ada")
      assert.equal((await kit.http.get(`/meetings/leave/${asked.code}`, ada)).text(), "given")
      assert.equal((await kit.http.get(`/meetings/orders/${asked.code}`, ada)).text(), "ada's orders")
    } finally {
      await kit.stop()
      await orders.stop()
    }
  })
  // docs:end acting-kit

  // docs:start acting-change-test
  test("a leave that allows changes opens the marked route of the service it names", async () => {
    const kit = await AnkkaTestKit.start(Ankka.service().register(CustomerOrdersEndpoint))
    try {
      const by = { project: "shop", service: "reorder", reference: "groceries" }
      const here = kit.actingHeaders("ada", { ...by, changesAt: [kit.serviceRef] })
      const elsewhere = kit.actingHeaders("ada", { ...by, changesAt: [{ project: "shop", name: "billing" }] })
      assert.equal((await kit.http.post("/customer/orders", undefined, here)).text(), "placed for ada")
      const refused = await kit.http.post("/customer/orders", undefined, elsewhere)
      assert.equal(refused.status, 403)
      assert.match(refused.text(), /the leave does not name this service/)
    } finally {
      await kit.stop()
    }
  })
  // docs:end acting-change-test

  test("an unmarked route is refused to a leave that allows changes, and a marked one to a read-only leave", async () => {
    const kit = await AnkkaTestKit.start(Ankka.service().register(CustomerOrdersEndpoint).register(HistoryEndpoint), {
      env: { ANKKA_SERVICE_PROJECT: "shop", ANKKA_SERVICE_NAME: "orders" },
    })
    try {
      assert.deepEqual(kit.serviceRef, { project: "shop", name: "orders" })
      const by = { project: "shop", service: "reorder", reference: "groceries" }
      const changing = kit.actingHeaders("ada", { ...by, changesAt: [kit.serviceRef] })
      const reading = kit.actingHeaders("ada", by)
      assert.equal((await kit.http.post("/customer/orders", undefined, changing)).status, 200)
      // It reads where it is named, too.
      assert.equal((await kit.http.get("/history/", changing)).text(), "ada's orders, read by reorder for groceries")
      const unmarked = await kit.http.post("/customer/address", undefined, changing)
      assert.equal(unmarked.status, 403)
      assert.match(unmarked.text(), /this route is not marked as changing for a person/)
      const readOnly = await kit.http.post("/customer/orders", undefined, reading)
      assert.equal(readOnly.status, 403)
      assert.match(readOnly.text(), /the leave is read only/)
    } finally {
      await kit.stop()
    }
  })

  test("the test gives, declines and ends a leave that allows changes", async () => {
    const orders = await standInForOrders()
    const kit = await AnkkaTestKit.start(Ankka.service().register(ReorderEndpoint), { env: orders.env })
    try {
      const ada = kit.personHeaders("ada")
      const ask = async () => (await kit.http.post("/reorder/groceries/leave", undefined, ada)).text()
      const declined = await ask()
      const asked = await kit.leaves.next()
      assert.deepEqual([asked.code, asked.allows, asked.services], [declined, "change", [{ project: "shop", name: "orders" }]])
      assert.deepEqual([asked.project, asked.service], [kit.serviceRef.project, kit.serviceRef.name])
      await kit.leaves.decline(declined)
      assert.equal((await kit.http.post(`/reorder/orders/${declined}`, undefined, ada)).status, 403)

      const given = await ask()
      await kit.leaves.give(given, "ada")
      assert.equal((await kit.http.post(`/reorder/orders/${given}`, undefined, ada)).text(), "ada's orders")
      assert.deepEqual(orders.leaves.at(-1), { allows: "change", services: ["shop/orders"] })
      assert.equal((await kit.http.get(`/reorder/orders/${given}/changes`, ada)).text(), "orders: 0 made, 0 refused")

      const ended = await ask()
      await kit.leaves.end(await kit.leaves.give(ended, "ada"))
      const refused = await kit.http.post(`/reorder/orders/${ended}`, undefined, ada)
      assert.deepEqual([refused.status, refused.text()], [409, "the leave was ended by the person"])
    } finally {
      await kit.stop()
      await orders.stop()
    }
  })

  test("a declined request is learned, and a leave ended by the service or the person is refused", async () => {
    const kit = await AnkkaTestKit.start(Ankka.service().register(MeetingsEndpoint))
    try {
      const ada = kit.personHeaders("ada")
      const first = (await kit.http.post("/meetings/meeting-1/leave", undefined, ada)).text()
      const second = (await kit.http.post("/meetings/meeting-2/leave", undefined, ada)).text()
      // Each is answered with once, oldest first.
      assert.deepEqual([(await kit.leaves.next()).code, (await kit.leaves.next()).code], [first, second])
      await assert.rejects(kit.leaves.next(200), /asked for no leave within 200 ms/)
      await kit.leaves.decline(first)
      assert.equal((await kit.http.get(`/meetings/leave/${first}`, ada)).text(), "declined")
      await kit.leaves.give(second, "ada")
      assert.equal((await kit.http.post(`/meetings/orders/${second}/end`, undefined, ada)).text(), "ended")
      const refused = await kit.http.get(`/meetings/orders/${second}`, ada)
      assert.deepEqual([refused.status, refused.text()], [409, "the leave was ended by the service"])
      const third = (await kit.http.post("/meetings/meeting-3/leave", undefined, ada)).text()
      await kit.leaves.end(await kit.leaves.give(third, "ada"))
      assert.equal((await kit.http.get(`/meetings/orders/${third}`, ada)).text(), "the leave was ended by the person")
      await assert.rejects(kit.leaves.give("no-such-code", "ada"), /404/)
    } finally {
      await kit.stop()
    }
  })
})

/** The orders service, on this machine: it answers whoever sends it a token under a leave. */
async function standInForOrders() {
  const leaves: { allows?: string; services?: string[] }[] = []
  const server = createServer((request, response) => {
    const token = request.headers.authorization?.replace(/^Bearer /, "") ?? ""
    const claims = JSON.parse(Buffer.from(token.split(".")[1] ?? "", "base64url").toString("utf8") || "{}") as { sub?: string; ankka_leave?: { allows?: string; services?: string[] } }
    leaves.push({ allows: claims.ankka_leave?.allows, services: claims.ankka_leave?.services })
    response.writeHead(claims.sub ? 200 : 401, { "Content-Type": "text/plain" }).end(`${claims.sub ?? "nobody"}'s orders`)
  })
  await new Promise<void>((r) => server.listen(0, "0.0.0.0", () => r()))
  return {
    /** What each request's token says its leave allows, and where. */
    leaves,
    env: { JAVA_OPTS: `-Dankka.local-services.orders=http://host.docker.internal:${(server.address() as AddressInfo).port}` },
    stop: async () => {
      server.closeAllConnections()
      await new Promise<void>((r) => server.close(() => r()))
    },
  }
}
