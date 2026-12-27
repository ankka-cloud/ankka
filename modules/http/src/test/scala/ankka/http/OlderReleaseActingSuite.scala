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
