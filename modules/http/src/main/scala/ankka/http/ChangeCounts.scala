package ankka.http

import ankka.runtime.leaves.{ChangeReporter, LeaveTotals}
import org.apache.pekko.actor.typed.ActorSystem

import java.time.{Clock, Duration}

/**
 * What this instance was asked to change under each leave, answered and refused apart (feature 074,
 * R10). Totals are whole since the leave was first counted, so a report of them made twice counts
 * once. Kept in memory: an instance that stops without warning loses what it had not yet reported.
 */
private[ankka] final class ChangeCounts(
    clock: Clock = Clock.systemUTC(),
    /** What is done in place of counting, where there is nobody to tell. */
    uncounted: Option[() => Unit] = None
):
  import ChangeCounts.*

  private var held = Map.empty[String, Held]
  private var run  = nextRun()

  /** One request under `acting`'s leave, answered with a change made, or refused. */
  private def count(acting: Acting, answered: Boolean): Unit =
    uncounted.fold(add(acting, answered))(_())

  private def add(acting: Acting, answered: Boolean): Unit = synchronized {
    val now    = clock.instant()
    val before = held
      .get(acting.leave)
      .fold(LeaveTotals(acting.leave, run, 0, 0, now, now))(_.totals)
    val after = before.copy(
      answered = before.answered + (if answered then 1 else 0),
      refused = before.refused + (if answered then 0 else 1),
      last = now
    )
    held += acting.leave -> Held(after, reported = false)
  }

  /** The rules of a leave refused a request: whatever the route, it is counted. */
  def refusedByRules(acting: Option[Acting]): Unit =
    acting.filter(_.allowsChanges).foreach(count(_, answered = false))

  /**
   * A route answered. Only one marked as changing for a person made, or refused, a change; a `GET`
   * its mark reaches, in an endpoint or a scope marked whole, still only read.
   */
  def answered(acting: Option[Acting], route: RouteFacts, outcome: => Option[Boolean]): Unit =
    if ChangeCounts.counted(route) then
      for
        who <- acting
        if who.allowsChanges
        yes <- outcome
      do count(who, yes)

  /**
   * Hands `take` every total that has moved since one was last taken, when any has; they are taken
   * when it answers true. A leave nobody has used for a while is then forgotten.
   */
  def report(take: Vector[LeaveTotals] => Boolean): Unit =
    val moved = synchronized(held.values.filterNot(_.reported).map(_.totals).toVector)
    if moved.isEmpty || take(moved) then
      synchronized {
        moved.foreach { sent =>
          // Counted again while it was being sent: what is held now is still to be told.
          if held.get(sent.leave).exists(_.totals == sent) then
            held += sent.leave -> Held(sent, reported = true)
        }
        val since = clock.instant().minus(KeptFor)
        val kept  = held.filterNot((_, h) => h.reported && h.totals.last.isBefore(since))
        // What is counted from here on is of another run: a leave forgotten and used again starts
        // from nothing, and would read as an older total of the run it was in.
        if kept.size < held.size then run = nextRun()
        held = kept
      }

  private[http] def leaves: Set[String] = synchronized(held.keySet)

private[ankka] object ChangeCounts:

  private final case class Held(totals: LeaveTotals, reported: Boolean)

  private def nextRun(): String = java.util.UUID.randomUUID().toString

  /** How long a leave's totals are held after its last request, once they have been taken. */
  val KeptFor: Duration = Duration.ofMinutes(10)

  /** Whether an answer of this route is a change made for a person, or one refused. */
  def counted(route: RouteFacts): Boolean = route.changesForPerson && !route.reads

  /** An HTTP answer as a change: made, refused, or neither, which is a fault or a bad request. */
  def ofStatus(status: Int): Option[Boolean] = status match
    case s if s < 400          => Some(true)
    case 401 | 403 | 404 | 409 => Some(false)
    case _                     => None

  /** The counts of a server of this service, reported to the control plane where there is one. */
  def reported(system: ActorSystem[?]): ChangeCounts =
    val reporter = ChangeReporter(system)
    val counts   = ChangeCounts(uncounted = Option.unless(reporter.counts)(reporter.uncounted))
    reporter.from(counts.report)
    counts
