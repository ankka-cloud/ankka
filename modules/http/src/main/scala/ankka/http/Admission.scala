package ankka.http

import ankka.runtime.RotatingTls

/** Why an ACL did not admit a request, before it is rendered as a response. */
private[ankka] enum Refusal:
  /** Rendered as `401` with `WWW-Authenticate: Bearer <challenge>`. */
  case Unauthenticated(challenge: String)
  case Forbidden(reason: String)

  /**
   * The ACL admitted the person, and the service acting for them may not have it (`ActingRules`).
   * Rendered as `Forbidden` is.
   */
  case ActingForbidden(reason: String)
  case Unavailable(reason: String)

/**
 * Decides ACLs for requests to one server: who this service is, and the grants it holds. The one
 * place an `Acl` is turned into a decision for HTTP; the router asks it for every request, and an
 * endpoint asks it again from inside a handler through `Admission.decide`.
 */
private[ankka] final class Admitter(
    val self: RotatingTls.Identity,
    grants: Grants,
    acting: ActingSource = ActingSource.none
):

  def decide(
      acl: Acl,
      context: RequestContext,
      target: Option[GrantTarget],
      route: RouteFacts = RouteFacts.unknown
  ): Either[Refusal, RequestContext] =
    def forbidden = Left(Refusal.Forbidden("not permitted by this endpoint's acl"))
    acl match
      case Acl.DenyAll            => forbidden
      case Acl.AllowAll           => Right(context)
      case Acl.AllowIf(predicate) =>
        if predicate(context) then Right(context) else forbidden
      case Acl.AllowCallers(matchers) =>
        // The same refusal text as every other ACL: naming the callers that would have been
        // admitted tells an unauthorised caller whose certificate to go looking for — and says
        // nothing of which grants exist.
        if matchers.exists(_.admits(context.caller, self, target, grants)) then Right(context)
        else forbidden
      case Acl.Authenticate(decide) =>
        Admission.named(decide, context).getOrElse(decide(context)) match
          case AuthDecision.Allow(who) =>
            val principal = ActingRules.named(who, context.leave)
            ActingRules.check(principal, context.leave, route, acting) match
              case Some(reason) => Left(Refusal.ActingForbidden(reason))
              case None         => Right(Admission.withPrincipal(context, principal))
          case AuthDecision.Unauthenticated(challenge) => Left(Refusal.Unauthenticated(challenge))
          case AuthDecision.Forbidden(reason)          => Left(Refusal.Forbidden(reason))
          case AuthDecision.Unavailable(reason)        => Left(Refusal.Unavailable(reason))
      case Acl.AnyOf(acls) => anyOf(acls, context, target, route)

  /**
   * The first member that admits, unless a service acts for a person in the request and a member
   * that knew the person refused the service acting for them (feature 073). That refusal is final,
   * whatever the order of the members: a leave that is read only would otherwise be no bar to a
   * service the acl also admits as the workload it is. A service that asks as itself presents no
   * such token.
   *
   * When none admits: an unavailable member's answer, since it might have admitted; else the first
   * challenge that says what was wrong with the credential presented (`error=`), then the first
   * challenge; else the first refusal.
   */
  private def anyOf(
      acls: Vector[Acl],
      context: RequestContext,
      target: Option[GrantTarget],
      route: RouteFacts
  ): Either[Refusal, RequestContext] =
    // Lazy, so a member past the one that admits is not asked, except to find a leave's refusal.
    val decisions = LazyList.from(acls).map(decide(_, context, target, route))
    val refused   =
      if !Admission.maybeActing(context) then None
      else decisions.collectFirst { case Left(r: Refusal.ActingForbidden) => r }
    refused match
      case Some(refusal) => Left(refusal)
      case None          => decisions.find(_.isRight).getOrElse(Left(foremost(decisions)))

  private def foremost(decisions: Seq[Either[Refusal, RequestContext]]): Refusal =
    val all        = decisions.collect { case Left(refusal) => refusal }
    val challenges = all.collect { case r: Refusal.Unauthenticated => r }
    all
      .collectFirst { case r: Refusal.Unavailable => r }
      .orElse(challenges.find(_.challenge.contains("error=")))
      .orElse(challenges.headOption)
      .orElse(all.headOption)
      .getOrElse(Refusal.Forbidden("not permitted by this endpoint's acl"))

private[ankka] object Admitter:
  /** Outside a server: no certificate, no grants. Every caller is `Caller.Local` there. */
  val local: Admitter = Admitter(RotatingTls.Identity("local", "local"), Grants.none)

/**
 * Admission asked from inside a handler (feature 054): an MCP endpoint decides each tool's ACL
 * against the request it is serving, with the server's own `Admitter`, on the handler's thread.
 */
private[ankka] object Admission:

  private val current = ThreadLocal[(Admitter, Option[GrantTarget], RouteFacts)]()

  /** Runs `body` with `admitter` deciding for `target`; the router wraps every dispatch in it. */
  def within[A](
      admitter: Admitter,
      target: Option[GrantTarget],
      route: RouteFacts = RouteFacts.unknown
  )(body: => A): A =
    val previous = current.get()
    current.set((admitter, target, route))
    try body
    finally if previous == null then current.remove() else current.set(previous)

  /**
   * Decides `acl` for the request on this thread, as the server decided its route's — from the
   * request as it arrived, with no principal another ACL established.
   */
  def decide(acl: Acl): Either[Refusal, RequestContext] =
    val target = Option(current.get()).flatMap(_._2)
    decide(acl, target)

  /**
   * As `decide`, for what a grant would name instead of the route: an MCP endpoint's tool, which a
   * grant opens by its own record (`MCP /mcp get_cart`), not by the route it is served on.
   */
  def decide(acl: Acl, target: Option[GrantTarget]): Either[Refusal, RequestContext] =
    val context = RequestScope.currentContext.getOrElse(
      throw IllegalStateException("admission is only decided inside a route handler")
    )
    val (admitter, _, route) =
      Option(current.get()).getOrElse((Admitter.local, None, RouteFacts.unknown))
    admitter.decide(acl, withoutPrincipal(context), target, route)

  /**
   * The person a test named on the request, for an ACL that admits an issuer's tokens; `None` for
   * any other ACL, under TLS, and for every request that names nobody (`LocalPrincipals`).
   */
  def named(
      decide: RequestContext => AuthDecision,
      context: RequestContext
  ): Option[AuthDecision] =
    (decide, context) match
      case (_: TokenAuthenticator, simple: SimpleRequestContext) =>
        simple.localPrincipal.map(AuthDecision.Allow(_))
      case _ => None

  /** Whether a service may be acting in the request: by a token, or by a test's word. */
  def maybeActing(context: RequestContext): Boolean = actingOf(context).isDefined

  /** The service acting in the request, whether or not any ACL has let it in. */
  def actingOf(context: RequestContext): Option[Acting] =
    context.leave
      .map(_.acting)
      .orElse(context match
        case simple: SimpleRequestContext => simple.localPrincipal.flatMap(_.acting)
        case _                            => None)

  def withPrincipal(context: RequestContext, principal: Principal): RequestContext =
    context match
      case simple: SimpleRequestContext => simple.copy(principal = Some(principal))
      case other                        => copyOf(other).copy(principal = Some(principal))

  private def withoutPrincipal(context: RequestContext): RequestContext =
    context match
      case simple: SimpleRequestContext => simple.copy(principal = None)
      case other                        => copyOf(other)

  private def copyOf(context: RequestContext): SimpleRequestContext =
    SimpleRequestContext(
      context.method,
      context.path,
      context.query,
      context.headers,
      context.remoteAddress,
      None,
      context.caller,
      context.leave
    )
