package ankka.crd

/** The names of a managed database (feature 071), which both halves derive the same. */
class DatabasesSuite extends munit.FunSuite:

  private val restore = "ankka-db-r202612191200"

  test("a database is named for its project and its service") {
    val name = Databases.name("shop", "cart")
    assert(name.matches("shop_cart__[a-z2-7]{26}"), name)
  }

  test("a hyphen becomes an underscore, which an identifier needs no quotes for") {
    val name = Databases.name("shop-eu", "cart")
    assert(name.startsWith("shop_eu_cart_"), name)
    assert(name.matches("[a-z][a-z0-9_]*"), name)
  }

  test("two projects' services of one name have databases of two names") {
    assertNotEquals(Databases.name("shop", "cart"), Databases.name("games", "cart"))
  }

  test("two pairs that read the same once joined have databases of two names") {
    // On the shared host a collision would hand one service the other's data.
    assertNotEquals(Databases.name("a-b", "c"), Databases.name("a", "b-c"))
    assertNotEquals(Databases.name("a-b", "c"), Databases.name("a", "b_c"))
  }

  test("a name leaves room under Postgres's 63 bytes, however long the two are") {
    for
      p <- Vector(1, 20, 27, 40, 63)
      s <- Vector(1, 20, 27, 28, 40, 63)
    do
      val name = Databases.name("p" * p, "s" * s)
      assert(name.getBytes("UTF-8").length <= Databases.MaxName, name)
  }

  test("a name that had to be cut ends in a digest of the two, so two cut alike still differ") {
    val long = "s" * 60
    val a    = Databases.name("shop", long + "a")
    val b    = Databases.name("shop", long + "b")
    assertEquals(a.take(27), b.take(27))
    assertNotEquals(a, b)
    assertEquals(a, Databases.name("shop", long + "a"), "and it is the same every time")
  }

  test("the digest is too long to find a second pair for, and no pair of names can spell it") {
    // Both names are a member's to choose, and on the shared host one name is one project's data.
    val victim = Databases.name("p" * 50, "ledger")
    assert(victim.matches("p{27}__[a-z2-7]{26}"), victim)
    val digest = victim.takeRight(26)
    for service <- Vector(digest, s"-$digest", s"--$digest") do
      assertNotEquals(Databases.name("p" * 27, service), victim)
  }

  test("no pair of names is a role somebody else made") {
    for (project, service) <- Vector("rds" -> "superuser", "ankka" -> "admin", "pg" -> "monitor") do
      val name = Databases.name(project, service)
      assert(!name.endsWith(service), name)
      assert(name.contains("__"), name)
  }

  test("no name begins as Postgres's own roles do") {
    assert(!Databases.name("pg", "cart").startsWith("pg_"))
    assertNotEquals(Databases.name("pg", "cart"), Databases.name("p", "pg-cart"))
  }

  test("each request, Secret and ConfigMap is named for its line") {
    assertEquals(Databases.sharedHostRequest(Databases.Line), "platform.database-host")
    assertEquals(
      Databases.sharedHostRequest(restore),
      "platform.database-host-r202612191200"
    )
    assertEquals(Databases.projectHostRequest("bank", Databases.Line), "bank.database-host")
    assertEquals(
      Databases.projectHostRequest("bank", "ankka-db-x202612191200"),
      "bank.database-host-x202612191200"
    )
    assertEquals(Databases.databaseRequest(Databases.Line), "database")
    assertEquals(Databases.databaseRequest(restore), "database-r202612191200")
    assertEquals(Databases.credentialRequest(Databases.Line), "database-credential")
    assertEquals(Databases.credentialRequest(restore), "database-credential-r202612191200")
    assertEquals(Databases.loginSecret("cart", Databases.Line), "cart-db-login")
    assertEquals(Databases.loginSecret("cart", restore), "cart-db-login-r202612191200")
    assertEquals(Databases.authorityConfigMap(Databases.Line), "ankka-db-authority-ankka-db")
    assertEquals(Databases.verifyJob(restore), "ankka-db-verify-ankka-db-r202612191200")
    assertEquals(Databases.verifyRequest(restore), "database-verify-ankka-db-r202612191200")
  }

  test("the Secret a restore is verified with is no service's") {
    assert(Databases.verifySecret(restore).contains('.'))
  }
