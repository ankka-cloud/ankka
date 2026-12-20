package ankka.controlplane.api

import com.github.plokhotnyuk.jsoniter_scala.core.{readFromString, writeToString}
import ankka.controlplane.api.Wire.given

/**
 * What a descriptor's `edge` object may say (feature 070), and the installation's ceiling as a
 * rate. The two outlines of refusals in `features/edge-protection/` are run here, row by row.
 */
final class EdgeRulesSuite extends munit.FunSuite:

  private val tenAMinute = RequestLimit(10, "minute")

  private def limited(path: String, methods: String*): EdgeRule =
    EdgeRule(path, Option.when(methods.nonEmpty)(methods.toVector), Some(tenAMinute))

  private def rules(rules: EdgeRule*): EdgeSpec = EdgeSpec(rules = rules.toVector)

  private def problems(edge: EdgeSpec): Vector[String] =
    ServiceDescriptor("cart", ServiceSpec("cart:1.0", edge = Some(edge))).problems

  test("the contract's example is a descriptor, and reads back as it was written") {
    val text =
      """{"name":"shop","service":{"image":"registry.example/shop:1.4.0","edge":{
        |"rateLimit":{"requests":300,"per":"minute"},
        |"rules":[
        |{"path":"/login","methods":["POST"],"rateLimit":{"requests":10,"per":"minute"}},
        |{"path":"/admin","allowFrom":["203.0.113.0/24","2001:db8::/32"]}]}}}""".stripMargin
    val descriptor = readFromString[ServiceDescriptor](text)(using Wire.strictDescriptorCodec)
    assertEquals(
      descriptor.service.edge,
      Some(
        EdgeSpec(
          Some(RequestLimit(300, "minute")),
          Vector(
            limited("/login", "POST"),
            EdgeRule("/admin", allowFrom = Some(Vector("203.0.113.0/24", "2001:db8::/32")))
          )
        )
      )
    )
    assertEquals(descriptor.problems, Vector.empty)
    assertEquals(readFromString[ServiceDescriptor](writeToString(descriptor)), descriptor)
  }

  test("a field the platform does not know inside the object is refused by its name") {
    val text =
      """{"name":"shop","service":{"image":"shop:1","edge":{"rules":[{"path":"/a","denyFrom":[]}]}}}"""
    val refusal =
      intercept[com.github.plokhotnyuk.jsoniter_scala.core.JsonReaderException](
        readFromString[ServiceDescriptor](text)(using Wire.strictDescriptorCodec)
      )
    assert(Wire.descriptorProblem(refusal).contains("\"denyFrom\""))
  }

  test("a descriptor that states no protection has the digest it had") {
    val without = ServiceDescriptor("cart", ServiceSpec("cart:1.0"))
    assert(!writeToString(without).contains("edge"))
    assertNotEquals(
      without.digest,
      without.copy(service = without.service.copy(edge = Some(EdgeSpec(Some(tenAMinute))))).digest
    )
  }

  /** Each row of "a descriptor whose protection is malformed is refused when applied". */
  private val malformed = Vector(
    ("seventeen rules", rules((1 to 17).map(i => limited(s"/p$i"))*), "edge.rules: ", "at most 16"),
    ("a path with no slash", rules(limited("login")), "edge.rules[0].path: ", "start with '/'"),
    ("a path that is none", rules(limited("/a b")), "edge.rules[0].path: ", "'/a b'"),
    (
      "no requests",
      EdgeSpec(Some(RequestLimit(0, "minute"))),
      "edge.rateLimit.requests: ",
      "1 or more"
    ),
    (
      "a period that is none",
      EdgeSpec(Some(RequestLimit(5, "day"))),
      "edge.rateLimit.per: ",
      "second, minute or hour"
    ),
    ("a rule that states neither", rules(EdgeRule("/a")), "edge.rules[0]: ", "neither"),
    (
      "one path twice",
      rules(limited("/login"), limited("/login/", "POST")),
      "edge.rules[1]: ",
      "(edge.rules[0])"
    ),
    (
      "one path and method twice",
      rules(limited("/login", "POST", "PUT"), limited("/login", "POST")),
      "edge.rules[1]: ",
      "already has a path rule"
    ),
    (
      "methods with no limit",
      rules(EdgeRule("/a", Some(Vector("POST")), allowFrom = Some(Vector("203.0.113.9")))),
      "edge.rules[0].methods: ",
      "a rateLimit counts"
    ),
    (
      "a method that is none",
      rules(limited("/a", "FETCH")),
      "edge.rules[0].methods: ",
      "'FETCH' is not a method"
    ),
    (
      "an empty list of methods",
      rules(EdgeRule("/a", Some(Vector.empty), Some(tenAMinute))),
      "edge.rules[0].methods: ",
      "is empty"
    ),
    ("an object that states nothing", EdgeSpec(), "edge: ", "neither a rateLimit nor a rule"),
    (
      "a rule's own limit",
      rules(EdgeRule("/a", rateLimit = Some(RequestLimit(-1, "fortnight")))),
      "edge.rules[0].rateLimit.requests: ",
      "-1"
    )
  )

  for (fault, edge, field, why) <- malformed do
    test(s"a descriptor whose protection is malformed is refused when applied: $fault") {
      val found = problems(edge)
      assert(found.exists(p => p.startsWith(field) && p.contains(why)), found)
    }

  /** Each row of "a descriptor whose admitted ranges are malformed is refused when applied". */
  for (fault, ranges, why) <- Vector(
      ("a word", Vector("office"), "'office' is not a range"),
      ("too long a prefix", Vector("203.0.113.0/33"), "'203.0.113.0/33' is not a range"),
      ("an empty list", Vector.empty, "is empty"),
      ("thirty-three", Vector.tabulate(33)(i => s"203.0.113.$i"), "at most 32")
    )
  do
    test(s"a descriptor whose admitted ranges are malformed is refused when applied: $fault") {
      val found = problems(rules(EdgeRule("/admin", allowFrom = Some(ranges))))
      assertEquals(found.size, 1, found)
      assert(found.head.startsWith("edge.rules[0].allowFrom: ") && found.head.contains(why), found)
    }

  test("a range may be of either family of addresses") {
    for range <- Vector("203.0.113.0/24", "203.0.113.9", "2001:db8::/32") do
      assertEquals(
        problems(rules(EdgeRule("/admin", allowFrom = Some(Vector(range))))),
        Vector.empty
      )
  }

  test("an empty list is told from a field left out, on the wire") {
    def rule(fields: String) =
      readFromString[ServiceDescriptor](
        s"""{"name":"a","service":{"image":"a:1","edge":{"rules":[{"path":"/x"$fields}]}}}"""
      ).service.edge.get.rules.head
    assertEquals(rule("").allowFrom, None)
    assertEquals(rule(""","allowFrom":[]""").allowFrom, Some(Vector.empty))
    assertEquals(rule(""","methods":[]""").methods, Some(Vector.empty))
  }

  test("a path rule matches what a path can be, and refuses what the gateway would never match") {
    for path <- Vector("/", "/login", "/login/", "/a.b/c_d-e~f", "/shop.v1.Cart/Get")
    do assertEquals(problems(rules(limited(path))), Vector.empty, path)
    for path <- Vector("", "//", "/a//b", "/a/../b", "/..", "/.", "/%61", "/a;b", "/a?b", "/a#b")
    do
      val found = problems(rules(limited(path)))
      assert(found.exists(_.startsWith("edge.rules[0].path: ")), s"$path: $found")
  }

  test("a path rule holds no character a caller could write another way past the gateway") {
    for c <- "!$&'()*+,=:@;%?# é" do
      val path  = s"/a${c}b"
      val found = problems(rules(limited(path)))
      assert(found.exists(_.contains("holds a character a path rule cannot")), s"$path: $found")
  }

  test("two rules for one path stand when no method is in both, or the paths differ") {
    assertEquals(
      problems(rules(limited("/login", "POST"), limited("/login", "GET"), limited("/logins"))),
      Vector.empty
    )
  }

  test("one path is closed by one rule, whichever methods two would name") {
    def closing(method: String) =
      limited("/admin", method).copy(allowFrom = Some(Vector("203.0.113.0/24")))
    val found = problems(rules(closing("POST"), closing("GET")))
    assertEquals(found.size, 1, found)
    assert(found.head.startsWith("edge.rules[1].allowFrom: "), found)
    assertEquals(problems(rules(closing("POST"), limited("/admin", "GET"))), Vector.empty)
  }

  test("a limit is held to the ceiling as a rate, whatever its period") {
    def over(requests: Int, per: String) =
      EdgeRules.ceilingProblems(EdgeSpec(Some(RequestLimit(requests, per))), 50)
    for (requests, per) <- Vector(50 -> "minute", 50 -> "hour") do
      assertEquals(over(requests, per), Vector.empty, s"$requests a $per")
    for (requests, per) <- Vector(51 -> "minute", 1 -> "second", 3001 -> "hour") do
      val found = over(requests, per)
      assertEquals(found.size, 1, s"$requests a $per")
      assert(found.head.contains("ceiling of 50 requests a minute"), found.head)
    // Within the ceiling as a rate, and over it as what one address may send in a moment.
    val burst = over(3000, "hour")
    assertEquals(burst.size, 1)
    assert(
      burst.head.contains("3000 requests an hour lets an address send 3000 at once"),
      burst.head
    )
    assert(over(51, "hour").head.contains("ceiling of 50 requests a minute"))
    // Wider than an Int once multiplied.
    assertEquals(over(Int.MaxValue, "hour").size, 1)
  }

  test("a path rule's limit over the ceiling is named by its rule") {
    val edge = EdgeSpec(
      Some(tenAMinute),
      Vector(limited("/a"), EdgeRule("/b", None, Some(RequestLimit(51, "minute"))))
    )
    val found = EdgeRules.ceilingProblems(edge, 50)
    assertEquals(found.size, 1)
    assert(found.head.startsWith("edge.rules[1].rateLimit of 51 requests a minute"), found.head)
  }
