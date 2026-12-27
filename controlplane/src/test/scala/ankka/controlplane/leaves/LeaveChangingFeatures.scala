package ankka.controlplane.leaves

import ankka.controlplane.ControlPlane
import ankka.controlplane.api.*
import ankka.controlplane.api.Wire.given
import ankka.http.{Acl, Caller, EndpointClients}

import scala.jdk.CollectionConverters.*

/**
 * `features/leaves/changing.feature`, over the control plane in this JVM and the services a leave
 * names beside it (`NamedServices`).
 */
class LeaveChangingFeatures extends LeaveSteps("../features/leaves/changing.feature"):

  override protected lazy val ranElsewhere: Map[String, String] = Map(
    "a leave that allows changes opens a gRPC method marked as changing for a person, and no socket and no MCP tool" ->
      "LeavesClusterFeatures",
    "a service of a release before leaves that allow changes opens no route that changes something to a token under one" ->
      "OlderReleaseActingSuite",
    "a service of a release before leaves that allow changes opens nothing to a token under one that does not name it" ->
      "OlderReleaseActingSuite"
  )

  private val named = NamedServices(world)

  override def beforeAll(): Unit =
    super.beforeAll()
    named.start()

  override def afterAll(): Unit =
    named.stop()
    super.afterAll()

  override def beforeEach(context: BeforeEach): Unit =
    super.beforeEach(context)
    named.begin()

  // ── the world ─────────────────────────────────────────────────────────────

  Given("the projects {string}, {string} and {string} of the organization {string}") {
    (a: String, b: String, c: String, org: String) => Vector(a, b, c).foreach(project(_, org))
  }

  private def serves(name: String, proj: String): Unit =
    service(name, proj, acts = false)
    named.is(name, id(proj))

  Given("a deployed service {string} in {string} that lists the installation's issuer") {
    (name: String, proj: String) => serves(name, proj)
  }
  Given("an authenticated route {string} of {string}") { (route: String, name: String) =>
    val is = named.declared(name, route)
    assert(!is.changesForPerson && !is.refusesActing, is.toString)
    assertEquals(is.reads, route.startsWith("GET "))
  }
  Given("an authenticated route {string} of {string} that is marked as changing for a person") {
    (route: String, name: String) => assert(named.declared(name, route).changesForPerson)
  }
  Given("an authenticated route {string} of {string} that is marked as only reading") {
    (route: String, name: String) => assert(named.declared(name, route).reads)
  }
  Given("an authenticated route {string} of {string} that refuses acting services") {
    (route: String, name: String) => assert(named.declared(name, route).refusesActing)
  }
  Given(
    "{string} lists the installation's issuer and has an authenticated route {string} that is marked as changing for a person"
  ) { (name: String, route: String) =>
    named.is(name, id(projectOf(name)))
    assert(named.declared(name, route).changesForPerson)
  }
  Given("{string} is not a member of {string}") { (person: String, org: String) =>
    assertEquals(cp.send("GET", s"/organizations/${id(org)}", as = id(person))._1, 404)
  }
  Given("{string} has no service {string}") { (proj: String, name: String) =>
    val owner = ownerOf(organizationOfProject(proj))
    assertEquals(cp.send("GET", s"/services/${id(proj)}/$name", as = owner)._1, 404)
  }

  // ── asking ────────────────────────────────────────────────────────────────

  When("{string} asks for a leave that allows changes at the control plane") { (name: String) =>
    val terms = LeaveTerms(allows = "change", reference = "meeting-43")
    // The control plane by its own identity, and beside a service that may be named.
    val alone = Vector(ServiceName("platform", "controlplane"))
    askAs(name, terms.copy(services = alone :+ ServiceName(id("instance"), "core")))
    assertEquals(answered._1, 400, answered._2)
    askAs(name, terms.copy(services = alone))
  }
  When("{string} asks for a leave that allows changes at {string} services") {
    (name: String, many: String) =>
      askAs(name, changing("meeting-43", (1 to many.toInt).map(n => s"core-$n" -> "instance")*))
  }
  When(
    "{string} asks for a leave that allows changes at {string} of {string} and that reaches the organization {string}"
  ) { (name: String, at: String, proj: String, org: String) =>
    askAs(name, changing("meeting-43", at -> proj).copy(organizations = Some(Vector(id(org)))))
  }
  When("{string} asks for a read-only leave that names {string} of {string}") {
    (name: String, at: String, proj: String) =>
      askAs(name, changing("meeting-43", at -> proj).copy(allows = "read"))
  }

  private def says(status: Int, words: String): Unit =
    assertEquals(answered._1, status, answered._2)
    assert(answered._2.contains(words), answered._2)

  Then("the refusal says that a leave cannot name the control plane") { () =>
    says(400, "a leave cannot name the control plane")
  }
  Then("the refusal names the limit of {string} named services") { (limit: String) =>
    says(400, s"a leave names at most $limit services")
  }
  Then("the refusal says that a leave that allows changes states no reach") { () =>
    says(400, "a leave that allows changes states no reach")
  }
  Then("the refusal says that a read-only leave names no service") { () =>
    says(400, "a read-only leave names no service")
  }

  // ── the token ─────────────────────────────────────────────────────────────

  Then(
    "the token carries the reference {string}, that the leave allows changes, and the named service {string} of {string}"
  ) { (reference: String, name: String, proj: String) =>
    val leave = claims.get("ankka_leave")
    assertEquals(leave.get("reference").asText, reference)
    assertEquals(leave.get("allows").asText, "change")
    assertEquals(
      leave.get("services").elements().asScala.map(_.asText).toVector,
      Vector(s"${id(proj)}/$name")
    )
    assert(!leave.has("organizations"), leave.toString)
  }

  // ── requests to a named service ───────────────────────────────────────────

  private var each = Vector.empty[(Int, String)]

  private def request(from: String, route: String, to: String): Unit =
    answered = named.send(to, route, token, Caller.Service(id(projectOf(from)), from))

  When("{string} sends a request to the route {string} of {string} with a token under the leave") {
    (from: String, route: String, to: String) =>
      takeToken(theLeave)
      request(from, route, to)
  }
  When("{string} sends a request to the route {string} of {string} with that token") {
    (from: String, route: String, to: String) => request(from, route, to)
  }
  When(
    "{string} sends a request to the route {string} of {string} with a token under the leave with the reference {string}"
  ) { (from: String, route: String, to: String, reference: String) =>
    takeToken(leaveFor(reference))
    request(from, route, to)
  }
  When(
    "{string} sends a request to each of the routes {string} and {string} of {string} with a token under the leave"
  ) { (from: String, one: String, two: String, to: String) =>
    takeToken(theLeave)
    each = Vector(one, two).map { route =>
      request(from, route, to)
      answered
    }
  }
  When(
    "{string} sends a request to the route {string} of {string} with a token under the leave {string} gave {string}"
  ) { (from: String, route: String, to: String, giver: String, _: String) =>
    takeToken(leaveOf(giver))
    request(from, route, to)
    assertEquals(answered._1, 401, answered._2)
  }
  Then(
    "a request from {string} to the route {string} of {string} with a token under the leave with the reference {string} is refused"
  ) { (from: String, route: String, to: String, reference: String) =>
    takeToken(leaveFor(reference))
    request(from, route, to)
    says(403, "the leave does not name this service")
    assertEquals(named.ran, Vector.empty)
  }
  Then(
    "a request from {string} to the route {string} of {string} with a token under the leave with the reference {string} is served"
  ) { (from: String, route: String, to: String, reference: String) =>
    takeToken(leaveFor(reference))
    request(from, route, to)
    assertEquals(answered._1, 200, answered._2)
    assertEquals(named.ran.map(_.route), Vector(route))
  }

  Then("the handler is run") { () =>
    assertEquals(answered._1, 200, answered._2)
    assertEquals(named.ran.size, 1)
  }
  Then("the handler of each is run") { () =>
    assertEquals(each.map(_._1), Vector(200, 200), each.toString)
    assertEquals(named.ran.size, 2)
  }
  Then("no handler runs")(() => assertEquals(named.ran, Vector.empty))
  Then("{string} holds no grant on any route of {string}") { (name: String, of: String) =>
    val proj           = projectOf(of)
    val (status, body) = cp.send("GET", s"/projects/${id(proj)}/grants", as = ownerOfService(of))
    assertEquals(status, 200, body)
    assert(!body.contains(name), body)
  }
  private def handled = named.ran.lastOption.flatMap(_.principal).getOrElse(fail("told nobody"))
  Then("the handler is told a principal whose subject is {string}") { (person: String) =>
    assertEquals(handled.subject, id(person))
  }
  Then("the handler reads the acting service as {string} of the project {string}") {
    (name: String, proj: String) =>
      assertEquals(handled.acting.map(a => (a.service, a.project)), Some((name, id(proj))))
  }
  Then("the handler reads the reference {string} and that the leave allows changes") {
    (reference: String) =>
      val acting = handled.acting.get
      assertEquals(acting.reference, reference)
      assert(acting.allowsChanges)
      assertEquals(acting.services.map(s => (s.project, s.name)), Vector((id("instance"), "core")))
  }

  Then("the refusal says that the route is not marked as changing for a person") { () =>
    says(403, "this route is not marked as changing for a person")
  }
  Then("the refusal says that the leave does not name {string}") { (_: String) =>
    says(403, "the leave does not name this service")
  }

  // ── the control plane ─────────────────────────────────────────────────────

  private def atControlPlane(method: String, path: String, body: Option[String] = None): Unit =
    takeToken(theLeave)
    answered = world.under(token, method, path, body)

  When("{string} lists the projects with a token under the leave") { (_: String) =>
    atControlPlane("GET", "/projects")
  }
  When("{string} asks for the project {string} with a token under the leave") {
    (_: String, proj: String) => atControlPlane("GET", s"/projects/${id(proj)}")
  }
  When("{string} pauses the service {string} with a token under the leave") {
    (_: String, name: String) =>
      atControlPlane("POST", s"/services/${id(projectOf(name))}/$name/pause")
  }
  When("{string} creates the project {string} in {string} with a token under the leave") {
    (_: String, proj: String, org: String) =>
      atControlPlane(
        "POST",
        s"/projects/${id(proj)}",
        Some(s"""{"name":"x","organizationId":"${id(org)}"}""")
      )
  }
  Then(
    "the refusal says that a leave that allows changes opens nothing of the control plane"
  )(() => says(403, "a leave that allows changes opens nothing of the control plane"))

  Then("{string} has given {string} two leaves") { (person: String, name: String) =>
    cp.eventually("both are listed") {
      val listed = world.listed(id(person)).filter(_.service.name == name)
      Option.when(listed.map(_.allows).toSet == Set("read", "change") && listed.size == 2)(())
    }
  }

  // ── beside the scenarios ──────────────────────────────────────────────────

  test(
    "no route of the control plane is opened by a leave that allows changes, and none is counted"
  ) {
    Vector("meetings", "instance").foreach(project(_, "acme"))
    service("smith", "meetings", acts = true)
    member("ada", "acme")
    asked("smith", changing("meeting-42", "core" -> "instance"))
    gives("ada")
    takeToken(theLeave)
    val served = ControlPlane
      .endpoints(Acl.DenyAll, auth = Some(cp.identity.config()))
      .map(_(EndpointClients.unavailable))
      // Those that take no person's token at all: a machine's sign-in, and a service's own reports.
      .filterNot(e =>
        Set("/oauth", "/secret-reads", "/.well-known", "/internal/erasure-log", "/auth")(e.prefix)
      )
      .flatMap(e => e.routes.map(r => (r.method, e.prefix + r.template.render)))
    assert(served.size > 100, served.size.toString)
    val wrong = served
      .map { (method, template) =>
        val path = template.replaceAll("\\{[^}]*\\}", "x")
        val body = Option.when(method != "DELETE" && method != "GET")("{}")
        (s"$method $template", world.under(token, method, path, body))
      }
      .filterNot { (_, answer) =>
        answer._1 == 403 &&
        answer._2.contains("a leave that allows changes opens nothing of the control plane")
      }
    assertEquals(wrong, Seq.empty)
    val reads = cp.send("GET", s"/leaves/${theLeave.id}/reads", as = id("ada"))
    assertEquals(world.read[LeaveReadCounts](reads).readings, Vector.empty)
  }
