package ankka.controlplane.api

import ankka.auth.oidc.{Oidc, OidcVerifier}
import ankka.controlplane.auth.{AuthConfig, DeployTokens}
import ankka.controlplane.domain.DeployToken
import ankka.controlplane.leaves.LeaveIndex
import ankka.http.{
  Acl,
  AuthDecision,
  Caller,
  PlatformTokens,
  Principal,
  RequestContext,
  VerifiedLeave
}

/**
 * Who may reach the control plane: anyone presenting a valid access token from the installation's
 * own identity provider (feature 008).
 *
 * Authentication only. Whether that person may touch a given organization is the endpoints'
 * decision, made from the `Organization` entity's own state — the identity provider never learns
 * what an organization is, and this process never holds a credential able to ask it anything.
 *
 * The shared bearer token that stood here before is gone, with no compatibility mode: a mode that
 * accepted an unverified secret would be the thing this feature removes.
 */
object ControlPlaneAcl:

  /**
   * The claim a deploy token scoped to one project carries on its principal: the project's id.
   * `Authorization` reads it to make the token a member of that project and of no other.
   */
  val ProjectClaim: String = "project"

  /**
   * The claim the principal of a service acting for a person carries when their leave names
   * organizations (feature 073): the ids it reaches, separated by commas, which no id holds.
   * `Authorization` reads it, and only from a principal that has an acting service.
   */
  val ReachClaim: String = "leave-organizations"

  /**
   * Three kinds of credential, one door: a deploy token, a token under a leave (feature 073), else
   * an identity-provider token.
   *
   * Which is which is decided by *inspection*, never by trying one and falling back — `ankka_` is a
   * deploy token's prefix and nothing else's, and the OIDC rule refuses anything that is not
   * dot-dot-shaped before it parses, so a guess would produce a misleading message. A bearer that
   * claims to be a deploy token and is malformed is refused as one rather than handed to the OIDC
   * verifier, so the caller is told what was actually wrong.
   *
   * The token path performs no I/O. That is the whole reason `DeployTokenIndex` exists: this
   * function runs on the server's dispatcher, not on a handler's virtual thread. A token under a
   * leave is answered from `LeaveIndex` for the same reason; the server verified it before this
   * ran.
   *
   * A registered machine has nothing to do here, though its token carries this installation's
   * signature: it is refused as a token of an issuer the control plane does not take.
   */
  def composite(
      index: ankka.controlplane.auth.DeployTokenIndex,
      oidc: Acl,
      config: AuthConfig,
      leaves: Option[LeaveIndex] = None
  ): Acl =
    val realm      = s"""realm="${config.realmHint}""""
    val decideOidc = oidc match
      case Acl.Authenticate(decide) => decide
      case _                        =>
        throw IllegalArgumentException(
          "the control plane's fallback acl must authenticate; got " + oidc
        )

    Acl.Authenticate { context =>
      (context.leave, leaves, presented(context)) match
        case (Some(leave), Some(standing), _) => admitLeave(standing, leave, realm)
        case (_, _, Some(bearer)) if DeployTokens.looksLikeOne(bearer) =>
          admitToken(index, bearer, realm)
        case (_, _, Some(bearer)) if PlatformTokens.saysUnderLeave(bearer) =>
          rejected(realm, ExpiredLeave)
        case _ if isMachine(context.caller) => rejected(realm, "issuer not accepted")
        case _                              => decideOidc(context)
    }

  /** What every token under a leave that opens nothing is told, whatever is wrong with it. */
  private val ExpiredLeave = "token expired"

  private def isMachine(caller: Caller): Boolean = caller match
    case _: Caller.Machine => true
    case _                 => false

  private def rejected(realm: String, why: String) =
    AuthDecision.Unauthenticated(s"""$realm, error="invalid_token", error_description="$why"""")

  /**
   * The person a service acts for, when the leave stands and is that service's. No email and no
   * role: so no invitation is claimed through it and nobody is a platform administrator by it.
   */
  private def admitLeave(standing: LeaveIndex, leave: VerifiedLeave, realm: String): AuthDecision =
    if !standing.ready then AuthDecision.Unavailable("leaves cannot be verified yet on this node")
    else if !standing.admits(leave) then rejected(realm, ExpiredLeave)
    else
      AuthDecision.Allow(
        Principal(
          subject = leave.subject,
          name = leave.name,
          claims =
            leave.organizations.fold(Map.empty)(named => Map(ReachClaim -> named.mkString(","))),
          acting = Some(leave.acting)
        )
      )

  private def admitToken(
      index: ankka.controlplane.auth.DeployTokenIndex,
      bearer: String,
      realm: String
  ): AuthDecision =
    // Before anything else: a node that has not replayed the token journal does not know whether
    // this token is good, and must say so rather than refuse a perfectly valid credential. In
    // practice the platform does not route here — readiness is false until the replay finishes.
    if !index.ready then
      AuthDecision.Unavailable("deploy tokens cannot be verified yet on this node")
    else
      DeployTokens.parse(bearer) match
        case None               => rejected(realm, "not a deploy token")
        case Some((id, secret)) =>
          index.lookup(id) match
            // Unknown, revoked and expired are one answer on purpose. Distinguishing them would
            // tell a caller holding a guessed id that the id exists.
            case None => rejected(realm, "deploy token not recognised")
            case Some(entry) if !DeployTokens.matches(entry.digest, secret) =>
              rejected(realm, "deploy token not recognised")
            case Some(entry) =>
              index.touch(id)
              AuthDecision.Allow(
                Principal(
                  subject = DeployToken.subjectOf(id),
                  name = Some(entry.label),
                  claims = Map(
                    "kind"         -> "deploy-token",
                    "organization" -> entry.organizationId
                  ) ++ entry.project.map(ControlPlaneAcl.ProjectClaim -> _)
                )
              )

  /**
   * The installation's issuer's tokens, through the verifier every service uses (feature 022). The
   * one answer kept apart is to a bearer that is not a token at all: a shared secret from before
   * feature 008, whose holder is told how to get a real credential.
   */
  def oidc(config: AuthConfig): Acl = oidc(OidcVerifier.remote(config.toOidc), config)

  /** The same over a verifier already built, which is how a suite hands in a test issuer's keys. */
  def oidc(verifier: OidcVerifier, config: AuthConfig): Acl =
    val realm    = s"""realm="${config.realmHint}""""
    val verified = Oidc.authenticate(verifier, config.realmHint) match
      case Acl.Authenticate(decide) => decide
      case other => throw IllegalStateException(s"not an authenticating acl: $other")
    Acl.Authenticate { context =>
      presented(context) match
        case Some(token) if token.count(_ == '.') != 2 =>
          AuthDecision.Unauthenticated(
            s"""$realm, error="invalid_token", error_description="shared tokens are no """ +
              """longer accepted; run 'ankka login'""""
          )
        case _ => verified(context)
    }

  private def presented(context: RequestContext): Option[String] = Oidc.presented(context)
