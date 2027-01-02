package ankka.javasdk.bridge

import ankka.http.Acl
import ankka.javasdk.http.HttpEndpoint
import ankka.javasdk.routes.RuledRoutes

/** A route's own rule: on every kind of route, in code, inherited, and refused at start. */
class RouteAclSuite extends munit.FunSuite:

  private def served(cls: Class[? <: HttpEndpoint]): Served =
    val plan = Routes.read(cls, Map.empty).fold(p => fail(p.mkString("\n")), identity)
    Routes.scalaRoutes(plan, plan.construct().asInstanceOf[HttpEndpoint], Map.empty)

  private def rules(s: Served): Map[String, Option[Acl]] =
    (s.routes.map(r => r.template.render -> r.acl) ++
      s.streams.map(r => r.template.render -> r.acl) ++
      s.sockets.map(r => r.template.render -> r.acl)).toMap

  test("a route's own rule replaces the endpoint's on every kind of route, and is asked once") {
    RuledRoutes.asked = 0
    assertEquals(
      rules(served(classOf[RuledRoutes])),
      Map(
        "/ruled/closed"       -> Some(Acl.DenyAll),
        "/ruled/plain"        -> Some(Acl.AllowAll),
        "/ruled/events"       -> Some(Acl.AllowAll),
        "/ruled/socket"       -> Some(Acl.AllowAll),
        "/ruled/upload"       -> Some(Acl.AllowAll),
        "/ruled/coded-closed" -> Some(Acl.DenyAll),
        "/ruled/coded"        -> Some(Acl.AllowAll)
      )
    )
    assertEquals(RuledRoutes.asked, 1)
  }

  test("a method an open route's path lacks is judged by the endpoint's rule") {
    val endpoint = JavaHttpEndpoint(served(classOf[RuledRoutes]))
    assertEquals(endpoint.unmatchedAcl(Vector("ruled", "plain")), Acl.DenyAll)
    assertEquals(endpoint.unmatchedAcl(Vector("ruled", "coded")), Acl.DenyAll)
  }

  test("the rule may be a method of a class the endpoint extends") {
    assertEquals(rules(served(classOf[RuledRoutes.Child]))("/child"), Some(Acl.AllowAll))
  }

  test("a name that is no rule stops the start, each naming its route") {
    val problems = Routes
      .read(classOf[RuledRoutes.Broken], Map.empty)
      .fold(_.map(_.toString).sorted, _ => fail("read a broken endpoint"))
    assertEquals(problems.size, 4, problems.mkString("\n"))
    def about(member: String) = problems.filter(_.contains(member)).mkString
    assert(about("missing").contains("no method nobody()"), problems.mkString("\n"))
    assert(about("takes").contains("no method taking()"), problems.mkString("\n"))
    assert(about("other").contains("does not return an Acl"), problems.mkString("\n"))
    assert(about("unrouted").contains("is not a route"), problems.mkString("\n"))
  }

  test("a rule that answers null is refused by name") {
    val refused = intercept[IllegalStateException](served(classOf[RuledRoutes.Null]))
    assert(refused.getMessage.contains("none() returned null"), refused.getMessage)
  }
