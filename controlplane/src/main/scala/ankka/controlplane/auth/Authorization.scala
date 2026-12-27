package ankka.controlplane.auth

import ankka.controlplane.api.{ControlPlaneAcl, Role}
import ankka.controlplane.application.{OrganizationEntity, ProjectEntity}
import ankka.controlplane.domain.{Actor, Attribution}
import ankka.core.{CommandError, EntityId, ErrorCode, Metadata}
import ankka.http.{EndpointClients, Principal}

import java.time.Clock

/** A caller's standing in one organization, resolved and sufficient for what they asked. */
final case class Authorized(
    actor: Actor,
    role: Role,
    organizationId: String,
    disabled: Boolean,
    /** The projects a member of named projects is a member of; `None` for every other caller. */
    projects: Option[Set[String]] = None
)

/**
 * Who may do what, answered from the entities — never from a view (research R8).
 *
 * A project or service route resolves project → organization → the caller's role with two entity
 * calls, both in memory once the shard is warm, so removal from an organization is visible on the
 * very next request (FR-020). Non-membership on a read is the *same* answer as a missing id
 * (FR-022): an outsider learns nothing about which ids exist. A platform administrator passes every
 * check, and the attribution records that it was the role and not membership that let them through
 * (FR-012).
 *
 * Two things narrow a caller below their role (feature 073). A member of named projects is told any
 * other project of the organization does not exist, and is refused what is the organization's own,
 * as a deploy token scoped to a project is. A service acting for a person opens nothing of an
 * organization whose owner refuses it.
 */
final class Authorization(clients: EndpointClients, clock: Clock):

  private val claims = InvitationClaim(clients, clock)

  /** Never a service acting for a person, whoever the person is (feature 073). */
  def isAdmin(principal: Principal): Boolean =
    principal.acting.isEmpty && Principals.isPlatformAdmin(principal)

  /**
   * Whether an organization is within what the principal may ask about at all. A person's own token
   * reaches every one; a service acting for them, those their leave names, when it names any. The
   * others are answered as if they had never existed.
   */
  private def reaches(principal: Principal, organizationId: String): Boolean =
    principal.acting.isEmpty ||
      principal.claims
        .get(ControlPlaneAcl.ReachClaim)
        .forall(_.split(',').contains(organizationId))

  /**
   * Anyone logged in. What an organization's creator needs. A deploy token scoped to one project
   * creates nothing above its project, so it is refused here too.
   */
  def anyone(principal: Principal): Metadata =
    scopedTo(principal).foreach { scope =>
      throw CommandError(
        s"a deploy token scoped to project '$scope' may not create an organization",
        ErrorCode.Forbidden
      )
    }
    attribution(principal, administrative = false)

  /**
   * A platform administrator acting on nothing in particular yet — creating an organization for
   * someone else (feature 011). The attribution says it was the role that let them, so the event
   * records an administrative actor rather than a member.
   */
  def administrator(principal: Principal): Metadata =
    if !isAdmin(principal) then
      throw CommandError("platform administrator role required", ErrorCode.Forbidden)
    attribution(principal, administrative = true)

  /**
   * The one project a deploy token is scoped to (spec 057), from the claim its principal carries;
   * `None` for every other principal. Only a deploy token's claim is read: a person's or a
   * machine's token from an issuer never narrows, and never widens, through this.
   */
  def scopedTo(principal: Principal): Option[String] =
    if principal.claims.get("kind").contains("deploy-token") then
      principal.claims.get(ControlPlaneAcl.ProjectClaim)
    else None

  /**
   * A route on the organization itself. A deploy token scoped to one project acts on nothing above
   * its project, and neither does a member of named projects, so both are refused here whatever the
   * route asks, as beyond what they may do.
   */
  def requireMember(principal: Principal, organizationId: String, write: Boolean): Authorized =
    refuseScoped(principal, organizationId)
    require(principal, organizationId, Role.Member, write, On.Organization)

  def requireOwner(principal: Principal, organizationId: String, write: Boolean): Authorized =
    refuseScoped(principal, organizationId)
    require(principal, organizationId, Role.Owner, write, On.Organization)

  /**
   * Reading the organization itself, which a member of named projects may: what they are shown of
   * it is `Authorized.projects`' to narrow.
   */
  def readOrganization(principal: Principal, organizationId: String): Authorized =
    refuseScoped(principal, organizationId)
    require(principal, organizationId, Role.Member, write = false, On.Reading)

  /** Platform administrators only. The organization need not be visible to them as a member. */
  def requireAdmin(principal: Principal, organizationId: String): Authorized =
    if !isAdmin(principal) then
      throw CommandError("platform administrator role required", ErrorCode.Forbidden)
    val answer =
      organization(organizationId).call(OrganizationEntity.roleOf).invoke(principal.subject)
    if !answer.exists then throw notFound(organizationId)
    Authorized(actor(principal, administrative = true), Role.Owner, organizationId, answer.disabled)

  /**
   * A project's organization, or the project's own not-found if it has none. A non-member of the
   * organization sees the *project* as missing — the organization's existence is not theirs to
   * learn either.
   */
  def project(principal: Principal, projectId: String, write: Boolean): Authorized =
    outsideScope(principal, projectId)
    val organizationId = organizationOf(projectId).getOrElse(throw noSuchProject(projectId))
    try require(principal, organizationId, Role.Member, write, On.Project(projectId))
    catch
      case failure: CommandError if failure.code == ErrorCode.NotFound =>
        throw noSuchProject(projectId)

  /**
   * As `project`, for what only an owner of the project's organization may do: a restore and a
   * switch (feature 041), and grant, withdraw and revoke (feature 040). A member who is not an
   * owner is refused as member management refuses one; a non-member sees the project as missing.
   */
  def projectOwner(principal: Principal, projectId: String, write: Boolean = true): Authorized =
    outsideScope(principal, projectId)
    val organizationId = organizationOf(projectId).getOrElse(throw noSuchProject(projectId))
    try require(principal, organizationId, Role.Owner, write, On.Project(projectId))
    catch
      case failure: CommandError if failure.code == ErrorCode.NotFound =>
        throw noSuchProject(projectId)

  /**
   * Making and ending a project's own grants (spec 057): an owner of the project's organization, as
   * `projectOwner`, or a deploy token scoped to this project, which a module's agent needs to open
   * what the module declares. The answers on the grantee's side stay an owner's.
   */
  def projectGrants(principal: Principal, projectId: String): Authorized =
    if scopedTo(principal).contains(projectId) then project(principal, projectId, write = true)
    else projectOwner(principal, projectId, write = true)

  /** A scoped token asking for another project is told it does not exist, as a stranger is. */
  private def outsideScope(principal: Principal, projectId: String): Unit =
    if scopedTo(principal).exists(_ != projectId) then throw noSuchProject(projectId)

  private def refuseScoped(principal: Principal, organizationId: String): Unit =
    scopedTo(principal).foreach { scope =>
      throw CommandError(
        s"a deploy token scoped to project '$scope' may not act on organization '$organizationId'",
        ErrorCode.Forbidden
      )
    }

  def organizationOf(projectId: String): Option[String] =
    try
      Some(
        clients.componentClient
          .forEventSourcedEntity(EntityId(projectId))
          .call(ProjectEntity.get)
          .invoke()
          .organizationId
      )
    catch case failure: CommandError if failure.code == ErrorCode.NotFound => None

  /**
   * The command metadata for an authorized action: who, when, and whether it was administrative.
   */
  def metadata(authorized: Authorized): Metadata =
    Attribution(authorized.actor, clock.instant()).metadata

  private def require(
      principal: Principal,
      organizationId: String,
      needed: Role,
      write: Boolean,
      on: On
  ): Authorized =
    if !reaches(principal, organizationId) then throw notFound(organizationId)
    val before = standing(principal, organizationId)
    if !before.exists then throw notFound(organizationId)
    // A service acting for a person claims nothing for them. What a claim made of them is asked
    // again: the invitation may have been to named projects.
    val answer =
      if before.role.isEmpty && principal.acting.isEmpty &&
        claims.claimIfPending(principal, organizationId).isDefined
      then standing(principal, organizationId)
      else before
    val role   = answer.role
    val within = on match
      case On.Project(id)  => answer.projects.forall(_.contains(id))
      case On.Organization => answer.projects.isEmpty
      case On.Reading      => true
    val sufficient = within && role.exists(r => r == Role.Owner || needed == Role.Member)
    val admin      = isAdmin(principal)
    if role.isDefined && principal.acting.isDefined && within && answer.actingRefused then
      throw CommandError(Authorization.actingRefused(organizationId), ErrorCode.Forbidden)
    if !sufficient && !admin then
      (role, on) match
        case (None, _)                      => throw notFound(organizationId)
        case (_, On.Project(id)) if !within => throw noSuchProject(id)
        case (_, _) if !within              =>
          throw CommandError(
            s"a member of named projects may not act on organization '$organizationId'",
            ErrorCode.Forbidden
          )
        case _ =>
          throw CommandError(
            s"owner role required in organization '$organizationId'",
            ErrorCode.Forbidden
          )
    if write && answer.disabled then
      throw CommandError(s"organization '$organizationId' is disabled", ErrorCode.Conflict)
    Authorized(
      actor(principal, administrative = admin && !sufficient),
      role.getOrElse(Role.Owner),
      organizationId,
      answer.disabled,
      if admin then None else answer.projects
    )

  private def standing(principal: Principal, organizationId: String) =
    organization(organizationId).call(OrganizationEntity.roleOf).invoke(principal.subject)

  private def actor(principal: Principal, administrative: Boolean): Actor =
    Principals.actor(principal, administrative)

  private def attribution(principal: Principal, administrative: Boolean): Metadata =
    Attribution(actor(principal, administrative), clock.instant()).metadata

  private def organization(id: String) = clients.componentClient.forEventSourcedEntity(EntityId(id))

  // The exact message the entity gives for an id that was never used: the two must be indistinguishable.
  private def notFound(organizationId: String) =
    CommandError(s"no such organization '$organizationId'", ErrorCode.NotFound)

  private def noSuchProject(projectId: String) =
    CommandError(s"no such project '$projectId'", ErrorCode.NotFound)

  /**
   * Organizations the caller may see, for listings only, never enforcement. Which ones there are is
   * the view's, a moment behind; whether one refuses acting for people, and which projects a member
   * is limited to, are the organization's own answer, since both hold from the next request.
   */
  def visible(
      principal: Principal
  ): Vector[ankka.controlplane.application.OrganizationRow] =
    if principal.acting.isEmpty then claims.claimAll(principal)
    val rows = clients.viewClient.forView(
      ankka.controlplane.application.OrganizationRows
    )
    if isAdmin(principal) then
      rows.ordered(
        ankka.runtime.SqlFragment.empty,
        order = ankka.runtime.SqlSyntax.jsonText("name")
      )
    else
      rows
        .ordered(
          ankka.runtime.SqlSyntax.jsonContains("members", principal.subject),
          order = ankka.runtime.SqlSyntax.jsonText("name")
        )
        .filter(row => reaches(principal, row.id))
        .flatMap { row =>
          val answer = standing(principal, row.id)
          Option.unless(answer.role.isEmpty || principal.acting.isDefined && answer.actingRefused) {
            row.copy(
              actingRefused = answer.actingRefused,
              changesRefused = answer.changesRefused,
              limits = answer.projects match
                case Some(named) => row.limits.updated(principal.subject, named)
                case None        => row.limits - principal.subject
            )
          }
        }

  /**
   * Whether the principal, shown the organization of `row`, is shown this project of it; for
   * listings, as `visible` is.
   */
  def shows(
      principal: Principal,
      row: ankka.controlplane.application.OrganizationRow,
      projectId: String
  ): Boolean =
    isAdmin(principal) || row.limitOf(principal.subject).forall(_.contains(projectId))

  /**
   * Whether `subject` is a member of the project (feature 073), asked by someone who may read it:
   * from the organization alone, claiming nothing for them and recording nothing.
   */
  def mayRead(subject: String, projectId: String): Boolean =
    organizationOf(projectId).exists { organizationId =>
      val answer = organization(organizationId).call(OrganizationEntity.roleOf).invoke(subject)
      answer.exists && answer.role.isDefined && answer.projects.forall(_.contains(projectId))
    }

object Authorization:

  /** What an organization whose owner refused it answers to anything asked by an acting service. */
  def actingRefused(organizationId: String): String =
    s"organization '$organizationId' refuses acting for people"

  /** What a service of an organization is told that refuses leaves that allow changes. */
  def changesRefused(organizationId: String): String =
    s"organization '$organizationId' refuses leaves that allow changes"

/** What a check is about: one project, the organization's own settings, or reading it. */
private enum On:
  case Project(id: String)
  case Organization
  case Reading
