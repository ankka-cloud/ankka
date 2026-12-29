package ankka.http

import ankka.sdk.ServiceRef

/** What a token under a leave says the leave allows, and where (feature 074). */
class LeaveTokensSuite extends munit.FunSuite:

  private val issuer = "https://api.example.test"
  private val signer = MachineTokenSigner()
  private val leaves =
    LeaveTokens(MachineTokens.withKeys(issuer, Map(signer.kid -> signer.publicKey)).platform)

  private def verified(allows: String, services: Option[Vector[String]]) =
    val leave = MachineTokenSigner.leave(allows, services = services)
    leaves.verify(signer.sign(signer.leaveClaims(issuer, leave = Some(leave))))

  test("a token under a leave that allows changes says so, and names each service") {
    val leave = verified("change", Some(Vector("shop/orders", "works/kiln")))
    assertEquals(
      leave.map(l => (l.acting.allowsChanges, l.acting.readOnly, l.acting.services)),
      Right((true, false, Vector(ServiceRef("shop", "orders"), ServiceRef("works", "kiln"))))
    )
  }

  test("a token that allows changes and does not say where, or says it badly, proves no leave") {
    Vector(
      None,
      Some(Vector.empty),
      Some(Vector("orders")),
      Some(Vector("shop/")),
      Some(Vector("/orders")),
      Some(Vector("shop/orders/items")),
      // One that cannot be read spoils the whole: the rest is not what the person was shown.
      Some(Vector("shop/orders", "orders"))
    ).foreach { services =>
      assertEquals(
        verified("change", services),
        Left("the leave allows changes and does not say where"),
        services.toString
      )
    }
  }

  test("a read-only token is read as it was, and names no service whatever it carries") {
    assertEquals(verified("read", None).map(_.acting.services), Right(Vector.empty))
    assertEquals(
      verified("read", Some(Vector("shop/orders"))).map(l =>
        (l.acting.readOnly, l.acting.services)
      ),
      Right((true, Vector.empty))
    )
  }
