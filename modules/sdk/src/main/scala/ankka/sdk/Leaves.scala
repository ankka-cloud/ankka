package ankka.sdk

import ankka.core.ErrorCode

import java.time.Instant
import scala.concurrent.duration.FiniteDuration

/**
 * Acting for a person, with their leave (feature 073): `services.leaves`, and `leaves` wherever a
 * component may call another service. The service asks for a leave and shows the person the code it
 * is given; once they give it, the service reads as them, never more than they may read, until the
 * leave ends.
 *
 * {{{
 * val asked = leaves.ask(LeaveTerms("meeting-42", organizations = Some(Vector("acme"))))
 * // show the person asked.code, and asked.address when there is one
 * leaves.outcome(asked.code) match
 *   case LeaveOutcome.Given(leave, person, _) =>
 *     leaves.acting(leave).service("shop", "orders").get[Orders]("/orders")
 *   case other => ...
 * }}}
 *
 * The service's descriptor must declare `actsForPeople`. Every call blocks, as a call to another
 * service does. What the control plane refuses is a `LeaveRefused` in its words; where none is
 * reachable, or it does not answer, a `LeavesUnavailable`.
 */
trait Leaves:

  /** Asks a person's leave, under a code that is open for ten minutes. */
  def ask(terms: LeaveTerms): LeaveRequest

  /** What became of a request this service made. */
  def outcome(code: String): LeaveOutcome

  /**
   * A token under a leave, to send as a bearer. It lives five minutes; one is kept and handed out
   * again until ten seconds before its life ends. `acting` takes and sends it for you.
   */
  def token(leave: String): LeaveToken

  /** Ends a leave this service was given. Ending one that has ended says nothing. */
  def end(leave: String): Unit

  /** How often each thing was read on the control plane under a leave, answered and refused. */
  def reads(leave: String): LeaveReadCounts

  /** Clients whose requests are made for the person who gave the leave. */
  def acting(leave: String): ActingClients

object Leaves:

  /** For a context with no control plane to ask: every call says so. */
  val unavailable: Leaves = new Leaves:
    private def none: Nothing =
      throw LeavesUnavailable(
        "acting for a person needs the control plane, and this service reaches none"
      )
    def ask(terms: LeaveTerms): LeaveRequest  = none
    def outcome(code: String): LeaveOutcome   = none
    def token(leave: String): LeaveToken      = none
    def end(leave: String): Unit              = none
    def reads(leave: String): LeaveReadCounts = none
    def acting(leave: String): ActingClients  = none

/**
 * What a leave is asked for. `reference` is the service's own word for what it is for, which the
 * person is shown and every record of an act under the leave names.
 */
final case class LeaveTerms(
    reference: String,
    /** The organizations it reaches; `None` for every one the person is a member of. */
    organizations: Option[Vector[String]] = None,
    /** How long it lasts from when it is given; `None` for as long as the installation allows. */
    lasts: Option[FiniteDuration] = None,
    /** `"read"`, the only thing a leave can allow. */
    allows: String = "read"
)

/** A leave asked for: the code the person answers, and the page, where there is a console. */
final case class LeaveRequest(code: String, address: Option[String], openUntil: Instant)

/** The person who gave a leave. */
final case class LeavePerson(subject: String, display: Option[String] = None)

enum LeaveOutcome:
  /** Nobody has answered yet. */
  case Open

  /** `leave` is what every other call names; `bound` is when it ends by itself. */
  case Given(leave: String, person: LeavePerson, bound: Instant)
  case Declined

  /** Nobody answered in time. */
  case Lapsed

final case class LeaveToken(value: String, expiresAt: Instant):
  /** Without the value, which opens what the leave opens for whoever reads a log. */
  override def toString: String = s"LeaveToken(***,$expiresAt)"

/** One thing read under a leave: `GET /projects/shop`, and how often it was answered or refused. */
final case class LeaveReading(reading: String, answered: Long, refused: Long)

final case class LeaveReadCounts(readings: Vector[LeaveReading])

/** Clients whose requests carry a token under one leave. */
trait ActingClients:
  /** A service in this service's own project. */
  def service(name: String): ServiceClient

  /** A service in another project. It needs no grant: it admits the person. */
  def service(project: String, name: String): ServiceClient

  /** The control plane, as the person may read it. */
  def controlPlane: ActingControlPlane

/** The control plane, read for a person: any `GET` route of it they may read. */
trait ActingControlPlane:
  /**
   * `path` with its query, `/projects/shop`. Answers whatever the control plane does, a refusal
   * included, whose status and body say why.
   */
  def get(path: String): ServiceResponse

/** The control plane refused, for `reason`, in its words. */
final case class LeaveRefused(reason: String, code: ErrorCode = ErrorCode.Forbidden)
    extends RuntimeException(reason)

/** No control plane is configured, or it did not answer. */
final case class LeavesUnavailable(reason: String, cause: Throwable | Null = null)
    extends RuntimeException(reason, cause)
