package ankka.controlplane.leaves

import ankka.controlplane.domain.Attribution
import ankka.core.{CommandError, ComponentId, EntityId, ErrorCode}
import ankka.core.Serializers.given
import ankka.sdk.*

import java.time.{Clock, Duration}
import scala.concurrent.duration.DurationLong

/**
 * What a leave's timer does (feature 073): asks the leave to record that its times have passed. A
 * read never waits for it; it is what puts the lapse and the end at the bound on the record, and in
 * the person's list, of a leave nobody asks after.
 */
final class LeaveTimers(context: TimedActionContext) extends TimedAction:

  def due(leave: String): Effect =
    try
      val state = context.componentClient
        .forEventSourcedEntity(EntityId(leave))
        .call(LeaveEntity.lapse)
        .withMetadata(Attribution(Attribution.platform, context.clock.instant()).metadata)
        .invoke()
      // Set again for the bound when the leave was given while this was on its way.
      state.due.foreach(at => LeaveTimers.set(context.timers, context.clock, leave, at))
      effects.done()
    catch case e: CommandError if e.code == ErrorCode.NotFound => effects.done()

object LeaveTimers extends TimedAction.Companion[LeaveTimers](ComponentId("leave-timers")):

  def create(context: TimedActionContext): LeaveTimers = new LeaveTimers(context)

  val due = handler("due")(_.due)

  def nameOf(leave: String): String = s"leave-$leave"

  def set(timers: TimerScheduler, clock: Clock, leave: String, at: java.time.Instant): Unit =
    val delay = Duration.between(clock.instant(), at).toMillis.max(0L)
    timers.createSingleTimer(nameOf(leave), delay.millis, due.deferred(leave))

/**
 * Keeps each leave's one timer set for the next moment that changes it: `openUntil` once asked, the
 * bound once given, and none after. A consumer of the leave's own events, because an entity sets no
 * timer and a timer set by the endpoint would be lost with it between the two writes.
 */
final class LeaveDeadlines(timers: () => TimerScheduler, clock: () => Clock)
    extends Consumer[LeaveEvent, Nothing]:

  import LeaveEvent.*

  def onMessage(event: LeaveEvent): Effect =
    val leave = messageContext.subject
    event match
      case asked: LeaveAsked    => LeaveTimers.set(timers(), clock(), leave, asked.openUntil)
      case answered: LeaveGiven => LeaveTimers.set(timers(), clock(), leave, answered.bound)
      case _: LeaveDeclined | _: LeaveLapsed | _: LeaveEnded =>
        timers().delete(LeaveTimers.nameOf(leave))
    effects.ignore()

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
