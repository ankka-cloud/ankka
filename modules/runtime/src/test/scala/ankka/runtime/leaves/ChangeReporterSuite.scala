package ankka.runtime.leaves

import ankka.runtime.{ControlPlaneHttp, LocalCallerToken}
import ankka.sdk.ServiceClients
import com.github.plokhotnyuk.jsoniter_scala.core.readFromArray
import com.sun.net.httpserver.HttpServer
import munit.FunSuite

import java.net.InetSocketAddress
import java.time.Instant
import scala.collection.mutable
import scala.concurrent.duration.DurationInt

/** What a service tells the control plane it changed under leaves (feature 074, R10). */
final class ChangeReporterSuite extends FunSuite:
  import LeaveWire.given

  private val at = Instant.parse("2026-12-27T10:00:00Z")

  private def total(leave: String, answered: Long, run: String = "r1") =
    LeaveTotals(leave, run, answered, 0, at, at)

  /** A control plane that takes reports, or answers `status` in place of taking one. */
  private final class Plane:
    @volatile var status: Int = 204
    val reports               = mutable.ArrayBuffer.empty[LeaveWire.Report]
    val callers               = mutable.Set.empty[String]
    private val server        = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(
      "/leaves/changes",
      exchange =>
        val sent = readFromArray[LeaveWire.Report](exchange.getRequestBody.readAllBytes())
        synchronized {
          callers += exchange.getRequestHeaders.getFirst(LocalCallerToken.CallerHeader)
          if status == 204 then reports += sent
        }
        exchange.sendResponseHeaders(status, -1)
        exchange.close()
    )
    server.start()
    val said   = mutable.ArrayBuffer.empty[String]
    val leaves = ControlPlaneLeaves(
      ControlPlaneHttp(s"http://127.0.0.1:${server.getAddress.getPort}", None, 5.seconds),
      ServiceClients.unavailable,
      Some(LocalCallerToken.CallerHeader -> "me")
    )
    lazy val reporter: ChangeReporter = new ChangeReporter(
      Some((run, totals) => reporter.answered(leaves.report(run, totals))),
      why => said += why
    )
    def stop(): Unit = server.stop(0)

  private val world = FunFixture[Plane](_ => Plane(), _.stop())

  world.test("every total not yet taken is sent, as this service, one run in one report") { plane =>
    val taken = mutable.ArrayBuffer.empty[Boolean]
    plane.reporter.from(take =>
      taken += take(Vector(total("l1", 1), total("l2", 2), total("l3", 3, "r2")))
    )
    plane.reporter.report()
    assertEquals(taken.toVector, Vector(true))
    assertEquals(
      plane.reports.map(r => (r.instance, r.counts.map(c => (c.leave, c.answered)))).toSet,
      Set(("r1", Vector(("l1", 1L), ("l2", 2L))), ("r2", Vector(("l3", 3L))))
    )
    assertEquals(plane.reports.head.counts.head.first, at)
    assertEquals(plane.callers.toSet, Set("me"))
  }

  world.test("a report the control plane does not take is not taken, and an outage is said once") {
    plane =>
      val taken = mutable.ArrayBuffer.empty[Boolean]
      plane.reporter.from(take => taken += take(Vector(total("l1", 1))))
      plane.status = 503
      plane.reporter.report()
      plane.reporter.report()
      plane.status = 204
      plane.reporter.report()
      plane.status = 429
      plane.reporter.report()
      assertEquals(taken.toVector, Vector(false, false, true, false))
      assertEquals(plane.said.size, 2, plane.said.toString)
      plane.stop()
      plane.reporter.report()
      assertEquals(taken.last, false)
  }

  world.test("no more than a thousand leaves are in one report") { plane =>
    plane.reporter.from(take => assert(take((1 to 2001).map(n => total(s"l$n", 1)).toVector)))
    plane.reporter.report()
    assertEquals(plane.reports.map(_.counts.size).toVector.sorted, Vector(1, 1000, 1000))
  }

  test("with no control plane nothing is counted, which is said once") {
    val said     = mutable.ArrayBuffer.empty[String]
    val reporter = new ChangeReporter(None, why => said += why)
    assert(!reporter.counts)
    reporter.uncounted()
    reporter.uncounted()
    assertEquals(said.size, 1)
    assert(said.head.contains("ankka.controlplane.url"), said.head)
    reporter.stop()
  }
