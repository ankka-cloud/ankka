package ankka.http

import java.time.Instant

/**
 * A token under a leave, verified (feature 073): who the person is, which service acts for them,
 * and the leave it acts under. Evidence, not a decision: `Oidc.authenticate()` makes a principal of
 * it when the service lists the person's issuer, and a service's own `Acl.Authenticate` may read it
 * from the request to do the same.
 */
final case class VerifiedLeave(
    /** The person's subject, as their issuer gave it. */
    subject: String,
    name: Option[String],
    /** The URL of the issuer the person was signed in with when they gave the leave. */
    issuer: String,
    acting: Acting,
    /** The organizations the leave reaches; `None` is every one the person is a member of. */
    organizations: Option[Vector[String]],
    /** When the token stops being one: a stream it opened is ended by then. */
    expiresAt: Instant
)

/**
 * Reads the token under a leave a request carries, whichever workload sent it: an acting service
 * calls directly, not through the gateway. A bearer that is not one, or that proves nothing, is as
 * any bearer this service does not know: the request goes on and its ACL answers it.
 */
private[ankka] final class LeaveTokens(platform: PlatformTokens):

  def leaveOf(bearer: String): Option[VerifiedLeave] =
    // Read before it is verified, so a request carrying any other token costs no signature check.
    platform
      .claimed(bearer)
      .filter(claims => claims.iss == platform.issuer && claims.act.isDefined)
      .flatMap(_ => verify(bearer).toOption)

  /** The leave a token proves, or why it proves none. */
  def verify(token: String): Either[String, VerifiedLeave] =
    for
      claims  <- platform.verify(token)
      actor   <- claims.act.toRight("no service acts in it")
      service <- Caller.decode(actor.sub) match
        case Some(s: Caller.Service) => Right(s)
        case _                       => Left(s"'${actor.sub}' is not a service")
      leave <- claims.leave.toRight("it names no leave")
      _     <- Either.cond(
        leave.id.nonEmpty && leave.reference.nonEmpty && leave.allows.nonEmpty && leave.issuer.nonEmpty,
        (),
        "the leave it names is not whole"
      )
      _ <- Either.cond(
        claims.sub.nonEmpty && Caller.decode(claims.sub).isEmpty,
        (),
        s"subject '${claims.sub}' is not a person"
      )
      expires <- claims.exp.toRight("it does not expire")
    yield VerifiedLeave(
      claims.sub,
      claims.name.filter(_.nonEmpty),
      leave.issuer,
      Acting(service.project, service.name, leave.id, leave.reference, leave.allows),
      leave.organizations,
      Instant.ofEpochSecond(expires)
    )
