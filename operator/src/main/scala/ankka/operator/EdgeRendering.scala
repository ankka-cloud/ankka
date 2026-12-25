package ankka.operator

import ankka.core.AddressRanges
import ankka.crd.{AnkkaService, AnkkaServiceSpec, EdgeRuleResource, LimitResource}
import io.fabric8.kubernetes.api.model.gatewayapi.v1.{
  HTTPHeaderMatchBuilder,
  HTTPPathMatchBuilder,
  HTTPRoute,
  HTTPRouteBuilder,
  HTTPRouteMatch,
  HTTPRouteMatchBuilder,
  HTTPRouteRule,
  HTTPRouteRuleBuilder,
  HTTPRouteSpecBuilder
}
import io.fabric8.kubernetes.api.model.{
  GenericKubernetesResource,
  GenericKubernetesResourceBuilder,
  ObjectMetaBuilder
}

import scala.jdk.CollectionConverters.*

/**
 * A service's protection at the installation's gateway (feature 070), as Envoy Gateway's policies
 * and one more route for each path with a limit of its own. Pure.
 *
 * Three facts about the gateway shape it, each held by `EdgeProofsClusterSuite`:
 *
 *   - a limit is counted for each route apart and a route's own limit takes the Gateway's place, so
 *     a path rule's limit is a route for the path with a policy of its own, and what that route
 *     serves is counted there and nowhere else;
 *   - two routes with the same matches are the older one's, so a limit on `/` for every method is
 *     the limit of the service's own route;
 *   - a route's authorization takes the place of the Gateway's, so the installation's denied ranges
 *     come first in every one rendered here.
 */
object EdgeRendering:

  /** What is wanted at the gateway for one service, and what is there that no longer is. */
  final case class Plan(
      /** The authorization first, then the limits. */
      policies: Vector[GenericKubernetesResource],
      /** One per path rule with a limit of its own. */
      routes: Vector[HTTPRoute],
      /** Whether any path is closed: the service's route then carries the label they go by. */
      closes: Boolean,
      /** Whether the service is answered for by the gateway until its authorization is accepted. */
      held: Boolean,
      staleRoutes: Vector[Action],
      stalePolicies: Vector[Action]
  ):
    /** The policies by kind and name, as the gateway is asked about them. */
    def wantedPolicies: Set[PolicyRef] =
      policies.map(p => PolicyRef(p.getKind, p.getMetadata.getName)).toSet
    def wantedRoutes: Set[String] = routes.map(_.getMetadata.getName).toSet

  // model:start closedpath.order
  /**
   * The order the objects are written and taken away in: a policy before the route it guards, and a
   * route before the policy that guarded it, so no write of ours leaves a closed path open.
   */
  def arranged(
      plan: Plan,
      beforeRoute: Vector[Action],
      route: Action,
      afterRoute: Vector[Action]
  ): Vector[Action] =
    plan.policies.map(Action.EnsureEdgePolicy(_)) ++
      beforeRoute ++
      plan.staleRoutes ++
      Vector(route) ++
      plan.routes.map(Action.EnsureHttpRoute(_)) ++
      afterRoute ++
      plan.stalePolicies

  /**
   * The gateway watches policies and routes apart, so a policy written first can still be seen
   * second. A service that closes a path and is not serving yet therefore gets its routes with no
   * backend, which the gateway answers with an error, until the gateway says it has accepted the
   * authorization as it now stands: an acceptance of the one this pass is about to replace is of
   * ranges the member may have taken away. A route that already serves goes on serving.
   */
  def held(wanted: Option[PolicyRef], digest: String, view: EdgeView): Boolean =
    wanted.exists(ref =>
      !view.serving && !view.policies.get(ref).exists(p => p.accepted && p.digest.contains(digest))
    )
  // model:end closedpath.order

  def plan(
      resource: AnkkaService,
      spec: AnkkaServiceSpec,
      namespace: String,
      settings: Settings,
      view: EdgeView
  ): Plan =
    val ownerUid = Option(resource.getMetadata).flatMap(m => Option(m.getUid)).getOrElse("")
    val name     = spec.serviceName
    val stated   = spec.edge.filter(_ => rendered(spec, settings))
    val rules    = stated.toVector.flatMap(_.rules)

    // A rule on `/` for every method would be a second route with the service's own matches.
    val whole   = rules.find(r => r.path == "/" && r.methods.isEmpty).flatMap(_.rateLimit)
    val limited = rules.filter(r => r.rateLimit.isDefined && !(r.path == "/" && r.methods.isEmpty))
    val closing = rules.filter(_.allowFrom.nonEmpty).distinctBy(_.path)
    val closes  = closing.nonEmpty

    val admissions = EdgeAdmissions.denied(settings.edge) ++
      closing.sortBy(r => (-r.path.length, r.path)).flatMap(closed)
    val digest = Names.digestOf(admissions.mkString(";"))
    val hold   = held(
      Option.when(closes)(PolicyRef(EdgeReconciler.SecurityPolicy, Names.edge(name))),
      digest,
      view
    )

    val authorization = Option.when(closes)(
      policy(
        resource,
        spec,
        namespace,
        EdgeReconciler.SecurityPolicy,
        Names.edge(name),
        Map[String, AnyRef](
          "targetSelectors" -> List(
            Map[String, AnyRef](
              "group"       -> RouteGroup,
              "kind"        -> "HTTPRoute",
              "matchLabels" -> Map(Labels.EdgeKey -> name).asJava
            ).asJava
          ).asJava,
          "authorization" -> Map[String, AnyRef](
            "defaultAction" -> "Allow",
            "rules"         -> admissions.map(_.rendered).asJava
          ).asJava
        ),
        Map(Labels.EdgeDigestKey -> digest)
      )
    )
    val serviceLimit = whole
      .orElse(stated.flatMap(_.rateLimit))
      .map(limit(resource, spec, namespace, Names.httpRoute(name), _))
    val ruled = limited.flatMap(r => r.rateLimit.map(l => (r, l))).map { (rule, l) =>
      val routeName = Names.edgeRoute(name, Names.edgeRuleId(rule.path, rule.methods))
      (
        route(resource, spec, namespace, settings, routeName, counted(rule, limited), closes, hold),
        limit(resource, spec, namespace, routeName, l)
      )
    }
    val policies = authorization.toVector ++ serviceLimit ++ ruled.map(_._2)
    val routes   = ruled.map(_._1)

    val keepRoutes   = routes.map(_.getMetadata.getName).toSet + Names.httpRoute(name)
    val keepPolicies = policies.map(p => PolicyRef(p.getKind, p.getMetadata.getName)).toSet
    Plan(
      policies,
      routes,
      closes,
      hold,
      // Only what was seen: a service that never stated any renders what it always rendered.
      Option
        .when((view.routes.keySet -- keepRoutes).nonEmpty)(
          Action.PruneEdgeRoutes(namespace, name, ownerUid, keepRoutes)
        )
        .toVector,
      Option
        .when((view.policies.keySet -- keepPolicies).nonEmpty)(
          Action.PruneEdgePolicies(namespace, name, ownerUid, keepPolicies)
        )
        .toVector
    )

  /** Where a route is: the service is exposed, serves something and the operator can name it. */
  def rendered(spec: AnkkaServiceSpec, settings: Settings): Boolean =
    spec.exposed && spec.port.orElse(spec.grpcPort).isDefined && settings.baseDomain.isDefined

  /** The service's own route as its protection needs it; unchanged for a service with none. */
  def shaped(route: HTTPRoute, serviceName: String, plan: Plan): HTTPRoute =
    if !plan.closes then route
    else
      val labels = Option(route.getMetadata.getLabels).map(_.asScala.toMap).getOrElse(Map.empty)
      val shown  = new HTTPRouteBuilder(route)
        .withMetadata(
          new ObjectMetaBuilder(route.getMetadata)
            .withLabels((labels + (Labels.EdgeKey -> serviceName)).asJava)
            .build()
        )
        .build()
      if plan.held then withoutBackends(shown) else shown

  /**
   * A route that names what it would serve and has nothing to serve it: the gateway answers 500.
   */
  private def withoutBackends(route: HTTPRoute): HTTPRoute =
    val bare = route.getSpec.getRules.asScala.toVector.map { rule =>
      val matches = Option(rule.getMatches).map(_.asScala.toVector).getOrElse(Vector.empty)
      new HTTPRouteRuleBuilder()
        // Said, where the serving route leaves it to the default: an empty rule is not written.
        .withMatches((if matches.isEmpty then Vector(prefix("/")) else matches)*)
        .build()
    }
    withRules(route, bare)

  private def withRules(route: HTTPRoute, rules: Vector[HTTPRouteRule]): HTTPRoute =
    new HTTPRouteBuilder(route)
      .withSpec(new HTTPRouteSpecBuilder(route.getSpec).withRules(rules*).build())
      .build()

  private val RouteGroup = "gateway.networking.k8s.io"

  private def prefix(path: String, method: Option[String] = None): HTTPRouteMatch =
    val matching = new HTTPRouteMatchBuilder()
      .withPath(new HTTPPathMatchBuilder().withType("PathPrefix").withValue(path).build())
      .build()
    method.fold(matching)(m => new HTTPRouteMatchBuilder(matching).withMethod(m).build())

  /**
   * `rule` with `HEAD` beside `GET`, held to the same limit: a `HEAD` runs the handler of the
   * `GET`, and would otherwise be let through at the service's own limit. The gateway counts each
   * method apart, so the two together may reach twice the limit. Another rule of the path that
   * names `HEAD` limits it itself.
   */
  private def counted(rule: EdgeRuleResource, all: Iterable[EdgeRuleResource]): EdgeRuleResource =
    val named = all.exists(r => r.path == rule.path && r.methods.contains("HEAD"))
    if rule.methods.contains("GET") && !named then rule.copy(methods = rule.methods :+ "HEAD")
    else rule

  /**
   * The service's route again for the requests one rule counts: the same hostnames, parents and
   * backends, each of its rules narrowed to the path and, when the rule names methods, to them.
   */
  private def route(
      resource: AnkkaService,
      spec: AnkkaServiceSpec,
      namespace: String,
      settings: Settings,
      name: String,
      rule: EdgeRuleResource,
      closes: Boolean,
      hold: Boolean
  ): HTTPRoute =
    val whole = Rendering.httpRoute(
      resource,
      spec,
      namespace,
      settings.baseDomain.getOrElse(""),
      HostnameRendering.rendered(spec, settings),
      HostnameRendering.parent(spec, settings)
    )
    val wanted =
      if rule.methods.isEmpty then Vector(prefix(rule.path))
      else rule.methods.distinct.sorted.toVector.map(m => prefix(rule.path, Some(m)))
    def narrowed(of: HTTPRouteRule): HTTPRouteRule =
      val headers = Option(of.getMatches)
        .map(_.asScala.toVector)
        .getOrElse(Vector.empty)
        .flatMap(m => Option(m.getHeaders).map(_.asScala.toVector).getOrElse(Vector.empty))
      val matches = wanted.map { m =>
        if headers.isEmpty then m
        else
          new HTTPRouteMatchBuilder(m)
            .withHeaders(headers.map(h => new HTTPHeaderMatchBuilder(h).build())*)
            .build()
      }
      new HTTPRouteRuleBuilder(of).withMatches(matches*).build()
    val labels = whole.getMetadata.getLabels.asScala.toMap ++
      Map(Labels.EdgeKey -> spec.serviceName, Labels.EdgeRuleKey -> "true")
    val built = withRules(
      new HTTPRouteBuilder(whole)
        .withMetadata(
          new ObjectMetaBuilder(whole.getMetadata).withName(name).withLabels(labels.asJava).build()
        )
        .build(),
      whole.getSpec.getRules.asScala.toVector.map(narrowed)
    )
    if closes && hold then withoutBackends(built) else built

  /** Who is let in under a closed path, then everyone else turned away. */
  private def closed(rule: EdgeRuleResource): Vector[AdmissionRule] =
    val id = Names.edgeRuleId(rule.path, Nil)
    // What is not a range was refused by the control plane; here it admits nobody.
    val admitted = rule.allowFrom.toVector.flatMap(AddressRanges.parse).distinct
    Option
      .when(admitted.nonEmpty)(
        AdmissionRule(s"admit-$id", allow = true, admitted, Some(rule.path))
      )
      .toVector :+
      AdmissionRule(s"close-$id", allow = false, AddressRanges.EveryAddress, Some(rule.path))

  /** One limit, for each address of either family, over the route of the same name. */
  private def limit(
      resource: AnkkaService,
      spec: AnkkaServiceSpec,
      namespace: String,
      route: String,
      limit: LimitResource
  ): GenericKubernetesResource =
    val unit = limit.per match
      case "second" => "Second"
      case "hour"   => "Hour"
      case _        => "Minute"
    val rules = AddressRanges.EveryAddress.map { range =>
      Map[String, AnyRef](
        "clientSelectors" -> List(
          Map[String, AnyRef](
            "sourceCIDR" -> Map("type" -> "Distinct", "value" -> range).asJava
          ).asJava
        ).asJava,
        "limit" -> Map[String, AnyRef](
          "requests" -> Integer.valueOf(limit.requests),
          "unit"     -> unit
        ).asJava
      ).asJava
    }
    policy(
      resource,
      spec,
      namespace,
      EdgeReconciler.BackendTrafficPolicy,
      route,
      Map[String, AnyRef](
        "targetRefs" -> List(
          Map("group" -> RouteGroup, "kind" -> "HTTPRoute", "name" -> route).asJava
        ).asJava,
        "rateLimit" -> Map[String, AnyRef](
          "local" -> Map[String, AnyRef]("rules" -> rules.asJava).asJava
        ).asJava
      )
    )

  private def policy(
      resource: AnkkaService,
      spec: AnkkaServiceSpec,
      namespace: String,
      kind: String,
      name: String,
      fields: Map[String, AnyRef],
      annotations: Map[String, String] = Map.empty
  ): GenericKubernetesResource =
    val meta = new ObjectMetaBuilder()
      .withName(name)
      .withNamespace(namespace)
      .withLabels(
        (Labels.merged(spec.projectId, spec.serviceName, spec.labels) +
          (Labels.EdgeKey -> spec.serviceName)).asJava
      )
      .withOwnerReferences(Labels.ownerReference(resource))
    new GenericKubernetesResourceBuilder()
      .withApiVersion(EdgeReconciler.ApiVersion)
      .withKind(kind)
      .withMetadata(
        (if annotations.isEmpty then meta else meta.withAnnotations(annotations.asJava)).build()
      )
      .withAdditionalProperties(Map[String, AnyRef]("spec" -> fields.asJava).asJava)
      .build()
