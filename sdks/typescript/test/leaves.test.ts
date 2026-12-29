// Acting for a person as a TypeScript service does it (protocol 1.25, and 1.26 for a leave that
// allows changes): the principal's acting service, the marks in discovery and the runtime too old for them, what each call on a leave sends the sidecar and
// how each reply is read, who is given `leaves`, and the integration kit's headers.
import { test, describe, before, after } from "node:test"
import assert from "node:assert/strict"
import { inspect } from "node:util"
import { createServer, type Http2Server, type ServerHttp2Session } from "node:http2"
import type { AddressInfo } from "node:net"
import type { MessageInitShape } from "@bufbuild/protobuf"
import { Code, ConnectError } from "@connectrpc/connect"
import { connectNodeAdapter } from "@connectrpc/connect-node"
import {
  Client,
  LeaveState,
  type AskLeaveReplySchema,
  type AskLeaveRequest,
  type ControlPlaneReadReplySchema,
  type ControlPlaneReadRequest,
  type EndLeaveReplySchema,
  type LeaveChangesReplySchema,
  type LeaveOutcomeReplySchema,
  type LeaveReadsReplySchema,
  type LeaveTokenReplySchema,
  type ServiceRequest,
} from "../src/_proto/ankka/protocol/v1/client_pb.ts"
import { ErrorCode as ProtoErrorCode } from "../src/_proto/ankka/protocol/v1/payload_pb.ts"
import { ComponentClient, discoveredBy, noClient } from "../src/client.ts"
import { CommandError } from "../src/effects/common.ts"
import { Leaves, LeaveRefused, LeavesUnavailable, ScriptedLeaves } from "../src/leaves.ts"
import { ScriptedServices, noServices } from "../src/services.ts"
import { Acl, get, post, sse, socket } from "../src/routes.ts"
import { s } from "../src/schema.ts"
import { Ankka, RegistrationError } from "../src/service.ts"
import { actingRefusal, changingRefusal } from "../src/server/discovery.ts"
import { principalOf } from "../src/server/http.ts"
import { Duration, Instant } from "../src/time.ts"
import { EndpointTestKit } from "../src/testkit/unit.ts"
import { Endpoint } from "../src/endpoint.ts"
import { Consumer } from "../src/consumer.ts"
import { GraphConsumer } from "../src/graph.ts"
import { TimedAction } from "../src/timedAction.ts"
import { Agent } from "../src/agent.ts"
import { AutonomousAgent } from "../src/autonomous.ts"
import { Workflow } from "../src/workflow.ts"
import { EventSourcedEntity } from "../src/eventSourcedEntity.ts"
import { KeyValueEntity } from "../src/keyValueEntity.ts"
import { View } from "../src/view.ts"
import { startServer } from "./helpers.ts"

const smith = { project: "meetings", service: "smith", leave: "leave-1", reference: "meeting-42", allows: "read", allowsChanges: false, services: [] }
const orders = { project: "shop", name: "orders" }

class Orders extends Endpoint {
  static readonly prefix = "/orders"
  static readonly acl = Acl.authenticated
  static readonly routes = {
    who: get("/who", s.string, (_ep: Orders, req) => JSON.stringify(req.principal!.acting)),
    search: post("/search", s.string, () => "found", { onlyReads: true }),
    mine: get("/mine", s.string, () => "mine", { refusesActing: true }),
    open: socket("/open", async (_ep: Orders, req, open) => open.send(req.principal!.acting?.service ?? "nobody")),
  }
}

class Reports extends Endpoint {
  static readonly prefix = "/reports"
  static readonly acl = Acl.authenticated
  static readonly onlyReads = true
  static readonly refusesActing = true
  static readonly routes = {
    run: post("/run", s.string, () => "ran"),
    schedule: post("/schedule", s.string, () => "scheduled", { onlyReads: false, refusesActing: false }),
    feed: sse("/feed", async function* () {
      yield "tick"
    }),
  }
}

class Customer extends Endpoint {
  static readonly prefix = "/customer"
  static readonly acl = Acl.authenticated
  static readonly changesForPerson = true
  static readonly routes = {
    place: post("/orders", s.string, () => "placed"),
    move: post("/address", s.string, () => "moved", { changesForPerson: false }),
  }
}

class Basket extends Endpoint {
  static readonly prefix = "/basket"
  static readonly acl = Acl.authenticated
  static readonly routes = {
    add: post("/items", s.string, () => "added", { changesForPerson: true }),
    clear: post("/clear", s.string, () => "cleared"),
  }
}

class Plain extends Endpoint {
  static readonly prefix = "/plain"
  static readonly acl = Acl.allowAll
  static readonly routes = { root: get("/", s.string, () => "plain") }
}

describe("the acting service beside the principal", () => {
  const ada = { subject: "ada", name: null, email: null, emailVerified: false, roles: [] }

  test("a route and a socket read it, and none when the person sent the request", async () => {
    const kit = EndpointTestKit.of(Orders)
    assert.deepEqual(JSON.parse((await kit.get("/orders/who", { principal: { ...ada, acting: smith } })).text()), smith)
    assert.equal((await kit.get("/orders/who", { principal: ada })).text(), "null")
    assert.deepEqual((await kit.socket("/orders/open", [], { principal: { ...ada, acting: smith } })).sent, ["smith"])
  })

  test("a leave that allows changes says so, and where", async () => {
    const kit = EndpointTestKit.of(Orders)
    const { allowsChanges: _, ...wire } = { ...smith, allows: "change", services: [orders] }
    assert.deepEqual(JSON.parse((await kit.get("/orders/who", { principal: { ...ada, acting: wire } })).text()), { ...wire, allowsChanges: true })
  })

  test("a tool call's principal is read by the same function", () => {
    const principal = { subject: "ada", emailVerified: false, roles: [], claims: {}, acting: smith } as unknown as NonNullable<Parameters<typeof principalOf>[0]["principal"]>
    assert.deepEqual(principalOf({ principal })?.acting, smith)
    assert.equal(principalOf({ principal: { ...principal, acting: undefined } })?.acting, null)
  })
})

describe("the marks in discovery", () => {
  const service = (...endpoints: (typeof Orders | typeof Reports | typeof Plain | typeof Customer | typeof Basket)[]) => endpoints.reduce((b, e) => b.register(e as typeof Plain), Ankka.service({ client: noClient(), log: () => {} }))

  test("a mark is on the route that states it and on the endpoint, and unset is absent", () => {
    const spec = service(Orders, Reports).spec()
    const of = (id: string) => spec.endpoints.find((e) => e.id === id)!
    const route = (id: string, name: string) => of(id).routes.find((r) => r.id === name)!
    assert.deepEqual([of("Orders").onlyReads, of("Orders").refusesActing], [false, false])
    assert.deepEqual([of("Reports").onlyReads, of("Reports").refusesActing], [true, true])
    assert.deepEqual([route("Orders", "search").onlyReads, route("Orders", "search").refusesActing], [true, undefined])
    assert.deepEqual([route("Orders", "mine").onlyReads, route("Orders", "mine").refusesActing], [undefined, true])
    assert.deepEqual([route("Reports", "run").onlyReads, route("Reports", "run").refusesActing], [undefined, undefined])
    assert.deepEqual([route("Reports", "schedule").onlyReads, route("Reports", "schedule").refusesActing], [false, false])
  })

  test("a runtime at 1.24 is refused them, naming 1.25, its own version and the routes", async () => {
    const marked = await startServer(service(Orders, Reports))
    const plain = await startServer(service(Plain))
    try {
      await assert.rejects(marked.discovery.discover({ protocolVersion: "1.24", runtimeVersion: "t" }), (e: unknown) => {
        assert.ok(e instanceof ConnectError)
        assert.equal(e.code, Code.FailedPrecondition)
        for (const part of ["speaks protocol 1.24", "need 1.25", "Orders.search", "Orders.mine", "Reports"]) assert.ok(e.message.includes(part), e.message)
        return true
      })
      assert.equal((await marked.discovery.discover({ protocolVersion: "1.25", runtimeVersion: "t" })).protocolVersion, "1.26")
      assert.ok((await plain.discovery.discover({ protocolVersion: "1.24", runtimeVersion: "t" })).endpoints.some((e) => e.id === "Plain"))
    } finally {
      await marked.stop()
      await plain.stop()
    }
    assert.equal(actingRefusal(service(Orders).spec(), "2.0"), undefined)
  })

  test("changesForPerson is on the route that states it and on the endpoint, and unset is absent", () => {
    const spec = service(Customer, Basket).spec()
    const marks = spec.endpoints.map((e) => [e.id, e.changesForPerson, ...e.routes.map((r) => r.changesForPerson)])
    assert.deepEqual(marks.sort(), [["Basket", false, true, undefined], ["Customer", true, undefined, false]])
  })

  test("a runtime at 1.25 is refused changesForPerson and nothing else, naming 1.26, its own version and the routes", async () => {
    const marked = await startServer(service(Customer, Basket))
    const older = await startServer(service(Orders, Reports))
    try {
      await assert.rejects(marked.discovery.discover({ protocolVersion: "1.25", runtimeVersion: "t" }), (e: unknown) => {
        assert.ok(e instanceof ConnectError)
        assert.equal(e.code, Code.FailedPrecondition)
        for (const part of ["speaks protocol 1.25", "changesForPerson needs 1.26", "Basket.add", "Customer"]) assert.ok(e.message.includes(part), e.message)
        assert.ok(!e.message.includes("Basket.clear") && !e.message.includes("Customer.move"), e.message)
        return true
      })
      assert.equal((await marked.discovery.discover({ protocolVersion: "1.26", runtimeVersion: "t" })).protocolVersion, "1.26")
      assert.equal((await older.discovery.discover({ protocolVersion: "1.25", runtimeVersion: "t" })).protocolVersion, "1.26")
    } finally {
      await marked.stop()
      await older.stop()
    }
    assert.equal(changingRefusal(service(Basket).spec(), "2.0"), undefined)
  })

  test("marks that contradict fail registration, naming the route and both", () => {
    const problems = (cls: typeof Plain): readonly string[] => {
      try {
        Ankka.service({ client: noClient(), log: () => {} }).register(cls).validate()
      } catch (e) {
        assert.ok(e instanceof RegistrationError, String(e))
        return e.problems
      }
      return []
    }
    const routes = (options: object) => ({ root: get("/", s.string, () => "plain"), act: post("/act", s.string, () => "done", options) })
    class Reads extends Plain {
      static override readonly routes = routes({ changesForPerson: true, onlyReads: true })
    }
    class Refuses extends Plain {
      static override readonly routes = routes({ changesForPerson: true, refusesActing: true })
    }
    // The endpoint's mark meets the route's own, and a route may take itself out of it.
    class Inherits extends Plain {
      static readonly onlyReads = true
      static override readonly routes = routes({ changesForPerson: true })
    }
    class Apart extends Plain {
      static readonly onlyReads = true
      static override readonly routes = routes({ changesForPerson: true, onlyReads: false })
    }
    class Opens extends Plain {
      static override readonly routes = { root: get("/", s.string, () => "plain"), open: socket("/open", async () => {}, { changesForPerson: true }) }
    }
    const reads = "POST /plain/act is marked as only reading and as changing for a person; it can be one or the other"
    assert.deepEqual(problems(Reads), [`Reads: ${reads}`])
    assert.deepEqual(problems(Refuses), ["Refuses: POST /plain/act is marked as changing for a person and refuses acting services; it can be one or the other"])
    assert.deepEqual(problems(Inherits), [`Inherits: ${reads}`])
    assert.deepEqual(problems(Apart), [])
    assert.match(problems(Opens).join(), /routes.open is a socket route, which no leave opens/)
  })

  test("a mark that is not true or false fails registration", () => {
    class Wrong extends Plain {
      static readonly onlyReads = "yes" as unknown as boolean
    }
    assert.throws(() => Ankka.service({ client: noClient() }).register(Wrong).validate(), (e: unknown) => e instanceof RegistrationError && /onlyReads is true or false/.test(e.message))
  })
})

describe("asking the sidecar", () => {
  const TRACE = { "ankka-trace-id": "abc", "ankka-caller": "meetings#ask" }
  const error = (message: string, code: ProtoErrorCode) => ({ case: "error" as const, value: { message, code } })
  let server: Http2Server
  let leaves: Leaves
  const sessions = new Set<ServerHttp2Session>()
  let asked: AskLeaveRequest | undefined
  let read: ControlPlaneReadRequest | undefined
  const sent: ServiceRequest[] = []
  const metadata: Record<string, string>[] = []
  let onAsk: MessageInitShape<typeof AskLeaveReplySchema> = {}
  let onOutcome: MessageInitShape<typeof LeaveOutcomeReplySchema> = {}
  let onToken: MessageInitShape<typeof LeaveTokenReplySchema> = {}
  let onEnd: MessageInitShape<typeof EndLeaveReplySchema> = {}
  let onReads: MessageInitShape<typeof LeaveReadsReplySchema> = {}
  let onChanges: MessageInitShape<typeof LeaveChangesReplySchema> = {}
  let onControlPlane: MessageInitShape<typeof ControlPlaneReadReplySchema> = {}

  function told(request: { metadata?: { entries: { key: string; value: string }[] } }) {
    metadata.push(Object.fromEntries(request.metadata?.entries.map((e) => [e.key, e.value]) ?? []))
  }

  before(async () => {
    server = createServer(
      connectNodeAdapter({
        routes: (router) =>
          router.service(Client, {
            async askLeave(r) { asked = r; told(r); return onAsk },
            async leaveOutcome(r) { told(r); return onOutcome },
            async leaveToken(r) { told(r); return onToken },
            async endLeave(r) { told(r); return onEnd },
            async leaveReads(r) { told(r); return onReads },
            async leaveChanges(r) { told(r); return onChanges },
            async controlPlaneRead(r) { read = r; told(r); return onControlPlane },
            async request(r) {
              sent.push(r)
              told(r)
              return { result: { case: "response", value: { status: 200, contentType: "text/plain", body: new TextEncoder().encode("theirs") } } }
            },
          }),
      }),
    )
    server.on("session", (session) => {
      sessions.add(session)
      session.once("close", () => sessions.delete(session))
    })
    await new Promise<void>((r) => server.listen(0, "127.0.0.1", () => r()))
    leaves = new Leaves(new ComponentClient(`127.0.0.1:${(server.address() as AddressInfo).port}`).withMetadata(TRACE))
  })
  after(async () => {
    for (const session of sessions) session.destroy()
    await new Promise<void>((r) => server.close(() => r()))
  })

  test("ask sends the terms, and reads the code, the page and the time", async () => {
    onAsk = { reply: { case: "asked", value: { code: "C-1", address: "https://console/leaves", openUntilMillis: 5000n } } }
    const answer = await leaves.ask({ reference: "meeting-42", organizations: ["acme"], lasts: Duration.ofMinutes(5) })
    assert.deepEqual([asked!.allows, asked!.reference, asked!.organizations, asked!.lastsSeconds], ["read", "meeting-42", ["acme"], 300n])
    assert.deepEqual([answer.code, answer.address, answer.openUntil.toEpochMilli()], ["C-1", "https://console/leaves", 5000])
    onAsk = { reply: { case: "asked", value: { code: "C-2", openUntilMillis: 5000n } } }
    assert.equal((await leaves.ask({ reference: "meeting-43" })).address, null)
    assert.deepEqual([asked!.organizations, asked!.lastsSeconds], [[], undefined])
  })

  test("ask for changes sends the services, and a read-only leave none", async () => {
    onAsk = { reply: { case: "asked", value: { code: "C-3", openUntilMillis: 5000n } } }
    const sentServices = () => asked!.services.map(({ project, name }) => ({ project, name }))
    await leaves.ask({ changesAt: [orders], reference: "groceries" })
    assert.deepEqual([asked!.allows, asked!.reference, sentServices()], ["change", "groceries", [orders]])
    await leaves.ask({ reference: "groceries" })
    assert.deepEqual([asked!.allows, sentServices()], ["read", []])
    asked = undefined
    await assert.rejects(leaves.ask({ allows: "read", changesAt: [orders], reference: "r" }), (e: unknown) => e instanceof LeaveRefused && e.code === "BAD_REQUEST")
    assert.equal(asked, undefined)
  })

  test("a runtime at 1.25 is not asked for a leave that allows changes, and is asked for a read-only one", async () => {
    const address = `127.0.0.1:${(server.address() as AddressInfo).port}`
    const client = new ComponentClient(address)
    // What discovery tells the process, which every handler's client then knows.
    const process = await startServer(Ankka.service({ client, log: () => {} }).register(Plain))
    const scoped = new Leaves(client.withMetadata(TRACE))
    try {
      await process.discovery.discover({ protocolVersion: "1.25", runtimeVersion: "t" })
      asked = undefined
      await assert.rejects(scoped.ask({ changesAt: [orders], reference: "r" }), (e: unknown) => e instanceof CommandError && e.code === "UNAVAILABLE" && e.message.includes("needs protocol 1.26") && e.message.includes("speaks 1.25"))
      assert.equal(asked, undefined)
      assert.equal((await scoped.ask({ reference: "r" })).code, "C-3")
      await process.discovery.discover({ protocolVersion: "1.26", runtimeVersion: "t" })
      assert.equal((await scoped.ask({ changesAt: [orders], reference: "r" })).code, "C-3")
    } finally {
      await process.stop()
    }
  })

  test("an empty list of organizations is refused, never sent as every one", async () => {
    asked = undefined
    await assert.rejects(leaves.ask({ reference: "r", organizations: [] }), (e: unknown) => e instanceof LeaveRefused && e.code === "BAD_REQUEST")
    assert.equal(asked, undefined)
  })

  test("each outcome is read", async () => {
    const states = [[LeaveState.LEAVE_OPEN, "open"], [LeaveState.LEAVE_DECLINED, "declined"], [LeaveState.LEAVE_LAPSED, "lapsed"]] as const
    for (const [state, kind] of states) {
      onOutcome = { reply: { case: "standing", value: { state } } }
      assert.deepEqual(await leaves.outcome("C-1"), { kind })
    }
    onOutcome = { reply: { case: "standing", value: { state: LeaveState.LEAVE_GIVEN, leave: "l1", person: { subject: "ada", display: "Ada" }, boundMillis: 9000n } } }
    assert.deepEqual(await leaves.outcome("C-1"), { kind: "given", leave: "l1", person: { subject: "ada", display: "Ada" }, bound: Instant.ofEpochMilli(9000), allows: "read", services: [] })
    onOutcome = { reply: { case: "standing", value: { state: LeaveState.LEAVE_GIVEN, leave: "l2", person: { subject: "ada" }, boundMillis: 9000n, allows: "change", services: [orders] } } }
    const changing = await leaves.outcome("C-3")
    assert.ok(changing.kind === "given")
    assert.deepEqual([changing.allows, changing.services], ["change", [orders]])
    onOutcome = { reply: { case: "standing", value: { state: LeaveState.LEAVE_STATE_UNSPECIFIED } } }
    await assert.rejects(leaves.outcome("C-1"), CommandError)
  })

  test("a call under a leave carries its token in place of any Authorization, in this project and another", async () => {
    sent.length = 0
    onToken = { reply: { case: "token", value: { token: "t-1", expiresAtMillis: 7000n } } }
    const token = await leaves.token("l1")
    assert.deepEqual([token.value, token.expiresAt.toEpochMilli()], ["t-1", 7000])
    // It is a credential: an object that is logged or serialised shows none.
    for (const printed of [inspect(token), JSON.stringify(token)]) assert.ok(!printed.includes("t-1"), printed)
    const acting = leaves.acting("l1")
    assert.equal(await acting.service("orders").getText("/orders", { headers: [["authorization", "Bearer mine"], ["X-Id", "7"]] }), "theirs")
    await acting.service("shop", "orders").getText("/orders")
    assert.deepEqual(sent.map((r) => [r.project, r.service, r.path]), [[undefined, "orders", "/orders"], ["shop", "orders", "/orders"]])
    assert.deepEqual(sent[0]!.headers.map((h) => [h.name, h.value]), [["X-Id", "7"], ["Authorization", "Bearer t-1"]])
  })

  test("no request is made when the token is refused, and the refusal keeps its words and code", async () => {
    sent.length = 0
    onToken = { reply: error("the leave was ended by the person", ProtoErrorCode.CONFLICT) }
    await assert.rejects(leaves.acting("l1").service("orders").getText("/orders"), (e: unknown) => e instanceof LeaveRefused && e.reason === "the leave was ended by the person" && e.code === "CONFLICT")
    assert.equal(sent.length, 0)
  })

  test("the control plane is read under the leave, a refusal of its own answered", async () => {
    onControlPlane = { reply: { case: "response", value: { status: 403, contentType: "application/json", body: new TextEncoder().encode("{}"), headers: [{ name: "X-A", value: "b" }] } } }
    const answer = await leaves.acting("l1").controlPlane.get("/projects/shop?full=1")
    assert.deepEqual([read!.leave, read!.path], ["l1", "/projects/shop?full=1"])
    assert.deepEqual([answer.status, answer.contentType, answer.text, answer.headers], [403, "application/json", "{}", [["X-A", "b"]]])
  })

  test("the reads are counted, and an end says nothing", async () => {
    onReads = { readings: [{ reading: "GET /projects/shop", answered: 2n, refused: 1n }] }
    assert.deepEqual(await leaves.reads("l1"), [{ reading: "GET /projects/shop", answered: 2n, refused: 1n }])
    onEnd = {}
    assert.equal(await leaves.end("l1"), undefined)
  })

  test("the changes are counted for each named service", async () => {
    onChanges = { services: [{ ...orders, answered: 2n, refused: 1n }, { project: "shop", name: "billing" }] }
    assert.deepEqual(await leaves.changes("l2"), [
      { service: orders, answered: 2n, refused: 1n },
      { service: { project: "shop", name: "billing" }, answered: 0n, refused: 0n },
    ])
  })

  test("every call carries the metadata of the handler making it", () => {
    assert.ok(metadata.length > 10)
    for (const m of metadata) assert.deepEqual(m, TRACE)
  })

  test("a refusal and no control plane are two errors, from every call", async () => {
    const calls: [string, () => Promise<unknown>][] = [
      ["ask", () => leaves.ask({ reference: "r" })],
      ["outcome", () => leaves.outcome("C")],
      ["token", () => leaves.token("l")],
      ["end", () => leaves.end("l")],
      ["reads", () => leaves.reads("l")],
      ["changes", () => leaves.changes("l")],
      ["controlPlane", () => leaves.acting("l").controlPlane.get("/x")],
    ]
    const answer = (message: string, code: ProtoErrorCode) => {
      const reply = error(message, code)
      onAsk = { reply }
      onOutcome = { reply }
      onToken = { reply }
      onControlPlane = { reply }
      onEnd = { error: reply.value }
      onReads = { error: reply.value }
      onChanges = { error: reply.value }
    }
    answer("no such leave", ProtoErrorCode.NOT_FOUND)
    for (const [name, call] of calls) await assert.rejects(call(), (e: unknown) => e instanceof LeaveRefused && e.reason === "no such leave" && e.code === "NOT_FOUND", name)
    answer("no control plane", ProtoErrorCode.UNAVAILABLE)
    for (const [name, call] of calls) await assert.rejects(call(), (e: unknown) => e instanceof LeavesUnavailable && e.reason === "no control plane", name)
  })

  test("a runtime older than 1.25 is reported as too old", async () => {
    const stub = new Proxy({}, { get: () => () => Promise.reject(new ConnectError("Method not found", Code.Unimplemented)) })
    const old = new Leaves(new ComponentClient("old-runtime", { address: "old-runtime", transport: undefined, stub: stub as never }))
    for (const call of [() => old.ask({ reference: "r" }), () => old.outcome("C"), () => old.token("l"), () => old.end("l"), () => old.reads("l"), () => old.acting("l").controlPlane.get("/x")]) {
      await assert.rejects(call(), (e: unknown) => e instanceof CommandError && e.code === "UNAVAILABLE" && e.message.includes("protocol 1.25"))
    }
    await assert.rejects(old.changes("l"), (e: unknown) => e instanceof CommandError && e.code === "UNAVAILABLE" && e.message.includes("needs protocol 1.26"))
  })
})

describe("who may act for a person", () => {
  test("the kinds that call other services, and no other", () => {
    for (const cls of [Consumer, GraphConsumer, TimedAction, Agent, AutonomousAgent, Endpoint, Workflow]) assert.equal("leaves" in cls.prototype, true, cls.name)
    for (const cls of [EventSourcedEntity, KeyValueEntity, View]) assert.equal("leaves" in cls.prototype, false, cls.name)
  })

  test("a workflow does in a step and not in a command", () => {
    class Meeting extends Workflow<string> {
      static readonly componentId = "meeting-leaves-test"
      emptyState(): string {
        return ""
      }
    }
    const workflow = new Meeting()
    workflow.leaves = new ScriptedLeaves()
    assert.throws(() => workflow.leaves, (e: unknown) => e instanceof CommandError && e.code === "BAD_REQUEST" && e.message.includes("in a step"))
    workflow._enterStep()
    assert.ok(workflow.leaves instanceof ScriptedLeaves)
  })

  test("a component's calls under a leave go through the services it was given", async () => {
    class Poller extends TimedAction {}
    const action = new Poller()
    action._bind({}, noClient())
    action.services = new ScriptedServices().answer("orders", () => ScriptedServices.text("x"))
    // The token is the runtime's to give, and there is none here.
    await assert.rejects(action.leaves.acting("l").service("orders").getText("/"))
    assert.deepEqual((action.services as ScriptedServices).requests, [])
  })
})

describe("scripted leaves", () => {
  test("a request is open until the test answers it, and is answered once", async () => {
    const leaves = new ScriptedLeaves()
    const [a, b, c] = [await leaves.ask({ reference: "a" }), await leaves.ask({ reference: "b" }), await leaves.ask({ reference: "c" })]
    assert.deepEqual(await leaves.outcome(a.code), { kind: "open" })
    leaves.decline(a.code)
    leaves.lapse(b.code)
    const leave = leaves.give(c.code, "ada")
    assert.deepEqual([(await leaves.outcome(a.code)).kind, (await leaves.outcome(b.code)).kind], ["declined", "lapsed"])
    const given = await leaves.outcome(c.code)
    assert.ok(given.kind === "given" && given.leave === leave && given.person.subject === "ada")
    assert.throws(() => leaves.give(a.code, "ada"), /no open request/)
    await assert.rejects(leaves.outcome("other"), LeaveRefused)
    await assert.rejects(leaves.ask({ reference: " " }), LeaveRefused)
  })

  test("a leave that allows changes is given at its services, counts what a test tells, and reads no control plane", async () => {
    const leaves = new ScriptedLeaves().answer("/projects/shop", ScriptedServices.json("{}"))
    const { code } = await leaves.ask({ changesAt: [orders], reference: "groceries" })
    const leave = leaves.give(code, "ada")
    const given = await leaves.outcome(code)
    assert.ok(given.kind === "given")
    assert.deepEqual([given.allows, given.services], ["change", [orders]])
    assert.deepEqual(await leaves.changes(leave), [{ service: orders, answered: 0n, refused: 0n }])
    leaves.tell(leave, orders, { answered: 2n, refused: 1n })
    assert.deepEqual(await leaves.changes(leave), [{ service: orders, answered: 2n, refused: 1n }])
    assert.throws(() => leaves.tell(leave, { project: "shop", name: "billing" }, { answered: 1n }), /does not name shop\/billing/)
    await assert.rejects(leaves.acting(leave).controlPlane.get("/projects/shop"), (e: unknown) => e instanceof LeaveRefused && e.reason === "a leave that allows changes opens nothing of the control plane")
    assert.ok((await leaves.token(leave)).expiresAt.toEpochMilli() <= Date.now() + 60_000)
    const reading = leaves.give((await leaves.ask({ reference: "a" })).code, "ada")
    await assert.rejects(leaves.changes(reading), (e: unknown) => e instanceof LeaveRefused && e.reason === "no such leave")
  })

  test("what the control plane refuses of a leave that allows changes is refused in its words", async () => {
    const leaves = new ScriptedLeaves()
    const refused = async (terms: object, why: RegExp) => assert.rejects(leaves.ask({ reference: "r", ...terms }), (e: unknown) => e instanceof LeaveRefused && e.code === "BAD_REQUEST" && why.test(e.reason))
    await refused({ changesAt: [] }, /names the services it allows them at/)
    await refused({ changesAt: Array.from({ length: 11 }, (_, i) => ({ project: "shop", name: `s${i}` })) }, /at most 10 services/)
    await refused({ changesAt: [{ project: "platform", name: "control-plane" }] }, /cannot name the control plane/)
    await refused({ changesAt: [orders], organizations: ["acme"] }, /states no reach/)
    assert.deepEqual(leaves.asked, [])
  })

  test("the control plane answers as scripted, is counted, and is refused once the leave ends", async () => {
    const leaves = new ScriptedLeaves(noServices()).answer("/projects/shop?full=1", ScriptedServices.json("{}")).answer("/projects/other", ScriptedServices.text("no", 403))
    const leave = leaves.give((await leaves.ask({ reference: "a" })).code, "ada")
    const plane = leaves.acting(leave).controlPlane
    assert.equal((await plane.get("/projects/shop?full=1")).text, "{}")
    assert.equal((await plane.get("/projects/other")).status, 403)
    await assert.rejects(plane.get("/unscripted"), /nothing is scripted for it/)
    assert.deepEqual(await leaves.reads(leave), [
      { reading: "GET /projects/shop", answered: 1n, refused: 0n },
      { reading: "GET /projects/other", answered: 0n, refused: 1n },
    ])
    await leaves.end(leave)
    await leaves.end(leave)
    await assert.rejects(plane.get("/projects/other"), (e: unknown) => e instanceof LeaveRefused && e.code === "CONFLICT" && e.reason === "the leave was ended by the service")
    await assert.rejects(leaves.token("nope"), (e: unknown) => e instanceof LeaveRefused && e.reason === "no such leave")
  })
})
