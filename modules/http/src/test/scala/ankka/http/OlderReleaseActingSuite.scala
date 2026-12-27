package ankka.http

import ankka.sdk.ServiceRef

/**
 * What a service of a release before leaves that allow changes makes of a token under one (feature
 * 074): it opens nothing. The rule is the one released in `v0.23.0`, copied here so that no later
 * change to `ActingRules` can move it; this suite never calls the branch's.
 */
class OlderReleaseActingSuite extends munit.FunSuite:

  private val RouteRefuses: String        = "this route admits no service acting for a person"
  private val ReadOnly: String            = "the leave is read only"
  private val OrganizationRefuses: String = "this organization refuses acting for people"
  private val OutOfReach: String          = "the leave does not reach this organization"

  /** `ActingRules.check` of the tag `v0.23.0`, verbatim. */
  private def released(
      principal: Principal,
      leave: Option[VerifiedLeave],
      route: RouteFacts,
      source: ActingSource
  ): Option[String] =
    principal.acting.flatMap { acting =>
      lazy val standing = source.standing
      lazy val reached  = leave.flatMap(_.organizations).forall { named =>
        standing.everyOrganization || standing.organization.exists(named.contains)
      }
      if route.refusesActing then Some(RouteRefuses)
      // A leave that allows something this service has no word for allows nothing here.
      else if acting.allows != Acting.Read then
        Some(s"this service does not know what a leave that allows '${acting.allows}' allows")
      else if !route.reads then Some(ReadOnly)
      else if standing.refused then Some(OrganizationRefuses)
      else if !reached then Some(OutOfReach)
      else None
    }

  test(
    "a service of a release before leaves that allow changes opens no route to a token under one, " +
      "whether the leave names it or not"
  ) {
    val answers =
      for
        reads    <- Vector(false, true)
        refuses  <- Vector(false, true)
        refused  <- Vector(false, true)
        everyone <- Vector(false, true)
        named    <- Vector("ledger", "orders")
      yield
        val acting = Acting(
          "meetings",
          "smith",
          "leave-1",
          "meeting-42",
          "change",
          Vector(ServiceRef("instance", named))
        )
        val leave = VerifiedLeave(
          "ada",
          None,
          "https://auth.example.test",
          acting,
          None,
          java.time.Instant.now().plusSeconds(60)
        )
        released(
          Principal("ada", acting = Some(acting)),
          Some(leave),
          RouteFacts("/entries", reads, refuses),
          ActingSource.fixed(ActingStanding(Some("acme"), refused, everyone))
        )
    assertEquals(answers.size, 32)
    assert(answers.forall(_.isDefined), answers.toString)
  }

  /** `LeaveTokens.verify` of the tag `v0.23.0`, verbatim: it has no word for what a leave names. */
  private def read(platform: PlatformTokens, token: String): Either[String, VerifiedLeave] =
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
      java.time.Instant.ofEpochSecond(expires)
    )

  /** What the released service makes of a token on a `GET` and a `POST` route with no mark. */
  private def answers(named: String): Vector[Option[String]] =
    val signer   = MachineTokenSigner()
    val issuer   = "https://api.example.test"
    val platform = MachineTokens.withKeys(issuer, Map(signer.kid -> signer.publicKey)).platform
    val leave    = MachineTokenSigner.leave("change", services = Some(Vector(named)))
    val token    = signer.sign(signer.leaveClaims(issuer, leave = Some(leave)))
    // Read, and understood to be under a leave: refused for what it allows, not as a bad token.
    val verified = read(platform, token).fold(fail(_), identity)
    assertEquals(verified.acting.allows, "change")
    Vector(true, false).map { reads =>
      released(
        Principal(verified.subject, acting = Some(verified.acting)),
        Some(verified),
        RouteFacts("/entries", reads, false),
        ActingSource.fixed(ActingStanding(Some("acme"), false, true))
      )
    }

  private val unknown =
    Some("this service does not know what a leave that allows 'change' allows")

  test(
    "a service of a release before leaves that allow changes opens no route that changes something to a token under one"
  ) {
    assertEquals(answers("instance/ledger"), Vector(unknown, unknown))
  }

  test(
    "a service of a release before leaves that allow changes opens nothing to a token under one that does not name it"
  ) {
    assertEquals(answers("instance/core"), Vector(unknown, unknown))
  }
