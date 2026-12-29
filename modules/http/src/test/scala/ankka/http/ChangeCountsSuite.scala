package ankka.http

import ankka.runtime.leaves.LeaveTotals
import ankka.sdk.ServiceRef
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.http.scaladsl.model.HttpMethods.{GET, POST}
import org.apache.pekko.http.scaladsl.model.headers.RawHeader
import org.apache.pekko.http.scaladsl.model.{HttpMethod, HttpRequest}

import java.time.{Clock, Duration, Instant, ZoneOffset}
import scala.concurrent.Await
import scala.concurrent.duration.DurationInt

/** What a service counts of the changes it is asked for under a leave (feature 074, R10). */
class ChangeCountsSuite extends munit.FunSuite:

  private given system: ActorSystem[Nothing] = ActorSystem(
    Behaviors.empty,
    "change-counts-suite",
    com.typesafe.config.ConfigFactory
      .parseString("pekko.actor.provider = local")
      .withFallback(com.typesafe.config.ConfigFactory.load())
  )

  private given scala.concurrent.ExecutionContext = system.executionContext

  override def afterAll(): Unit =
    system.terminate()
    Await.ready(system.whenTerminated, 10.seconds): Unit

  private final class Moving extends Clock:
    @volatile var at: Instant                            = Instant.parse("2026-12-27T10:00:00Z")
    def instant(): Instant                               = at
    def getZone                                          = ZoneOffset.UTC
    override def withZone(zone: java.time.ZoneId): Clock = this

  private val marked  = RouteFacts("POST /changes", false, false, changesForPerson = true)
  private val changes = Acting(
    "meetings",
    "smith",
    "l1",
    "meeting-43",
    allows = "change",
    services = Vector(ServiceRef("shop", "core"))
  )

  /** What a report hands over, taken or not. */
  private def told(counts: ChangeCounts, taken: Boolean = true): Vector[LeaveTotals] =
    var seen = Vector.empty[LeaveTotals]
    counts.report { totals =>
      seen = totals
      taken
    }
    seen

  private def numbers(totals: Vector[LeaveTotals]) =
    totals.map(t => (t.leave, t.answered, t.refused)).sorted

  // ── the counts ────────────────────────────────────────────────────────────

  test("totals only grow, with the first request and the last") {
    val clock  = Moving()
    val counts = ChangeCounts(clock)
    val began  = clock.at
    counts.answered(Some(changes), marked, Some(true))
    clock.at = clock.at.plusSeconds(5)
    counts.answered(Some(changes), marked, Some(false))
    counts.refusedByRules(Some(changes))
    val first = told(counts)
    assertEquals(numbers(first), Vector(("l1", 1L, 2L)))
    assertEquals(first.map(t => (t.first, t.last)), Vector((began, clock.at)))
    counts.answered(Some(changes), marked, Some(true))
    assertEquals(numbers(told(counts)), Vector(("l1", 2L, 2L)))
  }

  test("nothing is reported when nothing moved, and a report not taken is made again whole") {
    val counts = ChangeCounts()
    assertEquals(told(counts), Vector.empty)
    counts.answered(Some(changes), marked, Some(true))
    assertEquals(numbers(told(counts, taken = false)), Vector(("l1", 1L, 0L)))
    assertEquals(numbers(told(counts)), Vector(("l1", 1L, 0L)))
    assertEquals(told(counts), Vector.empty)
  }

  test("a change counted while a report is on its way is in the next one") {
    val counts = ChangeCounts()
    counts.answered(Some(changes), marked, Some(true))
    counts.report { _ =>
      counts.answered(Some(changes), marked, Some(true))
      true
    }
    assertEquals(numbers(told(counts)), Vector(("l1", 2L, 0L)))
  }

  test("a leave is forgotten ten minutes after its last request, and only once it was reported") {
    val clock  = Moving()
    val counts = ChangeCounts(clock)
    counts.answered(Some(changes), marked, Some(true))
    clock.at = clock.at.plus(Duration.ofMinutes(11))
    told(counts, taken = false): Unit
    assertEquals(counts.leaves, Set("l1"))
    told(counts): Unit
    assertEquals(counts.leaves, Set.empty)
  }

  test("a leave used again after it was forgotten is counted in another run") {
    val clock  = Moving()
    val counts = ChangeCounts(clock)
    (1 to 3).foreach(_ => counts.answered(Some(changes), marked, Some(true)))
    val before = told(counts)
    clock.at = clock.at.plus(Duration.ofMinutes(11))
    // Another leave's request is what the next report is made for; the first is forgotten in it.
    counts.answered(Some(changes.copy(leave = "l2")), marked, Some(true))
    val other = told(counts)
    counts.answered(Some(changes), marked, Some(true))
    counts.answered(Some(changes.copy(leave = "l2")), marked, Some(true))
    val after = told(counts)
    assertEquals(numbers(after), Vector(("l1", 1L, 0L), ("l2", 2L, 0L)))
    def run(of: Vector[LeaveTotals], leave: String) = of.find(_.leave == leave).map(_.run)
    assertNotEquals(run(after, "l1"), run(before, "l1"))
    // One that was not forgotten goes on in its own, or it would be counted twice.
    assertEquals(run(after, "l2"), run(other, "l2"))
  }

  test("only a leave that allows changes is counted, and only at a route marked so") {
    val counts = ChangeCounts()
    val reads  = Acting("meetings", "smith", "l0", "meeting-42")
    counts.refusedByRules(Some(reads))
    counts.refusedByRules(None)
    counts.answered(Some(reads), marked, Some(true))
    counts.answered(None, marked, Some(true))
    counts.answered(Some(changes), RouteFacts("GET /changes", true, false), Some(true))
    counts.answered(Some(changes), marked, None)
    assertEquals(told(counts), Vector.empty)
  }

  test("where there is nobody to tell nothing is counted, and it is said") {
    var said   = 0
    val counts = ChangeCounts(uncounted = Some(() => said += 1))
    counts.answered(Some(changes), marked, Some(true))
    counts.refusedByRules(Some(Acting("meetings", "smith", "l0", "meeting-42")))
    assertEquals((said, counts.leaves), (1, Set.empty[String]))
  }

  // ── at a server ───────────────────────────────────────────────────────────

  private val issuer = "https://api.example.test"
  private val signer = MachineTokenSigner()

  private def fails(why: Throwable): String = throw why

  private final class Changes extends HttpEndpoint("/changes"):
    val acl: Acl =
      Acl.Authenticate(c => AuthDecision.Allow(Principal("ada", acting = c.leave.map(_.acting))))
    private val nobody = Acl.Authenticate(_ => AuthDecision.Forbidden("not an operator"))
    private val token  = Acl.Authenticate(_ => AuthDecision.Unauthenticated("realm=\"c\""))
    changingForPerson {
      post("/made")(() => "made")
      get("/made")(() => "what was made")
      get("/gone")(() => fails(HttpProblem.notFound("no such change")))
      post("/missing")(() => fails(HttpProblem.notFound("no such change")))
      post("/clash")(() => fails(HttpProblem(409, "already changed")))
      post("/malformed")(() => fails(HttpProblem(400, "not a change")))
      post("/broken")(() => fails(IllegalStateException("broken")))
      postStream("/streamed")((body: StreamedBody) => body.body.readAllBytes().length.toString)
      withAcl(nobody)(post("/operators")(() => "made"))
      withAcl(token)(post("/other-issuer")(() => "made"))
      withAcl(Acl.AllowAll)(post("/open")(() => "made"))
    }
    get("/")(() => "read")
    post("/settings")(() => "set")

  private def counted(allows: String, services: Vector[String])(
      requests: (HttpMethod, String, Int)*
  ): Vector[(String, Long, Long)] =
    val counts = ChangeCounts()
    val router = Router(
      Vector(new Changes),
      5.seconds,
      CallerSource(
        None,
        Some(MachineTokens.withKeys(issuer, Map(signer.kid -> signer.publicKey))),
        true
      ),
      acting = ActingSource.fixed(ActingStanding(self = Some(ServiceRef("shop", "core")))),
      changes = Some(counts)
    )
    val token = signer.sign(
      signer.leaveClaims(
        issuer,
        leave = Some(
          MachineTokenSigner
            .leave(allows = allows, services = Option.when(services.nonEmpty)(services))
        )
      )
    )
    requests.foreach { (method, path, status) =>
      val request = HttpRequest(method, s"/changes$path")
        .withHeaders(RawHeader("Authorization", s"Bearer $token"))
      val answer = Await.result(router.handle(request), 10.seconds)
      assertEquals(answer.status.intValue, status, s"${method.value} $path")
      answer.discardEntityBytes(): Unit
    }
    numbers(told(counts))

  private val core = Vector("shop/core")

  test("a marked route's answers are counted by what they were, and its faults not at all") {
    assertEquals(
      counted("change", core)(
        (POST, "/made", 200),
        (POST, "/made", 200),
        (POST, "/streamed", 200),
        (POST, "/missing", 404),
        (POST, "/clash", 409),
        (POST, "/malformed", 400),
        (POST, "/broken", 500)
      ),
      Vector(("leave-1", 3L, 2L))
    )
  }

  test("a marked route whose acl refuses the person is counted as refused") {
    assertEquals(
      counted("change", core)((POST, "/operators", 403), (POST, "/other-issuer", 401)),
      Vector(("leave-1", 0L, 2L))
    )
  }

  test("a refusal by the leave's rules is counted, whatever the route") {
    assertEquals(
      counted("change", core)((POST, "/settings", 403), (GET, "", 200)),
      Vector(("leave-1", 0L, 1L))
    )
    // Even where it is not named, which is where its count is dropped by the control plane.
    assertEquals(
      counted("change", Vector("shop/orders"))((POST, "/made", 403)),
      Vector(("leave-1", 0L, 1L))
    )
  }

  test("a GET among routes marked as changing for a person is a read, and counts nothing") {
    assertEquals(counted("change", core)((GET, "/made", 200), (GET, "/gone", 404)), Vector.empty)
    assertEquals(
      counted("change", core)((GET, "/made", 200), (POST, "/made", 200)),
      Vector(("leave-1", 1L, 0L))
    )
  }

  test("a read, a read-only leave and a route that asks nobody who they are count nothing") {
    assertEquals(counted("change", core)((GET, "", 200), (POST, "/open", 200)), Vector.empty)
    assertEquals(counted("read", Vector.empty)((GET, "", 200), (POST, "/made", 403)), Vector.empty)
  }
