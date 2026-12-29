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
    /** `read`, or `change` at the services it names (feature 074). */
    allows: String = LeaveTerms.Read,
    /** The organizations the leave reaches. Absent: every one the person is a member of. */
    organizations: Option[Vector[String]] = None,
    /** The service's own word for what the leave is for, shown to the person. */
    reference: String = "",
    /** How long the leave is to last, in seconds. Absent: as long as the installation allows. */
    lasts: Option[Long] = None,
    /** Under `change`: the services the leave allows changes at, one to ten. Empty under `read`. */
    services: Vector[ServiceName] = Vector.empty
):

  /** Whether the leave allows changes, at the services it names and nowhere else. */
  def allowsChanges: Boolean = allows == LeaveTerms.Change

  /** The same terms, a service named twice kept once. */
  def folded: LeaveTerms = copy(services = services.distinct)

  /** What is wrong with the terms on their own, whatever the installation says. */
  def problems: Vector[String] =
    val named = services.distinct
    Vector(
      Option.when(allows != LeaveTerms.Read && !allowsChanges)("a leave allows 'read' or 'change'"),
      Option.when(allows == LeaveTerms.Read && named.nonEmpty)(
        "a read-only leave names no service"
      ),
      Option.when(allowsChanges && named.isEmpty)(
        "a leave that allows changes names the services it allows them at"
      ),
      Option.when(allowsChanges && named.size > LeaveTerms.MostServices)(
        s"a leave names at most ${LeaveTerms.MostServices} services"
      ),
      // The platform's own workloads are the services of a project no member can make.
      Option.when(allowsChanges && named.exists(_.project == LeaveTerms.PlatformProject))(
        "a leave cannot name the control plane"
      ),
      // Not quoted back: it is whatever was sent.
      Option.when(allowsChanges && named.exists(!LeaveTerms.isService(_)))(
        "a service is named by its project's id and its name"
      ),
      Option.when(allowsChanges && organizations.isDefined)(
        "a leave that allows changes states no reach"
      ),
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
  val Change: String         = "change"
  val MostServices: Int      = 10
  val LongestReference: Int  = 200
  val MostOrganizations: Int = 100

  /**
   * The reserved project the control plane, the console and the platform's other workloads are of.
   */
  private val PlatformProject = "platform"

  /** Whether both parts can be what they say. Whether the service exists is never said. */
  private def isService(service: ServiceName): Boolean =
    ankka.core.Names.ServiceNamePattern.matches(service.project) &&
      ankka.core.Names.ServiceNamePattern.matches(service.name)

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

  /**
   * What a leave was ended with a refusal *of*, when that was leaves that allow changes and not
   * acting for people (feature 074). A word beside the end and not an end of its own: a reader of
   * the release before refuses an end it does not know, and skips a field it does not.
   */
  val OfChanges: String = "changes"

  /** How a leave ended, in a sentence, with what the refusal was of. */
  def sentence(how: LeaveEnd, of: Option[String]): String =
    if how == Refused && of.contains(OfChanges) then
      "the leave was ended by a refusal of leaves that allow changes"
    else how.sentence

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
    bound: Option[Instant] = None,
    /** What a leave that was given allows; absent from a control plane older than changes. */
    allows: Option[String] = None,
    services: Vector[ServiceName] = Vector.empty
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
    organizations: Option[Vector[String]] = None,
    /** Where it would allow changes; empty for a read-only leave. */
    services: Vector[ServiceName] = Vector.empty
)

/** How a leave ended. `of` is `changes` when only leaves that allow changes were refused. */
final case class LeaveEnded(how: LeaveEnd, at: Instant, of: Option[String] = None):
  def sentence: String = LeaveEnd.sentence(how, of)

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
    ended: Option[LeaveEnded] = None,
    /** Where it allows changes; empty for a read-only leave. */
    services: Vector[ServiceName] = Vector.empty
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

/** What one named service did under a leave that allows changes: answered, and refused. */
final case class ServiceChanges(
    project: String,
    name: String,
    answered: Long,
    refused: Long,
    first: Option[Instant] = None,
    last: Option[Instant] = None
)

/** `GET /leaves/{leaveId}/changes`: every service the leave names, with what each reported. */
final case class LeaveChangeCounts(leave: String, services: Vector[ServiceChanges] = Vector.empty)

/** One leave in a report: everything one instance has counted under it since it started. */
final case class LeaveTotals(
    leave: String,
    answered: Long,
    refused: Long,
    first: Instant,
    last: Instant
)

/**
 * `POST /leaves/changes`: a named service's instance says what it counted. The totals are whole and
 * only grow, so a report sent twice counts once.
 */
final case class ChangeReport(instance: String, counts: Vector[LeaveTotals] = Vector.empty)

/** `GET /projects/{projectId}/readers/{subject}`: whether that person may read the project. */
final case class MayRead(subject: String, mayRead: Boolean)

/** `PUT /organizations/{organizationId}/acting`: whether it admits acting for people. */
final case class OrganizationActing(admitted: Boolean)

/**
 * `PUT /organizations/{organizationId}/acting/changes`: whether it admits leaves that allow
 * changes.
 */
final case class OrganizationChanging(admitted: Boolean)

/** `PUT /organizations/{organizationId}/members/{subject}/projects`. */
final case class MemberProjects(projects: Vector[String])

/** The service that acted for the person an act is recorded under. */
final case class ActingService(project: String, service: String, reference: String, leave: String):
  /** As a history says it, after "via": `smith of meetings (meeting-42)`. */
  def shown: String = s"$service of $project ($reference)"
