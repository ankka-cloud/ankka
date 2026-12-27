package ankka.http

import ankka.runtime.RotatingTls
import ankka.sdk.ServiceRef
import com.typesafe.config.Config

/**
 * What admission, and an answer observer, know of the route a request selected.
 *
 * `reads` is whether the route only reads: its method is `GET`, or its author marked it so. A
 * socket never does, and neither does a gRPC method that is not marked.
 */
private[ankka] final case class RouteFacts(
    /** `GET /orders/{id}`, or empty when the request selected no route. */
    name: String,
    reads: Boolean,
    refusesActing: Boolean,
    /** Its author marked it as changing for a person (feature 074). Never a socket. */
    changesForPerson: Boolean = false
)

private[ankka] object RouteFacts:
  /** Nothing said: a decision asked outside a route, which opens nothing to a leave. */
  val unknown: RouteFacts = RouteFacts("", reads = false, refusesActing = false)

/**
 * What this service knows of its organization, as the platform wrote it: which one it is, and
 * whether it refuses acting for people, or only leaves that allow changes; and which service this
 * one is.
 */
private[ankka] final case class ActingStanding(
    organization: Option[String] = None,
    refused: Boolean = false,
    /**
     * This service answers for every organization and holds each to the leave itself: the control
     * plane, and nothing else.
     */
    everyOrganization: Boolean = false,
    /** Whether the organization refuses leaves that allow changes (feature 074). */
    changesRefused: Boolean = false,
    /**
     * Which service this is, held against the services a leave names. `None`, a service that does
     * not know, is named by no leave.
     */
    self: Option[ServiceRef] = None,
    /** This is the control plane, of which a leave that allows changes opens nothing. */
    controlPlane: Boolean = false
)

private[ankka] trait ActingSource:
  def standing: ActingStanding

private[ankka] object ActingSource:
  /** No file: nothing refused, and the organization unknown. */
  val none: ActingSource = fixed(ActingStanding())

  /** The control plane's: it holds each organization a request names to the leave itself. */
  val everyOrganization: ActingSource =
    fixed(ActingStanding(everyOrganization = true, controlPlane = true))

  def fixed(value: ActingStanding): ActingSource = new ActingSource:
    def standing: ActingStanding = value

  /** `source`, read by `self`, unless it says itself which service it is read by. */
  def readBy(self: Option[ServiceRef], source: ActingSource): ActingSource = new ActingSource:
    def standing: ActingStanding =
      val held = source.standing
      if held.self.isDefined then held else held.copy(self = self)

  /**
   * Which service this process is: by its certificate where it has one, and there by nothing else;
   * by its settings on a developer's machine and in a test, when they name it.
   */
  def self(config: Config, tls: Option[RotatingTls]): Option[ServiceRef] = tls match
    case Some(certified) => certified.identity.map(i => ServiceRef(i.project, i.service))
    case None            =>
      def said(key: String) =
        Option.when(config.hasPath(key))(config.getString(key).trim).filter(_.nonEmpty)
      for
        project <- said("ankka.service.project")
        name    <- said("ankka.service.name")
      yield ServiceRef(project, name)

/**
 * Whether a service acting for a person may have what the person would (feature 073), asked once an
 * ACL has admitted the principal. The first rule that refuses is the one that answers.
 */
private[ankka] object ActingRules:

  val RouteRefuses: String        = "this route admits no service acting for a person"
  val ReadOnly: String            = "the leave is read only"
  val OrganizationRefuses: String = "this organization refuses acting for people"
  val OutOfReach: String          = "the leave does not reach this organization"

  val ControlPlaneClosed: String =
    "a leave that allows changes opens nothing of the control plane"
  val NotNamed: String       = "the leave does not name this service"
  val ChangesRefused: String = "this organization refuses leaves that allow changes"
  val NotMarked: String      = "this route is not marked as changing for a person"

  /**
   * What is wrong with a route's marks together (feature 074), each decided by its endpoint's where
   * it says nothing itself. Asked when a service starts, of an HTTP route, a gRPC method and what a
   * process declares alike: the rules below would settle either pairing silently.
   */
  def contradictions(
      route: String,
      onlyReads: Boolean,
      refusesActing: Boolean,
      changesForPerson: Boolean
  ): Vector[String] =
    Vector(
      Option.when(changesForPerson && onlyReads)(
        s"$route is marked as only reading and as changing for a person; it can be one or the other"
      ),
      Option.when(changesForPerson && refusesActing)(
        s"$route is marked as changing for a person and refuses acting services; " +
          "it can be one or the other"
      )
    ).flatten

  /**
   * The principal with the service that acts for them, whatever the authenticator made of it. One a
   * service wrote itself may name the person, under this service's own id for them as well as the
   * token's, and not say that a service acts: no rule here would then be asked. A request with a
   * leave is always its acting service's, whoever the principal is. What the leave allows, and
   * where, is the leave's to say too, so a handler reads what the rules were asked about.
   */
  def named(principal: Principal, leave: Option[VerifiedLeave]): Principal =
    leave match
      case Some(l) =>
        val acting = principal.acting.getOrElse(l.acting)
        principal.copy(acting =
          Some(acting.copy(allows = l.acting.allows, services = l.acting.services))
        )
      case None => principal

  /** The refusal, or `None` when the principal may be served. */
  def check(
      principal: Principal,
      leave: Option[VerifiedLeave],
      route: RouteFacts,
      source: ActingSource
  ): Option[String] =
    leave.map(_.acting).orElse(principal.acting).flatMap { acting =>
      lazy val standing = source.standing
      lazy val reached  = leave.flatMap(_.organizations).forall { named =>
        standing.everyOrganization || standing.organization.exists(named.contains)
      }
      if acting.allowsChanges then changing(acting, route, standing)
      else if route.refusesActing then Some(RouteRefuses)
      // A leave that allows something this service has no word for allows nothing here.
      else if acting.allows != Acting.Read then
        Some(s"this service does not know what a leave that allows '${acting.allows}' allows")
      else if !route.reads then Some(ReadOnly)
      else if standing.refused then Some(OrganizationRefuses)
      else if !reached then Some(OutOfReach)
      else None
    }

  /**
   * Under a leave that allows changes. A service it does not name says that first, and nothing of
   * its routes or its organization. The marked route is admitted for the leave's own reason; what a
   * read-only leave would open here is open too.
   */
  private def changing(
      acting: Acting,
      route: RouteFacts,
      standing: ActingStanding
  ): Option[String] =
    if standing.controlPlane then Some(ControlPlaneClosed)
    else if !standing.self.exists(acting.services.contains) then Some(NotNamed)
    else if route.refusesActing then Some(RouteRefuses)
    else if standing.refused then Some(OrganizationRefuses)
    else if standing.changesRefused then Some(ChangesRefused)
    else if !route.reads && !route.changesForPerson then Some(NotMarked)
    else None
