package ankka.runtime.leaves

import ankka.core.{CommandError, ErrorCode}
import ankka.runtime.{ControlPlaneHttp, LocalCallerToken, ServiceIdentity, StepScope}
import ankka.sdk.*
import com.typesafe.config.ConfigFactory
import munit.FunSuite

import java.time.{Clock, Duration, Instant, ZoneOffset}
import scala.collection.mutable
import scala.concurrent.duration.DurationInt

/** `leaves` as a component calls it, against the desk (feature 073). */
final class ControlPlaneLeavesSuite extends FunSuite:

  private final class Moving extends Clock:
    @volatile var at: Instant                            = Instant.parse("2026-12-24T10:00:00Z")
    def instant(): Instant                               = at
    def getZone                                          = ZoneOffset.UTC
    override def withZone(zone: java.time.ZoneId): Clock = this

  /** Another service, which records what it is sent. */
  private final class Recording extends ServiceClients:
    val sent = mutable.ArrayBuffer.empty[(String, String, Seq[(String, String)])]
    def apply(name: String): ServiceClient                  = apply("meetings", name)
    def apply(project: String, name: String): ServiceClient = new ServiceClient:
      def target = s"$project/$name"
      def request(
          method: String,
          path: String,
          body: Option[Array[Byte]],
          contentType: Option[String],
          headers: Seq[(String, String)]
      ): ServiceResponse =
        sent += ((target, s"$method $path", headers))
        ServiceResponse(200, "text/plain", "ok".getBytes, Vector.empty)

  private final class World:
    val clock    = Moving()
    val serving  = LeaveDesk.serve("127.0.0.1", 0, clock = clock)
    val services = Recording()
    val leaves   = ControlPlaneLeaves(
      ControlPlaneHttp(serving.url, None, 5.seconds),
      services,
      Some(LocalCallerToken.CallerHeader -> s"${LocalCallerToken.value} service:meetings/smith"),
      clock
    )
    def granted(): String =
      serving.desk.give(leaves.ask(LeaveTerms("meeting-42")).code, "ada").id

  private val world = FunFixture[World](_ => World(), _.serving.stop())

  world.test("a leave is asked for, given, and its outcome names the person and the bound") { w =>
    val asked = w.leaves.ask(LeaveTerms("meeting-42", Some(Vector("acme")), Some(1.hour)))
    assertEquals(asked.openUntil, w.clock.at.plusSeconds(600))
    assertEquals(asked.address, None)
    assertEquals(w.leaves.outcome(asked.code), LeaveOutcome.Open)
    val leave = w.serving.desk.give(asked.code, "ada").id
    assertEquals(
      w.leaves.outcome(asked.code),
      LeaveOutcome.Given(leave, LeavePerson("ada"), w.clock.at.plusSeconds(3600))
    )
    val other = w.leaves.ask(LeaveTerms("meeting-43"))
    w.serving.desk.decline(other.code)
    assertEquals(w.leaves.outcome(other.code), LeaveOutcome.Declined)
    val third = w.leaves.ask(LeaveTerms("meeting-44"))
    w.clock.at = w.clock.at.plus(Duration.ofMinutes(10))
    assertEquals(w.leaves.outcome(third.code), LeaveOutcome.Lapsed)
  }

  world.test("a leave that allows changes is asked for with its services, and lasts an hour") { w =>
    val at    = Vector(ServiceRef("shop", "core"))
    val asked = w.leaves.ask(LeaveTerms.changing(at, "meeting-42"))
    val leave = w.serving.desk.give(asked.code, "ada").id
    assertEquals(
      w.leaves.outcome(asked.code),
      LeaveOutcome.Given(leave, LeavePerson("ada"), w.clock.at.plusSeconds(3600), "change", at)
    )
    assertEquals(
      w.leaves.changes(leave),
      LeaveChangeCounts(Vector(ServiceChanges(at.head, 0, 0)))
    )
  }

  world.test("a token of one minute is kept until ten seconds before it ends") { w =>
    val asked = w.leaves.ask(LeaveTerms.changing(Seq(ServiceRef("shop", "core")), "m"))
    val leave = w.serving.desk.give(asked.code, "ada").id
    val first = w.leaves.token(leave)
    assertEquals(first.expiresAt, w.clock.at.plusSeconds(60))
    w.clock.at = w.clock.at.plusSeconds(49)
    assertEquals(w.leaves.token(leave).value, first.value)
    w.clock.at = w.clock.at.plusSeconds(1)
    assertNotEquals(w.leaves.token(leave).value, first.value)
  }

  world.test("the control plane is not read under a leave that allows changes") { w =>
    val asked   = w.leaves.ask(LeaveTerms.changing(Seq(ServiceRef("shop", "core")), "m"))
    val leave   = w.serving.desk.give(asked.code, "ada").id
    val refused = intercept[LeaveRefused](w.leaves.acting(leave).controlPlane.get("/projects/shop"))
    assertEquals(refused.reason, "a leave that allows changes opens nothing of the control plane")
    assertEquals(refused.code, ErrorCode.Forbidden)
  }

  world.test("a refusal is the control plane's own words, with its kind") { w =>
    def refused(body: => Any) = intercept[LeaveRefused](body)
    assertEquals(
      refused(w.leaves.ask(LeaveTerms("m", allows = "write"))),
      LeaveRefused("a leave allows 'read' or 'change'", ErrorCode.BadRequest)
    )
    assertEquals(
      refused(w.leaves.ask(LeaveTerms("m", lasts = Some(12.hours)))).reason,
      "a leave lasts at most 8h"
    )
    assertEquals(
      refused(w.leaves.outcome("BBBB-BBBB")),
      LeaveRefused("no leave request is open to you under that code", ErrorCode.NotFound)
    )
    assertEquals(refused(w.leaves.token("none")).code, ErrorCode.NotFound)
    val leave = w.granted()
    w.serving.desk.end(leave)
    assertEquals(
      refused(w.leaves.token(leave)),
      LeaveRefused("the leave was ended by the person", ErrorCode.Conflict)
    )
  }

  world.test("a call under a leave carries its token and no other, to any project") { w =>
    val acting = w.leaves.acting(w.granted())
    acting.service("orders").getText("/orders", Seq("authorization" -> "Bearer mine", "X-A" -> "1"))
    acting.service("shop", "orders").getText("/orders")
    val token = s"Bearer ${w.leaves.token(w.serving.desk.leaves.head.id).value}"
    assertEquals(
      w.services.sent.toVector,
      Vector(
        ("meetings/orders", "GET /orders", Seq("X-A" -> "1", "Authorization" -> token)),
        ("shop/orders", "GET /orders", Seq("Authorization" -> token))
      )
    )
  }

  world.test("the control plane is read under a leave, and its refusal is the answer") { w =>
    val answer = w.leaves.acting(w.granted()).controlPlane.get("/projects/shop")
    assertEquals(answer.status, 403)
    assert(answer.text.contains("a local project has no control plane"), answer.text)
  }

  world.test("one token is kept until ten seconds before its life ends, and handed out no later") {
    w =>
      val leave = w.granted()
      val first = w.leaves.token(leave)
      w.clock.at = w.clock.at.plusSeconds(289)
      assertEquals(w.leaves.token(leave), first)
      // The control plane is out: the token still held is handed out, and then nothing is.
      w.serving.stop()
      assertEquals(w.leaves.token(leave), first)
      w.clock.at = w.clock.at.plusSeconds(1)
      intercept[LeavesUnavailable](w.leaves.token(leave)): Unit
      intercept[LeavesUnavailable](
        w.leaves.acting(leave).service("orders").getText("/orders")
      ): Unit
      assertEquals(w.services.sent.size, 0)
  }

  world.test("a leave the service ends is used no more, though a token of it was kept") { w =>
    val leave = w.granted()
    w.leaves.token(leave): Unit
    w.leaves.end(leave)
    w.leaves.end(leave)
    assertEquals(
      intercept[LeaveRefused](w.leaves.token(leave)).reason,
      "the leave was ended by the service"
    )
  }

  world.test("what was read under a leave is counted by the control plane, and the desk has none") {
    w => assertEquals(w.leaves.reads(w.granted()), LeaveReadCounts(Vector.empty))
  }

  test("with no control plane named, or one that has no leaves, every call says so") {
    val config = ConfigFactory.load()
    val none   =
      ControlPlaneLeaves.from(config, Right(ServiceIdentity.unnamed), ServiceClients.unavailable)
    intercept[LeavesUnavailable](none.ask(LeaveTerms("m"))): Unit
    val old =
      com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
    old.createContext(
      "/",
      exchange =>
        val said = """{"status":404,"error":"not found"}""".getBytes
        exchange.sendResponseHeaders(404, said.length.toLong)
        exchange.getResponseBody.write(said)
        exchange.close()
    )
    old.start()
    try
      val leaves = ControlPlaneLeaves(
        ControlPlaneHttp(s"http://127.0.0.1:${old.getAddress.getPort}", None, 5.seconds),
        ServiceClients.unavailable,
        None
      )
      val said = intercept[LeavesUnavailable](leaves.ask(LeaveTerms("m")))
      assert(said.reason.contains("older"), said.reason)
    finally old.stop(0)
  }

  world.test("a workflow uses a leave in a step, and in no command handler") { w =>
    val services = new ServiceClients:
      def apply(name: String)                  = w.services(name)
      def apply(project: String, name: String) = w.services(project, name)
      override def leaves                      = w.leaves
    val guarded = StepScope.stepsOnly(services).leaves
    val leave   = w.granted()
    assertEquals(intercept[CommandError](guarded.token(leave)).code, ErrorCode.BadRequest)
    val client = StepScope.within(guarded.acting(leave).service("orders"))
    intercept[CommandError](client.getText("/orders")): Unit
    assertEquals(StepScope.within(client.getText("/orders")), "ok")
  }
