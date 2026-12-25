package ankka.controlplane.leaves

import ankka.controlplane.ControlPlane
import ankka.controlplane.api.*
import ankka.controlplane.api.Wire.given
import ankka.http.{Acl, EndpointClients}
import com.fasterxml.jackson.databind.{JsonNode, ObjectMapper}

import java.util.Base64
import scala.concurrent.duration.DurationInt
import scala.concurrent.{Await, Future}
import scala.jdk.CollectionConverters.*

/** `features/leaves/using.feature`, over the control plane in this JVM (`LeavesHarness`). */
class LeaveUsingFeatures extends LeaveSteps("../features/leaves/using.feature"):

  private def claims: JsonNode =
    new ObjectMapper().readTree(Base64.getUrlDecoder.decode(token.split('.')(1)))

  private def readUnder(path: String): Unit =
    if token.isEmpty then takeToken(theLeave)
    answered = world.under(token, "GET", path)

  // ── taking a token ────────────────────────────────────────────────────────

  When("{string} asks for a token under the leave, proving only its workload identity") {
    (name: String) => answered = world.token(id(projectOf(name)), name, theLeave.id)
  }
  Then("{string} is given a token under the leave") { (_: String) =>
    token = world.read[LeaveToken](answered).token
    assertEquals(token.count(_ == '.'), 2)
  }
  Then("{string} holds no sign-in, no token and no secret of {string}") {
    (_: String, person: String) =>
      // Everything the service was ever answered: the leave, its outcome and the token's claims.
      val known = Vector(answered._2, outcome("smith").toString, claims.toString)
      val hers  = cp.tokenOf(id(person))
      known.foreach { text =>
        assert(!text.contains(hers), text)
        assert(!text.contains("@"), text)
      }
  }
  Then("the subject of the token is {string}") { (person: String) =>
    assertEquals(claims.get("sub").asText, id(person))
  }
  Then("the token names {string} of {string} as the acting service") {
    (name: String, project: String) =>
      assertEquals(claims.get("act").get("sub").asText, s"service:${id(project)}/$name")
  }
  Then("the token carries the reference {string} and that the leave is read only") {
    (reference: String) =>
      val leave = claims.get("ankka_leave")
      assertEquals(leave.get("reference").asText, reference)
      assertEquals(leave.get("allows").asText, "read")
      assertEquals(leave.get("id").asText, theLeave.id)
      assertEquals(leave.get("issuer").asText, cp.identity.issuer)
      assert(!leave.has("organizations"), leave.toString)
      // What a token of the person's own would say more, and this one never does.
      Vector("email", "email_verified", "realm_access").foreach(c => assert(!claims.has(c), c))
      assertEquals(claims.get("exp").asLong - claims.get("iat").asLong, 300L)
  }

  // ── reading ───────────────────────────────────────────────────────────────

  When("{string} lists the projects with a token under the leave") { (_: String) =>
    listing("/projects", "meetings")
  }
  When("{string} lists the projects with a token under the leave with the reference {string}") {
    (_: String, reference: String) =>
      takeToken(leaveFor(reference))
      listing("/projects", "meetings")
  }
  When(
    "{string} lists the organizations with a token under the leave with the reference {string}"
  ) { (_: String, reference: String) =>
    takeToken(leaveFor(reference))
    listing("/organizations", "acme")
  }

  /** A listing follows what was made; it is read again until it shows what it surely should. */
  private def listing(path: String, sure: String): Unit =
    cp.eventually(s"$sure is listed") {
      readUnder(path)
      Option.when(answered._2.contains(s""""id":"${id(sure)}""""))(())
    }

  private def shown(name: String) = answered._2.contains(s""""id":"${id(name)}"""")

  Then("{string} is shown the projects {string}, {string} and {string}") {
    (_: String, a: String, b: String, c: String) =>
      cp.eventually("all three are listed") {
        readUnder("/projects")
        Option.when(Vector(a, b, c).forall(shown))(())
      }
  }
  Then("{string} is shown the projects {string} and {string}") { (_: String, a: String, b: String) =>
    cp.eventually("both are listed") {
      readUnder("/projects")
      Option.when(Vector(a, b).forall(shown))(())
    }
  }
  Then("{string} is shown {string}")((_: String, org: String) => assert(shown(org), answered._2))
  Then("{string} is shown nothing of {string}")((_: String, org: String) => nothingOf(org))
  Then("{string} is shown nothing of {string} or of {string}") {
    (_: String, one: String, two: String) =>
      nothingOf(one)
      nothingOf(two)
  }

  private def nothingOf(org: String): Unit =
    // The person's own reading shows it where they are a member, so its absence is the leave's.
    assert(!answered._2.contains(id(org)), answered._2)
    assertEquals(world.under(token, "GET", s"/organizations/${id(org)}")._1, 404)

  When("{string} asks for the project {string} with a token under the leave") {
    (_: String, project: String) =>
      readUnder(s"/projects/${id(project)}")
      remember("project", id(project))
  }
  Then("{string} is given the same answer as for a project that never existed") { (_: String) =>
    val never = world.under(token, "GET", "/projects/never-was")
    assertEquals(answered._1, 404)
    assertEquals(answered._2.replace(remembered("project"), "never-was"), never._2)
  }
  Given("{string} has been shown the project {string} with a token under the leave") {
    (_: String, project: String) =>
      readUnder(s"/projects/${id(project)}")
      assertEquals(answered._1, 200, answered._2)
  }
  Given("an owner of {string} removes {string}") { (org: String, person: String) =>
    val gone =
      cp.send("DELETE", s"/organizations/${id(org)}/members/${id(person)}", as = ownerOf(org))
    assertEquals(gone._1, 204, gone._2)
  }

  // ── changing ──────────────────────────────────────────────────────────────

  private def change(method: String, path: String, body: Option[String] = None): Unit =
    takeToken(theLeave)
    answered = world.under(token, method, path, body)

  When("{string} creates the project {string} in {string} with a token under the leave") {
    (_: String, project: String, org: String) =>
      change(
        "POST",
        s"/projects/${id(project)}",
        Some(s"""{"name":"x","organizationId":"${id(org)}"}""")
      )
  }
  When(
    "{string} applies a descriptor for the service {string} in {string} with a token under the leave"
  ) { (_: String, name: String, project: String) =>
    change(
      "PUT",
      s"/services/${id(project)}/$name",
      Some(s"""{"name":"$name","service":{"image":"x:1"}}""")
    )
  }
  When("{string} pauses the service {string} with a token under the leave") {
    (_: String, name: String) => change("POST", s"/services/${id(projectOf(name))}/$name/pause")
  }
  When("{string} invites {string} into {string} with a token under the leave") {
    (_: String, email: String, org: String) =>
      remember(org, members(org))
      change(
        "POST",
        s"/organizations/${id(org)}/members",
        Some(s"""{"email":"$email","role":"member"}""")
      )
  }
  Then("{string} has no project {string}") { (org: String, project: String) =>
    assertEquals(cp.send("GET", s"/projects/${id(project)}", as = ownerOf(org))._1, 404)
  }
  Then("{string} has no service {string}") { (project: String, name: String) =>
    val owner = ownerOf(organizationOfProject(project))
    assertEquals(cp.send("GET", s"/services/${id(project)}/$name", as = owner)._1, 404)
  }
  Then("the service {string} is not paused") { (name: String) =>
    val (_, body) =
      cp.send("GET", s"/services/${id(projectOf(name))}/$name", as = ownerOfService(name))
    assert(!body.contains("\"paused\":true") && !body.contains("\"Paused\""), body)
  }
  Then("the members of {string} are unchanged") { (org: String) =>
    assertEquals(members(org), remembered(org))
  }

  private def members(org: String): String =
    cp.send("GET", s"/organizations/${id(org)}/members", as = ownerOf(org))._2

  // ── no leave, or not this service's ───────────────────────────────────────

  private def tokenFor(person: String, leave: String, bearer: Option[String] = None): Unit =
    val body = s"""{"subject":"${id(person)}"}"""
    answered = cp.request(
      "POST",
      s"/leaves/$leave/token",
      Some(body),
      bearer,
      Some(cp.callerHeader(ankka.http.Caller.Service(id("meetings"), "smith")))
    )
    // Naming nobody opens it no more than naming them.
    if bearer.isEmpty && leave != theLeave.id then
      assert(world.token(id("meetings"), "smith", leave)._1 >= 400)

  When("{string} asks for a token for {string} and presents nothing but its workload identity") {
    (_: String, person: String) => tokenFor(person, "0" * 64)
  }
  When("{string} asks for a token for {string} and presents the leave {string} gave it") {
    (_: String, person: String, giver: String) => tokenFor(person, leaveOf(giver).id)
  }
  When(
    "{string} asks for a token for {string} and presents a token of {string} that it was handed"
  ) { (_: String, person: String, of: String) =>
    tokenFor(person, "0" * 64, Some(cp.tokenOf(id(of))))
  }
  When("{string} asks for a token for {string} and presents the reference {string}") {
    (_: String, person: String, reference: String) => tokenFor(person, reference)
  }
  When(
    "{string} asks for a token for {string} and presents a leave that {string} gave it and that has ended"
  ) { (name: String, person: String, _: String) =>
    val hers = leaves
    member(person, "acme")
    granted(name, person, "meeting-45")
    val ended = theLeave.id
    assertEquals(world.end(id(person), ended)._1, 204)
    leaves = hers
    tokenFor(person, ended)
  }
  When("{string} asks for a token under the leave {string} gave {string}") {
    (name: String, person: String, _: String) =>
      answered = world.token(id(projectOf(name)), name, leaveOf(person).id)
      assertEquals(answered._1, 404)
  }

  // ── a token sent by another service ───────────────────────────────────────

  When("{string} sends the control plane a token under the leave {string} gave {string}") {
    (name: String, person: String, _: String) =>
      val hers = world.tokenUnder(leaveOf(person))
      val path = s"/projects/${id("shop")}"
      answered = cp.request(
        "GET",
        path,
        None,
        Some(hers),
        Some(cp.callerHeader(ankka.http.Caller.Service(id(projectOf(name)), name)))
      )
      assertEquals(answered._1, 401, answered._2)
      // Nor through the gateway, and the service it names is answered with the very same token.
      val outside =
        cp.request("GET", path, None, Some(hers), Some(cp.callerHeader(ankka.http.Caller.Gateway)))
      assertEquals(outside._1, 401, outside._2)
      assertEquals(readings, Vector.empty)
      assertEquals(world.under(hers, "GET", s"/projects/${id("meetings")}")._1, 200)
  }
  Then("no read is counted under the leave") { () =>
    // But the one its own service made.
    assertEquals(
      readings.map(r => (r.reading, r.answered, r.refused)),
      Vector((s"GET /projects/${id("meetings")}", 1L, 0L))
    )
  }
  private def readings: Vector[LeaveReading] =
    val leave = theLeave
    world
      .read[LeaveReadCounts](
        cp.send("GET", s"/leaves/${leave.id}/reads", as = leave.person.subject)
      )
      .readings

  // ── a token gives no leave ────────────────────────────────────────────────

  When("{string} gives a leave as {string} with a token under the leave") {
    (name: String, _: String) =>
      asked(name, terms("meeting-46"))
      change("POST", s"/leaves/answer/$code/give")
      assertEquals(outcome(name).state, LeaveRequestState.Open)
  }
  When("{string} ends a leave {string} gave with a token under the leave") {
    (_: String, _: String) =>
      change("POST", s"/leaves/${theLeave.id}/end")
      world.tokenUnder(theLeave): Unit
  }
  When("{string} lists the leaves {string} has given with a token under the leave") {
    (_: String, _: String) => change("GET", "/leaves")
  }
  When("{string} reads the read counts of a leave as {string} with a token under the leave") {
    (_: String, _: String) => change("GET", s"/leaves/${theLeave.id}/reads")
  }

  // ── beside the scenarios ──────────────────────────────────────────────────

  /** `ada`, a member of `acme`, has given `smith` a leave. */
  private def background(): Unit =
    project("shop", "acme")
    project("meetings", "acme")
    service("smith", "meetings", acts = true)
    member("ada", "acme")
    granted("smith", "ada", "meeting-42")

  test("every route of the control plane that is not a GET is refused under a read-only leave") {
    background()
    takeToken(theLeave)
    val changing = ControlPlane
      .endpoints(Acl.DenyAll, auth = Some(cp.identity.config()))
      .map(_(EndpointClients.unavailable))
      // Those that take no person's token at all: a machine's sign-in, and a service's own reports.
      .filterNot(e => Set("/oauth", "/secret-reads", "/.well-known", "/erasure-log")(e.prefix))
      .flatMap(e =>
        e.routes.filterNot(_.method == "GET").map(r => (r.method, e.prefix + r.template.render))
      )
    assert(changing.size > 50, changing.size.toString)
    val served = changing.map { (method, template) =>
      val path   = template.replaceAll("\\{[^}]*\\}", "x")
      val answer = world.under(token, method, path, Option.when(method != "DELETE")("{}"))
      (s"$method $template", answer)
    }
    val wrong = served.filterNot { (route, answer) =>
      answer._1 == 403 && (answer._2.contains("the leave is read only") ||
        (route.contains("/leaves") && answer._2.contains("admits no service acting")))
    }
    assertEquals(wrong, Seq.empty)
  }

  test("two instances of a service take a token under one leave at once, and each is given one") {
    background()
    given scala.concurrent.ExecutionContext = ankka.runtime.AnkkaExecutors.virtual
    val both                                = Await.result(
      Future.sequence(Vector.fill(2)(Future(world.tokenUnder(theLeave)))),
      30.seconds
    )
    assertEquals(both.distinct.size, 2)
    both.foreach(t => assertEquals(world.under(t, "GET", "/projects")._1, 200))
  }

  test("the first read under a leave succeeds within five seconds of the leave being given") {
    val start = System.nanoTime()
    background()
    // The world above is made first; from the giving on, two calls.
    val asked = System.nanoTime()
    granted("smith", "ada", "meeting-47")
    takeToken(theLeave)
    assertEquals(world.under(token, "GET", s"/projects/${id("shop")}")._1, 200)
    val took = (System.nanoTime() - asked) / 1000000
    assert(took < 5000, s"took $took ms of ${(System.nanoTime() - start) / 1000000}")
  }

  test(
    "a token under a leave whose signature is another's, or whose leave is unknown, is refused"
  ) {
    background()
    takeToken(theLeave)
    val Array(header, payload, signature) = token.split('.'): @unchecked
    val altered = new ObjectMapper().readTree(Base64.getUrlDecoder.decode(payload))
    altered.asInstanceOf[com.fasterxml.jackson.databind.node.ObjectNode].put("sub", id("mallory"))
    val forged =
      Base64.getUrlEncoder.withoutPadding.encodeToString(altered.toString.getBytes("UTF-8"))
    val stranger = LeaveSigner(cp.machineKeys, cp.machineSettings, world.clock).issue(
      Leave(
        "f" * 64,
        service = LeaveService(id("meetings"), "smith", id("acme")),
        terms = LeaveTerms(reference = "x"),
        person = Some(LeaveGiver(id("ada"), None, cp.identity.issuer))
      )
    )
    val challenges = Vector(s"$header.$forged.$signature", stranger.token).map { bearer =>
      val (status, _, headers) =
        cp.raw("GET", "/projects", None, headers = Map("Authorization" -> s"Bearer $bearer"))
      assertEquals(status, 401)
      headers("www-authenticate")
    }
    assertEquals(challenges.distinct.size, 1, challenges.toString)
    assertEquals(claims.fieldNames().asScala.toSet.contains("email"), false)
  }
