package ankka.controlplane.leaves

import ankka.runtime.leaves.LeaveWords
import ankka.controlplane.api.*
import ankka.controlplane.domain.Actor
import com.github.plokhotnyuk.jsoniter_scala.core.{JsonReader, JsonValueCodec, JsonWriter}

import java.time.{Duration, Instant}

/** The service a leave was asked by, and the organization its project was in when it asked. */
final case class LeaveService(project: String, name: String, organization: String):
  def is(otherProject: String, otherName: String): Boolean =
    project == otherProject && name == otherName

/**
 * The person who answered. `issuer` is the URL of the issuer that signed them in, which a token
 * under the leave names, so a service can tell whose subject it is. Never an email address.
 */
final case class LeaveGiver(subject: String, display: Option[String], issuer: String)

/** Where a leave stands (data-model.md): `asked`, then one of the others, and `given` may end. */
enum LeaveState(val word: String):
  case Asked    extends LeaveState("asked")
  case Given    extends LeaveState("given")
  case Declined extends LeaveState("declined")
  case Lapsed   extends LeaveState("lapsed")
  case Ended    extends LeaveState("ended")

object LeaveState:
  given codec: JsonValueCodec[LeaveState] = new JsonValueCodec[LeaveState]:
    def decodeValue(in: JsonReader, default: LeaveState): LeaveState =
      val text = in.readString(null)
      values.find(_.word == text).getOrElse(in.decodeError(s"unknown leave state '$text'"))
    def encodeValue(x: LeaveState, out: JsonWriter): Unit = out.writeVal(x.word)
    def nullValue: LeaveState                             = null.asInstanceOf[LeaveState]

/** How a leave ended, who ended it, and when. */
final case class LeaveClosed(
    how: LeaveEnd,
    at: Instant,
    by: Option[Actor] = None,
    /** What a refusal was of, when not of acting for people: `LeaveEnd.OfChanges`. */
    of: Option[String] = None
):
  def sentence: String = LeaveEnd.sentence(how, of)

/**
 * A leave through its whole life, from asked to ended. One that its times have overtaken reads as
 * they say (`asOf`), whether or not the timer has recorded it yet.
 */
final case class Leave(
    id: String,
    state: Option[LeaveState] = None,
    service: LeaveService = LeaveService("", "", ""),
    terms: LeaveTerms = LeaveTerms(),
    askedAt: Option[Instant] = None,
    openUntil: Option[Instant] = None,
    person: Option[LeaveGiver] = None,
    givenAt: Option[Instant] = None,
    bound: Option[Instant] = None,
    ended: Option[LeaveClosed] = None
):

  def exists: Boolean = state.isDefined

  /** The leave as it stands at `now`. */
  def asOf(now: Instant): Leave = state match
    case Some(LeaveState.Asked) if openUntil.exists(!_.isAfter(now)) =>
      copy(state = Some(LeaveState.Lapsed))
    case Some(LeaveState.Given) if bound.exists(!_.isAfter(now)) =>
      copy(
        state = Some(LeaveState.Ended),
        ended = bound.map(LeaveClosed(LeaveEnd.AtBound, _))
      )
    case _ => this

  /** When its times next change what it is: the moment a timer is set for. */
  def due: Option[Instant] = state match
    case Some(LeaveState.Asked) => openUntil
    case Some(LeaveState.Given) => bound
    case _                      => None

  /** Until when a leave that is over is kept, with what was read under it; none for one in hand. */
  def keptUntil: Option[Instant] =
    val over = state match
      case Some(LeaveState.Ended)                        => ended.map(_.at)
      case Some(LeaveState.Declined | LeaveState.Lapsed) => openUntil
      case _                                             => None
    over.map(_.plus(Leave.KeptFor))

  /** The leave as its person lists it; none for one never given. */
  def view: Option[LeaveView] =
    for
      giver <- person
      since <- givenAt
      until <- bound
    yield LeaveView(
      id,
      ServiceName(service.project, service.name),
      terms.allows,
      terms.reference,
      LeavePerson(giver.subject, giver.display),
      since,
      until,
      terms.organizations,
      ended.map(e => LeaveEnded(e.how, e.at, e.of)),
      terms.services
    )

object Leave:

  /** How long a leave request stays open for an answer. */
  val OpenFor: Duration = Duration.ofMinutes(10)

  /** How long an ended leave, and the counts of what was read under it, are kept. */
  val KeptFor: Duration = Duration.ofDays(90)

  /**
   * The answer to a code, whatever is wrong with it: nothing of a request is shown by a refusal.
   */
  val NotOpen: String = LeaveWords.NotOpen

  val NoSuchLeave: String = LeaveWords.NoSuchLeave

/** What became of a leave. No event holds the code, a token or an email address. */
enum LeaveEvent:
  case LeaveAsked(
      service: LeaveService,
      terms: LeaveTerms,
      openUntil: Instant,
      actor: Option[Actor] = None,
      at: Option[Instant] = None
  )
  case LeaveGiven(
      person: LeaveGiver,
      bound: Instant,
      actor: Option[Actor] = None,
      at: Option[Instant] = None
  )
  case LeaveDeclined(
      person: LeaveGiver,
      actor: Option[Actor] = None,
      at: Option[Instant] = None
  )
  case LeaveLapsed(actor: Option[Actor] = None, at: Option[Instant] = None)
  case LeaveEnded(
      how: LeaveEnd,
      actor: Option[Actor] = None,
      at: Option[Instant] = None,
      of: Option[String] = None
  )

/** `ask`: the terms as the endpoint checked them. */
final case class AskLeave(service: LeaveService, terms: LeaveTerms)

/** `give`: who gives it, and how many seconds it lasts from now. */
final case class GiveLeave(person: LeaveGiver, lasts: Long)

/** `standing`: whether tokens may be issued under the leave, now, to this service. */
final case class StandingAsk(project: String, name: String, at: Instant)
