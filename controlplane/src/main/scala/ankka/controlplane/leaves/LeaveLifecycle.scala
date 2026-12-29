package ankka.controlplane.leaves

import ankka.controlplane.api.LeaveEnd
import ankka.controlplane.application.{OrganizationEntity, ServiceEntity}
import ankka.controlplane.domain.{
  Attribution,
  MembershipAnswer,
  OrganizationEvent,
  ServiceEvent,
  ServiceKey
}
import ankka.core.{Codecs, CommandError, ComponentId, EntityId, ErrorCode, Serializer}
import ankka.runtime.{AnkkaService, RuntimeExtension}
import ankka.sdk.*
import org.apache.pekko.actor.Cancellable
import org.slf4j.LoggerFactory

import java.time.{Clock, Instant}
import scala.concurrent.duration.{DurationInt, FiniteDuration}
import scala.jdk.DurationConverters.*
import scala.util.control.NonFatal

/** A service that was deleted, or stopped declaring that it acts for people, and when. */
final case class ServiceGone(project: String, name: String, at: Instant)

object ServiceGone:
  given Serializer[ServiceGone] = Codecs.serializer[ServiceGone]("service-gone")

/** An organization whose owner refused acting for people for it, and when. */
final case class ActingEnded(organization: String, at: Instant)

object ActingEnded:
  given Serializer[ActingEnded] = Codecs.serializer[ActingEnded]("acting-ended")

/**
 * Ends leaves nobody asked to end (feature 073): a service's, with the service; those of an
 * organization's services, when its owner refuses acting for people; and every one, when the
 * installation comes to refuse it. Where only leaves that allow changes are refused (feature 074),
 * only those end. Each leave is found in the listing and ended by the leave itself, so ending one
 * twice changes nothing.
 *
 * The refusal is a setting, so it arrives with a restart: every instance looks while the setting
 * says so, and a leave an instance of the release before still gave is ended at the next look. The
 * routes refuse by the setting meanwhile.
 */
final class LeaveEnding(
    settings: => LeaveSettings,
    clock: Clock = Clock.systemUTC(),
    index: Option[LeaveIndex] = None,
    every: FiniteDuration = LeaveEnding.Every
) extends RuntimeExtension:

  private val log = LoggerFactory.getLogger("ankka.controlplane.leaves")

  @volatile private var running: Option[AnkkaService] = None
  @volatile private var looking: Option[Cancellable]  = None

  val name: String = "leave-ending"

  def start(service: AnkkaService): Unit =
    running = Some(service)
    looking = Some(
      service.system.scheduler
        .scheduleWithFixedDelay(java.time.Duration.ZERO, every.toJava, () => look(), virtual)
    )

  override def stop(): Unit =
    looking.foreach(_.cancel())
    looking = None
    running = None

  private def virtual = ankka.runtime.AnkkaExecutors.virtual

  private def look(): Unit =
    try pass()
    catch
      case NonFatal(failure) =>
        log.warn("the leaves of an installation that refuses them could not be ended yet", failure)

  /** Ends every standing leave the installation refuses: all of them, or those that change. */
  def pass(): Unit =
    if !settings.admitted then
      val standing = rows.ask(LeaveRows.standing).toVector
      standing.foreach(end(_, LeaveEnd.Refused))
      if standing.nonEmpty then
        log.info("ended {} leave(s): {}", standing.size, LeaveSettings.Refusal)
    else if !settings.changing then
      val standing = rows.ask(LeaveRows.standing).filter(_.terms.allowsChanges).toVector
      standing.foreach(refuseChanges)
      if standing.nonEmpty then
        log.info("ended {} leave(s): {}", standing.size, LeaveSettings.ChangesRefusal)

  /** Ends what a gone service was given before it went, and nothing it was given since. */
  def withService(gone: ServiceGone): Unit =
    rows
      .ask(LeaveRows.standingOf, "project" -> gone.project, "name" -> gone.name)
      .filter(_.givenAt.forall(!_.isAfter(gone.at)))
      .foreach(end(_, LeaveEnd.WithService))

  /**
   * Ends what the services of an organization hold when it refuses acting for people. While it
   * refuses that is every leave, one given in the moment the refusal was being written included.
   * Once it is admitted again, only what was given before the refusal.
   */
  def withRefusal(refused: ActingEnded): Unit =
    refusedBy(refused, _.actingRefused).foreach(end(_, LeaveEnd.Refused))

  /** The same, when it refuses leaves that allow changes: those, and no read-only one. */
  def withChangesRefused(refused: ActingEnded): Unit =
    refusedBy(refused, _.changesRefused).filter(_.terms.allowsChanges).foreach(refuseChanges)

  private def refusedBy(
      refused: ActingEnded,
      still: MembershipAnswer => Boolean
  ): Vector[Leave] =
    lazy val refuses = still(
      service.componentClient
        .forEventSourcedEntity(EntityId(refused.organization))
        .call(OrganizationEntity.roleOf)
        .invoke("")
    )
    rows
      .ask(LeaveRows.standingIn, "organization" -> refused.organization)
      .filter(leave => leave.givenAt.forall(!_.isAfter(refused.at)) || refuses)
      .toVector

  private def service: AnkkaService =
    running.getOrElse(throw IllegalStateException("the control plane has not started"))

  private def rows = service.viewClient.forView(LeaveRows)

  private def end(leave: Leave, how: LeaveEnd): Unit =
    ending(leave)(_.call(LeaveEntity.end).withMetadata(platform).invoke(how): Unit)

  private def refuseChanges(leave: Leave): Unit =
    ending(leave)(_.call(LeaveEntity.refuseChanges).withMetadata(platform).invoke(): Unit)

  private def platform = Attribution(Attribution.platform, clock.instant()).metadata

  private def ending(leave: Leave)(told: EventSourcedEntityCalls => Unit): Unit =
    try
      told(service.componentClient.forEventSourcedEntity(EntityId(leave.id)))
      index.foreach(_.evict(leave.id))
    catch case e: CommandError if e.code == ErrorCode.NotFound => ()

object LeaveEnding:
  /** How often an installation that refuses acting for people looks for a leave still standing. */
  val Every: FiniteDuration = 1.minute

/**
 * Ends a service's leaves when it is deleted, and when a descriptor is applied that no longer
 * declares that it acts for people. A service applied again under the same name was given nothing.
 *
 * The listing it finds them in follows the leaves a moment behind, so one given just before the
 * service went may not be in it yet: a second look follows a minute after. Until then the token
 * route refuses by the descriptor itself, and a service applied again is held to the time it went.
 */
final class LeaveLifecycle(
    ending: LeaveEnding,
    timers: () => TimerScheduler,
    clock: () => Clock
) extends Consumer[ServiceEvent, Nothing]:

  import ServiceEvent.*

  def onMessage(event: ServiceEvent): Effect =
    event match
      case ServiceDeleted(_, at)                                                => gone(at)
      case applied: ServiceApplied if !applied.descriptor.service.actsForPeople =>
        gone(applied.at)
      case _ => ()
    effects.ignore()

  private def gone(at: Option[Instant]): Unit =
    ServiceKey.parse(messageContext.subject).foreach { key =>
      val service = ServiceGone(key.projectId, key.name, at.getOrElse(clock().instant()))
      ending.withService(service)
      LeaveTimers.lookAgain(timers(), service)
    }

object LeaveLifecycle:
  def companion(
      ending: LeaveEnding,
      timers: () => TimerScheduler,
      clock: () => Clock
  ): Consumer.Companion[LeaveLifecycle, ServiceEvent, Nothing] =
    new Consumer.Companion[LeaveLifecycle, ServiceEvent, Nothing](
      componentId = ComponentId("leave-lifecycle"),
      source = ChangeSource.eventsOf(ServiceEntity)
    ):
      def create(ctx: ConsumerContext): LeaveLifecycle =
        new LeaveLifecycle(ending, timers, clock)

/**
 * Ends the leaves of an organization's own services when an owner refuses acting for people for it,
 * and those of them that allow changes when an owner refuses only those. Admitting it again brings
 * none back. The listing follows a moment behind, so a second look follows, as it does for a
 * service that went; the routes refuse by the organization meanwhile.
 */
final class LeaveRefusals(
    ending: LeaveEnding,
    timers: () => TimerScheduler,
    clock: () => Clock
) extends Consumer[OrganizationEvent, Nothing]:

  def onMessage(event: OrganizationEvent): Effect =
    event match
      case OrganizationEvent.ActingRefused(_, at) =>
        val refused = ActingEnded(messageContext.subject, at.getOrElse(clock().instant()))
        ending.withRefusal(refused)
        LeaveTimers.lookAgain(timers(), refused)
      case OrganizationEvent.ChangeLeavesRefused(_, at) =>
        val refused = ActingEnded(messageContext.subject, at.getOrElse(clock().instant()))
        ending.withChangesRefused(refused)
        LeaveTimers.lookAgainAtChanges(timers(), refused)
      case _ => ()
    effects.ignore()

object LeaveRefusals:
  def companion(
      ending: LeaveEnding,
      timers: () => TimerScheduler,
      clock: () => Clock
  ): Consumer.Companion[LeaveRefusals, OrganizationEvent, Nothing] =
    new Consumer.Companion[LeaveRefusals, OrganizationEvent, Nothing](
      componentId = ComponentId("leave-refusals"),
      source = ChangeSource.eventsOf(OrganizationEntity)
    ):
      def create(ctx: ConsumerContext): LeaveRefusals =
        new LeaveRefusals(ending, timers, clock)
