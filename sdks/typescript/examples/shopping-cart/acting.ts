// Acting for a person: a service that is read under a person's leave, and one that asks for the leave.
// The sidecar holds a service acting for a person to what each route says before the process is asked.
import { Acl, Endpoint, HttpProblem, LeaveRefused, get, post, s } from "ankka"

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
/** Reads a person's orders for a meeting, with their leave, and ends the leave with the meeting. */
export class MeetingsEndpoint extends Endpoint {
  static readonly prefix = "/meetings"
  static readonly acl = Acl.allowAll

  static readonly routes = {
    /** Asks for the leave; the person is shown the code, and gives the leave with it. */
    ask: post("/{meeting}/leave", s.string, async (ep: MeetingsEndpoint, req) => (await ep.leaves.ask({ reference: req.params.meeting })).code),

    /** What became of the request: `given` carries the leave, which every other call names. */
    outcome: get("/leave/{code}", s.string, async (ep: MeetingsEndpoint, req) => {
      const outcome = await ep.leaves.outcome(req.params.code)
      return outcome.kind === "given" ? outcome.leave : outcome.kind
    }),

    /** Calls the orders service as the person: the request carries a token under the leave. */
    orders: get("/orders/{leave}", s.string, async (ep: MeetingsEndpoint, req) => {
      try {
        return await ep.leaves.acting(req.params.leave).service("orders").getText("/history/")
      } catch (e) {
        // The leave has ended, or was never this service's; the reason says which.
        if (e instanceof LeaveRefused) throw new HttpProblem(409, e.reason)
        throw e
      }
    }),

    end: post("/orders/{leave}/end", s.string, async (ep: MeetingsEndpoint, req) => {
      await ep.leaves.end(req.params.leave)
      return "ended"
    }),
  }
}
// docs:end acting-leaves
