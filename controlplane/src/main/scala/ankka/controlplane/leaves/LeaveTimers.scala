package ankka.controlplane.leaves

import ankka.controlplane.domain.Attribution
import ankka.core.{CommandError, ComponentId, EntityId, ErrorCode}
import ankka.core.Serializers.given
import ankka.sdk.*

import java.time.{Clock, Duration, Instant}
import scala.concurrent.duration.{DurationInt, DurationLong, FiniteDuration}

/**
 * What a leave's timer does (feature 073): asks the leave to record that its times have passed, and
 * at the last of them, ninety days after it was over, deletes it with the counts of what was read
 * and changed under it. A read never waits for it; it is what puts the lapse and the end at the
 * bound on the record, and in the person's list, of a leave nobody asks after.
 */
final class LeaveTimers(
    context: TimedActionContext,
    reads: LeaveReads,
    changes: LeaveChanges,
    end: LeaveEnding
) extends TimedAction:

  def due(leave: String): Effect =
    val entity = context.componentClient.forEventSourcedEntity(EntityId(leave))
    val as     = Attribution(Attribution.platform, context.clock.instant()).metadata
    try
      val state = entity.call(LeaveEntity.lapse).withMetadata(as).invoke()
      if state.keptUntil.exists(!_.isAfter(context.clock.instant())) then
        // The counts first: a run cut short between the two finds the leave again and does both.
        reads.remove(leave)
        changes.remove(leave)
        entity.call(LeaveEntity.forget).withMetadata(as).invoke(): Unit
      else
        // Set again for the bound when the leave was given while this was on its way.
        state.due
          .orElse(state.keptUntil)
          .foreach(at => LeaveTimers.set(context.timers, context.clock, leave, at))
      effects.done()
    catch case e: CommandError if e.code == ErrorCode.NotFound => effects.done()

  /** A second look at the leaves of a service that is gone: see `LeaveLifecycle`. */
  def ended(service: ServiceGone): Effect =
    end.withService(service)
    effects.done()

  /** A second look at the leaves of an organization that refuses them: see `LeaveRefusals`. */
  def refused(organization: ActingEnded): Effect =
    end.withRefusal(organization)
    effects.done()

  /** The same, where only leaves that allow changes are refused (feature 074). */
  def changesRefused(organization: ActingEnded): Effect =
    end.withChangesRefused(organization)
    effects.done()

/** Hosts the timed action, over where the counts are kept. */
final class LeaveTimersHost(reads: LeaveReads, changes: LeaveChanges, end: LeaveEnding)
    extends TimedAction.Companion[LeaveTimers](LeaveTimers.Id):

  def create(context: TimedActionContext): LeaveTimers =
    new LeaveTimers(context, reads, changes, end)

  val due   = handler("due")(_.due)
  val ended = handler("service-gone")(_.ended)

  val refused = handler("acting-refused")(_.refused)

  // A name of its own: an instance of the release before would end the read-only leaves as well.
  val changesRefused = handler("change-leaves-refused")(_.changesRefused)

object LeaveTimers:

  val Id: ComponentId = ComponentId("leave-timers")

  /** The handlers by name, to schedule: what hosts them is made with the service. */
  private val calls =
    LeaveTimersHost(LeaveReads.none, LeaveChanges.none, LeaveEnding(LeaveSettings.default))

  def nameOf(leave: String): String = s"leave-$leave"

  def set(timers: TimerScheduler, clock: Clock, leave: String, at: Instant): Unit =
    val delay = Duration.between(clock.instant(), at).toMillis.max(0L)
    timers.createSingleTimer(nameOf(leave), delay.millis, calls.due.deferred(leave))

  /** Looks again at a gone service's leaves, once the listing has surely caught up. */
  def lookAgain(timers: TimerScheduler, gone: ServiceGone): Unit =
    timers.createSingleTimer(
      s"leaves-of-${gone.project}/${gone.name}",
      LookAgainAfter,
      calls.ended.deferred(gone)
    )

  /** The same, for the leaves of a refusing organization's services. */
  def lookAgain(timers: TimerScheduler, refused: ActingEnded): Unit =
    timers.createSingleTimer(
      s"leaves-refused-by-${refused.organization}",
      LookAgainAfter,
      calls.refused.deferred(refused)
    )

  /** The same, for those of them that allow changes. */
  def lookAgainAtChanges(timers: TimerScheduler, refused: ActingEnded): Unit =
    timers.createSingleTimer(
      s"change-leaves-refused-by-${refused.organization}",
      LookAgainAfter,
      calls.changesRefused.deferred(refused)
    )

  val LookAgainAfter: FiniteDuration = 1.minute

/**
 * Keeps each leave's one timer set for the next moment that changes it: `openUntil` once asked, the
 * bound once given, and once it is over the day it is deleted. A consumer of the leave's own
 * events, because an entity sets no timer and a timer set by the endpoint would be lost with it
 * between the two writes.
 */
final class LeaveDeadlines(timers: () => TimerScheduler, clock: () => Clock)
    extends Consumer[LeaveEvent, Nothing]:

  import LeaveEvent.*

  def onMessage(event: LeaveEvent): Effect =
    val leave = messageContext.subject
    event match
      case asked: LeaveAsked       => LeaveTimers.set(timers(), clock(), leave, asked.openUntil)
      case answered: LeaveGiven    => LeaveTimers.set(timers(), clock(), leave, answered.bound)
      case declined: LeaveDeclined => over(leave, declined.at)
      case lapsed: LeaveLapsed     => over(leave, lapsed.at)
      case ended: LeaveEnded       => over(leave, ended.at)
    effects.ignore()

  private def over(leave: String, at: Option[Instant]): Unit =
    val since = at.getOrElse(clock().instant())
    LeaveTimers.set(timers(), clock(), leave, since.plus(Leave.KeptFor))

object LeaveDeadlines:
  def companion(
      timers: () => TimerScheduler,
      clock: () => Clock
  ): Consumer.Companion[LeaveDeadlines, LeaveEvent, Nothing] =
    new Consumer.Companion[LeaveDeadlines, LeaveEvent, Nothing](
      componentId = ComponentId("leave-deadlines"),
      source = ChangeSource.eventsOf(LeaveEntity)
    ):
      def create(ctx: ConsumerContext): LeaveDeadlines = new LeaveDeadlines(timers, clock)
