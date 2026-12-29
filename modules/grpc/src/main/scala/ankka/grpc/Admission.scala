package ankka.grpc

import ankka.http.{
  ChangeCounts,
  Acl,
  ActingRules,
  ActingSource,
  Admission as HttpAdmission,
  AuthDecision,
  Caller,
  GrantTarget,
  Grants,
  LeaveTokens,
  LocalCallers,
  LocalPrincipals,
  MachineTokens,
  QueryParams,
  RequestContext,
  RouteFacts,
  SimpleRequestContext
}
import ankka.runtime.RotatingTls
import io.grpc.{Grpc, Metadata, ServerCall, Status}

import java.security.cert.X509Certificate
import scala.util.Try

/**
 * Who a call came from, and whether the ACL that governs it lets it through.
 *
 * The same decision an HTTP endpoint makes, over the same types: the caller is read from the client
 * certificate under TLS and from nothing the call says about itself, and the ACL is handed a
 * `RequestContext` whose path is `/<service definition>/<method>` and whose headers are the call's
 * text metadata — so an authenticator written for an HTTP endpoint, reading `Authorization`, admits
 * a gRPC call carrying `authorization` metadata unchanged.
 *
 * Outside TLS every caller is `Caller.Local`, or the caller a test names with the process's local
 * token, exactly as on the HTTP server.
 */
private[grpc] final class Admission(
    val tls: Boolean,
    val self: RotatingTls.Identity,
    val grants: Grants = Grants.none,
    val machines: Option[MachineTokens] = None,
    val acting: ActingSource = ActingSource.none,
    val changes: Option[ChangeCounts] = None
):

  private val leaves = machines.map(m => LeaveTokens(m.platform))

  /** The same admission, reading `grants` for `Callers.granted` (feature 040). */
  def withGrants(grants: Grants): Admission =
    Admission(tls, self, grants, machines, acting, changes)

  /** The same admission, reading a machine's token on a call through the gateway (feature 040). */
  def withMachines(machines: Option[MachineTokens]): Admission =
    Admission(tls, self, grants, machines, acting, changes)

  /**
   * The same admission, knowing what `source` says of this service's organization (feature 073).
   */
  def withActing(source: ActingSource): Admission =
    Admission(tls, self, grants, machines, source, changes)

  /** The same admission, counting in `counts` what is changed under leaves (feature 074). */
  def withChangeCounts(counts: ChangeCounts): Admission =
    Admission(tls, self, grants, machines, acting, Some(counts))

  /** Counts a call refused before any handler ran, when it came under a leave. */
  def refused(context: RequestContext, route: RouteFacts, status: Status): Unit =
    val under = ankka.http.Admission.actingOf(context).orElse(context.principal.flatMap(_.acting))
    changes.foreach { counts =>
      if status.getCause eq Admission.ActingRefused then counts.refusedByRules(under)
      else counts.answered(under, route, Admission.changed(status))
    }

  /** Counts how a call its ACL admitted ended. */
  def ended(context: RequestContext, route: RouteFacts, status: Status): Unit =
    changes.foreach(
      _.answered(context.principal.flatMap(_.acting), route, Admission.changed(status))
    )

  /** The context a handler and an ACL both see, or the refusal of a certificate naming nobody. */
  def contextFor(
      call: ServerCall[?, ?],
      headers: Metadata,
      fullName: String
  ): Either[Status, SimpleRequestContext] =
    callerOf(call, headers).map { caller =>
      SimpleRequestContext(
        method = "POST",
        path = s"/$fullName",
        query = QueryParams.empty,
        headers = CallMetadata.of(headers).toSeq,
        remoteAddress = None,
        caller = caller,
        // With or without TLS, from the service it names: an acting service calls directly.
        leave =
          for
            tokens <- leaves
            bearer <- bearerOf(headers)
            leave  <- tokens.leaveOf(bearer, caller)
          yield leave,
        localPrincipal =
          if tls then None
          else CallMetadata.localPrincipal(headers).flatMap(LocalPrincipals.principalFrom)
      )
    }

  private def callerOf(call: ServerCall[?, ?], headers: Metadata): Either[Status, Caller] =
    if tls then
      Option(call.getAttributes.get(Grpc.TRANSPORT_ATTR_SSL_SESSION))
        .flatMap(session => Try(session.getPeerCertificates.toVector).toOption)
        .flatMap(_.headOption)
        .collect { case certificate: X509Certificate => certificate } match
        case Some(certificate) =>
          // Read with this service's own identity, as the HTTP server reads it, so a certificate
          // means one caller whichever port it is presented on.
          Caller
            .fromCertificate(certificate, Some(self))
            .map {
              // A call from outside may say which machine it is; between services the
              // certificate is the caller (feature 040).
              case Caller.Gateway => machineOf(headers).getOrElse(Caller.Gateway)
              case other          => other
            }
            .left
            .map(Status.PERMISSION_DENIED.withDescription)
        case None => Left(Status.PERMISSION_DENIED.withDescription("no client certificate"))
    else
      Right(CallMetadata.localCaller(headers).map(LocalCallers.callerFrom).getOrElse(Caller.Local))

  /** The machine a bearer token in the call's `authorization` metadata proves, if any. */
  private def machineOf(headers: Metadata): Option[Caller] =
    for
      tokens <- machines
      bearer <- bearerOf(headers)
      if tokens.issuerOf(bearer).contains(tokens.issuer)
      machine <- tokens.verify(bearer).toOption
    yield machine

  private def bearerOf(headers: Metadata): Option[String] =
    Option(headers.get(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER)))
      .map(_.trim)
      .filter(_.regionMatches(true, 0, "Bearer ", 0, 7))
      .map(_.drop(7).trim)
      .filter(_.nonEmpty)

  /**
   * The context to dispatch with — carrying the principal, when the ACL established one — or the
   * status and trailers that refuse the call. A service acting for a person is held to
   * `ActingRules` over what `route` says of the method, as at an HTTP route.
   */
  def decide(
      acl: Acl,
      context: SimpleRequestContext,
      route: RouteFacts = RouteFacts.unknown
  ): Either[(Status, Metadata), RequestContext] =
    def refused(reason: String) = Left(
      Status.PERMISSION_DENIED.withDescription(reason) -> Metadata()
    )
    acl match
      case Acl.DenyAll            => refused(Admission.NotPermitted)
      case Acl.AllowAll           => Right(context)
      case Acl.AllowIf(predicate) =>
        if predicate(context) then Right(context) else refused(Admission.NotPermitted)
      case Acl.AllowCallers(matchers) =>
        // The same text as every other refusal: naming who would have been admitted tells an
        // unauthorised caller whose certificate to go looking for.
        // A grant opens one method, by the full name the call's path carries (feature 040).
        val target = Some(GrantTarget.Method(context.path.stripPrefix("/")))
        if matchers.exists(_.admits(context.caller, self, target, grants)) then Right(context)
        else refused(Admission.NotPermitted)
      case Acl.Authenticate(decide) =>
        HttpAdmission.named(decide, context).getOrElse(decide(context)) match
          case AuthDecision.Allow(who) =>
            val principal = ActingRules.named(who, context.leave)
            ActingRules.check(principal, context.leave, route, acting) match
              case Some(reason) =>
                val status = Status.PERMISSION_DENIED.withDescription(reason)
                Left(status.withCause(Admission.ActingRefused) -> Metadata())
              case None => Right(context.copy(principal = Some(principal)))
          case AuthDecision.Unauthenticated(challenge) =>
            val trailers = Metadata()
            trailers.put(Admission.Challenge, s"Bearer $challenge")
            Left(Status.UNAUTHENTICATED.withDescription("authentication required") -> trailers)
          case AuthDecision.Forbidden(reason)   => refused(reason)
          case AuthDecision.Unavailable(reason) =>
            Left(Status.UNAVAILABLE.withDescription(reason) -> Metadata())
      case Acl.AnyOf(acls) =>
        // As the HTTP server decides it. A refusal of a service acting for a person is final,
        // whatever the order of the members: a read-only leave would otherwise be no bar to a
        // service the acl also admits as the workload it is. Then the first member that admits, else
        // the refusal a caller can act on: unavailable, then the challenge that says what was wrong,
        // then any challenge, then the first refusal.
        // Lazy, so a member past the one that admits is not asked, except to find a leave's refusal.
        val decisions = LazyList.from(acls).map(decide(_, context, route))
        val final_    =
          if !HttpAdmission.maybeActing(context) then None
          else
            decisions.collectFirst { case Left(r) if r._1.getCause eq Admission.ActingRefused => r }
        final_.map(Left(_)).orElse(decisions.find(_.isRight)) match
          case Some(decided) => decided
          case None          =>
            val all                                = decisions.collect { case Left(r) => r }
            def challengeOf(r: (Status, Metadata)) = Option(r._2.get(Admission.Challenge))
            val unavailable = all.find(_._1.getCode == Status.Code.UNAVAILABLE)
            val challenged  = all.filter(challengeOf(_).isDefined)
            val pointed     = challenged.find(challengeOf(_).exists(_.contains("error=")))
            unavailable
              .orElse(pointed)
              .orElse(challenged.headOption)
              .orElse(all.headOption)
              .map(Left(_))
              .getOrElse(refused(Admission.NotPermitted))

  /** Whether any ACL here names callers, which outside a cluster cannot be enforced. */
  def namesCallers(endpoints: Vector[GrpcEndpoint]): Boolean =
    endpoints.exists(e =>
      (e.acl +: e.methods.flatMap(_.acl)).flatMap(Acl.flatten).exists {
        case Acl.AllowCallers(_) => true
        case _                   => false
      }
    )

private[grpc] object Admission:

  val NotPermitted: String = "not permitted by this endpoint's acl"

  /** Where an authenticator's challenge goes, as HTTP's `WWW-Authenticate` header carries it. */
  val Challenge: Metadata.Key[String] =
    Metadata.Key.of("www-authenticate", Metadata.ASCII_STRING_MARSHALLER)

  /** A call's status as a change: made, refused as an HTTP 401, 403, 404 or 409 is, or neither. */
  def changed(status: Status): Option[Boolean] = status.getCode match
    case Status.Code.OK => Some(true)
    case Status.Code.UNAUTHENTICATED | Status.Code.PERMISSION_DENIED | Status.Code.NOT_FOUND |
        Status.Code.FAILED_PRECONDITION =>
      Some(false)
    case _ => None

  /**
   * Marks a refusal of an acting service, so `anyOf` can tell it from another refusal. A status's
   * cause is never sent.
   */
  private object ActingRefused extends RuntimeException with scala.util.control.NoStackTrace

  /**
   * Outside a cluster this service has no certificate and so no identity of its own; `local/local`
   * is what `Callers.self` and `Callers.anyInProject` compare against, as on the HTTP server.
   */
  val LocalIdentity: RotatingTls.Identity = RotatingTls.Identity("local", "local")

  val local: Admission = Admission(tls = false, LocalIdentity)

  def under(tls: RotatingTls): Admission =
    Admission(
      tls = true,
      tls.identity.getOrElse(
        throw IllegalStateException(
          s"the service certificate in ${tls.directory} names no ankka:// identity"
        )
      )
    )
