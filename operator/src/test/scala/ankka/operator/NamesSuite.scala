package ankka.operator

/** The names a service's protection at the gateway is written under. */
final class NamesSuite extends munit.FunSuite:

  test("a path rule keeps its id when its methods are reordered or its path gains a slash") {
    val id = Names.edgeRuleId("/login", Vector("POST", "PUT"))
    assertEquals(Names.edgeRuleId("/login", Vector("PUT", "POST")), id)
    assertEquals(Names.edgeRuleId("/login/", Vector("POST", "PUT")), id)
  }

  test("two path rules have two ids") {
    val ids = Vector(
      Names.edgeRuleId("/login", Vector.empty),
      Names.edgeRuleId("/logins", Vector.empty),
      Names.edgeRuleId("/login", Vector("POST")),
      Names.edgeRuleId("/", Vector.empty)
    )
    assertEquals(ids.distinct.size, ids.size)
  }

  test("every name is a DNS label, for a service name of 40 characters") {
    val service = "a" * 40
    val id      = Names.edgeRuleId("/login", Vector("POST"))
    for name <- Vector(Names.edge(service), Names.edgeRoute(service, id)) do
      assert(Names.isLabel(name), name)
  }
