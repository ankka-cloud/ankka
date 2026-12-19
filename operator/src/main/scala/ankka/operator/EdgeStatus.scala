package ankka.operator

/** One of the gateway's policies, by what tells it from another in a namespace. */
final case class PolicyRef(kind: String, name: String)

/**
 * What the gateway says of one policy, reduced to what decides anything.
 *
 * @param generation
 *   the policy's own, which the API server raises when its spec changes
 * @param verdicts
 *   its `Accepted` condition for each thing it is attached to
 * @param digest
 *   which rules an authorization was written with, as the operator noted on it
 */
final case class PolicyView(
    generation: Long,
    verdicts: Vector[PolicyView.Verdict],
    digest: Option[String] = None
):

  /** The verdicts that are about the policy as it now stands. */
  private def current = verdicts.filter(_.observedGeneration == generation)

  /** Accepted everywhere it is attached, and attached to something. */
  def accepted: Boolean =
    verdicts.nonEmpty && current.size == verdicts.size && verdicts.forall(_.accepted)

  /** Why it was refused, as it now stands. */
  def refusal: Option[String] =
    current
      .find(!_.accepted)
      .map(v => if v.message.isEmpty then v.reason else s"${v.reason}: ${v.message}")

object PolicyView:
  final case class Verdict(
      accepted: Boolean,
      observedGeneration: Long,
      reason: String = "",
      message: String = ""
  )

/**
 * What one read of the cluster saw of a service's protection (feature 070).
 *
 * @param serving
 *   whether the service's own route is there and has a backend
 * @param routes
 *   the routes of its path rules
 */
final case class EdgeView(
    serving: Boolean = false,
    policies: Map[PolicyRef, PolicyView] = Map.empty,
    routes: Map[String, RouteView] = Map.empty
)

object EdgeView:
  val none: EdgeView = EdgeView()

object EdgeStatus:

  val Accepted: String = "accepted"
  val Pending: String  = "pending"

  // model:start closedpath.report
  /**
   * The one word for the resource's `status.edge`: `accepted` only when the gateway has accepted
   * every policy the service needs, each as it now stands, and every route of a path rule. An
   * acceptance of a policy as it was before its last change is of something the member has
   * replaced.
   */
  def decide(policies: Set[PolicyRef], routes: Set[String], view: EdgeView): Option[String] =
    if policies.isEmpty && routes.isEmpty then None
    else
      val seen         = policies.toVector.sortBy(p => (p.kind, p.name)).map(view.policies.get)
      val seenRoutes   = routes.toVector.sorted.map(view.routes.get)
      val refused      = seen.flatten.flatMap(_.refusal).headOption
      val routeWords   = seenRoutes.map(v => LifecycleRules.routeStatus(true, Some("set"), v))
      val routeRefusal = routeWords.find(_.startsWith("rejected"))
      Some(
        refused
          .map(why => s"rejected: $why")
          .orElse(routeRefusal)
          .getOrElse(
            if seen.forall(_.exists(_.accepted)) && routeWords.forall(_ == Accepted) then Accepted
            else Pending
          )
      )
  // model:end closedpath.report
