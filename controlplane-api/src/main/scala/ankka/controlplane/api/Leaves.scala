package ankka.controlplane.api

import com.github.plokhotnyuk.jsoniter_scala.core.{JsonReader, JsonValueCodec, JsonWriter}

import java.time.Instant

/** A service, named by the project it is in and its name there. */
final case class ServiceName(project: String, name: String):
  override def toString: String = s"$project/$name"

/**
 * `POST /leaves` (feature 073): what a service asks a person's leave for. The service itself is
 * read from its certificate and is never in the body.
 */
final case class LeaveTerms(
    /** `read` is the only value a leave can be asked for. */
    allows: String = LeaveTerms.Read,
    /** The organizations the leave reaches. Absent: every one the person is a member of. */
    organizations: Option[Vector[String]] = None,
    /** The service's own word for what the leave is for, shown to the person. */
    reference: String = "",
    /** How long the leave is to last, in seconds. Absent: as long as the installation allows. */
    lasts: Option[Long] = None
):

  /** What is wrong with the terms on their own, whatever the installation says. */
  def problems: Vector[String] =
    Vector(
      Option.when(allows != LeaveTerms.Read)("only a read-only leave can be asked for"),
      Option.when(reference.trim.isEmpty)(
        "a leave needs a reference: the service's own word for what it is for"
      ),
      Option.when(reference.length > LeaveTerms.LongestReference)(
        s"a reference is at most ${LeaveTerms.LongestReference} characters"
      ),
      // A format character can turn round the text beside it where a person reads the terms.
      Option.when(reference.codePoints.anyMatch(LeaveTerms.unprintable))(
        "a reference has no line break or control character"
      ),
      Option.when(organizations.exists(_.isEmpty))(
        "name at least one organization, or none at all for every organization of the person"
      ),
      Option.when(organizations.exists(_.size > LeaveTerms.MostOrganizations))(
        s"a leave names at most ${LeaveTerms.MostOrganizations} organizations"
      ),
      // Not quoted back: it is whatever was sent.
      Option.when(organizations.exists(_.exists(!LeaveTerms.OrganizationId.matches(_))))(
        "an organization is named by its id"
      ),
      Option.when(lasts.exists(_ <= 0))("a leave lasts longer than no time")
    ).flatten

object LeaveTerms:
  val Read: String           = "read"
  val LongestReference: Int  = 200
  val MostOrganizations: Int = 100

  /** An organization's id as a path carries it, but for the comma: a token's reach is a list. */
  private val OrganizationId = "[A-Za-z0-9._~%:@-]{1,128}".r

  /**
   * Whether a character is not seen as itself: it breaks a line, moves a cursor or turns text. The
   * joiner and the non-joiner are format characters too, and are how some emoji and words are
   * written.
   */
  def unprintable(c: Int): Boolean = c != 0x200c && c != 0x200d && {
    val of = Character.getType(c)
    of == Character.CONTROL || of == Character.FORMAT || of == Character.LINE_SEPARATOR ||
    of == Character.PARAGRAPH_SEPARATOR || of == Character.SURROGATE
  }

/**
 * The answer to a leave asked for: the code the person answers, and where, when there is a page.
 */
final case class LeaveRequested(code: String, openUntil: Instant, address: Option[String] = None)

/** Where a leave request stands. */
enum LeaveRequestState:
  case Open, Given, Declined, Lapsed

object LeaveRequestState:
  given codec: JsonValueCodec[LeaveRequestState] =
    words(values.toVector, _.toString.toLowerCase, "leave request state")

/** How a leave ended. */
enum LeaveEnd(val word: String, val sentence: String):
  case ByService   extends LeaveEnd("service", "the leave was ended by the service")
  case ByPerson    extends LeaveEnd("person", "the leave was ended by the person")
  case AtBound     extends LeaveEnd("bound", "the leave was ended at its bound")
  case WithService extends LeaveEnd("with-service", "the leave was ended with its service")
  case Refused extends LeaveEnd("refused", "the leave was ended by a refusal of acting for people")

object LeaveEnd:
  given codec: JsonValueCodec[LeaveEnd] = words(values.toVector, _.word, "end of a leave")

/** A status word as a plain string, never `{"type":"…"}`. */
private def words[A <: AnyRef](all: Vector[A], word: A => String, what: String): JsonValueCodec[A] =
  new JsonValueCodec[A]:
    def decodeValue(in: JsonReader, default: A): A =
      val text = in.readString(null)
      all
        .find(word(_) == text)
        .getOrElse(
          in.decodeError(s"unknown $what '$text'; one of ${all.map(word).mkString(", ")}")
        )
    def encodeValue(x: A, out: JsonWriter): Unit = out.writeVal(word(x))
    def nullValue: A                             = null.asInstanceOf[A]

/** The person a leave is from, as the service it was given to sees them. */
final case class LeavePerson(subject: String, display: Option[String] = None)

/** `GET /leaves/requests/{code}`: what became of a leave request, for the service that asked. */
final case class LeaveOutcome(
    state: LeaveRequestState,
    leave: Option[String] = None,
    person: Option[LeavePerson] = None,
    bound: Option[Instant] = None
)

/** `GET /leaves/answer/{code}`: what a person is shown before they give or decline. */
final case class LeaveAsked(
    service: String,
    project: String,
    organization: String,
    allows: String,
    reference: String,
    /** Until when the leave would last, were it given now. */
    until: Instant,
    openUntil: Instant,
    organizations: Option[Vector[String]] = None
)

final case class LeaveEnded(how: LeaveEnd, at: Instant)

/** A leave, as the person who gave it lists it. */
final case class LeaveView(
    id: String,
    service: ServiceName,
    allows: String,
    reference: String,
    person: LeavePerson,
    givenAt: Instant,
    bound: Instant,
    organizations: Option[Vector[String]] = None,
    ended: Option[LeaveEnded] = None
)

/** `POST /leaves/{leaveId}/token`: a token under the leave, and when it stops being one. */
final case class LeaveToken(token: String, expiresAt: Instant):
  /** Without the token, which opens what the leave opens for whoever reads a log. */
  override def toString: String = s"LeaveToken(***,$expiresAt)"

/** How often one thing was read under a leave: `reading` is the method and the path. */
final case class LeaveReading(
    reading: String,
    answered: Long,
    refused: Long,
    first: Option[Instant] = None,
    last: Option[Instant] = None
)

/** `GET /leaves/{leaveId}/reads`: what was read of the control plane under a leave. */
final case class LeaveReadCounts(leave: String, readings: Vector[LeaveReading] = Vector.empty)

/** `GET /projects/{projectId}/readers/{subject}`: whether that person may read the project. */
final case class MayRead(subject: String, mayRead: Boolean)

/** `PUT /organizations/{organizationId}/acting`: whether it admits acting for people. */
final case class OrganizationActing(admitted: Boolean)

/** `PUT /organizations/{organizationId}/members/{subject}/projects`. */
final case class MemberProjects(projects: Vector[String])

/** The service that acted for the person an act is recorded under. */
final case class ActingService(project: String, service: String, reference: String, leave: String):
  /** As a history says it, after "via": `smith of meetings (meeting-42)`. */
  def shown: String = s"$service of $project ($reference)"
