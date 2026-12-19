package ankka.controlplane

/**
 * Who may restore, switch and rehearse a managed project, and to when (feature 071, FR-023 and
 * FR-026), before anything is recorded.
 */
class ManagedRestoreRefusalSuite extends ManagedDatabaseRoutes:

  private val Who = Vector(
    "a platform administrator restores the shared database host",
    "a project restores itself only on a database host of its own"
  )
  private val Inside = "2026-12-10T00:00:00Z"

  override def beforeAll(): Unit =
    super.beforeAll()
    makeProject("bank")
    deploy("shop", "cart")
    deploy("bank", "wallet")
    reported("shop") = onHost("shared", "cart")
    reported("bank") = onHost("own", "wallet")

  private def restore(token: String, project: String, moment: String = Inside) =
    send("POST", s"/projects/$project/restores", token, Some(s"""{"moment":"$moment"}"""))
  private def rehearse(token: String, project: String, body: String = "{}") =
    send("POST", s"/projects/$project/rehearsals", token, Some(body))
  private def switch(token: String, project: String, service: String, to: String) =
    send("POST", s"/services/$project/$service/switch", token, Some(s"""{"cluster":"$to"}"""))

  test("a project on the shared host restores, switches and rehearses nothing, and is told who") {
    for
      answer <- Vector(
        restore(alice, "shop"),
        switch(alice, "shop", "cart", "ankka-db-r202612100000"),
        switch(alice, "shop", "cart", "ankka-db"),
        rehearse(bob, "shop")
      )
      words <- Who
    do refused(answer, 409, words)
  }

  test("a project not yet given a database is refused as it would be on the shared host") {
    makeProject("fresh")
    refused(restore(alice, "fresh"), 409, Who.head)
  }

  test("a moment the cloud cannot reach is refused with the moments it can") {
    for moment <- Vector("2026-11-01T00:00:00Z", "2027-01-01T00:00:00Z") do
      for answer <- Vector(
          restore(alice, "bank", moment),
          rehearse(bob, "bank", s"""{"moment":"$moment"}""")
        )
      do
        assertEquals(answer._1, 400, answer._2)
        assert(answer._2.contains(First) && answer._2.contains(Last), answer._2)
  }

  test("a member who is not an owner restores and switches nothing") {
    refused(restore(bob, "bank"), 403, "owner")
    refused(switch(bob, "bank", "wallet", "ankka-db"), 403, "owner")
  }

  test("a project on a host of its own restores with no backup target, one at a time") {
    val (code, body) = restore(alice, "bank")
    assertEquals(code, 200, body)
    refused(restore(alice, "bank"), 409, "in progress")
  }

  test("any member rehearses a project on a host of its own") {
    val (code, body) = rehearse(bob, "bank")
    assertEquals(code, 200, body)
  }
