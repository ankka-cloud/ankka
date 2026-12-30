package ankka.controlplane.leaves

import ankka.controlplane.api.*
import ankka.runtime.{AnkkaExecutors, Database, SqlFragment}
import ankka.testkit.{AnkkaTestKit, LogCapturing}

import java.time.Instant
import scala.concurrent.duration.{DurationInt, DurationLong}
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.util.Random

/** What named services say they changed under a leave (feature 074, R10), wherever it is kept. */
abstract class LeaveChangesBehaviours extends munit.FunSuite with LogCapturing:

  protected def changes: LeaveChanges

  protected val at   = Instant.parse("2026-12-27T09:00:00Z")
  private val core   = ServiceName("shop", "core")
  private val orders = ServiceName("shop", "orders")

  private def total(leave: String, answered: Long, refused: Long = 0, after: Long = 0) =
    LeaveTotals(leave, answered, refused, at, at.plusSeconds(after))

  private def counted(leave: String): Vector[(String, Long, Long)] =
    changes.of(leave).map(c => (c.name, c.answered, c.refused))

  test("each service's changes are the sum over its instances, with the first and the last") {
    changes.record(core, "a", Vector(total("l1", 3, 1, after = 5), total("l2", 9)))
    changes.record(core, "b", Vector(total("l1", 4, 2, after = 9).copy(first = at.minusSeconds(3))))
    changes.record(orders, "a", Vector(total("l1", 1)))
    assertEquals(
      changes.of("l1"),
      Vector(
        ServiceChanges("shop", "core", 7, 3, Some(at.minusSeconds(3)), Some(at.plusSeconds(9))),
        ServiceChanges("shop", "orders", 1, 0, Some(at), Some(at))
      )
    )
    assertEquals(counted("l2"), Vector(("core", 9L, 0L)))
    assertEquals(changes.of("nothing"), Vector.empty)
  }

  test("a report made twice, or after a later one, changes nothing") {
    changes.record(core, "a", Vector(total("late", 2, after = 2)))
    val later = Vector(total("late", 5, 1, after = 8))
    changes.record(core, "a", later)
    val once = changes.of("late")
    changes.record(core, "a", later)
    changes.record(core, "a", Vector(total("late", 2, after = 2)))
    assertEquals(changes.of("late"), once)
    assertEquals(counted("late"), Vector(("core", 5L, 1L)))
  }

  test("reports repeated, reordered and lost add up to the greatest each instance delivered") {
    given ExecutionContext = AnkkaExecutors.virtual
    val seed               = Random.nextLong()
    val random             = Random(seed)
    val leaves             = (1 to 4).map(n => s"g$n").toVector
    val delivered          = (1 to 6).toVector.flatMap { n =>
      var totals = leaves.map(l => l -> (0L, 0L)).toMap
      val sent   = (1 to 8).toVector.map { _ =>
        totals = totals.map { case (l, (a, r)) =>
          l -> (a + random.nextInt(4), r + random.nextInt(3))
        }
        s"i$n" -> totals
      }
      val kept = sent.filter(_ => random.nextInt(4) > 0)
      kept ++ kept.filter(_ => random.nextBoolean())
    }
    val all = random.shuffle(delivered).map { (instance, totals) =>
      Future(
        changes.record(
          core,
          instance,
          random.synchronized(random.shuffle(totals.toVector)).map { case (l, (a, r)) =>
            total(l, a, r)
          }
        )
      )
    }
    Await.result(Future.sequence(all), 60.seconds): Unit
    leaves.foreach { leave =>
      val greatest = delivered.groupMap(_._1)(_._2(leave)).values
      val expected = (greatest.map(_.map(_._1).max).sum, greatest.map(_.map(_._2).max).sum)
      assertEquals(counted(leave), Vector(("core", expected._1, expected._2)), s"seed $seed")
    }
  }

  test("what is told past a hundred instances of a service is kept together") {
    val most = LeaveChanges.MostInstances
    (1 to most).foreach(n => changes.record(core, s"i$n", Vector(total("many", 1))))
    changes.record(core, "more", Vector(total("many", 5)))
    changes.record(core, "another", Vector(total("many", 3)))
    assertEquals(counted("many"), Vector(("core", most + 5L, 0L)))
    // One already kept apart still is, and another service has a hundred of its own.
    changes.record(core, "i1", Vector(total("many", 4)))
    changes.record(orders, "more", Vector(total("many", 2)))
    assertEquals(counted("many"), Vector(("core", most + 8L, 0L), ("orders", 2L, 0L)))
  }

  test("a report that repeats a leave a thousand times is one entry of it, the greatest") {
    val told = (1 to 500).toVector.map(n => total("again", n.toLong, 501L - n))
    changes.record(core, "a", told ++ told :+ total("beside", 2))
    assertEquals(counted("again"), Vector(("core", 500L, 500L)))
    assertEquals(counted("beside"), Vector(("core", 2L, 0L)))
    assertEquals(LeaveChanges.folded(told ++ told).size, 1)
    changes.record(core, "a", Vector.empty)
  }

  test("a report of a thousand leaves is written whole") {
    changes.record(core, "a", (1 to 1000).toVector.map(n => total(s"w$n", n.toLong)))
    (1 to 1000).foreach(n => assertEquals(counted(s"w$n"), Vector(("core", n.toLong, 0L))))
  }

  test("a leave's counts are removed whole, and no other's") {
    changes.record(core, "a", Vector(total("gone", 1), total("kept", 1)))
    changes.remove("gone")
    assertEquals(changes.of("gone"), Vector.empty)
    assertEquals(counted("kept"), Vector(("core", 1L, 0L)))
  }

  test("a report is bounded, and its times are held to when a leave could have been used") {
    def why(instance: String = "a", counts: Vector[LeaveTotals] = Vector(total("l", 1))) =
      LeaveChanges.problem(ChangeReport(instance, counts))
    assertEquals(why(), None)
    assertEquals(why("x" * 64), None)
    Vector("", "x" * 65, "a b", "a\u0000", "é").foreach(i => assert(why(i).isDefined, i))
    assert(why(counts = Vector.fill(1001)(total("l", 1))).isDefined)
    assertEquals(why(counts = Vector.fill(1000)(total("l", 1))), None)
    assert(why(counts = Vector(total("l", -1))).isDefined)
    assert(why(counts = Vector(total("l", 1, Long.MaxValue))).isDefined)
    val far = total("l", 1).copy(first = Instant.MIN, last = Instant.MAX)
    assertEquals(
      LeaveChanges.within(far, at),
      far.copy(first = at.minus(Leave.KeptFor), last = at)
    )
    assertEquals(LeaveChanges.within(total("l", 1), at), total("l", 1))
  }

final class InMemoryLeaveChangesSuite extends LeaveChangesBehaviours:
  protected val changes: LeaveChanges = InMemoryLeaveChanges()

final class PostgresLeaveChangesSuite extends LeaveChangesBehaviours:

  // Two of them, as two nodes of one control plane, whose tables are made at the same time.
  private val one               = PostgresLeaveChanges()
  private val other             = PostgresLeaveChanges()
  private val brief             = PostgresLeaveChanges(2.seconds)
  private var kit: AnkkaTestKit = null

  private object turn extends LeaveChanges:
    private val next = java.util.concurrent.atomic.AtomicInteger()
    private def node = if next.getAndIncrement() % 2 == 0 then one else other
    def record(service: ServiceName, instance: String, totals: Vector[LeaveTotals]): Unit =
      node.record(service, instance, totals)
    def of(leave: String): Vector[ServiceChanges] = node.of(leave)
    def remove(leave: String): Unit               = node.remove(leave)

  protected def changes: LeaveChanges = turn

  override def beforeAll(): Unit =
    assertEquals(one.readiness.map(_()), Some(false))
    intercept[ankka.core.CommandError](one.of("l")): Unit
    kit = AnkkaTestKit.start(Seq.empty, Seq(one, other, brief))
    assertEquals(one.readiness.map(_()), Some(true))

  override def afterAll(): Unit = if kit != null then kit.stop()

  test("a report that is given up on has left no statement running") {
    given ExecutionContext = AnkkaExecutors.virtual
    val core               = ServiceName("shop", "core")
    val report             = Vector(LeaveTotals("held", 1, 0, at, at))
    one.record(core, "a", report)
    val database = Database()(using kit.service.system)
    val locked   = Promise[Unit]()
    val release  = Promise[Unit]()
    val holding  = database.inTransaction { tx =>
      val taken = tx.execute(
        SqlFragment.raw("SELECT 1 FROM leave_changes WHERE leave_id = 'held' FOR UPDATE")
      )
      locked.completeWith(taken.map(_ => ()))
      taken.flatMap(_ => release.future)
    }
    try
      Await.result(locked.future, 10.seconds)
      intercept[Exception](brief.record(core, "a", report)): Unit
      val running = Await.result(
        database.query(
          SqlFragment.raw(
            "SELECT count(*)::bigint AS n FROM pg_stat_activity WHERE state = 'active' AND " +
              "datname = current_database() AND query LIKE 'INSERT INTO leave_changes%'"
          )
        )(_.get("n", classOf[java.lang.Long]).longValue),
        10.seconds
      )
      assertEquals(running, Vector(0L))
    finally
      release.success(())
      Await.result(holding, 10.seconds)
    one.record(core, "a", Vector(LeaveTotals("held", 2, 0, at, at)))
    assertEquals(one.of("held").map(_.answered), Vector(2L))
  }

  test("a statement and the pool's wait before it are over before the report is given up on") {
    val pool = kit.service.system.settings.config
      .getDuration("pekko.persistence.r2dbc.connection-factory.acquire-timeout")
      .toMillis
      .millis
    val within = PostgresLeaveChanges.Within
    assert(pool + PostgresLeaveChanges.statementWithin(within) < within, s"the pool waits $pool")
  }

  test("one instance is one row of a leave, however often it reports") {
    (1 to 5).foreach(n =>
      changes.record(
        ServiceName("shop", "core"),
        "a",
        Vector(LeaveTotals("row", n.toLong, 0, at, at))
      )
    )
    val rows = Await.result(
      Database()(using kit.service.system).query(
        SqlFragment.raw("SELECT answered FROM leave_changes WHERE leave_id = 'row'")
      )(_.get("answered", classOf[java.lang.Long]).longValue),
      10.seconds
    )
    assertEquals(rows, Vector(5L))
  }
