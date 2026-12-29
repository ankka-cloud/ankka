// Acting for a person, with their leave (protocol 1.25). The service asks for a leave and
// shows the person the code it is given; once they give it, the service reads as them, never more than
// they may read, until the leave ends. A leave that allows changes (1.26) opens, at the services it names
// and nowhere else, what they read and the routes marked `changesForPerson`. The runtime beside this
// process makes every call as this service, by its own certificate. Offered wherever `services` is:
// endpoints, workflow steps, consumers, timed actions and agents.
//
//   const asked = await this.leaves.ask({ reference: "meeting-42", organizations: ["acme"] })
//   // show the person asked.code, and asked.address when there is one
//   const outcome = await this.leaves.outcome(asked.code)
//   if (outcome.kind === "given") await this.leaves.acting(outcome.leave).service("orders").getText("/orders")

import { Code, ConnectError } from "@connectrpc/connect"
import { LeaveState } from "./_proto/ankka/protocol/v1/client_pb.ts"
import type { Error as ProtoError } from "./_proto/ankka/protocol/v1/payload_pb.ts"
import { channelOf, type ComponentClient } from "./client.ts"
import { metadataToProto, serviceRefs, type ServiceRef } from "./context.ts"
import { CommandError, ErrorCode } from "./effects/common.ts"
import { errorCodeFromProto } from "./kinds.ts"
import { ServiceClient, Services, noServices, serviceResponse, type ServiceRequest, type ServiceResponse } from "./services.ts"
import { PROTOCOL_VERSION } from "./spec.ts"
import { olderThan } from "./startFrom.ts"
import { Duration, Instant } from "./time.ts"

/** The first protocol whose sidecar asks for a person's leave; an older one answers `UNIMPLEMENTED`. */
export const LEAVES_SINCE = "1.25"

/** The first protocol with a leave that allows changes; an older sidecar would drop the services one names. */
export const CHANGING_SINCE = "1.26"

/** What a leave is asked for. */
export interface LeaveTerms {
  /** The service's own word for what it is for: the person is shown it, and every record of an act under the leave names it. */
  readonly reference: string
  /** The organizations it reaches; every one the person is a member of when absent. */
  readonly organizations?: readonly string[]
  /** How long it lasts from when it is given, in whole seconds; as long as the installation allows when absent. */
  readonly lasts?: Duration
  /** `"read"`, what a leave allows when `changesAt` is absent. */
  readonly allows?: "read"
  /**
   * To change what the person may change at these services, one to ten of any project, and nowhere else
   * (protocol 1.26): each decides, as it does for the person, and only at a route marked
   * `changesForPerson`. The leave reads there too, and nothing elsewhere, so it states no `organizations`.
   */
  readonly changesAt?: readonly ServiceRef[]
}

/** A leave asked for: the code the person answers, and the page they answer on, where there is a console. */
export interface LeaveRequest {
  readonly code: string
  readonly address: string | null
  readonly openUntil: Instant
}

/** The person who gave a leave. */
export interface LeavePerson {
  readonly subject: string
  readonly display: string | null
}

/**
 * What became of a request: nobody has answered yet, given, declined, or nobody answered in time.
 * `leave` is what every other call names, and `bound` is when the leave ends by itself. It `allows`
 * `"read"`, or `"change"` at `services`.
 */
export type LeaveOutcome =
  | { readonly kind: "open" }
  | { readonly kind: "given"; readonly leave: string; readonly person: LeavePerson; readonly bound: Instant; readonly allows: string; readonly services: readonly ServiceRef[] }
  | { readonly kind: "declined" }
  | { readonly kind: "lapsed" }

/** A token to send as a bearer. `value` is a credential, left out of what prints the object. */
export interface LeaveToken {
  readonly value: string
  readonly expiresAt: Instant
}

/** One thing read under a leave, `GET /projects/shop`, and how often it was answered or refused. */
export interface LeaveReading {
  readonly reading: string
  readonly answered: bigint
  readonly refused: bigint
}

/**
 * What `service` was asked to change under a leave: how often it did, and how often it or the leave
 * refused. A failure of the service is neither.
 */
export interface ServiceChanges {
  readonly service: ServiceRef
  readonly answered: bigint
  readonly refused: bigint
}

/** The control plane refused, for `reason`, in its words. */
export class LeaveRefused extends Error {
  readonly reason: string
  readonly code: ErrorCode
  constructor(reason: string, code: ErrorCode = ErrorCode.Forbidden) {
    super(reason)
    this.name = "LeaveRefused"
    this.reason = reason
    this.code = code
  }
}

/** No control plane is configured, or it did not answer. */
export class LeavesUnavailable extends Error {
  readonly reason: string
  constructor(reason: string) {
    super(reason)
    this.name = "LeavesUnavailable"
    this.reason = reason
  }
}

const tooOldFor = (what: string, since: string, why: string): CommandError =>
  new CommandError({
    message: `the runtime beside this process is too old for ${what}, which needs protocol ${since}; this process speaks ${PROTOCOL_VERSION}: ${why}`,
    code: ErrorCode.Unavailable,
  })

const unimplemented =
  (what: string, since: string) =>
  (failure: unknown): never => {
    if (failure instanceof ConnectError && failure.code === Code.Unimplemented) throw tooOldFor(what, since, failure.rawMessage)
    throw failure
  }

const tooOld = unimplemented("acting for a person", LEAVES_SINCE)
const tooOldForChanges = unimplemented("a leave that allows changes", CHANGING_SINCE)

function refusalOf(error: ProtoError): Error {
  const code = errorCodeFromProto(error.code)
  if (code === ErrorCode.Unavailable) return new LeavesUnavailable(error.message)
  // The runtime's own fault, which the control plane had no part in.
  if (code === ErrorCode.Internal) return new CommandError({ message: error.message, code })
  return new LeaveRefused(error.message, code)
}

/**
 * A token, whose value is a credential: read by name and sent, and in nothing that prints, logs or
 * serialises the object.
 */
function tokenOf(value: string, expiresAt: Instant): LeaveToken {
  return Object.freeze(Object.defineProperty({ expiresAt }, "value", { value, enumerable: false }) as LeaveToken)
}

const nothing = (call: string): CommandError => new CommandError({ message: `the runtime answered ${call} with nothing`, code: ErrorCode.Internal })

/** An empty list means "every organization" to the runtime, which is not what whoever wrote it asked for. */
function organizationsOf(terms: LeaveTerms): string[] {
  if (terms.organizations?.length === 0) {
    throw new LeaveRefused("name at least one organization, or none at all for every organization of the person", ErrorCode.BadRequest)
  }
  return [...(terms.organizations ?? [])]
}

/** What the terms allow, and where. Both at once is a mistake of whoever wrote them. */
function allowedBy(terms: LeaveTerms): { allows: "read" | "change"; services: readonly ServiceRef[] } {
  if (terms.changesAt === undefined) return { allows: "read", services: [] }
  if (terms.allows !== undefined) throw new LeaveRefused("a read-only leave names no service", ErrorCode.BadRequest)
  return { allows: "change", services: serviceRefs(terms.changesAt) }
}

/**
 * Acting for a person, with their leave. The service's descriptor must declare `actsForPeople`. What
 * the control plane refuses is a `LeaveRefused` in its words; where none is reachable, or it does not
 * answer, a `LeavesUnavailable`.
 */
export class Leaves {
  readonly #client: ComponentClient | undefined
  readonly #services: Services

  /** Asked through `client`'s sidecar, as the handler it is scoped to; a call under a leave goes through `services`. */
  constructor(client?: ComponentClient, services: Services = new Services(client)) {
    this.#client = client
    this.#services = services
  }

  #channel() {
    const channel = this.#client ? channelOf(this.#client) : undefined
    if (!channel) throw new Error("these leaves are not connected to a runtime; a unit test passes a ScriptedLeaves")
    return { stub: channel.stub(), metadata: metadataToProto(channel.metadata), runtime: channel.runtime }
  }

  /** Asks a person's leave, under a code that is open for ten minutes. */
  async ask(terms: LeaveTerms): Promise<LeaveRequest> {
    const organizations = organizationsOf(terms)
    const { allows, services } = allowedBy(terms)
    const { stub, metadata, runtime } = this.#channel()
    if (allows === "change" && runtime !== undefined && olderThan(runtime, [1, 26])) {
      throw tooOldFor("a leave that allows changes", CHANGING_SINCE, `the runtime speaks ${runtime}`)
    }
    const { reply } = await stub
      .askLeave({
        allows,
        services: [...services],
        organizations,
        reference: terms.reference,
        ...(terms.lasts !== undefined ? { lastsSeconds: BigInt(Math.floor(terms.lasts.toMillis() / 1000)) } : {}),
        metadata,
      })
      .catch(tooOld)
    if (reply.case === "error") throw refusalOf(reply.value)
    if (reply.case !== "asked") throw nothing("a request for a leave")
    return Object.freeze({ code: reply.value.code, address: reply.value.address ?? null, openUntil: Instant.ofEpochMilli(Number(reply.value.openUntilMillis)) })
  }

  /** What became of a request this service made. */
  async outcome(code: string): Promise<LeaveOutcome> {
    const { stub, metadata } = this.#channel()
    const { reply } = await stub.leaveOutcome({ code, metadata }).catch(tooOld)
    if (reply.case === "error") throw refusalOf(reply.value)
    if (reply.case !== "standing") throw nothing("what became of a leave")
    const { state, leave, person, boundMillis, allows, services } = reply.value
    if (state === LeaveState.LEAVE_OPEN) return Object.freeze({ kind: "open" })
    if (state === LeaveState.LEAVE_DECLINED) return Object.freeze({ kind: "declined" })
    if (state === LeaveState.LEAVE_LAPSED) return Object.freeze({ kind: "lapsed" })
    if (state === LeaveState.LEAVE_GIVEN && leave !== undefined && person !== undefined && boundMillis !== undefined) {
      return Object.freeze({
        kind: "given",
        leave,
        person: Object.freeze({ subject: person.subject, display: person.display ?? null }),
        bound: Instant.ofEpochMilli(Number(boundMillis)),
        // A runtime before 1.26 says nothing: it knows no other.
        allows: allows || "read",
        services: serviceRefs(services),
      })
    }
    throw new CommandError({ message: `what became of a leave is not something this SDK knows: ${state}`, code: ErrorCode.Internal })
  }

  /**
   * A token under a leave, to send as a bearer. It lives five minutes, or one under a leave that allows
   * changes; the runtime keeps one and hands it out again until ten seconds before its life ends, so ask
   * each time rather than keep it. `acting`
   * takes and sends it for you.
   */
  async token(leave: string): Promise<LeaveToken> {
    const { stub, metadata } = this.#channel()
    const { reply } = await stub.leaveToken({ leave, metadata }).catch(tooOld)
    if (reply.case === "error") throw refusalOf(reply.value)
    if (reply.case !== "token") throw nothing("a request for a token under a leave")
    return tokenOf(reply.value.token, Instant.ofEpochMilli(Number(reply.value.expiresAtMillis)))
  }

  /** Ends a leave this service was given. Ending one that has ended says nothing. */
  async end(leave: string): Promise<void> {
    const { stub, metadata } = this.#channel()
    const reply = await stub.endLeave({ leave, metadata }).catch(tooOld)
    if (reply.error) throw refusalOf(reply.error)
  }

  /** How often each thing was read on the control plane under a leave, answered and refused. */
  async reads(leave: string): Promise<readonly LeaveReading[]> {
    const { stub, metadata } = this.#channel()
    const reply = await stub.leaveReads({ leave, metadata }).catch(tooOld)
    if (reply.error) throw refusalOf(reply.error)
    return Object.freeze(reply.readings.map((r) => Object.freeze({ reading: r.reading, answered: r.answered, refused: r.refused })))
  }

  /**
   * How often each service a leave names answered and refused a change under it (protocol 1.26), one that
   * told of nothing included. A service tells of a change some ten seconds after it, and what an instance
   * had not told yet is lost when it stops without warning. A read-only leave is refused, as one that is none.
   */
  async changes(leave: string): Promise<readonly ServiceChanges[]> {
    const { stub, metadata } = this.#channel()
    const reply = await stub.leaveChanges({ leave, metadata }).catch(tooOldForChanges)
    if (reply.error) throw refusalOf(reply.error)
    return Object.freeze(
      reply.services.map(({ project, name, answered, refused }) => Object.freeze({ service: Object.freeze({ project, name }), answered, refused })),
    )
  }

  /** Clients whose requests are made for the person who gave the leave. */
  acting(leave: string): ActingClients {
    return new ActingClients(this, this.#services, leave)
  }

  /** @internal */
  async _controlPlane(leave: string, path: string): Promise<ServiceResponse> {
    const { stub, metadata } = this.#channel()
    const { reply } = await stub.controlPlaneRead({ leave, path, metadata }).catch(tooOld)
    if (reply.case === "error") throw refusalOf(reply.value)
    if (reply.case !== "response") throw nothing("a read of the control plane")
    const r = reply.value
    return serviceResponse(r.status, r.contentType, r.body, r.headers.map((h) => [h.name, h.value] as const))
  }
}

/** Clients whose requests carry a token under one leave. */
export class ActingClients {
  readonly #leaves: Leaves
  readonly #services: Services
  readonly #leave: string
  /** The control plane, as the person may read it. A leave that allows changes opens nothing of it: a read under one is a `LeaveRefused`. */
  readonly controlPlane: ActingControlPlane

  /** @internal */
  constructor(leaves: Leaves, services: Services, leave: string) {
    this.#leaves = leaves
    this.#services = services
    this.#leave = leave
    this.controlPlane = Object.freeze({ get: (path: string) => leaves._controlPlane(leave, path) })
  }

  /** A service in this service's own project. */
  service(name: string): ServiceClient
  /** A service in another project. It needs no grant: it admits the person. */
  service(project: string, name: string): ServiceClient
  service(first: string, second?: string): ServiceClient {
    const send = async (request: ServiceRequest, target: string): Promise<ServiceResponse> => {
      const token = await this.#leaves.token(this.#leave)
      // The leave says who the request is for, so an Authorization given beside it is not sent.
      const rest = request.headers.filter(([name]) => name.toLowerCase() !== "authorization")
      return this.#services._send({ ...request, headers: [...rest, ["Authorization", `Bearer ${token.value}`]] }, target)
    }
    return second === undefined ? new ServiceClient(send, first, undefined) : new ServiceClient(send, second, first)
  }
}

/** The control plane, read for a person: any `GET` route of it they may read. */
export interface ActingControlPlane {
  /**
   * `path` with its query, `/projects/shop`. Answers whatever the control plane does, a refusal
   * included, whose status and body say why.
   */
  get(path: string): Promise<ServiceResponse>
}

interface Held {
  readonly code: string
  readonly terms: LeaveTerms
  outcome: LeaveOutcome
  ended?: string
  readonly told: Map<string, { answered: bigint; refused: bigint }>
}

/**
 * Leaves for a unit test, which answers for the person. `asked` holds what the component asked for;
 * `give`, `decline` and `lapse` answer a request, and `withdraw` ends a leave as the person who gave it.
 * A token is `token-<leave>`. A call to a service under a leave goes to `services`, a
 * `ScriptedServices`; a read of the control plane is answered as `answer` scripted it. What a service
 * tells of its changes under a leave is what the test has it `tell`.
 */
export class ScriptedLeaves extends Leaves {
  readonly #held: Held[] = []
  readonly #answers = new Map<string, ServiceResponse>()
  readonly #readings: { leave: string; reading: string; answered: bigint; refused: bigint }[] = []

  constructor(services: Services = noServices()) {
    super(undefined, services)
  }

  /** Every leave asked for, in order, with the code that answers it. */
  get asked(): readonly { readonly code: string; readonly terms: LeaveTerms }[] {
    return this.#held.map(({ code, terms }) => ({ code, terms }))
  }

  /** Gives the leave asked for under `code`, as `person`; answers the leave's id. */
  give(code: string, person: string, options: { readonly display?: string; readonly bound?: Instant } = {}): string {
    const held = this.#open(code)
    const leave = `leave-${this.#held.indexOf(held) + 1}`
    const { allows, services } = allowedBy(held.terms)
    const bound = options.bound ?? Instant.now().plus(held.terms.lasts ?? Duration.ofHours(allows === "change" ? 1 : 8))
    held.outcome = Object.freeze({ kind: "given", leave, person: Object.freeze({ subject: person, display: options.display ?? null }), bound, allows, services })
    return leave
  }

  decline(code: string): void {
    this.#open(code).outcome = Object.freeze({ kind: "declined" })
  }

  /** Nobody answered in time. */
  lapse(code: string): void {
    this.#open(code).outcome = Object.freeze({ kind: "lapsed" })
  }

  /** Ends a leave as the person who gave it. The next token is refused at once; a runtime may first hand out the one it holds. */
  withdraw(leave: string): void {
    this.#given(leave).ended ??= "the leave was ended by the person"
  }

  /** What `service`, one a leave names, tells it did under the leave: `changes` answers with it. */
  tell(leave: string, service: ServiceRef, counts: { readonly answered?: bigint; readonly refused?: bigint }): this {
    const named = nameOf(service)
    if (!this.#services(leave).some((s) => nameOf(s) === named)) throw new Error(`the leave ${leave} does not name ${named}`)
    this.#given(leave).told.set(named, { answered: counts.answered ?? 0n, refused: counts.refused ?? 0n })
    return this
  }

  /** What the control plane answers a read of `path` under any leave. */
  answer(path: string, response: ServiceResponse): this {
    this.#answers.set(path, response)
    return this
  }

  override async ask(terms: LeaveTerms): Promise<LeaveRequest> {
    organizationsOf(terms)
    const why = problemOf(terms)
    if (why !== undefined) throw new LeaveRefused(why, ErrorCode.BadRequest)
    if (terms.reference.trim() === "") throw new LeaveRefused("a leave needs a reference: the service's own word for what it is for", ErrorCode.BadRequest)
    const code = `CODE-${this.#held.length + 1}`
    this.#held.push({ code, terms, outcome: Object.freeze({ kind: "open" }), told: new Map() })
    return Object.freeze({ code, address: null, openUntil: Instant.now().plus(Duration.ofMinutes(10)) })
  }

  override async outcome(code: string): Promise<LeaveOutcome> {
    const held = this.#held.find((l) => l.code === code)
    if (!held) throw new LeaveRefused("no leave request is open to you under that code", ErrorCode.NotFound)
    return held.outcome
  }

  override async token(leave: string): Promise<LeaveToken> {
    const { ended } = this.#given(leave)
    if (ended !== undefined) throw new LeaveRefused(ended, ErrorCode.Conflict)
    return tokenOf(`token-${leave}`, Instant.now().plus(Duration.ofMinutes(this.#services(leave).length > 0 ? 1 : 5)))
  }

  override async end(leave: string): Promise<void> {
    this.#given(leave).ended ??= "the leave was ended by the service"
  }

  override async reads(leave: string): Promise<readonly LeaveReading[]> {
    this.#given(leave)
    return this.#readings.filter((r) => r.leave === leave).map(({ reading, answered, refused }) => ({ reading, answered, refused }))
  }

  override async changes(leave: string): Promise<readonly ServiceChanges[]> {
    const services = this.#services(leave)
    if (services.length === 0) throw new LeaveRefused("no such leave", ErrorCode.NotFound)
    const { told } = this.#given(leave)
    return services.map((service) => ({ service, ...(told.get(nameOf(service)) ?? { answered: 0n, refused: 0n }) }))
  }

  /** @internal */
  override async _controlPlane(leave: string, path: string): Promise<ServiceResponse> {
    await this.token(leave)
    if (this.#services(leave).length > 0) throw new LeaveRefused("a leave that allows changes opens nothing of the control plane")
    const response = this.#answers.get(path)
    if (response === undefined) {
      throw new Error(`the test read '${path}' of the control plane, and nothing is scripted for it: script it with answer("${path}", ScriptedServices.json(...))`)
    }
    const reading = `GET ${path.split("?")[0]}`
    let counts = this.#readings.find((r) => r.leave === leave && r.reading === reading)
    if (!counts) this.#readings.push((counts = { leave, reading, answered: 0n, refused: 0n }))
    if (response.status < 400) counts.answered += 1n
    else counts.refused += 1n
    return response
  }

  #open(code: string): Held {
    const held = this.#held.find((l) => l.code === code)
    if (held?.outcome.kind !== "open") throw new Error(`no open request has the code '${code}'; asked: ${this.#held.map((l) => l.code).join(", ") || "none"}`)
    return held
  }

  /** Where the leave allows changes; none under a read-only one. */
  #services(leave: string): readonly ServiceRef[] {
    return allowedBy(this.#given(leave).terms).services
  }

  #given(leave: string): Held {
    const held = this.#held.find((l) => l.outcome.kind === "given" && l.outcome.leave === leave)
    if (!held) throw new LeaveRefused("no such leave", ErrorCode.NotFound)
    return held
  }
}

const nameOf = ({ project, name }: ServiceRef): string => `${project}/${name}`

/** What the control plane refuses of a leave that allows changes, in its words. */
function problemOf(terms: LeaveTerms): string | undefined {
  const { allows, services } = allowedBy(terms)
  if (allows === "read") return undefined
  if (services.length === 0) return "a leave that allows changes names the services it allows them at"
  if (services.length > 10) return "a leave names at most 10 services"
  if (services.some((s) => s.project === "platform")) return "a leave cannot name the control plane"
  if (terms.organizations !== undefined) return "a leave that allows changes states no reach"
  return undefined
}

/** Leaves for a unit test whose every call throws: the unit kit's default, beside `noServices()`. */
export function noLeaves(): Leaves {
  return new Leaves(undefined)
}

/** @internal Leaves asked through `client`'s sidecar, whose calls to services go through `services`. */
export function leavesFor(client: ComponentClient, services: Services): Leaves {
  return new Leaves(client, services)
}
