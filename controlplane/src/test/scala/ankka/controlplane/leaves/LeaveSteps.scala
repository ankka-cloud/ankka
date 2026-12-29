package ankka.controlplane.leaves

import ankka.controlplane.api.*
import ankka.controlplane.api.Wire.given
import ankka.runtime.leaves.LeaveCodes
import ankka.testkit.{GherkinSuite, LogCapturing}
import com.fasterxml.jackson.databind.{JsonNode, ObjectMapper}
import com.github.plokhotnyuk.jsoniter_scala.core.{readFromString, writeToString}

import java.time.{Duration, Instant}
import java.util.Base64
import scala.concurrent.duration.DurationInt

/**
 * What the features about leaves share: the world their backgrounds describe, asking and giving,
 * and what a service or a person is then told. Every scenario has organizations, projects and
 * people of its own, whose ids are the feature's with the scenario's number, so none sees what
 * another left.
 */
abstract class LeaveSteps(feature: String) extends GherkinSuite(feature) with LogCapturing:

  override val munitTimeout = 3.minutes

  protected val world = LeavesHarness(harnessTopology)
  protected def cp    = world.cp

  /** Called while this class is built: a subclass gives a `lazy val` or a new one. */
  protected def harnessTopology: Option[ankka.controlplane.deploy.TopologyReader] = None

  private var started = false
  private var number  = 0

  private var organizations             = Map.empty[String, String] // name -> owner
  private var projects                  = Map.empty[String, String] // name -> organization
  protected var services                = Map.empty[String, String] // name -> project
  protected var answered: (Int, String) = (0, "")
  protected var code: String            = ""
  protected var address: Option[String] = None
  protected var leaves: Vector[(String, LeaveView)] = Vector.empty // person -> leave
  protected var token: String                       = ""
  private var before                                = Map.empty[String, String]

  override def beforeAll(): Unit =
    cp.start()
    started = true

  override def afterAll(): Unit = if started then cp.stop()

  override def beforeEach(context: BeforeEach): Unit =
    number += 1
    organizations = Map.empty
    projects = Map.empty
    services = Map.empty
    answered = (0, "")
    code = ""
    address = None
    leaves = Vector.empty
    token = ""
    before = Map.empty
    world.settings = LeavesHarness.withConsole
    // The limits a person and a leave are held to start afresh.
    world.advance(Duration.ofMinutes(2))

  // ── names ─────────────────────────────────────────────────────────────────

  /** A name of the feature, as this scenario's own id. */
  protected def id(name: String): String = s"$name-$number"

  protected def ownerOf(organization: String): String =
    organizations.getOrElse(organization, fail(s"no organization '$organization'"))

  protected def organizationOfProject(project: String): String =
    projects.getOrElse(project, fail(s"no project '$project'"))

  protected def projectOf(service: String): String =
    services.getOrElse(service, fail(s"no service '$service'"))

  protected def ownerOfService(service: String): String =
    ownerOf(organizationOfProject(projectOf(service)))

  protected def organization(name: String, ownedBy: Option[String] = None): Unit =
    if !organizations.contains(name) then
      val owner = id(ownedBy.getOrElse(s"owner-of-$name"))
      cp.organization(id(name), owner)
      organizations += name -> owner

  protected def project(name: String, of: String): Unit =
    organization(of)
    if !projects.contains(name) then
      cp.project(id(name), id(of), ownerOf(of))
      projects += name -> of

  protected def service(name: String, project: String, acts: Boolean): Unit =
    services += name -> project
    world.deploy(id(project), name, ownerOf(organizationOfProject(project)), acts)

  protected def member(person: String, of: String, role: String = "member"): Unit =
    organization(of)
    cp.member(id(person), id(of), ownerOf(of), role)

  protected def leaveOf(person: String): LeaveView =
    leaves.reverseIterator
      .collectFirst { case (`person`, leave) => leave }
      .getOrElse(fail(s"$person gave no leave"))

  protected def theLeave: LeaveView =
    leaves.lastOption.map(_._2).getOrElse(fail("no leave was given"))

  protected def leaveFor(reference: String): LeaveView =
    leaves
      .map(_._2)
      .find(_.reference == reference)
      .getOrElse(fail(s"no leave was given with the reference $reference"))

  // ── asking ────────────────────────────────────────────────────────────────

  protected def askAs(service: String, terms: LeaveTerms): Unit =
    answered = world.ask(id(projectOf(service)), service, terms)
    if answered._1 == 201 then
      val asked = readFromString[LeaveRequested](answered._2)
      code = asked.code
      address = asked.address

  protected def asked(service: String, terms: LeaveTerms): Unit =
    askAs(service, terms)
    assertEquals(answered._1, 201, answered._2)

  protected def terms(reference: String, organizations: String*): LeaveTerms =
    LeaveTerms(
      reference = reference,
      organizations = Option.when(organizations.nonEmpty)(organizations.toVector.map(id))
    )

  protected def give(person: String): Unit =
    answered = world.give(id(person), code)
    if answered._1 == 200 then leaves :+= person -> readFromString[LeaveView](answered._2)

  protected def gives(person: String): Unit =
    give(person)
    assertEquals(answered._1, 200, answered._2)

  protected def granted(
      service: String,
      person: String,
      reference: String,
      organizations: String*
  ): Unit =
    asked(service, terms(reference, organizations*))
    gives(person)

  protected def outcome(service: String): LeaveOutcome =
    world.read[LeaveOutcome](world.outcome(id(projectOf(service)), service, code))

  protected def takeToken(leave: LeaveView): Unit = token = world.tokenUnder(leave)

  /** The code in the address the service was given, as opening it in a browser would use it. */
  private def codeInAddress: String =
    address match
      case Some(url) if url.startsWith(s"${LeavesHarness.Console}/leaves/answer?code=") =>
        url.substring(url.indexOf('=') + 1)
      case other => fail(s"no address of a leave request: $other")

  private val neverIssued = "BBBB-BBBB"

  // ═══ the world ════════════════════════════════════════════════════════════

  Given(
    "an organization {string} with the project {string}, in which the service {string} is deployed"
  ) { (org: String, proj: String, name: String) =>
    project(proj, org)
    service(name, proj, acts = false)
  }
  Given("an organization {string} with the project(s) {string}")((org: String, proj: String) =>
    project(proj, org)
  )
  Given("an organization {string} with the projects {string} and {string}") {
    (org: String, one: String, two: String) =>
      project(one, org)
      project(two, org)
  }
  Given("{string} declares that it acts for people") { (name: String) =>
    service(name, projectOf(name), acts = true)
    // It was deployed without: what is heard of that later ends the leaves given up to that moment,
    // and by a clock that stands still one given from here on would be among them.
    world.advance(Duration.ofSeconds(1))
  }
  Given("a deployed service {string} in {string} that declares that it acts for people") {
    (name: String, proj: String) => service(name, proj, acts = true)
  }
  Given("a deployed service {string} in {string} that does not declare that it acts for people") {
    (name: String, proj: String) => service(name, proj, acts = false)
  }
  Given("{string} is a member of {string}")((person: String, org: String) => member(person, org))
  Given("{string} is a member of {string} and of {string}, and not of {string}") {
    (person: String, one: String, two: String, not: String) =>
      member(person, one)
      member(person, two)
      organization(not)
  }
  Given("{string} is signed in and is not a member of {string}") { (person: String, org: String) =>
    assertEquals(cp.send("GET", s"/organizations/${id(org)}", as = id(person))._1, 404)
  }
  Given("{string} is a platform administrator and a member of {string} only") {
    (person: String, org: String) =>
      cp.administrator(id(person))
      // Seated as anyone is: an administrator reads an organization without being its member, so
      // the invitation is claimed by listing rather than by the first read.
      val owner = ownerOf(org)
      val mail  = s"${id(person)}@example.test"
      val sent  = cp.send(
        "POST",
        s"/organizations/${id(org)}/members",
        Some(s"""{"email":"$mail","role":"member"}"""),
        as = owner
      )
      assertEquals(sent._1, 204, sent._2)
      cp.eventually(s"$person claims") {
        cp.send("GET", "/organizations", as = id(person)): Unit
        val (_, members) = cp.send("GET", s"/organizations/${id(org)}/members", as = owner)
        Option.when(members.contains(s""""subject":"${id(person)}""""))(())
      }
  }

  // ═══ asking and answering ═════════════════════════════════════════════════

  Given("{string} has asked for a read-only leave with the reference {string}") {
    (name: String, reference: String) => asked(name, terms(reference))
  }
  Given(
    "{string} has asked for a read-only leave with the reference {string} that reaches the organization {string}"
  )((name: String, reference: String, org: String) => asked(name, terms(reference, org)))
  Given("{string} has given {string} a read-only leave with the reference {string}") {
    (person: String, name: String, reference: String) => granted(name, person, reference)
  }
  Given(
    "{string} has given {string} a read-only leave with the reference {string} that reaches all her/their organizations"
  )((person: String, name: String, reference: String) => granted(name, person, reference))
  Given(
    "{string} has given {string} a read-only leave with the reference {string} that reaches the organization {string}"
  )((person: String, name: String, reference: String, org: String) =>
    granted(name, person, reference, org)
  )
  Given("{string} has given {string} no leave") { (person: String, name: String) =>
    assertEquals(
      world.listed(id(person)).filter(_.service == ServiceName(id(projectOf(name)), name)),
      Vector.empty
    )
  }
  Given("{string} has taken a token under the leave")((_: String) => takeToken(theLeave))
  When("{string} takes a token under the leave")((_: String) => takeToken(theLeave))

  Given("{string} is a member of {string} and not of {string}") {
    (person: String, one: String, not: String) =>
      member(person, one)
      organization(not)
  }
  Given("{string} is an owner of {string}")((person: String, org: String) =>
    member(person, org, "owner")
  )
  Given("{string} has ended the leave")((who: String) => ends(who))

  /** The leave ended by the service it was given to, or by the person who gave it. */
  protected def ends(who: String): Unit = endsOne(who, theLeave)

  protected def endsOne(who: String, leave: LeaveView): Unit =
    val sent =
      if services.contains(who) then world.endAsService(id(projectOf(who)), who, leave.id)
      else world.end(id(who), leave.id)
    assertEquals(sent._1, 204, sent._2)

  // ═══ what is answered ═════════════════════════════════════════════════════

  Then("{string} is refused") { (_: String) =>
    assert(answered._1 >= 400 && answered._1 < 500, answered.toString)
  }
  Then("no token is issued")(() => assert(!answered._2.contains("\"token\""), answered.toString))
  Then("the refusal says that the leave is read only") { () =>
    assertEquals(answered._1, 403)
    assert(answered._2.contains("the leave is read only"), answered._2)
  }

  When("{string} minutes have passed since the token was issued") { (minutes: String) =>
    world.advance(Duration.ofMinutes(minutes.toLong))
  }
  Then("a request to the control plane with the token is challenged") { () =>
    val (status, _, headers) =
      cp.raw("GET", "/projects", None, headers = Map("Authorization" -> s"Bearer $token"))
    assertEquals(status, 401)
    assert(headers("www-authenticate").contains("""error="invalid_token""""), headers.toString)
  }

  // ── what giving.feature and using.feature say ─────────────────────────────

  protected def openAddress(person: String): Unit =
    answered = world.shown(id(person), codeInAddress)

  protected def answerToCode(person: String, entered: String): Unit =
    answered = world.shown(id(person), entered)

  protected def sameAsNeverIssued(person: String): Unit =
    assertEquals(answered, world.shown(id(person), neverIssued))
    assertEquals(answered._1, 404)

  protected def remember(what: String, value: String): Unit = before += what -> value
  protected def remembered(what: String): String            =
    before.getOrElse(what, fail(s"nothing was remembered of $what"))

  /** What was journalled of one entity, oldest first, as an auditor of the journal reads it. */
  protected def journal(component: String, entity: String): Vector[ankka.runtime.JournalRecord] =
    import org.apache.pekko.persistence.query.PersistenceQuery
    import org.apache.pekko.persistence.r2dbc.query.scaladsl.R2dbcReadJournal
    given org.apache.pekko.actor.typed.ActorSystem[?] = cp.system
    scala.concurrent.Await
      .result(
        PersistenceQuery(cp.system)
          .readJournalFor[R2dbcReadJournal](R2dbcReadJournal.Identifier)
          .currentEventsByPersistenceId(s"$component|$entity", 0L, Long.MaxValue)
          .runWith(org.apache.pekko.stream.scaladsl.Sink.seq),
        30.seconds
      )
      .map(_.event)
      .collect { case record: ankka.runtime.JournalRecord => record }
      .toVector

  // ═══ what more than one of the features says ══════════════════════════════

  private var openUntil = Instant.EPOCH

  Then("{string} is given an address and a code for the person") { (_: String) =>
    assertEquals(answered._1, 201, answered._2)
    val asked = readFromString[LeaveRequested](answered._2)
    assert(LeaveCodes.leaveOf(asked.code).isDefined, asked.code)
    assertEquals(
      asked.address,
      Some(s"${LeavesHarness.Console}/leaves/answer?code=${asked.code}")
    )
  }
  Then("{string} is told until when the leave request stays open") { (_: String) =>
    openUntil = readFromString[LeaveRequested](answered._2).openUntil
    assertEquals(openUntil, now.plus(Leave.OpenFor))
  }

  When("{string} gives the leave")((person: String) => give(person))
  Then("{string} learns that the leave was given by {string}, and its bound") {
    (name: String, person: String) =>
      assertEquals(answered._1, 200, answered._2)
      val known = outcome(name)
      assertEquals(known.state, LeaveRequestState.Given)
      assertEquals(known.person.map(_.subject), Some(id(person)))
      assertEquals(known.leave, Some(leaveOf(person).id))
      assertEquals(known.bound, Some(leaveOf(person).bound))
  }

  protected def claims: JsonNode =
    new ObjectMapper().readTree(Base64.getUrlDecoder.decode(token.split('.')(1)))

  protected def readUnder(path: String): Unit =
    if token.isEmpty then takeToken(theLeave)
    answered = world.under(token, "GET", path)

  Then("the subject of the token is {string}") { (person: String) =>
    assertEquals(claims.get("sub").asText, id(person))
  }
  Then("the token names {string} of {string} as the acting service") {
    (name: String, project: String) =>
      assertEquals(claims.get("act").get("sub").asText, s"service:${id(project)}/$name")
  }
  When("{string} lists the projects with a token under the leave with the reference {string}") {
    (_: String, reference: String) =>
      takeToken(leaveFor(reference))
      listing("/projects", "meetings")
  }

  /** A listing follows what was made; it is read again until it shows what it surely should. */
  protected def listing(path: String, sure: String): Unit =
    cp.eventually(s"$sure is listed") {
      readUnder(path)
      Option.when(answered._2.contains(s""""id":"${id(sure)}""""))(())
    }

  protected def isShown(name: String): Boolean = answered._2.contains(s""""id":"${id(name)}"""")

  Then("{string} is shown the projects {string}, {string} and {string}") {
    (_: String, a: String, b: String, c: String) =>
      cp.eventually("all three are listed") {
        readUnder("/projects")
        Option.when(Vector(a, b, c).forall(isShown))(())
      }
  }
  Then("{string} is shown the projects {string} and {string}") { (_: String, a: String, b: String) =>
    cp.eventually("both are listed") {
      readUnder("/projects")
      Option.when(Vector(a, b).forall(isShown))(())
    }
  }

  // ═══ a leave that allows changes (feature 074) ════════════════════════════

  /** Terms that allow changes at each `<service> -> <project>` of the feature. */
  protected def changing(reference: String, at: (String, String)*): LeaveTerms =
    LeaveTerms(
      allows = LeaveTerms.Change,
      reference = reference,
      services = at.toVector.map((name, project) => ServiceName(id(project), name))
    )

  When(
    "{string} asks for a leave that allows changes at {string} of {string} with the reference {string}"
  ) { (name: String, at: String, project: String, reference: String) =>
    askAs(name, changing(reference, at -> project))
  }
  Given(
    "{string} has asked for a leave that allows changes at {string} of {string} with the reference {string}"
  ) { (name: String, at: String, project: String, reference: String) =>
    asked(name, changing(reference, at -> project))
  }
  Given(
    "{string} has given {string} a leave that allows changes at {string} of {string} with the reference {string}"
  ) { (person: String, name: String, at: String, project: String, reference: String) =>
    asked(name, changing(reference, at -> project))
    gives(person)
  }
  Then("the leave ends by itself {string} hour(s) after it was given") { (hours: String) =>
    val leave = theLeave
    assertEquals(leave.bound, leave.givenAt.plus(Duration.ofHours(hours.toLong)))
    world.tokenUnder(leave): Unit
    world.clock.set(leave.bound)
    assertEquals(world.token(leave.service.project, leave.service.name, leave.id)._1, 409)
  }
  Then("{string} is refused a token under the leave with the reference {string}") {
    (name: String, reference: String) => refusedToken(name, reference)
  }
  Then("{string} is refused a new token under the leave with the reference {string}") {
    (name: String, reference: String) => refusedToken(name, reference)
  }
  private def refusedToken(name: String, reference: String): Unit =
    answered = world.token(id(projectOf(name)), name, leaveFor(reference).id)
    assertEquals(answered._1, 409, answered._2)

  /** The person's listing, once it says so of the leave with that reference. */
  protected def isListed(person: String, reference: String)(as: LeaveView => Boolean): LeaveView =
    val leave = leaveFor(reference).id
    cp.eventually(s"$person is shown the leave so") {
      world.listed(id(person)).find(l => l.id == leave && as(l))
    }

  Then("{string} learns that the leave allows changes at {string} of {string}") {
    (name: String, at: String, project: String) =>
      val known = outcome(name)
      assertEquals(known.allows, Some(LeaveTerms.Change))
      assertEquals(known.services, Vector(ServiceName(id(project), at)))
  }

  protected def now: Instant = world.clock.instant()

  protected def json(terms: LeaveTerms): String = writeToString(terms)
