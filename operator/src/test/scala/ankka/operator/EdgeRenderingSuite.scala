package ankka.operator

import ankka.crd.{
  AnkkaSerialization,
  AnkkaService,
  AnkkaServiceSpec,
  EdgeResource,
  EdgeRuleResource,
  LimitResource
}
import io.fabric8.kubernetes.api.model.gatewayapi.v1.HTTPRoute
import io.fabric8.kubernetes.api.model.{GenericKubernetesResource, ObjectMetaBuilder}

import scala.jdk.CollectionConverters.*

/** What a service's protection becomes at the gateway, and in what order it is written (070). */
final class EdgeRenderingSuite extends munit.FunSuite:

  private val settings = Settings.default.copy(baseDomain = Some("example.test"))
  private val denying  =
    settings.copy(edge = EdgeAddresses.none.copy(denied = Vector("198.51.100.0/24")))

  private val base = AnkkaServiceSpec(
    projectId = "checkout",
    serviceName = "shop",
    image = "shop:1",
    port = Some(9000),
    exposed = true
  )

  private def minute(n: Int) = Some(LimitResource(n, "minute"))
  private val login          = EdgeRuleResource("/login", List("POST"), minute(10))
  private val admin          = EdgeRuleResource("/admin", allowFrom = List("203.0.113.0/24"))
  private def stating(limit: Option[LimitResource], rules: EdgeRuleResource*) =
    base.copy(edge = Some(EdgeResource(limit, rules.toList)))

  private def resource(spec: AnkkaServiceSpec): AnkkaService =
    val r = new AnkkaService
    r.setMetadata(
      new ObjectMetaBuilder().withNamespace("ankka-checkout").withName("shop").withUid("u1").build()
    )
    r.setSpec(spec)
    r

  private def plan(
      spec: AnkkaServiceSpec,
      view: EdgeView = EdgeView.none,
      settings: Settings = settings
  ): EdgeRendering.Plan =
    EdgeRendering.plan(resource(spec), spec, "ankka-checkout", settings, view)

  private def actions(spec: AnkkaServiceSpec, view: EdgeView = EdgeView.none): Vector[Action] =
    Rendering
      .render(resource(spec), settings, ProvisioningPlan.Ready(recovered = false), edgeView = view)
      .fold(p => fail(p.mkString("; ")), identity)

  private val mapper                             = AnkkaSerialization.mapper()
  private def json(value: AnyRef)                = mapper.readTree(mapper.writeValueAsString(value))
  private def spec(p: GenericKubernetesResource) = json(p).path("spec")

  private def limits(p: GenericKubernetesResource): Vector[(String, String, Int, String)] =
    spec(p).path("rateLimit").path("local").path("rules").asScala.toVector.map { r =>
      val source = r.path("clientSelectors").path(0).path("sourceCIDR")
      (
        source.path("type").asText,
        source.path("value").asText,
        r.path("limit").path("requests").asInt,
        r.path("limit").path("unit").asText
      )
    }

  private def each(n: Int, unit: String = "Minute") =
    Vector(("Distinct", "0.0.0.0/0", n, unit), ("Distinct", "::/0", n, unit))

  private def named(p: EdgeRendering.Plan, kind: String, name: String) =
    p.policies
      .find(x => x.getKind == kind && x.getMetadata.getName == name)
      .getOrElse(fail(s"no $kind $name in ${p.wantedPolicies}"))

  private val Btp = EdgeReconciler.BackendTrafficPolicy
  private val Sp  = EdgeReconciler.SecurityPolicy

  private def matches(route: HTTPRoute) =
    route.getSpec.getRules.asScala.toVector
      .flatMap(r => Option(r.getMatches).map(_.asScala.toVector).getOrElse(Vector.empty))
      .map(m => (m.getPath.getType, m.getPath.getValue, Option(m.getMethod)))

  // ── a service's limits ────────────────────────────────────────────────────

  test("a service's limit is a policy on its own route, for each address of either family") {
    val p = plan(stating(minute(300)))
    assertEquals(p.wantedPolicies, Set(PolicyRef(Btp, "shop")))
    assertEquals(p.routes, Vector.empty)
    val policy = named(p, Btp, "shop")
    assertEquals(limits(policy), each(300))
    val target = spec(policy).path("targetRefs").path(0)
    assertEquals((target.path("kind").asText, target.path("name").asText), ("HTTPRoute", "shop"))
    assertEquals(policy.getMetadata.getOwnerReferences.get(0).getUid, "u1")
    assertEquals(policy.getMetadata.getLabels.get(Labels.EdgeKey), "shop")
  }

  test("each period is the gateway's unit") {
    for (per, unit) <- Vector("second" -> "Second", "minute" -> "Minute", "hour" -> "Hour") do
      val p = plan(stating(Some(LimitResource(7, per))))
      assertEquals(limits(named(p, Btp, "shop")), each(7, unit))
  }

  test("a path rule's limit is a route for the path, counted by a policy of its own") {
    val p    = plan(stating(None, login))
    val name = Names.edgeRoute("shop", Names.edgeRuleId("/login", Vector("POST")))
    assertEquals(p.wantedPolicies, Set(PolicyRef(Btp, name)))
    assertEquals(limits(named(p, Btp, name)), each(10))
    val route = p.routes.head
    assertEquals(route.getMetadata.getName, name)
    assertEquals(matches(route), Vector(("PathPrefix", "/login", Some("POST"))))
    val own = Rendering.httpRoute(resource(base), base, "ankka-checkout", "example.test")
    assertEquals(route.getSpec.getHostnames, own.getSpec.getHostnames)
    assertEquals(route.getSpec.getParentRefs, own.getSpec.getParentRefs)
    assertEquals(
      route.getSpec.getRules.get(0).getBackendRefs,
      own.getSpec.getRules.get(0).getBackendRefs
    )
  }

  test("a rule of two methods is one route with a match for each, whatever order it lists them") {
    val a = plan(stating(None, login.copy(methods = List("PUT", "POST")))).routes
    val b = plan(stating(None, login.copy(methods = List("POST", "PUT")))).routes
    assertEquals(a, b)
    assertEquals(
      matches(a.head),
      Vector(("PathPrefix", "/login", Some("POST")), ("PathPrefix", "/login", Some("PUT")))
    )
  }

  test("a limit on GET holds HEAD to it too, unless another rule of the path names HEAD") {
    val gets = login.copy(methods = List("GET"))
    val both = plan(stating(None, gets)).routes
    assertEquals(
      matches(both.head),
      Vector(("PathPrefix", "/login", Some("GET")), ("PathPrefix", "/login", Some("HEAD")))
    )
    // Under the name the rule had before, so an installed service's route is changed in place.
    assertEquals(
      both.map(_.getMetadata.getName),
      Vector(Names.edgeRoute("shop", Names.edgeRuleId("/login", List("GET"))))
    )
    val apart = plan(stating(None, gets, login.copy(methods = List("HEAD")))).routes
    assertEquals(apart.map(matches(_).size), Vector(1, 1))
    val other = plan(stating(None, gets, EdgeRuleResource("/x", List("HEAD"), minute(5)))).routes
    assertEquals(other.map(matches(_).size).sorted, Vector(1, 2))
  }

  test("a limit on / for every method is the service's route's, where a second would never count") {
    val p = plan(stating(minute(300), EdgeRuleResource("/", rateLimit = minute(5))))
    assertEquals(p.routes, Vector.empty)
    assertEquals(limits(named(p, Btp, "shop")), each(5))
    // For one method it is more specific than the service's route, and has its own.
    val posts = plan(stating(minute(300), EdgeRuleResource("/", List("POST"), minute(5))))
    assertEquals(posts.routes.size, 1)
    assertEquals(limits(named(posts, Btp, "shop")), each(300))
  }

  test("a service of both protocols has its path rules for both, gRPC to its own port") {
    val both  = stating(None, login).copy(grpcPort = Some(9001))
    val rules = plan(both).routes.head.getSpec.getRules.asScala.toVector
    assertEquals(rules.map(_.getBackendRefs.get(0).getPort.intValue), Vector(9001, 9000))
    assertEquals(
      rules.map(r => Option(r.getMatches.get(0).getHeaders).fold(0)(_.size)),
      Vector(1, 0)
    )
    assertEquals(rules.head.getMatches.get(0).getPath.getValue, "/login")
    assertEquals(rules.head.getTimeouts.getRequest, "0s")
    val grpcOnly = plan(both.copy(port = None)).routes.head.getSpec.getRules
    assertEquals(grpcOnly.size, 1)
  }

  test("a path rule holds at the service's custom hostnames") {
    val spec  = stating(None, login).copy(customHostnames = List("app.example.com"))
    val with_ = settings.copy(hostnameIssuer = Some("ankka-ca"))
    val route = plan(spec, settings = with_).routes.head
    assert(route.getSpec.getHostnames.contains("app.example.com"))
    assertEquals(
      route.getSpec.getParentRefs.asScala.map(_.getKind).toSet,
      Set("Gateway", "ListenerSet")
    )
  }

  // ── a closed path ─────────────────────────────────────────────────────────

  private def authorization(p: EdgeRendering.Plan) =
    spec(named(p, Sp, "shop-edge")).path("authorization")

  private def rules(p: EdgeRendering.Plan): Vector[(String, String, Vector[String])] =
    authorization(p).path("rules").asScala.toVector.map { r =>
      (
        r.path("action").asText,
        r.path("operation").path("path").path("value").asText,
        r.path("principal").path("clientCIDRs").asScala.toVector.map(_.asText)
      )
    }

  private val everyone = Vector("0.0.0.0/0", "::/0")

  test("a closed path admits its ranges and then nobody, after the installation's denied ranges") {
    val p = plan(stating(None, admin), settings = denying)
    assertEquals(authorization(p).path("defaultAction").asText, "Allow")
    assertEquals(
      rules(p),
      Vector(
        ("Deny", "", Vector("198.51.100.0/24")),
        ("Allow", "/admin", Vector("203.0.113.0/24")),
        ("Deny", "/admin", everyone)
      )
    )
    val target = spec(named(p, Sp, "shop-edge")).path("targetSelectors").path(0)
    assertEquals(target.path("matchLabels").path(Labels.EdgeKey).asText, "shop")
  }

  test("the longest closed path is decided first, whatever order the rules are in") {
    val deep  = EdgeRuleResource("/admin/reports", allowFrom = List("2001:db8::1"))
    val whole = EdgeRuleResource("/", allowFrom = List("192.0.2.0/24"))
    val p     = plan(stating(None, whole, admin, deep))
    assertEquals(rules(p).map(_._2).distinct, Vector("/admin/reports", "/admin", "/"))
    assertEquals(rules(p).head._3, Vector("2001:db8::1/128"), "an address is the range of itself")
    assertEquals(p.policies, plan(stating(None, deep, admin, whole)).policies)
  }

  test("what is not a range admits nobody: the path stays closed") {
    val p = plan(stating(None, admin.copy(allowFrom = List("office"))))
    assertEquals(rules(p), Vector(("Deny", "/admin", everyone)))
  }

  test("methods narrow a limit and never what is closed") {
    val rule = EdgeRuleResource("/admin", List("POST"), minute(5), List("203.0.113.0/24"))
    val p    = plan(stating(None, rule))
    assertEquals(matches(p.routes.head), Vector(("PathPrefix", "/admin", Some("POST"))))
    assertEquals(rules(p).map(_._1), Vector("Allow", "Deny"))
    assert(!authorization(p).toString.contains("methods"), authorization(p).toString)
  }

  test("every route of a service that closes a path carries the label its authorization goes by") {
    val routes = actions(stating(None, login, admin)).collect { case Action.EnsureHttpRoute(r) =>
      r
    }
    assertEquals(routes.size, 2)
    for r <- routes do assertEquals(r.getMetadata.getLabels.get(Labels.EdgeKey), "shop")
    // And no other does: a service's own route is as it always was.
    val limited = actions(stating(minute(5))).collect { case Action.EnsureHttpRoute(r) => r }
    assertEquals(limited.map(_.getMetadata.getLabels.containsKey(Labels.EdgeKey)), Vector(false))
  }

  // ── held until accepted ───────────────────────────────────────────────────

  private def digestOf(of: AnkkaServiceSpec): Option[String] =
    Option(
      named(plan(of), Sp, "shop-edge").getMetadata.getAnnotations.get(Labels.EdgeDigestKey)
    )

  private def policyAt(generation: Long, observed: Long, accepted: Boolean = true) =
    PolicyView(
      generation,
      Vector(PolicyView.Verdict(accepted, observed, "Invalid", "why")),
      digestOf(stating(None, admin))
    )

  private def closing(view: PolicyView, serving: Boolean = false) =
    EdgeView(serving, Map(PolicyRef(Sp, "shop-edge") -> view))

  private def backends(view: EdgeView, of: AnkkaServiceSpec = stating(None, login, admin)) =
    actions(of, view)
      .collect { case Action.EnsureHttpRoute(r) => r }
      .flatMap(_.getSpec.getRules.asScala)
      .map(r => Option(r.getBackendRefs).fold(0)(_.size))

  test("a service that closes a path serves nothing until the gateway has accepted that") {
    for (what, view) <- Vector(
        "nothing made yet"             -> EdgeView.none,
        "no word yet"                  -> closing(PolicyView(1, Vector.empty)),
        "accepted as it was, not is"   -> closing(policyAt(generation = 2, observed = 1)),
        "refused"                      -> closing(policyAt(1, 1, accepted = false)),
        "accepted at one place of two" -> closing(
          PolicyView(1, Vector(PolicyView.Verdict(true, 1), PolicyView.Verdict(false, 1)))
        )
      )
    do assertEquals(backends(view), Vector(0, 0), what)
    assertEquals(backends(closing(policyAt(2, 2))), Vector(1, 1), "accepted as it stands")
  }

  test("an acceptance of ranges this pass is replacing does not let the service serve") {
    val narrowed = stating(None, admin.copy(allowFrom = List("203.0.113.9")))
    assertNotEquals(digestOf(narrowed), digestOf(stating(None, admin)))
    assertEquals(backends(closing(policyAt(1, 1)), narrowed), Vector(0))
    // What is said of a limit is no reason to wait: the authorization is the one it was.
    assertEquals(backends(closing(policyAt(1, 1)), stating(minute(5), admin)), Vector(1))
  }

  test("a held route says what it would match, and has nothing to send it to") {
    val held = actions(stating(None, admin)).collectFirst { case Action.EnsureHttpRoute(r) =>
      r
    }.get
    assertEquals(matches(held), Vector(("PathPrefix", "/", None)))
  }

  test("a service that already serves goes on serving, whatever the gateway says") {
    for view <- Vector(
        closing(policyAt(1, 1, accepted = false), serving = true),
        EdgeView(serving = true)
      )
    do assertEquals(backends(view), Vector(1, 1))
  }

  test("a service with no closed path is never held") {
    assertEquals(backends(EdgeView.none, stating(minute(5), login)), Vector(1, 1))
  }

  // ── the order ─────────────────────────────────────────────────────────────

  private def at(actions: Vector[Action])(p: PartialFunction[Action, Boolean]): Vector[Int] =
    actions.zipWithIndex.collect { case (a, i) if p.lift(a).contains(true) => i }

  test("every policy is written before every route") {
    val all      = actions(stating(minute(300), login, admin))
    val policies = at(all) { case _: Action.EnsureEdgePolicy => true }
    val routes   = at(all) { case _: Action.EnsureHttpRoute => true }
    assertEquals((policies.size, routes.size), (3, 2))
    assert(policies.max < routes.min, s"$policies $routes")
    all(policies.head) match
      case Action.EnsureEdgePolicy(p) => assertEquals(p.getKind, Sp, "the authorization first")
      case other                      => fail(s"$other")
  }

  private val leftover = EdgeView(
    serving = true,
    policies = Map(
      PolicyRef(Sp, "shop-edge")      -> policyAt(1, 1),
      PolicyRef(Btp, "shop")          -> policyAt(1, 1),
      PolicyRef(Btp, "shop-edge-old") -> policyAt(1, 1)
    ),
    routes = Map("shop-edge-old" -> RouteView(None, None))
  )

  test("what is no longer stated goes: every route before every policy") {
    for gone <- Vector(base, stating(None, admin).copy(exposed = false)) do
      val all    = actions(gone, leftover)
      val routes = at(all) {
        case _: Action.PruneEdgeRoutes            => true
        case Action.RemoveHttpRoute(_, "shop", _) => true
      }
      val policies = at(all) { case _: Action.PruneEdgePolicies => true }
      assertEquals(policies.size, 1)
      assert(routes.nonEmpty && routes.max < policies.min, s"$routes $policies")
      all(policies.head) match
        case Action.PruneEdgePolicies(_, _, uid, keep) =>
          assertEquals((uid, keep), ("u1", Set.empty[PolicyRef]))
        case other => fail(s"$other")
  }

  test("what is still stated is kept when something else goes") {
    val all  = actions(stating(minute(300)), leftover)
    val kept = all.collectFirst { case Action.PruneEdgePolicies(_, _, _, keep) => keep }
    assertEquals(kept, Some(Set(PolicyRef(Btp, "shop"))))
  }

  test("a service that is not exposed, or on an operator with no base domain, has none of it") {
    val stated = stating(minute(300), login, admin)
    for p <- Vector(
        plan(stated.copy(exposed = false)),
        plan(stated, settings = Settings.default),
        plan(stated.copy(port = None))
      )
    do assertEquals((p.policies, p.routes, p.held), (Vector.empty, Vector.empty, false))
  }

  test("a service that states no protection renders what it always rendered") {
    val before = actions(base)
    assert(
      !before.exists {
        case _: Action.EnsureEdgePolicy | _: Action.PruneEdgePolicies | _: Action.PruneEdgeRoutes =>
          true
        case _ => false
      }
    )
  }

  test("a policy nobody reported is found and taken away once its service states none") {
    // The pass that wrote it failed before its status was written, or the operator was restarted.
    val ref                                              = ServiceRef("ankka-checkout", "shop")
    val memory                                           = EdgeMemory()
    var reads                                            = 0
    var there                                            = leftover
    def look(states: Boolean, reported: Boolean = false) =
      memory.look(ref, states, reported) { reads += 1; there }
    val found = look(states = false)
    assert(actions(base, found).exists(_.isInstanceOf[Action.PruneEdgePolicies]))
    there = EdgeView(serving = true)
    look(states = false): Unit
    assertEquals(reads, 2)
    // Known to have none now, so it is not asked about again until it states some.
    assertEquals(look(states = false), EdgeView.none)
    assertEquals(reads, 2)
    look(states = true): Unit
    there = leftover
    assertEquals(look(states = false), leftover, "written by the pass before, and never reported")
    assertEquals(reads, 4)
    look(states = false, reported = true): Unit
    assertEquals(reads, 5)
  }

  // ── the word that is reported ─────────────────────────────────────────────

  private val sp       = PolicyRef(Sp, "shop-edge")
  private val btp      = PolicyRef(Btp, "shop")
  private val accepted = RouteView(Some((true, "Accepted")), Some((true, "ResolvedRefs")))

  private def word(
      policies: Map[PolicyRef, PolicyView],
      routes: Map[String, RouteView] = Map("r" -> accepted)
  ) = EdgeStatus.decide(Set(sp, btp), Set("r"), EdgeView(true, policies, routes))

  test("protection is accepted only when the gateway accepted all of it as it now stands") {
    val both = Map(sp -> policyAt(2, 2), btp -> policyAt(1, 1))
    assertEquals(word(both), Some("accepted"))
    assertEquals(word(both - btp), Some("pending"), "one is not there")
    assertEquals(word(both + (btp -> PolicyView(1, Vector.empty))), Some("pending"), "no word")
    assertEquals(word(both + (sp -> policyAt(3, 2))), Some("pending"), "a word on an earlier one")
    assertEquals(word(both, Map.empty), Some("pending"), "a path rule's route is not there")
    assertEquals(word(both, Map("r" -> RouteView(None, None))), Some("pending"))
    assertEquals(
      word(both, Map("r" -> accepted.copy(resolvedRefs = Some((false, "BackendNotFound"))))),
      Some("rejected: BackendNotFound")
    )
  }

  test("a refusal is reported with the gateway's reason, unless it was of an earlier one") {
    val refused = Map(sp -> policyAt(2, 2, accepted = false), btp -> policyAt(1, 1))
    assertEquals(word(refused), Some("rejected: Invalid: why"))
    assertEquals(word(refused + (sp -> policyAt(3, 2, accepted = false))), Some("pending"))
  }

  test("a service that wants nothing of the gateway has nothing reported") {
    assertEquals(EdgeStatus.decide(Set.empty, Set.empty, leftover), None)
  }
