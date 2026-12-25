package ankka.controlplane.leaves

import ankka.controlplane.api.*
import ankka.controlplane.api.Wire.given
import ankka.testkit.{GherkinSuite, LogCapturing}
import com.github.plokhotnyuk.jsoniter_scala.core.{readFromString, writeToString}

import java.time.{Duration, Instant}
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
  Given("{string} declares that it acts for people")((name: String) =>
    service(name, projectOf(name), acts = true)
  )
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
  protected def ends(who: String): Unit =
    val leave = theLeave
    val sent  =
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

  protected def now: Instant = world.clock.instant()

  protected def json(terms: LeaveTerms): String = writeToString(terms)
