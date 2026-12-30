package ankka.controlplane.leaves

import ankka.controlplane.api.Wire.given
import ankka.controlplane.api.{ChangeReport, LeaveTotals, ServiceChanges, ServiceName}
import ankka.core.{CommandError, ErrorCode}
import ankka.runtime.SqlSyntax.sql
import ankka.runtime.{AnkkaService, Database, RuntimeExtension, SqlFragment}
import com.github.plokhotnyuk.jsoniter_scala.core.writeToString

import java.time.Instant
import scala.concurrent.duration.{DurationInt, FiniteDuration}
import scala.concurrent.{Await, Future}

/**
 * What each service a leave names says it was asked to change under it (feature 074, R10). A named
 * service's instance reports its totals whole, and they only grow, so the greater of two is the
 * later: a report made twice, or one that arrives after a later one, changes nothing. What a
 * service was asked is the sum over its instances.
 */
trait LeaveChanges:

  /** What one instance of `service` has counted under each of these leaves so far. */
  def record(service: ServiceName, instance: String, totals: Vector[LeaveTotals]): Unit

  /** What was changed under a leave, by service: those that have reported. */
  def of(leave: String): Vector[ServiceChanges]

  /** Forgets a leave's counts. */
  def remove(leave: String): Unit

object LeaveChanges:

  /** What a control plane that keeps none is given. */
  val none: LeaveChanges = new LeaveChanges:
    def record(service: ServiceName, instance: String, totals: Vector[LeaveTotals]): Unit = closed
    def of(leave: String): Vector[ServiceChanges]                                         = closed
    def remove(leave: String): Unit                                                       = closed

  private[leaves] def closed: Nothing =
    throw CommandError(
      "the counts of changes under a leave are not open yet",
      ErrorCode.Unavailable
    )

  /** How many leaves one report may tell of. */
  val MostEntries: Int = 1000

  /**
   * How many instances of one service are kept apart under one leave. An instance names itself, so
   * a service could make a row of every report; what is told past these is kept as `Other`.
   */
  val MostInstances: Int = 100

  val Other: String = "other"

  /** The longest name an instance gives itself, which is a key of the table. */
  val LongestInstance: Int = 64

  /** No count is greater: a hundred of them add up, and any JSON reader holds one exactly. */
  val Most: Long = 1L << 53

  /** What is wrong with a report, if anything is. */
  def problem(report: ChangeReport): Option[String] =
    if report.instance.isEmpty || report.instance.length > LongestInstance ||
      report.instance.exists(c => c <= ' ' || c > '~')
    then Some(s"a report names its instance, in at most $LongestInstance plain characters")
    else if report.counts.size > MostEntries then
      Some(s"a report tells of at most $MostEntries leaves")
    else if report.counts.exists(c =>
        c.answered < 0 || c.refused < 0 || c.answered > Most || c.refused > Most
      )
    then Some("a count is a number of requests")
    else None

  /**
   * An entry with its times inside what a leave is kept for: they are the instance's own word, and
   * its clock may be wrong.
   */
  def within(totals: LeaveTotals, now: Instant): LeaveTotals =
    val since             = now.minus(Leave.KeptFor)
    def held(at: Instant) =
      if at.isAfter(now) then now else if at.isBefore(since) then since else at
    totals.copy(first = held(totals.first), last = held(totals.last))

  /** One instance's totals once `next` is told of it. */
  private[leaves] def merged(before: LeaveTotals, next: LeaveTotals): LeaveTotals =
    before.copy(
      answered = before.answered.max(next.answered),
      refused = before.refused.max(next.refused),
      first = if next.first.isBefore(before.first) then next.first else before.first,
      last = if next.last.isAfter(before.last) then next.last else before.last
    )

  /** A report with one entry a leave, in the leaves' order: what it repeats is merged. */
  private[leaves] def folded(totals: Vector[LeaveTotals]): Vector[LeaveTotals] =
    totals.groupMapReduce(_.leave)(identity)(merged).values.toVector.sortBy(_.leave)

/** In memory: for a control plane with no database, in a suite. */
final class InMemoryLeaveChanges extends LeaveChanges:
  import LeaveChanges.*

  private var rows = Map.empty[(String, ServiceName, String), LeaveTotals]

  def record(service: ServiceName, instance: String, totals: Vector[LeaveTotals]): Unit =
    synchronized {
      totals.foreach { told =>
        val others = rows.keySet.count((leave, of, name) =>
          leave == told.leave && of == service && name != Other
        )
        val kept =
          if rows.contains((told.leave, service, instance)) || others < MostInstances then instance
          else Other
        val key = (told.leave, service, kept)
        rows += key -> rows.get(key).fold(told)(merged(_, told))
      }
    }

  def of(leave: String): Vector[ServiceChanges] =
    synchronized(rows).toVector
      .collect { case ((`leave`, service, _), totals) => service -> totals }
      .groupMap(_._1)(_._2)
      .toVector
      .map { (service, told) =>
        ServiceChanges(
          service.project,
          service.name,
          told.map(_.answered).sum,
          told.map(_.refused).sum,
          Some(told.map(_.first).min),
          Some(told.map(_.last).max)
        )
      }
      .sortBy(s => (s.project, s.name))

  def remove(leave: String): Unit = synchronized {
    rows = rows.filterNot(_._1._1 == leave)
  }

/**
 * In the control plane's own database, whose table is made here as `PostgresLeaveReads` makes its.
 */
final class PostgresLeaveChanges(
    timeout: FiniteDuration = PostgresLeaveChanges.Within
) extends RuntimeExtension
    with LeaveChanges:
  import PostgresLeaveChanges.*

  @volatile private var database: Option[Database] = None

  val name: String = "leave-changes"

  def start(service: AnkkaService): Unit =
    val opened = Database()(using service.system)
    Await.result(opened.executeAllInTransaction(Schema.map(SqlFragment.raw)), timeout * 3)
    database = Some(opened)

  override def readiness: Option[() => Boolean] = Some(() => database.isDefined)

  private def await[A](work: Database => Future[A]): A =
    Await.result(work(database.getOrElse(LeaveChanges.closed)), timeout)

  // One statement of one text, whatever a report holds or repeats: it takes a connection of the pool
  // the journal uses, which also keeps what it has prepared. It is ended before it is given up on,
  // however long the pool made it wait for that connection, so a report that failed holds nothing. Its leaves are in one order, so two reports that both
  // write `other` wait for each other rather than for ever.
  def record(service: ServiceName, instance: String, totals: Vector[LeaveTotals]): Unit =
    val told = LeaveChanges.folded(totals)
    if told.nonEmpty then
      val most    = LeaveChanges.MostInstances.toLong
      val other   = LeaveChanges.Other
      val entries = writeToString(ChangeReport(instance, told))
      val of      =
        sql"c.leave_id = told.leave AND c.project = ${service.project} AND c.service = ${service.name}"
      val ended =
        SqlFragment.raw(s"SET LOCAL statement_timeout = ${statementWithin(timeout).toMillis}")
      await(
        _.executeAllInTransaction(
          Vector(
            ended,
            sql"INSERT INTO leave_changes " ++
              sql"(leave_id, project, service, instance, answered, refused, first_at, last_at) " ++
              sql"SELECT told.leave, ${service.project}, ${service.name}, " ++
              sql"CASE WHEN EXISTS (SELECT 1 FROM leave_changes c WHERE " ++ of ++
              sql" AND c.instance = $instance) OR (SELECT count(*) FROM leave_changes c WHERE " ++
              of ++ sql" AND c.instance <> $other) < $most THEN $instance ELSE $other END, " ++
              sql"COALESCE(told.answered, 0), COALESCE(told.refused, 0), told.first, told.last " ++
              sql"FROM jsonb_to_recordset($entries::jsonb -> 'counts') " ++
              SqlFragment.raw(
                "AS told (leave text, answered bigint, refused bigint, " +
                  "first timestamptz, last timestamptz) ORDER BY told.leave " +
                  "ON CONFLICT (leave_id, project, service, instance) DO UPDATE SET " +
                  "answered = GREATEST(leave_changes.answered, EXCLUDED.answered), " +
                  "refused = GREATEST(leave_changes.refused, EXCLUDED.refused), " +
                  "first_at = LEAST(leave_changes.first_at, EXCLUDED.first_at), " +
                  "last_at = GREATEST(leave_changes.last_at, EXCLUDED.last_at)"
              )
          )
        )
      ): Unit

  def of(leave: String): Vector[ServiceChanges] =
    await(
      _.query(
        SqlFragment.raw(
          "SELECT project, service, sum(answered)::bigint AS answered, " +
            "sum(refused)::bigint AS refused, min(first_at) AS first_at, max(last_at) AS last_at " +
            "FROM leave_changes "
        ) ++ sql"WHERE leave_id = $leave GROUP BY project, service ORDER BY project, service"
      ) { row =>
        def at(column: String) =
          Some(row.get(column, classOf[java.time.OffsetDateTime]).toInstant)
        ServiceChanges(
          row.get("project", classOf[String]),
          row.get("service", classOf[String]),
          row.get("answered", classOf[java.lang.Long]).longValue,
          row.get("refused", classOf[java.lang.Long]).longValue,
          at("first_at"),
          at("last_at")
        )
      }
    )

  def remove(leave: String): Unit =
    await(_.execute(sql"DELETE FROM leave_changes WHERE leave_id = $leave")): Unit

object PostgresLeaveChanges:

  /** How long a report is waited for, the wait for a connection of the pool included. */
  val Within: FiniteDuration = 10.seconds

  /**
   * How long its statement may run. The pool may take half of `timeout` to hand over a connection
   * (`acquire-timeout`, five seconds), and what is left is for the statement and for ending it.
   */
  private[leaves] def statementWithin(timeout: FiniteDuration): FiniteDuration = timeout * 2 / 5

  /** One node at a time makes the table: two making it at once is an error, not a wait. */
  val Schema: Vector[String] = Vector(
    "SELECT pg_advisory_xact_lock(hashtext('leave_changes'))",
    """CREATE TABLE IF NOT EXISTS leave_changes (
      |  leave_id TEXT NOT NULL,
      |  project TEXT NOT NULL,
      |  service TEXT NOT NULL,
      |  instance TEXT NOT NULL,
      |  answered BIGINT NOT NULL,
      |  refused BIGINT NOT NULL,
      |  first_at TIMESTAMPTZ NOT NULL,
      |  last_at TIMESTAMPTZ NOT NULL,
      |  PRIMARY KEY (leave_id, project, service, instance)
      |)""".stripMargin
  )
