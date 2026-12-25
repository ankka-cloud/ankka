package ankka.controlplane.leaves

import ankka.runtime.leaves.LeaveCodes
import ankka.controlplane.api.*
import ankka.controlplane.api.Wire.given
import com.github.plokhotnyuk.jsoniter_scala.core.readFromString

import java.time.Duration

/** `features/leaves/giving.feature`, over the control plane in this JVM (`LeavesHarness`). */
class LeaveGivingFeatures extends LeaveSteps("../features/leaves/giving.feature"):

  override protected lazy val ranElsewhere: Map[String, String] = Map(
    "a person who is not signed in signs in before they are shown what is asked" ->
      "console/e2e/tests/leaves.spec.ts",
    "guessing codes is slowed for each client address" -> "LeavesClusterFeatures"
  )

  private var openUntil = java.time.Instant.EPOCH

  When("{string} asks for a read-only leave with the reference {string}") {
    (name: String, reference: String) => askAs(name, terms(reference))
  }
  When("{string} asks for a leave that allows changes") { (name: String) =>
    askAs(name, terms("meeting-42").copy(allows = "change"))
  }
  When("{string} asks for a read-only leave that lasts {string} hours") {
    (name: String, hours: String) =>
      askAs(name, terms("meeting-42").copy(lasts = Some(hours.toLong * 3600)))
  }
  Given("{string} has asked for a read-only leave and stated no length") { (name: String) =>
    asked(name, terms("meeting-42"))
  }
  Given("the installation's bound on a leave is {string} hours") { (hours: String) =>
    world.settings = world.settings.copy(bound = Duration.ofHours(hours.toLong))
  }
  Given("the installation has no console") { () =>
    world.settings = world.settings.copy(consoleUrl = None)
  }
  Given("the installation names {string} of {string} as the installation's own service") {
    (name: String, project: String) =>
      world.settings = world.settings.copy(ownServices = Set(ServiceName(id(project), name)))
  }

  Then("{string} is given an address and a code for the person") { (_: String) =>
    assertEquals(answered._1, 201, answered._2)
    val asked = readFromString[LeaveRequested](answered._2)
    assert(LeaveCodes.leaveOf(asked.code).isDefined, asked.code)
    assertEquals(
      asked.address,
      Some(s"${LeavesHarness.Console}/leaves/answer?code=${asked.code}")
    )
  }
  Then("{string} is given a code for the person and no address") { (_: String) =>
    assertEquals(answered._1, 201, answered._2)
    val asked = readFromString[LeaveRequested](answered._2)
    assert(LeaveCodes.leaveOf(asked.code).isDefined, asked.code)
    assertEquals(asked.address, None)
  }
  Then("{string} is told until when the leave request stays open") { (_: String) =>
    openUntil = readFromString[LeaveRequested](answered._2).openUntil
    assertEquals(openUntil, now.plus(Leave.OpenFor))
  }

  When("{string}, who is signed in, opens the address of the leave request")((person: String) =>
    openAddress(person)
  )
  When("{string} opens the address of the leave request")((person: String) => openAddress(person))
  Then("{string} is shown the service {string} of the project {string}") {
    (_: String, name: String, project: String) =>
      val shown = world.read[LeaveAsked](answered)
      assertEquals(
        (shown.service, shown.project, shown.organization),
        (name, id(project), id("acme"))
      )
  }
  Then(
    "{string} is shown that the leave is read only, reaches the organization {string}, is for {string}, and until when it lasts"
  ) { (_: String, org: String, reference: String) =>
    val shown = world.read[LeaveAsked](answered)
    assertEquals(
      (shown.allows, shown.organizations, shown.reference, shown.until),
      ("read", Some(Vector(id(org))), reference, now.plus(world.settings.bound))
    )
  }
  Then("{string} is told the leave request is not open to them and is shown nothing of it") {
    (person: String) => sameAsNeverIssued(person)
  }

  Given("{string} is a member of {string} limited to the project {string}") {
    (person: String, org: String, of: String) =>
      project(of, org)
      member(person, org)
      val limited = cp.send(
        "PUT",
        s"/organizations/${id(org)}/members/${id(person)}/projects",
        Some(s"""{"projects":["${id(of)}"]}"""),
        as = ownerOf(org)
      )
      assertEquals(limited._1, 204, limited._2)
  }

  When("{string} gives the leave")((person: String) => give(person))
  Given("{string} has given the leave")((person: String) => gives(person))
  When("{string} declines the leave")((person: String) =>
    answered = world.decline(id(person), code)
  )
  Given("{string} has declined the leave") { (person: String) =>
    assertEquals(world.decline(id(person), code)._1, 204)
  }
  When("{string} minutes have passed and nobody has answered the leave request") {
    (minutes: String) => world.advance(Duration.ofMinutes(minutes.toLong))
  }

  Then("{string} learns that the leave was given by {string}, and its bound") {
    (name: String, person: String) =>
      assertEquals(answered._1, 200, answered._2)
      val known = outcome(name)
      assertEquals(known.state, LeaveRequestState.Given)
      assertEquals(known.person.map(_.subject), Some(id(person)))
      assertEquals(known.leave, Some(leaveOf(person).id))
      assertEquals(known.bound, Some(now.plus(world.settings.bound)))
  }
  Then("{string} has given {string} a leave with the reference {string}") {
    (person: String, name: String, reference: String) =>
      cp.eventually("the leave is listed") {
        world.listed(id(person)).find(l => l.service.name == name && l.reference == reference)
      }: Unit
  }
  Then("{string} learns that the leave request was declined") { (name: String) =>
    assertEquals(outcome(name), LeaveOutcome(LeaveRequestState.Declined))
  }
  Then("{string} learns that the leave request lapsed") { (name: String) =>
    assertEquals(outcome(name), LeaveOutcome(LeaveRequestState.Lapsed))
    // And the timer records it, though nobody asked again: read as the leave holds it.
    val leave = LeaveCodes.leaveOf(code).get
    cp.eventually("the lapse is recorded") {
      val held = cp.components
        .forEventSourcedEntity(ankka.core.EntityId(leave))
        .call(LeaveEntity.get)
        .invoke()
      Option.when(held.state.contains(LeaveState.Lapsed))(())
    }
  }
  Then("a person who opens the address of the leave request is told it is no longer open") { () =>
    openAddress("ada")
    sameAsNeverIssued("ada")
  }

  Given("an owner of the organization {string} has invited {string} into {string} as a member") {
    (org: String, _: String, _: String) =>
      organization(org)
      val sent = cp.send(
        "POST",
        s"/organizations/${id(org)}/members",
        Some(s"""{"email":"${id("ada")}@example.test"}"""),
        as = ownerOf(org)
      )
      assertEquals(sent._1, 204, sent._2)
      remember("acme", members("acme"))
      // Listed, so a claim made from the listing would find it.
      cp.eventually("the invitation is listed") {
        Option.when(members(org).contains(s"${id("ada")}@example.test"))(())
      }
  }
  When("{string}, whose verified email is {string}, gives the leave") {
    (person: String, _: String) => give(person)
  }
  Then("the members of {string} show the invitation for {string} as pending") {
    (org: String, _: String) =>
      assertEquals(answered._1, 200, answered._2)
      val shown = members(org)
      assert(shown.contains(s""""email":"${id("ada")}@example.test""""), shown)
      assert(!shown.contains(s""""subject":"${id("ada")}""""), shown)
  }
  Then("the members of {string} are unchanged") { (org: String) =>
    assertEquals(members(org), remembered(org))
  }

  Then("the refusal names the bound of {string} hours") { (hours: String) =>
    assertEquals(answered._1, 400)
    assert(answered._2.contains(s"a leave lasts at most ${hours}h"), answered._2)
  }
  Then("the leave ends by itself {string} hours after it was given") { (hours: String) =>
    val leave = theLeave
    assertEquals(leave.bound, leave.givenAt.plus(Duration.ofHours(hours.toLong)))
    world.tokenUnder(leave): Unit
    world.clock.set(leave.bound)
    assertEquals(world.token(leave.service.project, leave.service.name, leave.id)._1, 409)
  }
  Then("the refusal says that only a read-only leave can be asked for") { () =>
    assertEquals(answered._1, 400)
    assert(answered._2.contains("only a read-only leave can be asked for"), answered._2)
  }
  Then("the refusal says that {string} does not declare that it acts for people") {
    (name: String) =>
      assertEquals(answered._1, 403)
      assert(
        answered._2.contains(s"service '$name' does not declare that it acts for people"),
        answered._2
      )
  }

  When("a machine with a deploy token of {string} gives the leave") { (org: String) =>
    val secret = cp.deployToken(id(org), ownerOf(org))
    answered = cp.send("POST", s"/leaves/answer/$code/give", as = secret)
  }
  When("a registered machine of {string} gives the leave") { (org: String) =>
    val machine = readFromString[MachineRegistered](
      cp.send(
        "POST",
        s"/organizations/${id(org)}/machines",
        Some("""{"name":"network"}"""),
        as = ownerOf(org)
      )._2
    )
    def form(text: String) = java.net.URLEncoder.encode(text, "UTF-8")
    val (_, body, _)       = cp.raw(
      "POST",
      "/oauth/token",
      Some(
        s"grant_type=client_credentials&client_id=${form(machine.clientId)}" +
          s"&client_secret=${form(machine.clientSecret)}"
      )
    )
    val bearer = body.split("\"access_token\":\"")(1).takeWhile(_ != '"')
    // Through the gateway, which is where a machine's token makes a caller of it.
    answered = cp.request(
      "POST",
      s"/leaves/answer/$code/give",
      None,
      Some(bearer),
      Some(cp.callerHeader(ankka.http.Caller.Gateway))
    )
  }
  Then("the leave is not given") { () =>
    assert(Set(401, 403)(answered._1), answered.toString)
  }
  Then("the leave request is still open") { () =>
    assertEquals(outcome("smith").state, LeaveRequestState.Open)
  }

  Given("{string} has been shown the address {string} answers at and the code") {
    (_: String, _: String) => assert(address.isDefined && code.nonEmpty)
  }
  When(
    "{string} opens that address in a browser on another machine, enters the code and gives the leave"
  ) { (person: String) =>
    // The person's own sign-in and the code are all that is sent: nothing of where it was shown.
    answerToCode(person, code.toLowerCase.replace("-", "%20"))
    assertEquals(answered._1, 200, answered._2)
    give(person)
  }
  When("{string} enters the code again")((person: String) => answerToCode(person, code))
  When("{string}, who is signed in, enters the code") { (person: String) =>
    member(person, "acme")
    answerToCode(person, code)
  }
  Then("{string} is given the same answer as for a code that was never issued") { (person: String) =>
    sameAsNeverIssued(person)
  }

  // ── the command line ──────────────────────────────────────────────────────

  private var printed = ""

  Given("{string} is signed in on the command line")((person: String) =>
    remember("token", cp.tokenOf(id(person)))
  )
  When("{string} gives the leave from the command line with the code") { (person: String) =>
    val refused = cli("n\n", "leaves", "give", code)
    assertEquals(refused._1, 0, refused._2)
    assert(refused._2.contains("no leave was given"), refused._2)
    assertEquals(outcome("smith").state, LeaveRequestState.Open)
    val (exit, out) = cli("y\n", "leaves", "give", code.toLowerCase)
    assertEquals(exit, 0, out)
    printed = out
    leaves :+= person -> cp.eventually("the leave is listed")(world.listed(id(person)).headOption)
    answered = (200, out)
  }
  Then("{string} is shown what is asked before she confirms") { (_: String) =>
    val question = printed.indexOf("Give this leave? [y/N]")
    assert(question > 0, printed)
    Vector("'smith'", s"'${id("meetings")}'", s"'${id("acme")}'", "reading only", "meeting-42")
      .foreach(said => assert(printed.indexOf(said) >= 0 && printed.indexOf(said) < question, said))
    assert(printed.contains(leaveOf("ada").id), printed)
  }

  /** The real command line against this control plane, with a config file of its own. */
  private def cli(typed: String, args: String*): (Int, String) =
    val config   = java.nio.file.Files.createTempFile("ankka-cli-leaves", ".json")
    val previous = sys.props.get("ankka.config")
    java.nio.file.Files.writeString(config, "{}"): Unit
    sys.props("ankka.config") = config.toString
    val both   = java.io.ByteArrayOutputStream()
    val stream = java.io.PrintStream(both, true, "UTF-8")
    try
      val exit = Console.withIn(java.io.StringReader(typed))(
        ankka.cli.Main.run(
          args ++ Seq("--url", cp.url, "--token", remembered("token")),
          stream,
          stream,
          env = Map("CI" -> "true")
        )
      )
      (exit, both.toString("UTF-8"))
    finally
      previous.fold(sys.props.remove("ankka.config"): Unit)(p => sys.props("ankka.config") = p)
      java.nio.file.Files.deleteIfExists(config): Unit

  private def members(org: String): String =
    cp.send("GET", s"/organizations/${id(org)}/members", as = ownerOf(org))._2

  test("a person entering codes without end is told to wait, and another is answered") {
    val statuses =
      (1 to LeaveEndpoint.AnswersAMinute + 1).map(_ => world.shown("guesser", "BBBB-BBBB")._1)
    assertEquals(statuses.distinct.toVector, Vector(404, 429))
    assertEquals(statuses.count(_ == 429), 1)
    assertEquals(world.shown("another", "BBBB-BBBB")._1, 404)
  }
