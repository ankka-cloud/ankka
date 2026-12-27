package ankka.controlplane.leaves

import ankka.controlplane.api.LeaveReading
import ankka.core.{CommandError, ErrorCode}
import ankka.http.{RequestContext, RouteFacts}
import ankka.runtime.SqlSyntax.sql
import ankka.runtime.{AnkkaService, Database, RuntimeExtension, SqlFragment}

import java.time.{Clock, Instant}
import java.util.concurrent.ConcurrentHashMap
import scala.concurrent.duration.{DurationInt, FiniteDuration}
import scala.concurrent.{Await, Future}
import scala.jdk.CollectionConverters.*

/**
 * How often each thing was read of the control plane under each leave, answered and refused apart
 * (feature 073, R10). A read is counted before its answer is written, by one statement, so the
 * counts add up whichever nodes served the reads.
 */
trait LeaveReads:

  /** One more reading of `reading`, a method and a path, under a leave. */
  def count(leave: String, reading: String, answered: Boolean, at: Instant): Unit

  /** What was read under a leave, by reading. */
  def of(leave: String): Vector[LeaveReading]

  /** Forgets a leave's counts. */
  def remove(leave: String): Unit

object LeaveReads:

  /** What a control plane that keeps none is given: nothing under a leave is answered by it. */
  val none: LeaveReads = new LeaveReads:
    def count(leave: String, reading: String, answered: Boolean, at: Instant): Unit = closed
    def of(leave: String): Vector[LeaveReading]                                     = closed
    def remove(leave: String): Unit                                                 = closed

  private[leaves] def closed: Nothing =
    throw CommandError("the counts of reads under a leave are not open yet", ErrorCode.Unavailable)

  /** A path is the caller's to write, and a key of the table: no longer than this of it is kept. */
  val LongestReading: Int = 500

  /**
   * How many different things read under one leave are counted apart. The acting service writes the
   * path, so it could make a row of every request; what is read past these is counted as `Other`.
   */
  val MostReadings: Int = 1000

  /** What every reading past `MostReadings` is counted as. */
  val Other: String = "other"

  /**
   * Whether an answer's status is a reading answered, one refused, or neither: a failure of the
   * control plane's own told nobody anything and refused nobody.
   */
  def outcomeOf(status: Int): Option[Boolean] = status match
    case s if s < 400          => Some(true)
    case 401 | 403 | 404 | 409 => Some(false)
    case _                     => None

  /** Counts each request made under a leave: what the control plane's server reports to. */
  def observer(reads: LeaveReads, clock: Clock): (RequestContext, RouteFacts, Int) => Unit =
    (context, _, status) =>
      for
        // A request the server refused has no principal, and its leave is counted all the same.
        acting <- context.leave.map(_.acting).orElse(context.principal.flatMap(_.acting))
        // A leave that allows changes reads nothing here: every request under one was refused.
        if !acting.allowsChanges
        answered <- outcomeOf(status)
      do
        val reading = s"${context.method} ${context.path}".take(LongestReading)
        reads.count(acting.leave, reading, answered, clock.instant())

/** In memory: for a control plane with no database, in a suite. */
final class InMemoryLeaveReads extends LeaveReads:
  private val counts = ConcurrentHashMap[(String, String), LeaveReading]()

  def count(leave: String, reading: String, answered: Boolean, at: Instant): Unit = synchronized {
    val known = counts.containsKey((leave, reading))
    val kept  =
      if known || of(leave).count(_.reading != LeaveReads.Other) < LeaveReads.MostReadings then
        reading
      else LeaveReads.Other
    counts.compute(
      (leave, kept),
      (_, held) =>
        val before =
          Option(held).getOrElse(LeaveReading(kept, 0, 0, Some(at), Some(at)))
        before.copy(
          answered = before.answered + (if answered then 1 else 0),
          refused = before.refused + (if answered then 0 else 1),
          first = before.first.map(f => if f.isAfter(at) then at else f),
          last = before.last.map(l => if l.isBefore(at) then at else l)
        )
    ): Unit
  }

  def of(leave: String): Vector[LeaveReading] =
    counts.asScala.toVector.collect { case ((`leave`, _), counted) => counted }.sortBy(_.reading)

  def remove(leave: String): Unit =
    counts.keySet.removeIf(_._1 == leave): Unit

/**
 * In the control plane's own database. The table is made here when the service starts, as the
 * record of secret reads makes its own, so no installation's schema changes for it.
 */
final class PostgresLeaveReads(timeout: FiniteDuration = 10.seconds)
    extends RuntimeExtension
    with LeaveReads:
  import PostgresLeaveReads.*

  @volatile private var database: Option[Database] = None

  val name: String = "leave-reads"

  def start(service: AnkkaService): Unit =
    val opened = Database()(using service.system)
    Await.result(opened.executeAllInTransaction(Schema.map(SqlFragment.raw)), timeout * 3)
    database = Some(opened)

  override def readiness: Option[() => Boolean] = Some(() => database.isDefined)

  private def await[A](work: Database => Future[A]): A =
    Await.result(work(database.getOrElse(LeaveReads.closed)), timeout)

  // The rows are counted in the statement that writes one, so reads in flight at the bound may
  // each add one past it, and no more than that.
  def count(leave: String, reading: String, answered: Boolean, at: Instant): Unit =
    val (yes, no) = if answered then (1L, 0L) else (0L, 1L)
    val most      = LeaveReads.MostReadings.toLong
    val other     = LeaveReads.Other
    await(
      _.execute(
        sql"INSERT INTO leave_reads (leave_id, reading, answered, refused, first_at, last_at) " ++
          sql"SELECT $leave, CASE WHEN EXISTS (SELECT 1 FROM leave_reads " ++
          sql"WHERE leave_id = $leave AND reading = $reading) " ++
          sql"OR (SELECT count(*) FROM leave_reads WHERE leave_id = $leave " ++
          sql"AND reading <> $other) < $most THEN $reading ELSE $other END, " ++
          sql"$yes, $no, $at, $at " ++
          SqlFragment.raw(
            "ON CONFLICT (leave_id, reading) DO UPDATE SET " +
              "answered = leave_reads.answered + EXCLUDED.answered, " +
              "refused = leave_reads.refused + EXCLUDED.refused, " +
              "first_at = LEAST(leave_reads.first_at, EXCLUDED.first_at), " +
              "last_at = GREATEST(leave_reads.last_at, EXCLUDED.last_at)"
          )
      )
    ): Unit

  def of(leave: String): Vector[LeaveReading] =
    await(
      _.query(
        SqlFragment.raw("SELECT reading, answered, refused, first_at, last_at FROM leave_reads ") ++
          sql"WHERE leave_id = $leave ORDER BY reading"
      ) { row =>
        def at(column: String) =
          Some(row.get(column, classOf[java.time.OffsetDateTime]).toInstant)
        LeaveReading(
          row.get("reading", classOf[String]),
          row.get("answered", classOf[java.lang.Long]).longValue,
          row.get("refused", classOf[java.lang.Long]).longValue,
          at("first_at"),
          at("last_at")
        )
      }
    )

  def remove(leave: String): Unit =
    await(_.execute(sql"DELETE FROM leave_reads WHERE leave_id = $leave")): Unit

object PostgresLeaveReads:

  /** One node at a time makes the table: two making it at once is an error, not a wait. */
  val Schema: Vector[String] = Vector(
    "SELECT pg_advisory_xact_lock(hashtext('leave_reads'))",
    """CREATE TABLE IF NOT EXISTS leave_reads (
      |  leave_id TEXT NOT NULL,
      |  reading TEXT NOT NULL,
      |  answered BIGINT NOT NULL,
      |  refused BIGINT NOT NULL,
      |  first_at TIMESTAMPTZ NOT NULL,
      |  last_at TIMESTAMPTZ NOT NULL,
      |  PRIMARY KEY (leave_id, reading)
      |)""".stripMargin
  )
