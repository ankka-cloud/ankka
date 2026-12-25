package ankka.controlplane.leaves

import ankka.core.{Codecs, ComponentId}
import ankka.sdk.*

/**
 * One row per leave, for the listings: a person's leaves, and a service's standing ones. The row is
 * the leave itself, folded as the entity folds it. Never what a token is issued by.
 */
final class LeaveRowsView extends View[LeaveEvent, Leave]:

  def onChange(event: LeaveEvent): Effect =
    val row = rowState.getOrElse(Leave(updateContext.subject))
    effects.updateRow(LeaveEntity.folded(row, event))

object LeaveRows
    extends View.Companion[LeaveRowsView, LeaveEvent, Leave](
      componentId = ComponentId("leave-rows"),
      source = ChangeSource.eventsOf(LeaveEntity),
      rowSerializer = Codecs.serializer[Leave]("leave-row")
    ):
  def create(ctx: ViewComponentContext) = new LeaveRowsView

  /** The leaves a person gave: standing, and ended since `since`; newest first. */
  val byPerson = query("by-person")(
    s"SELECT payload FROM $table WHERE payload::jsonb->'person'->>'subject' = :person " +
      "AND payload::jsonb->>'givenAt' IS NOT NULL " +
      "AND (payload::jsonb->'ended' IS NULL " +
      "OR CAST(payload::jsonb->'ended'->>'at' AS timestamptz) >= CAST(:since AS timestamptz)) " +
      "ORDER BY payload::jsonb->>'givenAt' DESC"
  )

  /** Every leave that nothing has ended. */
  val standing = query("standing")(
    s"SELECT payload FROM $table WHERE payload::jsonb->>'state' = 'given'"
  )

  /** The leaves given to a service that nothing has ended. */
  val standingOf = query("standing-of")(
    s"SELECT payload FROM $table WHERE payload::jsonb->>'state' = 'given' " +
      "AND payload::jsonb->'service'->>'project' = :project " +
      "AND payload::jsonb->'service'->>'name' = :name"
  )

  /** The leaves given to an organization's services that nothing has ended. */
  val standingIn = query("standing-in")(
    s"SELECT payload FROM $table WHERE payload::jsonb->>'state' = 'given' " +
      "AND payload::jsonb->'service'->>'organization' = :organization"
  )
