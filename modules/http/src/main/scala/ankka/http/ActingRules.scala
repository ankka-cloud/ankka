package ankka.http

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
    refusesActing: Boolean
)

private[ankka] object RouteFacts:
  /** Nothing said: a decision asked outside a route, which opens nothing to a read-only leave. */
  val unknown: RouteFacts = RouteFacts("", reads = false, refusesActing = false)

/**
 * What this service knows of its organization, as the platform wrote it: which one it is, and
 * whether it refuses acting for people.
 */
private[ankka] final case class ActingStanding(
    organization: Option[String] = None,
    refused: Boolean = false,
    /**
     * This service answers for every organization and holds each to the leave itself: the control
     * plane, and nothing else.
     */
    everyOrganization: Boolean = false
)

private[ankka] trait ActingSource:
  def standing: ActingStanding

private[ankka] object ActingSource:
  /** No file: nothing refused, and the organization unknown. */
  val none: ActingSource = fixed(ActingStanding())

  /** The control plane's: it holds each organization a request names to the leave itself. */
  val everyOrganization: ActingSource = fixed(ActingStanding(everyOrganization = true))

  def fixed(value: ActingStanding): ActingSource = new ActingSource:
    def standing: ActingStanding = value

/**
 * Whether a service acting for a person may have what the person would (feature 073), asked once an
 * ACL has admitted the principal. The first rule that refuses is the one that answers.
 */
private[ankka] object ActingRules:

  val RouteRefuses: String        = "this route admits no service acting for a person"
  val ReadOnly: String            = "the leave is read only"
  val OrganizationRefuses: String = "this organization refuses acting for people"
  val OutOfReach: String          = "the leave does not reach this organization"

  /**
   * The principal with the service that acts for them, whatever the authenticator made of it. One a
   * service wrote itself may name the person, under this service's own id for them as well as the
   * token's, and not say that a service acts: no rule here would then be asked. A request with a
   * leave is always its acting service's, whoever the principal is.
   */
  def named(principal: Principal, leave: Option[VerifiedLeave]): Principal =
    leave.filter(_ => principal.acting.isEmpty) match
      case Some(l) => principal.copy(acting = Some(l.acting))
      case None    => principal

  /** The refusal, or `None` when the principal may be served. */
  def check(
      principal: Principal,
      leave: Option[VerifiedLeave],
      route: RouteFacts,
      source: ActingSource
  ): Option[String] =
    principal.acting.flatMap { acting =>
      lazy val standing = source.standing
      lazy val reached  = leave.flatMap(_.organizations).forall { named =>
        standing.everyOrganization || standing.organization.exists(named.contains)
      }
      if route.refusesActing then Some(RouteRefuses)
      // A leave that allows something this service has no word for allows nothing here.
      else if acting.allows != Acting.Read then
        Some(s"this service does not know what a leave that allows '${acting.allows}' allows")
      else if !route.reads then Some(ReadOnly)
      else if standing.refused then Some(OrganizationRefuses)
      else if !reached then Some(OutOfReach)
      else None
    }
