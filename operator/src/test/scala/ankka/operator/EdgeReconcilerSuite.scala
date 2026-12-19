package ankka.operator

/** The rules the operator writes into the policies the platform's components ship. */
final class EdgeReconcilerSuite extends munit.FunSuite:

  private val addresses = EdgeAddresses(
    trusted = Vector("203.0.113.0/24"),
    own = Vector("192.0.2.10/32"),
    denied = Vector("198.51.100.0/24", "2001:db8:bad::/48")
  )

  private val denials = Vector(
    AdmissionRule("denied-0", allow = false, Vector("198.51.100.0/24")),
    AdmissionRule("denied-1", allow = false, Vector("2001:db8:bad::/48"))
  )

  test("a policy that admits all refuses each denied range and says nothing else") {
    assertEquals(EdgeAdmissions.rules("all", addresses), Right(denials))
    assertEquals(EdgeAdmissions.rules("all", EdgeAddresses.none), Right(Vector.empty))
  }

  test("a policy that admits trusted addresses refuses the denied ranges first") {
    assertEquals(
      EdgeAdmissions.rules("trusted", addresses),
      Right(
        denials :+
          AdmissionRule("admitted", allow = true, Vector("203.0.113.0/24", "192.0.2.10/32"))
      )
    )
  }

  test("an installation that names no address admits none: there is no rule that allows") {
    assertEquals(EdgeAdmissions.rules("trusted", EdgeAddresses.none), Right(Vector.empty))
    val deniedOnly = addresses.copy(trusted = Vector.empty, own = Vector.empty)
    assertEquals(EdgeAdmissions.rules("trusted", deniedOnly), Right(denials))
  }

  test("the installation's own addresses are admitted when no trusted range is named") {
    assertEquals(
      EdgeAdmissions.rules("trusted", EdgeAddresses.none.copy(own = Vector("192.0.2.10/32"))),
      Right(Vector(AdmissionRule("admitted", allow = true, Vector("192.0.2.10/32"))))
    )
  }

  test("a label the operator does not know is a problem, never a policy with no rules") {
    assert(EdgeAdmissions.rules("trused", addresses).isLeft)
  }

  test("a rule is written in the gateway's own shape") {
    import scala.jdk.CollectionConverters.*
    val rule = AdmissionRule("close-0", allow = false, Vector("0.0.0.0/0"), Some("/admin")).rendered
    assertEquals(
      rule.asScala.toMap,
      Map[String, AnyRef](
        "name"      -> "close-0",
        "action"    -> "Deny",
        "principal" -> java.util.Map.of("clientCIDRs", java.util.List.of("0.0.0.0/0")),
        "operation" ->
          java.util.Map.of("path", java.util.Map.of("type", "PathPrefix", "value", "/admin"))
      )
    )
  }
