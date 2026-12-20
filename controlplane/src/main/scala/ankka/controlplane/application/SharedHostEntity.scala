package ankka.controlplane.application

import ankka.controlplane.domain.*
import ankka.controlplane.domain.SharedHostEvent.*
import ankka.core.*
import ankka.core.Serializers.given
import ankka.sdk.*

/**
 * The installation's record of its shared database host (feature 071, research R20): every restore
 * a platform administrator asked for, and every switch of the projects on it. There is one, with
 * one id, and it is the installation's audit of both. How far a restore has got is never here: each
 * project on the host reports its own.
 */
final class SharedHostEntity extends EventSourcedEntity[SharedHost, SharedHostEvent]:

  def emptyState: SharedHost = SharedHost()

  def applyEvent(event: SharedHostEvent): SharedHost = event match
    case SharedRestoreRequested(name, line, targetTime, actor, at) =>
      currentState.copy(restores =
        currentState.restores :+ SharedRestore(name, line, targetTime, actor, at)
      )
    case SharedHostSwitched(from, to, actor, at) =>
      currentState.copy(
        line = to,
        switches = currentState.switches :+ SharedSwitch(from, to, actor, at)
      )

  def requestRestore(request: RequestRestore): Effect[Done] =
    if currentState.restores.exists(_.name == request.name) then
      effects.error(s"a restore named ${request.name} already exists", ErrorCode.Conflict)
    else
      effects
        .persist(SharedRestoreRequested(request.name, request.line, request.targetTime, actor, at))
        .thenReply(_ => Done)

  /** Records a switch, once made; one to where the projects already are records nothing. */
  def switched(to: String): Effect[Done] =
    if currentState.line == to then effects.reply(Done)
    else effects.persist(SharedHostSwitched(currentState.line, to, actor, at)).thenReply(_ => Done)

  def get: ReadOnlyEffect[SharedHost] = effects.reply(currentState)

  private def attribution: Option[Attribution] = Attribution.from(commandContext.metadata)
  private def actor: Option[Actor]             = attribution.map(_.actor)
  private def at: Option[java.time.Instant]    = attribution.map(_.at)

object SharedHostEntity
    extends EventSourcedEntity.Companion[SharedHostEntity, SharedHost, SharedHostEvent](
      componentId = ComponentId("shared-database-host"),
      stateSerializer = Codecs.serializer[SharedHost]("shared-database-host"),
      eventSerializer = Codecs.serializer[SharedHostEvent]("shared-database-host-event")
    ):

  /** The one there is. */
  val Id: EntityId = EntityId("installation")

  given requestSerializer: Serializer[RequestRestore] =
    Codecs.serializer[RequestRestore]("request-shared-restore")
  given stateReply: Serializer[SharedHost] = Codecs.serializer[SharedHost]("shared-database-host")

  def create(context: EventSourcedEntityContext) = new SharedHostEntity

  val requestRestore = command("request-restore")(_.requestRestore)
  val switched       = command("switched")(_.switched)
  val get            = query("get")(_.get)
