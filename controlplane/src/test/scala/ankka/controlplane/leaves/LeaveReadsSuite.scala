package ankka.controlplane.leaves

import ankka.controlplane.api.LeaveReading
import ankka.http.*
import ankka.runtime.{AnkkaExecutors, Database, SqlFragment}
import ankka.testkit.{AnkkaTestKit, LogCapturing}

import java.time.{Clock, Instant, ZoneOffset}
import scala.concurrent.duration.DurationInt
import scala.concurrent.{Await, ExecutionContext, Future}

/** The counts of what was read under a leave (feature 073, R10), wherever they are kept. */
abstract class LeaveReadsBehaviours extends munit.FunSuite with LogCapturing:

  protected def reads: LeaveReads

  protected val at   = Instant.parse("2026-12-24T09:00:00Z")
  private val shop   = "GET /projects/shop"
  private val office = "GET /projects/office"

  test("answered and refused are counted apart, by reading, with the first and the last") {
    (0 to 2).foreach(n => reads.count("l1", shop, answered = true, at.plusSeconds(n.toLong)))
    reads.count("l1", shop, answered = false, at.plusSeconds(9))
    // One that finished out of order moves the first back and not the last.
    reads.count("l1", shop, answered = true, at.minusSeconds(5))
    reads.count("l1", office, answered = false, at)
    reads.count("l2", shop, answered = true, at)
    assertEquals(
      reads.of("l1"),
      Vector(
        LeaveReading(office, 0, 1, Some(at), Some(at)),
        LeaveReading(shop, 4, 1, Some(at.minusSeconds(5)), Some(at.plusSeconds(9)))
      )
    )
    assertEquals(reads.of("l2").map(_.answered), Vector(1L))
    assertEquals(reads.of("nothing"), Vector.empty)
  }

  test("reads counted at once add up exactly") {
    given ExecutionContext = AnkkaExecutors.virtual
    val all                = (1 to 200).map(n =>
      Future(reads.count("busy", shop, answered = n % 4 != 0, at.plusSeconds(n.toLong)))
    )
    Await.result(Future.sequence(all), 60.seconds): Unit
    assertEquals(
      reads.of("busy"),
      Vector(LeaveReading(shop, 150, 50, Some(at.plusSeconds(1)), Some(at.plusSeconds(200))))
    )
  }

  test("what is read past a thousand different things is counted together") {
    val most = LeaveReads.MostReadings
    (1 to most).foreach(n => reads.count("many", s"GET /p/$n", answered = false, at))
    (1 to 3).foreach(n => reads.count("many", s"GET /more/$n", answered = false, at))
    // One already counted apart still is.
    reads.count("many", "GET /p/1", answered = true, at)
    val counted = reads.of("many")
    assertEquals(counted.size, most + 1)
    assertEquals(counted.find(_.reading == LeaveReads.Other).map(_.refused), Some(3L))
    assertEquals(
      counted.find(_.reading == "GET /p/1").map(r => (r.answered, r.refused)),
      Some((1L, 1L))
    )
    assertEquals(counted.map(r => r.answered + r.refused).sum, most + 4L)
  }

  test("a leave's counts are removed whole, and no other's") {
    Vector("gone", "kept").foreach(l => reads.count(l, shop, answered = true, at))
    reads.remove("gone")
    assertEquals(reads.of("gone"), Vector.empty)
    assertEquals(reads.of("kept").size, 1)
  }

  test("an answer is counted by its status, a failure of the control plane's own as neither") {
    val expected = Map(
      200 -> Some(true),
      204 -> Some(true),
      304 -> Some(true),
      401 -> Some(false),
      403 -> Some(false),
      404 -> Some(false),
      409 -> Some(false),
      400 -> None,
      500 -> None,
      503 -> None
    )
    expected.foreach((status, counted) => assertEquals(LeaveReads.outcomeOf(status), counted))
  }

  test("only a request under a leave is counted, and by its path without its query") {
    val observe = LeaveReads.observer(reads, Clock.fixed(at, ZoneOffset.UTC))
    val acting  = Acting("meetings", "smith", "observed", "meeting-42")
    def asked(principal: Option[Principal], status: Int): Unit =
      observe(
        SimpleRequestContext(
          "GET",
          "/projects/shop",
          QueryParams.empty,
          Vector.empty,
          None,
          principal
        ),
        RouteFacts.unknown,
        status
      )
    asked(Some(Principal("ada", acting = Some(acting))), 200)
    asked(Some(Principal("ada", acting = Some(acting))), 500)
    asked(Some(Principal("ada")), 200)
    asked(None, 200)
    // Refused before there was a principal, as the leave's own rules refuse it.
    observe(
      SimpleRequestContext(
        "GET",
        "/projects/shop",
        QueryParams.empty,
        Vector.empty,
        None,
        leave = Some(ankka.http.VerifiedLeave("ada", None, "https://i", acting, None, at))
      ),
      RouteFacts.unknown,
      403
    )
    assertEquals(
      reads.of("observed").map(r => (r.reading, r.answered, r.refused)),
      Vector((shop, 1L, 1L))
    )
  }

final class InMemoryLeaveReadsSuite extends LeaveReadsBehaviours:
  protected val reads: LeaveReads = InMemoryLeaveReads()

final class PostgresLeaveReadsSuite extends LeaveReadsBehaviours:

  // Two of them, as two nodes of one control plane, whose tables are made at the same time.
  private val one               = PostgresLeaveReads()
  private val other             = PostgresLeaveReads()
  private var kit: AnkkaTestKit = null

  private object turn extends LeaveReads:
    private val next = java.util.concurrent.atomic.AtomicInteger()
    private def node = if next.getAndIncrement() % 2 == 0 then one else other
    def count(leave: String, reading: String, answered: Boolean, at: Instant): Unit =
      node.count(leave, reading, answered, at)
    def of(leave: String): Vector[LeaveReading] = node.of(leave)
    def remove(leave: String): Unit             = node.remove(leave)

  protected def reads: LeaveReads = turn

  override def beforeAll(): Unit =
    // Before the service has started there is no table, and it is not ready.
    assertEquals(one.readiness.map(_()), Some(false))
    intercept[ankka.core.CommandError](one.count("l", "GET /", answered = true, at)): Unit
    kit = AnkkaTestKit.start(Seq.empty, Seq(one, other))
    assertEquals(one.readiness.map(_()), Some(true))

  override def afterAll(): Unit = if kit != null then kit.stop()

  test("one reading is one row, however often it was read") {
    (1 to 5).foreach(_ => reads.count("row", "GET /projects", answered = true, at))
    val database = Database()(using kit.service.system)
    val rows     = Await.result(
      database.query(SqlFragment.raw("SELECT reading FROM leave_reads WHERE leave_id = 'row'"))(
        _.get("reading", classOf[String])
      ),
      10.seconds
    )
    assertEquals(rows, Vector("GET /projects"))
  }
