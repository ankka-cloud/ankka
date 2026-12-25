// Acting for a person: a service that is read under a person's leave, and one that asks for the leave.
// The sidecar holds a service acting for a person to what each route says before the process is asked.
import { Acl, Endpoint, HttpProblem, LeaveRefused, get, post, s, type Principal } from "ankka"

// docs:start acting-service
/** A person's orders, read by the person or by a service they gave leave to act for them. */
export class HistoryEndpoint extends Endpoint {
  static readonly prefix = "/history"
  static readonly acl = Acl.authenticated

  static readonly routes = {
    orders: get("/", s.string, (_ep: HistoryEndpoint, req) => {
      const person = req.principal!
      const by = person.acting
      return by === null ? `${person.subject}'s orders` : `${person.subject}'s orders, read by ${by.service} for ${by.reference}`
    }),
  }
}
// docs:end acting-service

// docs:start acting-marks
/** What each route is to a service acting for a person under a read-only leave. */
export class AccountOrdersEndpoint extends Endpoint {
  static readonly prefix = "/account-orders"
  static readonly acl = Acl.authenticated

  static readonly routes = {
    // A GET only reads, so the leave opens it. A POST is refused, unless its author says it only reads.
    list: get("/", s.string, () => "every order"),
    place: post("/", s.string, () => "placed"),
    search: post("/search", s.string, s.string, (_ep: AccountOrdersEndpoint, _req, text) => `orders with ${text}`, { onlyReads: true }),
    // Answered to the person, and to no service acting for them.
    card: get("/card", s.string, () => "the card on file", { refusesActing: true }),
  }
}

/** The same marks on the endpoint are every route's, unless a route states its own. */
export class ReportsEndpoint extends Endpoint {
  static readonly prefix = "/reports"
  static readonly acl = Acl.authenticated
  static readonly onlyReads = true

  static readonly routes = {
    run: post("/run", s.string, () => "the report"),
    schedule: post("/schedule", s.string, () => "scheduled", { onlyReads: false }),
  }
}
// docs:end acting-marks

// docs:start acting-leaves
/** The leave given under a code, to the person who gave it and to nobody else. */
async function givenByCaller(ep: MeetingsEndpoint, code: string, caller: Principal | null): Promise<string> {
  const outcome = await ep.leaves.outcome(code)
  if (outcome.kind === "given" && outcome.person.subject === caller?.subject) return outcome.leave
  throw new HttpProblem(403, "you gave no leave under this code")
}

/** Reads a person's orders for a meeting, with their leave, and ends the leave with the meeting. */
export class MeetingsEndpoint extends Endpoint {
  static readonly prefix = "/meetings"
  static readonly acl = Acl.authenticated

  static readonly routes = {
    /** Asks for the leave; the person is shown the code, and gives the leave with it. */
    ask: post("/{meeting}/leave", s.string, async (ep: MeetingsEndpoint, req) => (await ep.leaves.ask({ reference: req.params.meeting })).code),

    /** What became of the request: `given` carries the leave, and the person it is from. */
    outcome: get("/leave/{code}", s.string, async (ep: MeetingsEndpoint, req) => (await ep.leaves.outcome(req.params.code)).kind),

    /** Calls the orders service as the person: the request carries a token under the leave. */
    orders: get("/orders/{code}", s.string, async (ep: MeetingsEndpoint, req) => {
      const leave = await givenByCaller(ep, req.params.code, req.principal)
      try {
        return await ep.leaves.acting(leave).service("orders").getText("/history/")
      } catch (e) {
        // The leave has ended, or was never this service's; the reason says which.
        if (e instanceof LeaveRefused) throw new HttpProblem(409, e.reason)
        throw e
      }
    }),

    end: post("/orders/{code}/end", s.string, async (ep: MeetingsEndpoint, req) => {
      await ep.leaves.end(await givenByCaller(ep, req.params.code, req.principal))
      return "ended"
    }),
  }
}
// docs:end acting-leaves
