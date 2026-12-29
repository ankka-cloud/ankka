package ankka.controlplane.leaves

import ankka.controlplane.api.*
import ankka.controlplane.api.Wire.given
import ankka.controlplane.application.OrganizationEntity
import ankka.controlplane.domain.OrganizationEvent
import com.fasterxml.jackson.databind.ObjectMapper

import java.util.Base64

/** `features/leaves/declaring.feature`, over the control plane in this JVM (`LeavesHarness`). */
class LeaveDeclaringFeatures extends LeaveSteps("../features/leaves/declaring.feature"):

  override protected lazy val ranElsewhere: Map[String, String] = Map(
    "a service of an organization that refuses acting for people is refused a route to a token under a leave within \"120\" seconds" ->
      "LeavesClusterFeatures",
    "a service of an organization that refuses leaves that allow changes is opened by none within \"120\" seconds, and still by a read-only leave" ->
      "LeavesClusterFeatures",
    "an organization that refuses acting for people is opened by no leave that allows changes" ->
      "LeavesClusterFeatures"
  )

  Given("{string} is a member of {string} and of {string}") {
    (person: String, one: String, other: String) =>
      member(person, one)
      member(person, other)
  }

  // ── declaring ─────────────────────────────────────────────────────────────

  When(
    "a member applies a descriptor for the service {string} in {string} that declares that it acts for people"
  ) { (name: String, project: String) =>
    services += name -> project
    member("mel", organizationOfProject(project))
    answered = cp.send(
      "PUT",
      s"/services/${id(project)}/$name",
      Some(s"""{"name":"$name","service":{"image":"smith:1.0","actsForPeople":true}}"""),
      as = id("mel")
    )
  }
  Then("{string} asking for a read-only leave is given an address and a code for the person") {
    (name: String) =>
      if theChangesAreRefused then assertEquals(answered._1, 403, answered._2)
      else assertEquals(answered._1, 200, answered._2)
      asked(name, terms("meeting-42"))
      assert(address.exists(_.endsWith(s"?code=$code")), address.toString)
  }
  Then("nothing was made in the installation's issuer by a person") { () =>
    // The token the service is then given is the control plane's own, for the caller that its
    // certificate names: the issuer has no client, no secret and no key for either of them.
    gives("ada")
    takeToken(theLeave)
    val claims = new ObjectMapper().readTree(Base64.getUrlDecoder.decode(token.split('.')(1)))
    assertEquals(claims.get("iss").asText, cp.machineSettings.issuer)
    assertNotEquals(claims.get("iss").asText, cp.identity.issuer)
  }

  private var report: Option[ServiceStatus] = None

  When("a member reads the report of {string}") { (name: String) =>
    val project = id(projectOf(name))
    val read    = world.read[ServiceStatus](
      cp.send("GET", s"/services/$project/$name", as = ownerOfService(name))
    )
    report = Some(read)
    // The listing says so too, once it has followed.
    cp.eventually("the listing says so") {
      world
        .read[Vector[ServiceStatus]](
          cp.send("GET", s"/services/$project", as = ownerOfService(name))
        )
        .find(s => s.name == name && s.actsForPeople == read.actsForPeople)
    }: Unit
  }
  Then("the report says that {string} acts for people") { (name: String) =>
    assertEquals(report.map(r => (r.name, r.actsForPeople)), Some((name, true)))
    val other = world.read[ServiceStatus](
      cp.send("GET", s"/services/${id("lab")}/results", as = ownerOf("globex"))
    )
    assert(!other.actsForPeople)
  }

  // ── the installation refuses ──────────────────────────────────────────────

  private def installationRefuses(): Unit =
    world.settings = world.settings.copy(admitted = false)

  Given("the installation refuses acting for people")(() => installationRefuses())
  When("the installation comes to refuse acting for people") { () =>
    cp.eventually("the leave is listed")(world.listed(id("ada")).find(_.id == theLeave.id)): Unit
    installationRefuses()
    cp.leaveEnding.pass()
  }
  Then("the member is refused")(() => assertEquals(answered._1, 400, answered._2))
  Then("the refusal names the installation's setting") { () =>
    val setting =
      if world.settings.admitted then "ANKKA_CHANGING_FOR_PEOPLE" else "ANKKA_ACTING_FOR_PEOPLE"
    assert(answered._2.contains(setting), answered._2)
  }
  Then("{string} has no service {string}") { (project: String, name: String) =>
    val owner = ownerOf(organizationOfProject(project))
    assertEquals(cp.send("GET", s"/services/${id(project)}/$name", as = owner)._1, 404)
  }
  Then("{string} is refused a token under the leave") { (name: String) =>
    val refused = world.token(id(projectOf(name)), name, theLeave.id)
    assertEquals(refused._1, 409, refused._2)
  }
  Then("{string} is shown the leave as ended by a refusal of acting for people") {
    (person: String) =>
      cp.eventually("the leave is shown as ended") {
        world
          .listed(id(person))
          .find(l => l.id == theLeave.id && l.ended.exists(_.how == LeaveEnd.Refused))
      }: Unit
  }

  // ── an organization refuses ───────────────────────────────────────────────

  private def acting(org: String, admitted: Boolean, as: String): (Int, String) =
    cp.send(
      "PUT",
      s"/organizations/${id(org)}/acting",
      Some(s"""{"admitted":$admitted}"""),
      as = as
    )

  Given("an owner of {string} has refused acting for people for {string}") {
    (org: String, _: String) =>
      assertEquals(acting(org, admitted = false, ownerOf(org))._1, 204)
  }
  When("{string} asks for the project {string} with a token under the leave") {
    (_: String, project: String) =>
      takeToken(theLeave)
      answered = world.under(token, "GET", s"/projects/${id(project)}")
  }
  Then("the refusal says that {string} refuses acting for people") { (org: String) =>
    assertEquals(answered._1, 403)
    assert(
      answered._2.contains(s"organization '${id(org)}' refuses acting for people"),
      answered._2
    )
  }
  Then("{string} is shown the project {string} with the same token") {
    (_: String, project: String) =>
      assertEquals(world.under(token, "GET", s"/projects/${id(project)}")._1, 200)
      // Every other reading of the organization is refused so too, and no listing shows it.
      val refusing = id("globex")
      Vector(
        s"/organizations/$refusing",
        s"/organizations/$refusing/members",
        s"/services/${id("lab")}"
      )
        .foreach(path => assertEquals(world.under(token, "GET", path)._1, 403, path))
      // At once, though the listings follow a moment behind: a refusal holds from the next request.
      Vector("/organizations", "/projects", "/auth/whoami").foreach { path =>
        val listed = world.under(token, "GET", path)._2
        assert(!listed.contains(refusing), s"$path $listed")
      }
      // Theirs to read themselves, as before.
      assertEquals(cp.send("GET", s"/projects/${id("lab")}", as = id("ada"))._1, 200)
      // And opened again once an owner admits it, under the same leave and token.
      assertEquals(acting("globex", admitted = true, ownerOf("globex"))._1, 204)
      assertEquals(world.under(token, "GET", s"/projects/${id("lab")}")._1, 200)
  }
  When("{string} asks for a read-only leave with the reference {string}") {
    (name: String, reference: String) => askAs(name, terms(reference))
  }

  When("an owner of {string} refuses acting for people for {string}") { (org: String, _: String) =>
    assertEquals(acting(org, admitted = false, ownerOf(org))._1, 204)
  }
  Then("{string} is refused a new token under the leave") { (name: String) =>
    // At once: by the organization itself, before anything has ended the leave.
    answered = world.token(id(projectOf(name)), name, theLeave.id)
    assertEquals(answered._1, 409, answered._2)
  }
  Then("the refusal says that the leave was ended by a refusal of acting for people") { () =>
    assert(
      answered._2.contains("the leave was ended by a refusal of acting for people"),
      answered._2
    )
  }
  Then("when an owner of {string} admits acting for people again, the leave is still ended") {
    (org: String) =>
      // By the second look at the latest, a minute after the refusal: the first may be made before
      // the leave is in the listing.
      cp.eventually("the leave is shown as ended") {
        world.advance(java.time.Duration.ofSeconds(10))
        world.listed(id("ada")).find(l => l.id == theLeave.id && l.ended.nonEmpty)
      }: Unit
      assertEquals(acting(org, admitted = true, ownerOf(org))._1, 204)
      val service = theLeave.service
      assertEquals(world.token(service.project, service.name, theLeave.id)._1, 409)
      assertEquals(world.listed(id("ada")).flatMap(_.ended).map(_.how), Vector(LeaveEnd.Refused))
  }

  Given("{string} is a member of {string} and not an owner")((person: String, org: String) =>
    member(person, org)
  )
  When("{string} refuses acting for people for {string}") { (person: String, org: String) =>
    answered = acting(org, admitted = false, id(person))
    assertEquals(answered._1, 403)
  }

  private def lastOf(org: String): OrganizationEvent =
    OrganizationEntity.eventSerializer.fromBytes(
      journal(OrganizationEntity.componentId, id(org)).last.payload
    )

  Then("{string} still admits acting for people") { (org: String) =>
    lastOf(org) match
      case _: OrganizationEvent.ActingRefused => fail("a member's refusal was recorded")
      case _                                  => ()
  }
  Then(
    "when an owner refuses it, the history of {string} shows who refused acting for people and when"
  ) { (org: String) =>
    assertEquals(acting(org, admitted = false, ownerOf(org))._1, 204)
    lastOf(org) match
      case OrganizationEvent.ActingRefused(actor, at) =>
        assertEquals((actor.map(_.subject), at), (Some(ownerOf(org)), Some(now)))
      case other => fail(other.toString)
  }

  // ── leaves that allow changes (feature 074) ───────────────────────────────

  /** What was just asked for was a leave that allows changes, and it was refused. */
  private var theChangesAreRefused = false

  override def beforeEach(context: BeforeEach): Unit =
    super.beforeEach(context)
    theChangesAreRefused = false

  Given("the installation refuses leaves that allow changes") { () =>
    world.settings = world.settings.copy(changing = false)
    theChangesAreRefused = true
  }
  When("the installation comes to refuse leaves that allow changes") { () =>
    Vector("meeting-42", "meeting-43").foreach(isListed("ada", _)(_ => true))
    world.settings = world.settings.copy(changing = false)
    cp.leaveEnding.pass()
  }
  Then(
    "{string} is shown the leave with the reference {string} as ended by a refusal of leaves that allow changes"
  ) { (person: String, reference: String) =>
    val shown = isListed(person, reference)(_.ended.isDefined)
    assertEquals(
      shown.ended.map(e => (e.how, e.of)),
      Some((LeaveEnd.Refused, Some(LeaveEnd.OfChanges)))
    )
  }
  Then("{string} is given a token under the leave with the reference {string}") {
    (_: String, reference: String) =>
      takeToken(leaveFor(reference))
      assertEquals(world.under(token, "GET", "/projects")._1, 200)
  }

  private def changes(org: String, admitted: Boolean, as: String): (Int, String) =
    cp.send(
      "PUT",
      s"/organizations/${id(org)}/acting/changes",
      Some(s"""{"admitted":$admitted}"""),
      as = as
    )

  Given("an owner of {string} has refused leaves that allow changes for {string}") {
    (org: String, _: String) =>
      assertEquals(changes(org, admitted = false, ownerOf(org))._1, 204)
      theChangesAreRefused = true
  }
  When("an owner of {string} refuses leaves that allow changes for {string}") {
    (org: String, _: String) =>
      assertEquals(changes(org, admitted = false, ownerOf(org))._1, 204)
  }
  Then("the refusal says that {string} refuses leaves that allow changes") { (org: String) =>
    assertEquals(answered._1, 403)
    assert(
      answered._2.contains(s"organization '${id(org)}' refuses leaves that allow changes"),
      answered._2
    )
  }
  Then("the refusal says that the leave was ended by a refusal of leaves that allow changes") {
    () =>
      assert(
        answered._2.contains("the leave was ended by a refusal of leaves that allow changes"),
        answered._2
      )
      // And it is ended, for the reason said, once what ends leaves has looked.
      cp.eventually("the leave is shown as ended") {
        world.advance(java.time.Duration.ofSeconds(10))
        world
          .listed(id("ada"))
          .find(l => l.reference == "meeting-43" && l.ended.exists(_.of.contains("changes")))
      }: Unit
  }
  When("{string} refuses leaves that allow changes for {string}") { (person: String, org: String) =>
    answered = changes(org, admitted = false, id(person))
    assertEquals(answered._1, 403)
  }
  Then("{string} still admits leaves that allow changes") { (org: String) =>
    lastOf(org) match
      case _: OrganizationEvent.ChangeLeavesRefused => fail("a member's refusal was recorded")
      case _                                        => ()
    assert(!refusing(org))
  }
  private def refusing(org: String): Boolean =
    val read = cp.send("GET", s"/organizations/${id(org)}", as = ownerOf(org))
    world.read[OrganizationSummary](read).changesRefused
  Then(
    "when an owner refuses them, the history of {string} shows who refused leaves that allow changes and when"
  ) { (org: String) =>
    assertEquals(changes(org, admitted = false, ownerOf(org))._1, 204)
    lastOf(org) match
      case OrganizationEvent.ChangeLeavesRefused(actor, at) =>
        assertEquals((actor.map(_.subject), at), (Some(ownerOf(org)), Some(now)))
      case other => fail(other.toString)
    assert(refusing(org))
  }
