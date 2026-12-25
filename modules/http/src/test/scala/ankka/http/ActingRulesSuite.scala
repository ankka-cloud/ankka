package ankka.http

import ankka.runtime.RotatingTls

import java.time.Instant

/** What a service acting for a person is refused, in what order and in what words (feature 073). */
class ActingRulesSuite extends munit.FunSuite:

  private val self   = RotatingTls.Identity("shop", "orders")
  private val reads  = RouteFacts("GET /orders", reads = true, refusesActing = false)
  private val writes = RouteFacts("POST /orders", reads = false, refusesActing = false)
  private val acme   = ActingStanding(Some("acme"))

  private def leave(allows: String = "read", organizations: Option[Vector[String]] = None) =
    VerifiedLeave(
      "ada",
      None,
      "https://auth.example.test",
      Acting("meetings", "smith", "leave-1", "meeting-42", allows),
      organizations,
      Instant.now().plusSeconds(300)
    )

  private def context(leave: Option[VerifiedLeave]) =
    SimpleRequestContext("GET", "/orders", QueryParams.empty, Vector.empty, None, leave = leave)

  /** An ACL that admits the person, by whichever token they are named with. */
  private val people = Acl.Authenticate { c =>
    AuthDecision.Allow(Principal("ada", acting = c.leave.map(_.acting)))
  }

  private def decided(
      leave: Option[VerifiedLeave],
      route: RouteFacts,
      standing: ActingStanding = acme,
      acl: Acl = people
  ): Either[Refusal, Option[Principal]] =
    Admitter(self, Grants.none, ActingSource.fixed(standing))
      .decide(acl, context(leave), None, route)
      .map(_.principal)

  private def refused(reason: String) = Left(Refusal.ActingForbidden(reason))

  test("a route that reads admits a service under a read-only leave, and says who acts") {
    val admitted = decided(Some(leave()), reads).toOption.flatten
    assertEquals(admitted.map(_.subject), Some("ada"))
    assertEquals(admitted.flatMap(_.acting), Some(leave().acting))
  }

  test("a route that refuses acting services refuses one, and admits the person's own token") {
    val route = reads.copy(refusesActing = true)
    assertEquals(
      decided(Some(leave()), route),
      refused("this route admits no service acting for a person")
    )
    assertEquals(decided(None, route).map(_.flatMap(_.acting)), Right(None))
  }

  test("a route that does not read is refused under a read-only leave, and open to the person") {
    assertEquals(decided(Some(leave()), writes), refused("the leave is read only"))
    assert(decided(None, writes).isRight)
  }

  test("an organization that refuses acting for people refuses a service, and not the person") {
    val standing = acme.copy(refused = true)
    assertEquals(
      decided(Some(leave()), reads, standing),
      refused("this organization refuses acting for people")
    )
    assert(decided(None, reads, standing).isRight)
  }

  test("a leave for named organizations opens a service of one of them, and no other") {
    val named = Some(leave(organizations = Some(Vector("acme", "globex"))))
    assert(decided(named, reads).isRight)
    assert(decided(named, reads, ActingStanding(Some("globex"))).isRight)
    val out = refused("the leave does not reach this organization")
    assertEquals(decided(named, reads, ActingStanding(Some("initech"))), out)
    assertEquals(decided(named, reads, ActingStanding()), out, "an organization nobody told it")
    assert(
      decided(named, reads, ActingStanding(everyOrganization = true)).isRight,
      "the control plane holds each organization to the leave itself"
    )
    assert(decided(Some(leave()), reads, ActingStanding()).isRight, "a leave that names none")
  }

  test("the first rule that refuses is the one that answers") {
    val worst    = leave(organizations = Some(Vector("globex")))
    val standing = acme.copy(refused = true)
    val route    = writes.copy(refusesActing = true)
    val inOrder  = Vector(
      decided(Some(worst), route, standing),
      decided(Some(worst), writes, standing),
      decided(Some(worst), reads, standing),
      decided(Some(worst), reads, acme)
    )
    assertEquals(
      inOrder,
      Vector(
        refused(ActingRules.RouteRefuses),
        refused(ActingRules.ReadOnly),
        refused(ActingRules.OrganizationRefuses),
        refused(ActingRules.OutOfReach)
      )
    )
  }

  test("a leave that allows what this service does not know opens nothing") {
    assert(decided(Some(leave(allows = "change")), reads).left.exists {
      case Refusal.ActingForbidden(reason) => reason.contains("'change'")
      case _                               => false
    })
  }

  test("a decision asked outside a route opens nothing to an acting service") {
    val admitter = Admitter(self, Grants.none)
    assertEquals(
      admitter.decide(people, context(Some(leave())), None).left.toOption,
      Some(Refusal.ActingForbidden(ActingRules.ReadOnly))
    )
  }

  test(
    "a refusal of an acting service is final, whatever else the acl admits, in whatever order"
  ) {
    val keys = Acl.Authenticate(_ => AuthDecision.Unauthenticated("""realm="keys", error="none""""))
    assertEquals(
      decided(Some(leave()), writes, acl = Acl.anyOf(people, keys)),
      refused("the leave is read only")
    )
    // Not admitted as the workload it is either: it asked in the person's name.
    val billing = Acl.allowCallers(Callers.service("shop", "billing"))
    val called  = Admitter(self, Grants.none, ActingSource.fixed(acme))
    val from    = context(Some(leave())).copy(caller = Caller.Service("shop", "billing"))
    Vector(Acl.anyOf(people, billing), Acl.anyOf(billing, people)).foreach { acl =>
      assertEquals(called.decide(acl, from, None, writes), refused("the leave is read only"))
    }
    // The same workload asking as itself, with no such token.
    val itself = from.copy(leave = None, headers = Vector.empty)
    assertEquals(
      called.decide(Acl.anyOf(billing, people), itself, None, writes).map(_.principal),
      Right(None)
    )
    val smith = from.copy(caller = Caller.Service("meetings", "smith"))
    assert(called.decide(billing, smith, None, reads).isLeft, "a leave opens nothing by workload")
  }

  test("a service a test says acts for a person is refused as finally as one with a token") {
    val billing = Acl.allowCallers(Callers.service("shop", "billing"))
    val people  = Acl.Authenticate(NoTokens)
    val from    = context(None).copy(
      caller = Caller.Service("shop", "billing"),
      localPrincipal = Some(Principal("ada", acting = Some(leave().acting)))
    )
    val admitter = Admitter(self, Grants.none, ActingSource.fixed(acme))
    Vector(Acl.anyOf(people, billing), Acl.anyOf(billing, people)).foreach { acl =>
      assertEquals(admitter.decide(acl, from, None, writes), refused("the leave is read only"))
    }
  }

  test("an authenticator that forgets to say who acts is held to the leave all the same") {
    val forgets =
      Acl.Authenticate(c => AuthDecision.Allow(Principal(c.leave.fold("ada")(_.subject))))
    // One that gives the person this service's own id for them is held to it too.
    val renames = Acl.Authenticate(_ => AuthDecision.Allow(Principal("customer-17")))
    assertEquals(
      decided(Some(leave()), writes, acl = renames),
      refused("the leave is read only")
    )
    assertEquals(
      decided(Some(leave()), writes, acl = forgets),
      refused("the leave is read only")
    )
    assertEquals(
      decided(Some(leave()), reads, acl = forgets).map(_.flatMap(_.acting)),
      Right(Some(leave().acting))
    )
  }

  /** Admits nobody by a token, and whoever a test names. */
  private object NoTokens extends TokenAuthenticator:
    def authorizationServers: Vector[String]         = Vector.empty
    def apply(context: RequestContext): AuthDecision = AuthDecision.Unauthenticated("none")

  // What a route's own declaration makes of the rules, read as the router reads it.
  private final class Orders extends HttpEndpoint("/orders"):
    val acl: Acl = Acl.AllowAll
    get("/")(() => "all")
    post("/")(() => "placed")
    sse("/feed")(() => org.apache.pekko.stream.scaladsl.Source.empty[String])
    socket("/live")((_: Socket) => ())
    onlyReading {
      post("/search")(() => "found")
      refusingActingServices {
        post("/mine")(() => "mine")
      }
      post("/count")(() => "3")
    }
    delete("/")(() => "gone")

  private final class Reads extends HttpEndpoint("/reads"):
    val acl: Acl                        = Acl.AllowAll
    override def onlyReads: Boolean     = true
    override def refusesActing: Boolean = true
    post("/search")(() => "found")

  private def factsOf(e: HttpEndpoint): Map[String, (Boolean, Boolean)] =
    val all = e.routes.map(Matched.Plain(_, Vector.empty)) ++
      e.streamRoutes.map(Matched.Streaming(_, Vector.empty)) ++
      e.socketRoutes.map(Matched.Socket(_, Vector.empty))
    all.map(_.facts(e)).map(f => f.name -> (f.reads, f.refusesActing)).toMap

  test("marks scope the routes declared in them, and end with their scope") {
    assertEquals(
      factsOf(Orders()),
      Map(
        "GET /orders/"        -> (true, false),
        "POST /orders/"       -> (false, false),
        "GET /orders/feed"    -> (true, false),
        "SOCKET /orders/live" -> (false, false),
        "POST /orders/search" -> (true, false),
        "POST /orders/mine"   -> (true, true),
        "POST /orders/count"  -> (true, false),
        "DELETE /orders/"     -> (false, false)
      )
    )
  }

  test("an endpoint may say either mark for every route it declares") {
    assertEquals(factsOf(Reads()), Map("POST /reads/search" -> (true, true)))
  }
