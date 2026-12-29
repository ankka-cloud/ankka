package ankka.http

import ankka.sdk.ServiceRef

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
):
  /**
   * Whether the token is over at `now`, with the minute its admission allows for clocks: when a
   * request still being sent under it is read no further (feature 074).
   */
  private[ankka] def over(now: Instant): Boolean =
    !expiresAt.plus(PlatformTokens.Skew).isAfter(now)

/**
 * Reads the token under a leave a request carries, sent by the service it names: an acting service
 * calls directly, not through the gateway. A service that was sent the token cannot use it, since
 * its own certificate names it and not the one that acts. A bearer that is not one, that proves
 * nothing or that another workload sent is as any bearer this service does not know: the request
 * goes on and its ACL answers it.
 */
private[ankka] final class LeaveTokens(platform: PlatformTokens):

  def leaveOf(bearer: String, sender: Caller): Option[VerifiedLeave] =
    // Read before it is verified, so a request carrying any other token costs no signature check.
    platform
      .claimed(bearer)
      .filter(claims => claims.iss == platform.issuer && claims.act.isDefined)
      .flatMap(_ => verify(bearer).toOption)
      .filter(leave => LeaveTokens.sentBy(leave.acting, sender))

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
      services <- LeaveTokens.servicesOf(leave)
      expires  <- claims.exp.toRight("it does not expire")
    yield VerifiedLeave(
      claims.sub,
      claims.name.filter(_.nonEmpty),
      leave.issuer,
      Acting(service.project, service.name, leave.id, leave.reference, leave.allows, services),
      leave.organizations,
      Instant.ofEpochSecond(expires)
    )

private[ankka] object LeaveTokens:

  /** What a request still being sent when its token ends is told. */
  val EndedWhileSent: String = "the leave's token ended while the request was being sent"

  /**
   * Where the leave allows changes. One that allows them and does not say where, or says it in a
   * shape this service cannot read, is not whole; what any other leave names is nobody's to use.
   */
  private def servicesOf(
      leave: PlatformTokens.LeaveClaim
  ): Either[String, Vector[ServiceRef]] =
    if leave.allows != Acting.Change then Right(Vector.empty)
    else
      val claimed = leave.services.getOrElse(Vector.empty)
      val read    = claimed.flatMap(ServiceRef.parse)
      Either.cond(
        claimed.nonEmpty && read.sizeIs == claimed.size,
        read,
        "the leave allows changes and does not say where"
      )

  /** `Local` is every caller of a server with no certificates to tell them apart by. */
  def sentBy(acting: Acting, sender: Caller): Boolean = sender match
    case Caller.Local                  => true
    case Caller.Service(project, name) => project == acting.project && name == acting.service
    case _                             => false
