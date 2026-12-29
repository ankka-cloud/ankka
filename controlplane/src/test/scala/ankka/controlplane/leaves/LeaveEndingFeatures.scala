package ankka.controlplane.leaves

import ankka.auth.oidc.Oidc
import ankka.controlplane.api.*
import ankka.core.EntityId
import ankka.http.*
import ankka.testkit.AnkkaTestKit

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.time.Duration
import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.concurrent.duration.DurationInt
import scala.concurrent.{Await, Future}

/** `features/leaves/ending.feature`, over the control plane in this JVM (`LeavesHarness`). */
class LeaveEndingFeatures extends LeaveSteps("../features/leaves/ending.feature"):

  override protected lazy val ranElsewhere: Map[String, String] = Map(
    "the installation's bound for leaves that allow changes cannot be set longer than its bound on a leave" ->
      "LeaveSettingsSuite"
  )

  private val named = NamedServices(world)

  // ── a service with an authenticated route, beside the control plane ───────

  /** A route of a service of `acme`, holding a request in its handler while a case asks it to. */
  private object orders:
    @volatile var hold: Option[(CountDownLatch, CountDownLatch)] = None

  private final class Orders(people: Acl) extends HttpEndpoint("/orders"):
    val acl: Acl = people
    get("/") { () =>
      orders.hold.foreach { (entered, go) =>
        entered.countDown()
        go.await(30, TimeUnit.SECONDS): Unit
      }
      request.principal.map(_.subject).getOrElse("nobody")
    }

  private var kit: AnkkaTestKit  = null
  private var server: HttpServer = null
  private val http               = HttpClient.newHttpClient()

  override def beforeAll(): Unit =
    super.beforeAll()
    // It verifies as every service does: by the control plane's published keys, and on its own.
    val people = Oidc.authenticate(cp.identity.verifier(), "ankka")
    server = HttpServer
      .at("127.0.0.1", 0)(_ => Orders(people))
      .withMachines(
        MachineTokens.fetching(
          cp.machineSettings.issuer,
          URI(s"${cp.url}/.well-known/jwks.json"),
          None,
          cp.identity.clock
        )
      )
    kit = AnkkaTestKit.start(Seq.empty, Seq(server))
    named.start()

  override def afterAll(): Unit =
    named.stop()
    if kit != null then kit.stop()
    super.afterAll()

  override def beforeEach(context: BeforeEach): Unit =
    super.beforeEach(context)
    named.begin()
    named.is("core", id("instance"))

  private def orderRoute(): (Int, Option[String], String) =
    val (name, value) = kit.asCaller(Caller.Service(id("meetings"), "smith"))
    val port          = server.boundPort.getOrElse(fail("the service is not bound"))
    val response      = http.send(
      HttpRequest
        .newBuilder(URI(s"http://127.0.0.1:$port/orders"))
        .header("Authorization", s"Bearer $token")
        .header(name, value)
        .timeout(Duration.ofSeconds(40))
        .build(),
      HttpResponse.BodyHandlers.ofString()
    )
    (
      response.statusCode,
      Option(response.headers.firstValue("www-authenticate").orElse(null)),
      response.body
    )

  // ── ending ────────────────────────────────────────────────────────────────

  When("{string} ends the leave")((who: String) => ends(who))
  When("{string} asks for a token under the leave")((name: String) => asksForToken(name))
  Then("{string} is refused a token under the leave") { (name: String) =>
    asksForToken(name)
    assertEquals(answered._1, 409, answered._2)
  }
  Then("the refusal says that the leave was ended by the person") { () =>
    assertEquals(answered._1, 409)
    assert(answered._2.contains("the leave was ended by the person"), answered._2)
  }
  Then("a request to an authenticated route with the token is challenged") { () =>
    val (status, challenge, _) = orderRoute()
    assertEquals(status, 401)
    assert(challenge.exists(_.contains("Bearer")), challenge.toString)
  }

  private def asksForToken(name: String): Unit =
    answered = world.token(id(projectOf(name)), name, theLeave.id)

  // ── listing ───────────────────────────────────────────────────────────────

  private var listing = Vector.empty[LeaveView]

  When("{string} lists the leaves she/he has given") { (person: String) =>
    // The listing follows the leaves; it is read again until it shows the one that was given.
    listing =
      if leaves.exists(_._1 == person) then listed(person)(_ => true)
      else world.listed(id(person))
  }

  private def listed(person: String)(as: LeaveView => Boolean): Vector[LeaveView] =
    cp.eventually(s"$person is shown the leave so") {
      Some(world.listed(id(person))).filter(_.exists(l => l.id == theLeave.id && as(l)))
    }

  private def shownEnded(person: String, how: LeaveEnd): LeaveView =
    listed(person)(_.ended.exists(_.how == how)).find(_.id == theLeave.id).get

  Then(
    "{string} is shown the leave given to {string} of {string}, read only, with the reference {string}, when it was given and its bound"
  ) { (person: String, name: String, project: String, reference: String) =>
    assertEquals(listing, Vector(leaveOf(person)))
    val shown = listing.head
    assertEquals(
      (shown.service, shown.allows, shown.reference, shown.givenAt, shown.bound, shown.ended),
      (ServiceName(id(project), name), "read", reference, now, now.plus(world.settings.bound), None)
    )
  }
  Then("{string} is shown no leave")((_: String) => assertEquals(listing, Vector.empty))
  Then(
    "{string} ending the leave {string} gave is given the same answer as for a leave that never existed"
  ) { (person: String, giver: String) =>
    val hers  = world.end(id(person), leaveOf(giver).id)
    val never = world.end(id(person), "0" * 64)
    assertEquals(hers, never)
    assertEquals(hers._1, 404)
    world.tokenUnder(theLeave): Unit
  }
  Then("{string} is shown the leave as ended by the person") { (person: String) =>
    assertEquals(shownEnded(person, LeaveEnd.ByPerson).ended.map(_.at), Some(now))
  }
  Then("{string} is shown the leave as ended by the service, and when") { (person: String) =>
    assertEquals(
      listing.find(_.id == theLeave.id).flatMap(_.ended),
      Some(LeaveEnded(LeaveEnd.ByService, now))
    )
    assertEquals(leaveOf(person).id, theLeave.id)
  }

  // ── its bound ─────────────────────────────────────────────────────────────

  Given("the bound of the leave is {string} hours after it was given") { (hours: String) =>
    assertEquals(theLeave.bound, theLeave.givenAt.plus(Duration.ofHours(hours.toLong)))
  }
  When("{string} hours have passed since the leave was given") { (hours: String) =>
    world.clock.set(theLeave.givenAt.plus(Duration.ofHours(hours.toLong)))
  }
  Then("{string} is shown the leave as ended at its bound") { (person: String) =>
    assertEquals(shownEnded(person, LeaveEnd.AtBound).ended.map(_.at), Some(theLeave.bound))
    // And it is on the record, by its timer, though nobody asked after it.
    cp.eventually("the end is recorded") {
      held(theLeave.id).filter(_.state.contains(LeaveState.Ended))
    }: Unit
  }

  private def held(leave: String): Option[Leave] =
    try
      Some(
        cp.components
          .forEventSourcedEntity(EntityId(leave))
          .call(LeaveEntity.get)
          .invoke()
      )
    catch case e: ankka.core.CommandError if e.code == ankka.core.ErrorCode.NotFound => None

  // ── its service ───────────────────────────────────────────────────────────

  When("a member deletes the service {string}") { (name: String) =>
    listed("ada")(_ => true): Unit
    val gone =
      cp.send("DELETE", s"/services/${id(projectOf(name))}/$name", as = ownerOfService(name))
    assertEquals(gone._1 / 100, 2, gone._2)
  }
  When("a member applies a descriptor for {string} that does not declare that it acts for people") {
    (name: String) =>
      listed("ada")(_ => true): Unit
      service(name, projectOf(name), acts = false)
  }
  Then("{string} is shown the leave as ended with its service") { (person: String) =>
    shownEnded(person, LeaveEnd.WithService): Unit
  }
  Then("a service {string} applied again holds no leave") { (name: String) =>
    val before = theLeave
    world.advance(Duration.ofSeconds(1))
    service(name, projectOf(name), acts = true)
    val refused = world.token(id(projectOf(name)), name, before.id)
    assertEquals(refused._1, 409, refused._2)
    assert(refused._2.contains("ended with its service"), refused._2)
    // And it is given one as any service is, which the end of the first does not reach.
    granted(name, "ada", "meeting-48")
    world.advance(Duration.ofMinutes(2))
    Thread.sleep(1000)
    world.tokenUnder(theLeave): Unit
  }

  // ── a leave that allows changes (feature 074) ─────────────────────────────

  Then("{string} is shown the leave with the reference {string} as read only") {
    (person: String, reference: String) =>
      val shown = isListed(person, reference)(_ => true)
      assertEquals((shown.allows, shown.services), ("read", Vector.empty))
  }
  Then(
    "{string} is shown the leave with the reference {string} as allowing changes at the service {string} of the project {string}"
  ) { (person: String, reference: String, name: String, project: String) =>
    val shown = isListed(person, reference)(_ => true)
    assertEquals((shown.allows, shown.services), ("change", Vector(ServiceName(id(project), name))))
    val lines = ankka.cli.Output
      .leaves(world.listed(id(person)), ankka.cli.Format.Table)
      .linesIterator
      .toVector
    assert(
      lines.exists(l => l.contains("changes") && l.contains(s"$name of ${id(project)}")),
      lines.mkString("\n")
    )
  }
  Given(
    "the installation's bound on a leave is {string} hours and its bound on a leave that allows changes is {string} hour"
  ) { (hours: String, changing: String) =>
    world.settings = world.settings.copy(
      bound = Duration.ofHours(hours.toLong),
      changeBound = Duration.ofHours(changing.toLong)
    )
  }
  Given("the installation's bound on a leave that allows changes is {string} hour") {
    (hours: String) =>
      world.settings = world.settings.copy(changeBound = Duration.ofHours(hours.toLong))
  }
  When(
    "{string} asks for a leave that allows changes at {string} of {string} that lasts {string} hours"
  ) { (name: String, at: String, project: String, hours: String) =>
    askAs(name, changing("meeting-43", at -> project).copy(lasts = Some(hours.toLong * 3600)))
  }
  Given(
    "{string} has asked for a leave that allows changes at {string} of {string} and stated no length"
  ) { (name: String, at: String, project: String) =>
    asked(name, changing("meeting-43", at -> project))
  }
  Then("the refusal names the bound of {string} hour") { (hours: String) =>
    assertEquals(answered._1, 400)
    assert(
      answered._2.contains(s"a leave that allows changes lasts at most ${hours}h"),
      answered._2
    )
  }

  private def smith                      = Caller.Service(id("meetings"), "smith")
  private def sentTo(route: String): Int = named.send("core", route, token, smith)._1

  /** The token's life: one minute, by its own claims. */
  private def life: Duration =
    Duration.ofSeconds(claims.get("exp").asLong - claims.get("iat").asLong)

  Given("{string} has taken a token under the leave with the reference {string}") {
    (_: String, reference: String) =>
      takeToken(leaveFor(reference))
      // It opens the route now, so what is refused later is refused for its time.
      assertEquals(sentTo("POST /changes"), 200)
  }
  When("{string} minute has passed since the token was issued") { (minutes: String) =>
    assertEquals(life, Duration.ofMinutes(minutes.toLong))
    world.advance(life)
  }
  Then("a request to an authenticated route of {string} with the token is challenged") {
    (name: String) =>
      // Past what every service allows another's clock, which is on top of the token's own minute.
      world.advance(MachineTokens.Skew.plusSeconds(1))
      assertEquals(named.send(name, "GET /changes", token, smith)._1, 401)
  }
  When("{string} ends the leave with the reference {string}") { (who: String, reference: String) =>
    endsOne(who, leaveFor(reference))
  }
  Then(
    "within {string} seconds a request to a route of {string} marked as changing for a person with the token is challenged"
  ) { (seconds: String, name: String) =>
    val ended = now
    while named.send(name, "POST /changes", token, smith)._1 != 401 do
      world.advance(Duration.ofSeconds(5))
      assert(!now.isAfter(ended.plusSeconds(seconds.toLong)), s"served ${now} after $ended")
  }
  Then("no request with the token is served after that") { () =>
    Vector(1L, 60L, 3600L).foreach { later =>
      world.advance(Duration.ofSeconds(later))
      assertEquals((sentTo("POST /changes"), sentTo("GET /changes")), (401, 401))
    }
  }
  Then("{string} is shown the leave with the reference {string} as ended by the service") {
    (person: String, reference: String) =>
      isListed(person, reference)(_.ended.exists(_.how == LeaveEnd.ByService)): Unit
  }

  Given("an authenticated route {string} of {string}, which answers as a stream") {
    (route: String, name: String) => assert(named.declared(name, route).reads)
  }
  private var streaming: java.util.concurrent.CompletableFuture[(Int, String)] = null
  Given(
    "{string} is being answered a stream by {string} with a token under the leave with the reference {string}"
  ) { (_: String, route: String, reference: String) =>
    // The server ends a stream by its own clock, so the token is made as one with a few seconds
    // left would have been: by a clock that is behind by the rest of its minute.
    world.clock.set(java.time.Instant.now().minusSeconds(55))
    takeToken(leaveFor(reference))
    streaming = named.begun("core", route, token, smith)
    cp.eventually("the stream is being answered") {
      Option.when(named.ran.exists(_.route == route))(())
    }
    Thread.sleep(500)
    assert(!streaming.isDone, "the stream goes on while the token lives")
  }
  Then("the stream is ended") { () =>
    val expires     = claims.get("exp").asLong
    val (status, _) = streaming.get(30, TimeUnit.SECONDS)
    assertEquals(status, 200)
    val over = java.time.Instant.now()
    assert(over.getEpochSecond >= expires - 1, s"ended $over, before $expires")
    assert(over.isBefore(java.time.Instant.ofEpochSecond(expires + 10)), s"ended $over")
  }

  // ── beside the scenarios ──────────────────────────────────────────────────

  private def background(): Unit =
    project("meetings", "acme")
    service("smith", "meetings", acts = true)
    member("ada", "acme")
    granted("smith", "ada", "meeting-42")

  test("a request admitted before its leave ended is answered, and the next is refused") {
    given scala.concurrent.ExecutionContext = ankka.runtime.AnkkaExecutors.virtual
    background()
    takeToken(theLeave)
    val entered = CountDownLatch(1)
    val go      = CountDownLatch(1)
    orders.hold = Some((entered, go))
    val inHand = Future(orderRoute())
    try
      assert(
        entered.await(30, TimeUnit.SECONDS),
        s"the request reached the handler: ${inHand.value}"
      )
      ends("ada")
      // Past the token's five minutes and what a verifier allows another's clock.
      world.advance(Duration.ofMinutes(5).plus(MachineTokens.Skew).plusSeconds(1))
    finally
      orders.hold = None
      go.countDown()
    assertEquals(Await.result(inHand, 30.seconds)._1, 200)
    assertEquals(orderRoute()._1, 401)
    // The control plane holds the leaves, so it refuses at once and not at the token's end.
    granted("smith", "ada", "meeting-49")
    takeToken(theLeave)
    assertEquals(world.under(token, "GET", "/projects")._1, 200)
    ends("smith")
    assertEquals(world.under(token, "GET", "/projects")._1, 401)
  }

  test("ninety days after it ended, a leave and what was read under it are gone") {
    background()
    takeToken(theLeave)
    val leave = theLeave.id
    assertEquals(world.under(token, "GET", s"/projects/${id("meetings")}")._1, 200)
    ends("ada")
    listed("ada")(_.ended.isDefined): Unit
    val over = now
    world.clock.set(over.plus(Leave.KeptFor).minusSeconds(60))
    Thread.sleep(1500)
    assertEquals(cp.leaveReads.of(leave).map(_.answered), Vector(1L))
    assert(held(leave).isDefined)
    world.advance(Duration.ofMinutes(2))
    cp.eventually("the leave is gone")(Option.when(held(leave).isEmpty)(()))
    assertEquals(cp.leaveReads.of(leave), Vector.empty)
    assertEquals(world.listed(id("ada")), Vector.empty)
    assertEquals(world.end(id("ada"), leave)._1, 404)
  }
