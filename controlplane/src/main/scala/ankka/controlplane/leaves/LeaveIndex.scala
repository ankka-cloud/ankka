package ankka.controlplane.leaves

import ankka.controlplane.api.ServiceName
import ankka.controlplane.auth.JournalFollower
import ankka.http.VerifiedLeave
import ankka.runtime.{AnkkaService, JournalRecord, RuntimeExtension}
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.persistence.query.typed.EventEnvelope
import org.apache.pekko.persistence.query.{NoOffset, Offset, PersistenceQuery}
import org.apache.pekko.persistence.r2dbc.query.scaladsl.R2dbcReadJournal
import org.apache.pekko.persistence.{Persistence, typed}
import org.apache.pekko.stream.scaladsl.{Keep, Sink}
import org.apache.pekko.stream.{KillSwitches, UniqueKillSwitch}
import org.slf4j.LoggerFactory

import java.time.{Clock, Duration, Instant}
import java.util.concurrent.ConcurrentHashMap
import scala.concurrent.ExecutionContext
import scala.util.control.NonFatal

/**
 * Every standing leave, in this node's memory, so the ACL can admit a token under one without I/O
 * (feature 073, R4). Built and kept as `DeployTokenIndex` is, for its reasons: a cold replay whose
 * end is this node's readiness, a live query from there, and a write-through on the node that gave
 * or ended the leave. An ended leave's id is remembered for a while, so its giving, still on its
 * way through the live query, does not put it back.
 *
 * It decides whether a token already issued is admitted. Whether one may be issued is asked of the
 * leave itself.
 */
final class LeaveIndex(clock: Clock = Clock.systemUTC()) extends RuntimeExtension:

  import LeaveIndex.*

  private val log   = LoggerFactory.getLogger("ankka.controlplane.leaves")
  private val live  = new ConcurrentHashMap[String, Live]()
  private val asked = new ConcurrentHashMap[String, Asked]()
  private val ended = new ConcurrentHashMap[String, Instant]()
  private val late  = new ConcurrentHashMap[String, Late]()

  @volatile private var caughtUp                         = false
  @volatile private var switch: Option[UniqueKillSwitch] = None

  def name: String = "leaves"

  /** Not ready until this node has replayed the leaves: a cold index would refuse every token. */
  override def readiness: Option[() => Boolean] = Some(() => caughtUp)

  def ready: Boolean = caughtUp

  /**
   * Whether the token's leave stands, was given to that service by that person, and is unexpired.
   */
  def admits(token: VerifiedLeave): Boolean =
    val now = clock.instant()
    // Without the minute a token of another party's clock is allowed: this one signed it.
    token.expiresAt.isAfter(now) &&
    Option(live.get(token.acting.leave)).exists(leave =>
      leave.bound.isAfter(now) &&
        leave.service.is(token.acting.project, token.acting.service) &&
        leave.person == token.subject
    )

  /** Knows a leave now, on the node that gave it, without waiting for the journal. */
  def admit(leave: Leave): Unit =
    for person <- leave.person; bound <- leave.bound if !ended.containsKey(leave.id) do
      live.put(leave.id, Live(leave.service, person.subject, bound, leave.terms.services)): Unit

  /**
   * Whether a leave allows changes at `service`, or did until a while ago: a service tells what it
   * changed under a leave some seconds after it did, by when the leave may be over (feature 074).
   */
  def names(id: String, service: ServiceName): Boolean =
    val since = clock.instant().minus(NamedFor)
    Option(live.get(id)).exists(l => l.bound.isAfter(since) && l.services.contains(service)) ||
    Option(late.get(id)).exists(l => l.at.isAfter(since) && l.services.contains(service))

  /** Forgets a leave now, on the node that ended it. */
  def evict(id: String): Unit =
    remembered(ended, id, clock.instant())
    Option(live.remove(id)).foreach(over(late, id, _, clock.instant(), clock.instant()))

  def start(service: AnkkaService): Unit =
    given system: ActorSystem[?] = service.system
    given ExecutionContext       = system.executionContext
    val journal                  =
      PersistenceQuery(system).readJournalFor[R2dbcReadJournal](R2dbcReadJournal.Identifier)
    val maxSlice = Persistence(system).numberOfSlices - 1
    journal
      .currentEventsBySlices[JournalRecord](EntityType, 0, maxSlice, NoOffset)
      .runWith(Sink.fold(NoOffset: Offset)((_, envelope) => apply(envelope)))
      .onComplete {
        case scala.util.Success(resume) =>
          caughtUp = true
          log.info("leave index caught up with {} given leave(s)", live.size)
          follow(journal, resume)
        case scala.util.Failure(failure) =>
          log.error("leave index could not replay; this node will not become ready", failure)
      }

  override def stop(): Unit =
    switch.foreach(_.shutdown())
    switch = None
    live.clear()
    asked.clear()
    ended.clear()
    late.clear()

  private def follow(journal: R2dbcReadJournal, from: Offset)(using
      system: ActorSystem[?]
  ): Unit =
    val (killSwitch, done) = JournalFollower
      .follow(journal, EntityType, from)
      .viaMat(KillSwitches.single)(Keep.right)
      .toMat(Sink.foreach(envelope => apply(envelope): Unit))(Keep.both)
      .run()
    switch = Some(killSwitch)
    done.failed.foreach(failure => log.error("leave index stopped following", failure))(using
      system.executionContext
    )

  private def apply(envelope: EventEnvelope[JournalRecord]): Offset =
    val id = typed.PersistenceId.extractEntityId(envelope.persistenceId)
    decode(envelope.event).foreach(event =>
      fold(live, asked, ended, late, id, event, clock.instant())
    )
    envelope.offset

  private def decode(record: JournalRecord): Option[LeaveEvent] =
    if record.kind != JournalRecord.KindDomain then None
    else
      try Some(LeaveEntity.eventSerializer.fromBytes(record.payload))
      catch
        case NonFatal(failure) =>
          // Unknown is refused, which is the safe way to fail; the rest of the index is right.
          log.warn("skipping an unreadable leave event", failure)
          None

  private[ankka] def applyEvent(id: String, event: LeaveEvent): Unit =
    fold(live, asked, ended, late, id, event, clock.instant())

  private[ankka] def markCaughtUp(): Unit = caughtUp = true

object LeaveIndex:

  /** The persistence entity type leaves are written under. */
  val EntityType: String = LeaveEntity.componentId

  /** One given leave, as admitting a token under it needs it. */
  final case class Live(
      service: LeaveService,
      person: String,
      bound: Instant,
      /** Where it allows changes; empty for a read-only leave. */
      services: Vector[ServiceName] = Vector.empty
  )

  /** A leave asked for and not yet answered: who asked, and where it would allow changes. */
  final case class Asked(service: LeaveService, services: Vector[ServiceName] = Vector.empty)

  /** Where a leave that is over allowed changes, and when it was over. */
  final case class Late(services: Vector[ServiceName], at: Instant)

  /** How long after a leave is over what was changed under it may still be told. */
  val NamedFor: Duration = Duration.ofMinutes(10)

  private def over(
      late: ConcurrentHashMap[String, Late],
      id: String,
      leave: Live,
      at: Instant,
      now: Instant
  ): Unit =
    val since = now.minus(NamedFor)
    late.values.removeIf(!_.at.isAfter(since))
    if leave.services.nonEmpty && at.isAfter(since) then
      late.put(id, Late(leave.services, at)): Unit

  /**
   * How long an ended leave's id is kept: far longer than its giving can still be on its way, and
   * not for good, or every leave there ever was would be held on every node.
   */
  val EndedKeptFor: Duration = Duration.ofHours(1)

  /** Keeps `id` as ended, and lets go of those kept long enough. */
  private def remembered(
      ended: ConcurrentHashMap[String, Instant],
      id: String,
      now: Instant
  ): Unit =
    ended.values.removeIf(_.isBefore(now.minus(EndedKeptFor)))
    ended.put(id, now): Unit

  /**
   * The fold, over the maps, so a test drives it with no database. The asking names the service and
   * the giving the person, so a request is held until it is answered. An ended leave is removed,
   * and its id kept a while, whichever order its events reached this node in.
   */
  def fold(
      live: ConcurrentHashMap[String, Live],
      asked: ConcurrentHashMap[String, Asked],
      ended: ConcurrentHashMap[String, Instant],
      late: ConcurrentHashMap[String, Late],
      id: String,
      event: LeaveEvent,
      now: Instant
  ): Unit =
    import LeaveEvent.*
    event match
      case LeaveAsked(service, terms, _, _, _) =>
        if !ended.containsKey(id) then asked.put(id, Asked(service, terms.services)): Unit
      case LeaveGiven(person, bound, _, _) =>
        Option(asked.remove(id)).foreach { by =>
          if !ended.containsKey(id) then
            live.put(id, Live(by.service, person.subject, bound, by.services)): Unit
        }
      case _: LeaveDeclined | _: LeaveLapsed => asked.remove(id): Unit
      case over_ : LeaveEnded                =>
        remembered(ended, id, now)
        asked.remove(id)
        Option(live.remove(id)).foreach(over(late, id, _, over_.at.getOrElse(now), now))
