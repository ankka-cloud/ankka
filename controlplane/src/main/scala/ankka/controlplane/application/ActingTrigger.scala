package ankka.controlplane.application

import ankka.controlplane.deploy.ServiceProjector
import ankka.controlplane.domain.OrganizationEvent
import ankka.controlplane.domain.OrganizationEvent.*
import ankka.core.ComponentId
import ankka.sdk.*

/**
 * Tells an organization's services that its owner refused acting for people, or admits it again
 * (feature 073), or did either of leaves that allow changes (feature 074): each project's resource
 * says so, and the file every pod already mounts with it.
 *
 * The latency half of a pair, as `SuspensionTrigger` is: the projector's sweep writes the same
 * resources, which covers a project whose row had not reached the listing when this ran.
 */
final class ActingTrigger(projector: ServiceProjector) extends Consumer[OrganizationEvent, Nothing]:

  def onMessage(event: OrganizationEvent): Effect =
    event match
      // Passed over with no cluster behind the control plane, as a new project's resource is.
      case _: ActingRefused | _: ActingAdmitted | _: ChangeLeavesRefused | _: ChangeLeavesAdmitted
          if projector.ready =>
        projector.actingChanged(messageContext.subject)
      case _ => ()
    effects.ignore()

object ActingTrigger:
  def companion(
      projector: ServiceProjector
  ): Consumer.Companion[ActingTrigger, OrganizationEvent, Nothing] =
    new Consumer.Companion[ActingTrigger, OrganizationEvent, Nothing](
      componentId = ComponentId("acting-trigger"),
      source = ChangeSource.eventsOf(OrganizationEntity)
    ):
      def create(ctx: ConsumerContext): ActingTrigger = new ActingTrigger(projector)
