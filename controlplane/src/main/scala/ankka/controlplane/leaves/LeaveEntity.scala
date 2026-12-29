package ankka.controlplane.leaves

import ankka.controlplane.api.{LeaveEnd, LeaveTerms}
import ankka.controlplane.domain.{Actor, Attribution}
import ankka.controlplane.leaves.LeaveEvent.*
import ankka.core.*
import ankka.core.Serializers.given
import ankka.sdk.*

import java.time.Instant

/**
 * One leave (feature 073), its id the digest of the code it is answered by. It is the one writer of
 * everything that happens to the leave, so it is answered at most once, and no token is issued
 * under one that has ended: issuing asks `standing`. Who may do each is the endpoint's question.
 *
 * Its times decide before its timer does. A command that arrives after `openUntil` or the bound
 * finds the leave lapsed or ended, and records that first.
 */
final class LeaveEntity(context: EventSourcedEntityContext)
    extends EventSourcedEntity[Leave, LeaveEvent]:

  def emptyState: Leave = Leave(context.entityId)

  def applyEvent(event: LeaveEvent): Leave = LeaveEntity.folded(currentState, event)

  def ask(request: AskLeave): Effect[Leave] =
    if currentState.exists then
      effects.error("a leave was already asked for under that code", ErrorCode.Conflict)
    else
      request.terms.problems.headOption match
        case Some(problem) => effects.error(problem)
        case None          =>
          effects
            .persist(
              LeaveAsked(
                request.service,
                request.terms,
                now.plus(Leave.OpenFor),
                actor,
                Some(now)
              )
            )
            .thenReply(identity)

  /** Given, or found lapsed: the reply says which, as the leave now stands. */
  def give(request: GiveLeave): Effect[Leave] =
    whenOpen {
      if request.lasts <= 0 then effects.error("a leave lasts longer than no time")
      else
        effects
          .persist(LeaveGiven(request.person, now.plusSeconds(request.lasts), actor, Some(now)))
          .thenReply(identity)
    }

  def decline(person: LeaveGiver): Effect[Leave] =
    whenOpen(effects.persist(LeaveDeclined(person, actor, Some(now))).thenReply(identity))

  /** Ended by `how`. One that has already ended keeps how it did, and the reply says it. */
  def end(how: LeaveEnd): Effect[Leave] =
    currentState.asOf(now).state match
      case Some(LeaveState.Given) =>
        effects.persist(LeaveEnded(how, actor, Some(now))).thenReply(identity)
      case Some(LeaveState.Ended) => settled
      case _                      => effects.error(Leave.NoSuchLeave, ErrorCode.NotFound)

  /**
   * Ends a leave that allows changes, because those are refused now and no other is. A command of
   * its own, so an instance of the release before refuses it and does not end the leave as one
   * refused altogether.
   */
  def refuseChanges: Effect[Leave] =
    if currentState.terms.allowsChanges && currentState.asOf(now).state.contains(LeaveState.Given)
    then
      effects
        .persist(LeaveEnded(LeaveEnd.Refused, actor, Some(now), Some(LeaveEnd.OfChanges)))
        .thenReply(identity)
    else lapse

  /** The timer's: records what the leave's times have already decided, and nothing before then. */
  def lapse: Effect[Leave] =
    if !currentState.exists then effects.error(Leave.NoSuchLeave, ErrorCode.NotFound)
    else settled

  /** The timer's, last: a leave over for as long as one is kept is deleted, and no other is. */
  def forget: Effect[Done] =
    if !currentState.exists then effects.reply(Done)
    else if currentState.keptUntil.exists(!_.isAfter(now)) then
      effects.deleteEntity().thenReply(_ => Done)
    else effects.reply(Done)

  def get: ReadOnlyEffect[Leave] =
    if !currentState.exists then effects.error(Leave.NoSuchLeave, ErrorCode.NotFound)
    else effects.reply(currentState)

  /**
   * The leave, when a token may be issued under it to that service at that moment. A leave given to
   * another service, or never given, is no leave; one that has ended says how it did.
   */
  def standing(ask: StandingAsk): ReadOnlyEffect[Leave] =
    val leave = currentState.asOf(ask.at)
    if !leave.service.is(ask.project, ask.name) then
      effects.error(Leave.NoSuchLeave, ErrorCode.NotFound)
    else
      (leave.state, leave.ended) match
        case (Some(LeaveState.Given), _)           => effects.reply(leave)
        case (Some(LeaveState.Ended), Some(ended)) =>
          effects.error(ended.sentence, ErrorCode.Conflict)
        case _ => effects.error(Leave.NoSuchLeave, ErrorCode.NotFound)

  /** An answer to a request that is open. To any other it is an answer to a code never issued. */
  private def whenOpen(answer: => Effect[Leave]): Effect[Leave] =
    currentState.asOf(now).state match
      case Some(LeaveState.Asked)                                                   => answer
      case Some(LeaveState.Lapsed) if currentState.state.contains(LeaveState.Asked) => settled
      case _ => effects.error(Leave.NotOpen, ErrorCode.NotFound)

  /** Records what the leave's times have decided, if they have and nothing recorded it yet. */
  private def settled: Effect[Leave] =
    val due = currentState.due.filterNot(_.isAfter(now))
    (currentState.state, due) match
      case (Some(LeaveState.Asked), Some(_)) =>
        effects.persist(LeaveLapsed(None, Some(now))).thenReply(identity)
      case (Some(LeaveState.Given), Some(bound)) =>
        effects.persist(LeaveEnded(LeaveEnd.AtBound, None, Some(bound))).thenReply(identity)
      case _ => effects.reply(currentState)

  private def attribution: Option[Attribution] = Attribution.from(commandContext.metadata)
  private def actor: Option[Actor]             = attribution.map(_.actor)
  // The attribution's time when the endpoint gave one; otherwise the moment the command arrived.
  private def now: Instant = attribution.map(_.at).getOrElse(Instant.now())

object LeaveEntity
    extends EventSourcedEntity.Companion[LeaveEntity, Leave, LeaveEvent](
      componentId = ComponentId("leave"),
      stateSerializer = Codecs.serializer[Leave]("leave"),
      eventSerializer = Codecs.serializer[LeaveEvent]("leave-event")
    ):

  given Serializer[Leave]       = Codecs.serializer[Leave]("leave")
  given Serializer[AskLeave]    = Codecs.serializer[AskLeave]("ask-leave")
  given Serializer[GiveLeave]   = Codecs.serializer[GiveLeave]("give-leave")
  given Serializer[LeaveGiver]  = Codecs.serializer[LeaveGiver]("leave-giver")
  given Serializer[StandingAsk] = Codecs.serializer[StandingAsk]("standing-ask")
  given Serializer[LeaveEnd]    = Codecs.serializer[LeaveEnd]("leave-end")

  def create(context: EventSourcedEntityContext) = new LeaveEntity(context)

  val ask     = command("ask")(_.ask)
  val give    = command("give")(_.give)
  val decline = command("decline")(_.decline)
  val end     = command("end")(_.end)
  val lapse   = command("lapse")(_.lapse)

  val refuseChanges = command("refuse-changes")(_.refuseChanges)

  val forget   = command("forget")(_.forget)
  val get      = query("get")(_.get)
  val standing = query("standing")(_.standing)

  /** What an event makes of a leave: the entity's fold, and the listing's. */
  def folded(s: Leave, event: LeaveEvent): Leave =
    event match
      case LeaveAsked(service, terms, openUntil, _, at) =>
        s.copy(
          state = Some(LeaveState.Asked),
          service = service,
          terms = terms,
          askedAt = at,
          openUntil = Some(openUntil)
        )
      case LeaveGiven(person, bound, _, at) =>
        s.copy(
          state = Some(LeaveState.Given),
          person = Some(person),
          givenAt = at,
          bound = Some(bound)
        )
      case LeaveDeclined(person, _, _) =>
        s.copy(state = Some(LeaveState.Declined), person = Some(person))
      case _: LeaveLapsed                 => s.copy(state = Some(LeaveState.Lapsed))
      case LeaveEnded(how, actor, at, of) =>
        s.copy(
          state = Some(LeaveState.Ended),
          ended = Some(LeaveClosed(how, at.orElse(s.bound).getOrElse(Instant.EPOCH), actor, of))
        )
