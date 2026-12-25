// Acting for a person as a TypeScript service does it (protocol 1.25): the principal's acting service, the
// two marks in discovery and the runtime too old for them, what each call on a leave sends the sidecar and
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
  type LeaveOutcomeReplySchema,
  type LeaveReadsReplySchema,
  type LeaveTokenReplySchema,
  type ServiceRequest,
} from "../src/_proto/ankka/protocol/v1/client_pb.ts"
import { ErrorCode as ProtoErrorCode } from "../src/_proto/ankka/protocol/v1/payload_pb.ts"
import { ComponentClient, noClient } from "../src/client.ts"
import { CommandError } from "../src/effects/common.ts"
import { Leaves, LeaveRefused, LeavesUnavailable, ScriptedLeaves } from "../src/leaves.ts"
import { ScriptedServices, noServices } from "../src/services.ts"
import { Acl, get, post, sse, socket } from "../src/routes.ts"
import { s } from "../src/schema.ts"
import { Ankka, RegistrationError } from "../src/service.ts"
import { actingRefusal } from "../src/server/discovery.ts"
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

const smith = { project: "meetings", service: "smith", leave: "leave-1", reference: "meeting-42", allows: "read" }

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

  test("a tool call's principal is read by the same function", () => {
    const principal = { subject: "ada", emailVerified: false, roles: [], claims: {}, acting: smith } as unknown as NonNullable<Parameters<typeof principalOf>[0]["principal"]>
    assert.deepEqual(principalOf({ principal })?.acting, smith)
    assert.equal(principalOf({ principal: { ...principal, acting: undefined } })?.acting, null)
  })
})

describe("the marks in discovery", () => {
  const service = (...endpoints: (typeof Orders | typeof Reports | typeof Plain)[]) => endpoints.reduce((b, e) => b.register(e as typeof Plain), Ankka.service({ client: noClient(), log: () => {} }))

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
      assert.equal((await marked.discovery.discover({ protocolVersion: "1.25", runtimeVersion: "t" })).protocolVersion, "1.25")
      assert.ok((await plain.discovery.discover({ protocolVersion: "1.24", runtimeVersion: "t" })).endpoints.some((e) => e.id === "Plain"))
    } finally {
      await marked.stop()
      await plain.stop()
    }
    assert.equal(actingRefusal(service(Orders).spec(), "2.0"), undefined)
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
    assert.deepEqual(await leaves.outcome("C-1"), { kind: "given", leave: "l1", person: { subject: "ada", display: "Ada" }, bound: Instant.ofEpochMilli(9000) })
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
