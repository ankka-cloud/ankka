package ankka.controlplane.application

import ankka.controlplane.api.{OrganizationDetail, Quota, Role}
import ankka.controlplane.domain.{Actor, OrganizationEvent, UsageRecord}
import ankka.controlplane.domain.OrganizationEvent.*
import ankka.core.{Codecs, ComponentId}
import ankka.sdk.*

import java.time.Instant

/**
 * One row per organization, for listings — and, since feature 008, for *scoping* them: the row
 * carries the subjects of its members and owners and the emails it has invited, so
 * `GET /organizations` can ask the view "which organizations is this caller in" with one
 * containment query, and never has to open an entity to draw a list.
 *
 * A view lags; that is fine for a listing and never for enforcement, which reads the entity
 * (FR-021). The row holds subject ids only, never a role's worth of trust: whether the caller *may*
 * do something is always the entity's answer.
 *
 * `disabledBy` and `disabledAt` are the actor and time of the most recent disable or enable. The
 * projector's sweep reads them so that a suspension it performs is attributed to the administrator
 * who disabled the organization, exactly as the trigger attributes one — which path got there first
 * is a race, and the history must not depend on it. A row written before these fields existed
 * decodes with `None`, and the sweep then attributes to the platform.
 */
final case class OrganizationRow(
    id: String,
    name: String,
    disabled: Boolean = false,
    members: Vector[String] = Vector.empty,
    owners: Vector[String] = Vector.empty,
    invitations: Vector[String] = Vector.empty,
    disabledBy: Option[Actor] = None,
    disabledAt: Option[Instant] = None,
    quota: Option[Quota] = None,
    record: UsageRecord = UsageRecord(),
    /** The projects of each member who is not a member of every one (feature 073). */
    limits: Map[String, Set[String]] = Map.empty,
    /** The projects each invitation names, by its email, for its claim to take over. */
    invitedTo: Map[String, Set[String]] = Map.empty,
    actingRefused: Boolean = false,
    changesRefused: Boolean = false
):
  def detail: OrganizationDetail =
    OrganizationDetail(id, name, disabled, quota, record.usage, actingRefused, changesRefused)

  /** The projects `subject` is a member of, when they are not a member of every one. */
  def limitOf(subject: String): Option[Set[String]] = limits.get(subject)
  def roleOf(subject: String): Option[Role]         =
    if owners.contains(subject) then Some(Role.Owner)
    else if members.contains(subject) then Some(Role.Member)
    else None

final class OrganizationRowsView extends View[OrganizationEvent, OrganizationRow]:

  private def row = rowState.getOrElse(OrganizationRow(updateContext.subject, ""))

  private def withMember(subject: String, role: Role): OrganizationRow =
    val r = row
    r.copy(
      members = (r.members :+ subject).distinct,
      owners =
        if role == Role.Owner then (r.owners :+ subject).distinct
        else r.owners.filterNot(_ == subject),
      limits = if role == Role.Owner then r.limits - subject else r.limits
    )

  def onChange(event: OrganizationEvent): Effect = event match
    case OrganizationCreated(name, creator, _, owner) =>
      val created = row.copy(name = name)
      // The same rule as the entity's fold: a named owner is the first member, else the creator.
      effects.updateRow(
        owner
          .map(_.subject)
          .orElse(creator.map(_.subject))
          .fold(created)(subject =>
            created.copy(members = Vector(subject), owners = Vector(subject))
          )
      )
    case OrganizationRenamed(name, _, _)         => effects.updateRow(row.copy(name = name))
    case _: OrganizationDeleted                  => effects.deleteRow()
    case MemberInvited(email, _, _, _, projects) =>
      effects.updateRow(
        row.copy(
          invitations = (row.invitations :+ email).distinct,
          invitedTo = row.invitedTo ++ projects.map(email -> _)
        )
      )
    case InvitationRevoked(email, _, _) =>
      effects.updateRow(
        row.copy(
          invitations = row.invitations.filterNot(_ == email),
          invitedTo = row.invitedTo - email
        )
      )
    case InvitationClaimed(email, subject, _, _, _, projects) =>
      // The role is on the entity; the row learns it from the invitation it saw invited. Owner
      // invitations are rare, and a claim of one is followed by the entity's own answer anyway.
      effects.updateRow(
        row.copy(
          invitations = row.invitations.filterNot(_ == email),
          members = (row.members :+ subject).distinct,
          limits = row.limits ++ projects.orElse(row.invitedTo.get(email)).map(subject -> _),
          invitedTo = row.invitedTo - email
        )
      )
    case MemberAdded(subject, role, _, _, _, _) => effects.updateRow(withMember(subject, role))
    case MemberRemoved(subject, _, _)           =>
      effects.updateRow(
        row.copy(
          members = row.members.filterNot(_ == subject),
          owners = row.owners.filterNot(_ == subject),
          limits = row.limits - subject
        )
      )
    case MemberLimited(subject, projects, _, _) =>
      effects.updateRow(row.copy(limits = row.limits + (subject -> projects)))
    case MemberLimitRemoved(subject, _, _) =>
      effects.updateRow(row.copy(limits = row.limits - subject))
    case _: ActingRefused        => effects.updateRow(row.copy(actingRefused = true))
    case _: ActingAdmitted       => effects.updateRow(row.copy(actingRefused = false))
    case _: ChangeLeavesRefused  => effects.updateRow(row.copy(changesRefused = true))
    case _: ChangeLeavesAdmitted => effects.updateRow(row.copy(changesRefused = false))
    case MemberRoleChanged(subject, role, _, _) => effects.updateRow(withMember(subject, role))
    case OrganizationDisabled(actor, at)        =>
      effects.updateRow(row.copy(disabled = true, disabledBy = actor, disabledAt = at))
    case OrganizationEnabled(actor, at) =>
      effects.updateRow(row.copy(disabled = false, disabledBy = actor, disabledAt = at))
    // Quotas (feature 015): the listing shows them; the entity enforces them. The same fold as the
    // entity's, so the two cannot disagree about a count.
    case QuotaSet(quota, _, _) => effects.updateRow(row.copy(quota = Some(quota)))
    case _: QuotaCleared       => effects.updateRow(row.copy(quota = None))
    case usage @ (_: ProjectReserved | _: ProjectReleased | _: ServiceReserved |
        _: ServiceReleased | _: UsageReconciled) =>
      val counted = row.copy(record = row.record.fold(usage))
      effects.updateRow(usage match
        case ProjectReleased(projectId, _, _) =>
          counted.copy(
            limits = row.limits.view.mapValues(_ - projectId).toMap,
            invitedTo = row.invitedTo.view.mapValues(_ - projectId).toMap
          )
        case _ => counted)
    // Grants to the organization's machines are read from the entity, whose record is exact.
    case _: GrantRecorded => effects.ignore()

object OrganizationRows
    extends View.Companion[OrganizationRowsView, OrganizationEvent, OrganizationRow](
      componentId = ComponentId("organization-rows"),
      source = ChangeSource.eventsOf(OrganizationEntity),
      rowSerializer = Codecs.serializer[OrganizationRow]("organization-row")
    ):
  def create(ctx: ViewComponentContext) = new OrganizationRowsView
