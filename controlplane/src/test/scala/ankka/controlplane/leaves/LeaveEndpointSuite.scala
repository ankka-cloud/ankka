package ankka.controlplane.leaves

import ankka.controlplane.api.*
import ankka.controlplane.api.Wire.given
import ankka.testkit.LogCapturing
import com.github.plokhotnyuk.jsoniter_scala.core.readFromString

import java.time.Duration
import java.time.temporal.ChronoUnit.SECONDS
import scala.concurrent.duration.DurationInt

/**
 * What a person who enters a code is told, and how often they may (feature 073, FR-005, FR-006).
 */
class LeaveEndpointSuite extends munit.FunSuite with LogCapturing:

  override val munitTimeout = 2.minutes

  private val world = LeavesHarness()
  import world.cp

  override def beforeAll(): Unit =
    cp.start()
    cp.organization("acme", "olga")
    cp.project("meetings", "acme", "olga")
    cp.member("ada", "acme", "olga")
    world.deploy("meetings", "smith", "olga")
    cp.organization("globex", "gil")
    cp.project("elsewhere", "globex", "gil")
    world.deploy("elsewhere", "stranger", "gil")
  override def afterAll(): Unit = cp.stop()

  // Each case begins with a full allowance.
  override def beforeEach(context: BeforeEach): Unit = world.advance(Duration.ofMinutes(2))

  private def asked(project: String = "meetings", service: String = "smith"): String =
    world
      .read[LeaveRequested](
        world.ask(project, service, LeaveTerms(reference = "secret-reference")),
        201
      )
      .code

  test("a code that is not open to a person has one answer, byte for byte, whatever is wrong") {
    val answered = asked()
    assertEquals(world.give("ada", answered)._1, 200)
    val declined = asked()
    assertEquals(world.decline("ada", declined)._1, 204)
    val lapsed = asked()
    world.advance(Duration.ofMinutes(11))
    val codes = Vector(
      "never issued"                           -> "BBBB-BBBB",
      "not a code"                             -> "hello",
      "answered"                               -> answered,
      "declined"                               -> declined,
      "lapsed"                                 -> lapsed,
      "a service of no organization of theirs" -> asked("elsewhere", "stranger")
    )
    for (what, code) <- codes do
      world.advance(Duration.ofSeconds(30))
      Vector(world.shown("ada", code), world.give("ada", code), world.decline("ada", code))
        .foreach { answer =>
          assertEquals(answer, world.shown("ada", "BBBB-BBBB"), what)
          assertEquals(answer._1, 404, what)
          assert(answer._2.contains("no leave request is open to you under that code"), answer._2)
          assert(!answer._2.contains("secret-reference"), answer._2)
        }
  }

  test("a first token waits only while another instance may not have heard of the leave") {
    val given_ = java.time.Instant.parse("2026-12-25T10:00:00Z")
    val two    = Duration.ofSeconds(2)
    def after(millis: Long, within: Duration = two) =
      LeaveEndpoint.unheard(Some(given_), given_.plusMillis(millis), within).toMillis
    assertEquals(after(0), 2000L)
    assertEquals(after(1500), 500L)
    assertEquals(after(2000), 0L)
    assertEquals(after(60000), 0L)
    assertEquals(after(-60000), 2000L, "a clock behind the giver's waits no longer than that")
    assertEquals(after(0, Duration.ZERO), 0L, "one instance knows its own leaves at once")
    assertEquals(LeaveEndpoint.unheard(None, given_, two), Duration.ZERO)
  }

  test("a person enters twenty codes a minute, open or not, and another person's are their own") {
    val open = asked()
    (1 to 20).foreach(n => assertEquals(world.shown("ada", "BBBB-BBBB")._1, 404, s"entry $n"))
    // The open one is slowed as well, so a slowed answer says nothing of the code.
    assertEquals(world.shown("ada", open)._1, 429)
    assertEquals(world.give("ada", open)._1, 429)
    assertEquals(world.shown("olga", open)._1, 200)
    world.advance(Duration.ofMinutes(1))
    assertEquals(world.give("ada", open)._1, 200)
  }

  test("a token under a leave gives, declines, ends and lists none") {
    val token = world.tokenUnder(world.granted("meetings", "smith", "ada", "m"))
    val open  = asked()
    Vector(
      "GET"  -> "/leaves",
      "GET"  -> s"/leaves/answer/$open",
      "POST" -> s"/leaves/answer/$open/give",
      "POST" -> s"/leaves/answer/$open/decline"
    ).foreach((method, path) => assertEquals(world.under(token, method, path)._1, 403, path))
    assertEquals(world.shown("ada", open)._1, 200)
  }

  test("a service asks for thirty leaves a minute, and another's are its own") {
    world.deploy("meetings", "eager", "olga")
    val terms = LeaveTerms(reference = "m")
    (1 to LeaveEndpoint.RequestsAMinute).foreach { n =>
      assertEquals(world.ask("meetings", "eager", terms)._1, 201, s"request $n")
    }
    assertEquals(world.ask("meetings", "eager", terms)._1, 429)
    assertEquals(world.ask("meetings", "smith", terms)._1, 201)
    world.advance(Duration.ofMinutes(1))
    assertEquals(world.ask("meetings", "eager", terms)._1, 201)
  }

  test("nothing a service writes in its request can redraw what the person reads") {
    def refused(terms: LeaveTerms, why: String): Unit =
      val (status, said) = world.ask("meetings", "smith", terms)
      assertEquals(status, 400, said)
      assert(said.contains(why), said)
    def named(ids: String*) = LeaveTerms(reference = "m", organizations = Some(ids.toVector))
    Vector("\u001b[2K", "acme\n", "acme, globex", "", "\u202eemca", "a" * 129).foreach { id =>
      refused(named("acme", id), "an organization is named by its id")
    }
    refused(named((1 to 101).map(n => s"o$n")*), "at most 100 organizations")
    Vector("m\u202e", "m\u2066x", "m\u200b", "m\u2028", "m\u001b[1A").foreach { reference =>
      refused(LeaveTerms(reference = reference), "control character")
    }
    // What a person may well write, and an organization that does not exist, are neither.
    Vector("Rendez-vous à 9 h", "会議 42", "stand-up 🚀").foreach { reference =>
      assertEquals(
        world.ask("meetings", "smith", named("acme", "nobody-s").copy(reference = reference))._1,
        201
      )
    }
  }

  test(
    "a leave that allows changes is refused in the contract's words, whatever is wrong with it"
  ) {
    val core                           = ServiceName("meetings", "core")
    def change(services: ServiceName*) =
      LeaveTerms(allows = "change", reference = "m", services = services.toVector)
    def refused(terms: LeaveTerms, words: String): Unit =
      val (status, said) = world.ask("meetings", "smith", terms)
      assertEquals(status, 400, said)
      assert(said.contains(words), said)
    refused(change(), "a leave that allows changes names the services it allows them at")
    refused(
      change((1 to 11).map(n => ServiceName("meetings", s"core-$n"))*),
      "a leave names at most 10 services"
    )
    refused(
      change(core).copy(organizations = Some(Vector("acme"))),
      "a leave that allows changes states no reach"
    )
    refused(change(core).copy(allows = "read"), "a read-only leave names no service")
    refused(change(core).copy(allows = "write"), "a leave allows 'read' or 'change'")
    // The control plane, and every other workload of the platform's own project.
    Vector("controlplane", "console", "gateway", "operator").foreach { name =>
      refused(change(core, ServiceName("platform", name)), "a leave cannot name the control plane")
    }
    refused(change(ServiceName("a/b", "\u202ecore")), "a service is named by its project's id")
    // Ten are named, and one named twice is one.
    val ten = (1 to 10).map(n => ServiceName("meetings", s"core-$n"))
    assertEquals(world.ask("meetings", "smith", change((ten ++ ten)*))._1, 201)
    val twice = world.read[LeaveRequested](world.ask("meetings", "smith", change(core, core)), 201)
    assertEquals(world.read[LeaveAsked](world.shown("ada", twice.code)).services, Vector(core))
  }

  test("asking for a leave that allows changes tells nobody which services there are") {
    def answer(service: ServiceName) =
      val terms = LeaveTerms(allows = "change", reference = "m", services = Vector(service))
      val (status, said) = world.ask("meetings", "smith", terms)
      val code           = readFromString[LeaveRequested](said).code
      (status, said.replace(code, "CODE"))
    val there = answer(ServiceName("elsewhere", "stranger"))
    assertEquals(there._1, 201)
    assertEquals(there, answer(ServiceName("elsewhere", "ghost")))
    assertEquals(there, answer(ServiceName("nowhere", "ghost")))
  }

  test("a token under each kind of leave lives as long as its kind, and every service reads it") {
    val keys   = world.cp.machineKeys.keys.map(k => k.kid -> k.publicKey).toMap
    val reader =
      ankka.http.PlatformTokens.withKeys(world.cp.machineSettings.issuer, keys, world.clock)
    val core = ServiceName("meetings", "core")
    Vector(
      LeaveTerms(reference = "m")                                             -> 300L,
      LeaveTerms(allows = "change", reference = "m", services = Vector(core)) -> 60L
    ).foreach { (terms, seconds) =>
      val asked = world.read[LeaveRequested](world.ask("meetings", "smith", terms), 201)
      val leave = world.read[LeaveView](world.give("ada", asked.code))
      assertEquals((leave.allows, leave.services), (terms.allows, terms.services))
      val token = world.read[LeaveToken](world.token("meetings", "smith", leave.id))
      assertEquals(token.expiresAt, world.clock.instant().plusSeconds(seconds).truncatedTo(SECONDS))
      val known =
        ankka.http.LeaveTokens(reader).verify(token.token).fold(why => fail(why), identity)
      assertEquals(known.acting.allows, terms.allows)
      assertEquals(known.acting.services.map(s => ServiceName(s.project, s.name)), terms.services)
      assertEquals(known.expiresAt, token.expiresAt)
    }
  }

  test("the installation says what it admits of leaves that allow changes, and for how long") {
    def said =
      val read = world.read[Installation](world.cp.send("GET", "/installation", as = "ada"))
      (read.actingForPeople, read.changingForPeople, read.changeLeaveBound)
    assertEquals(said, (Some("admitted"), Some("admitted"), Some(3600L)))
    val before = world.settings
    try
      world.settings = before.copy(changing = false)
      assertEquals(said, (Some("admitted"), Some("refused"), Some(3600L)))
      world.settings = before.copy(admitted = false)
      assertEquals(said, (Some("refused"), Some("refused"), Some(3600L)))
    finally world.settings = before
  }

  private val coreOf = ServiceName("meetings", "core")

  private def changeLeave(services: ServiceName*): LeaveView =
    val terms = LeaveTerms(allows = "change", reference = "m", services = services.toVector)
    val asked = world.read[LeaveRequested](world.ask("meetings", "smith", terms), 201)
    world.read[LeaveView](world.give("ada", asked.code))

  private def tells(name: String, instance: String, counts: LeaveTotals*): (Int, String) =
    import com.github.plokhotnyuk.jsoniter_scala.core.writeToString
    val report = writeToString(ChangeReport(instance, counts.toVector))
    cp.sendAsService("POST", "/leaves/changes", Some(report), "meetings", name)

  private def total(leave: String, answered: Long, refused: Long = 0): LeaveTotals =
    val at = world.clock.instant().truncatedTo(SECONDS)
    LeaveTotals(leave, answered, refused, at, at)

  private def counts(leave: LeaveView): Vector[(String, Long, Long)] =
    world
      .read[LeaveChangeCounts](
        cp.sendAsService("GET", s"/leaves/${leave.id}/changes", None, "meetings", "smith")
      )
      .services
      .map(s => (s.name, s.answered, s.refused))

  test("a service's report counts only under leaves that name it, and says nothing of the others") {
    val both  = changeLeave(coreOf, ServiceName("meetings", "orders"))
    val other = changeLeave(ServiceName("meetings", "orders"))
    val reads = world.granted("meetings", "smith", "ada", "m")
    val sent  =
      Vector(total(both.id, 3, 1), total(other.id, 5), total(reads.id, 7), total("0" * 64, 9))
    assertEquals(tells("core", "a", sent*), (204, ""))
    assertEquals(tells("core", "a", total("0" * 64, 9)), (204, ""))
    assertEquals(counts(both), Vector(("core", 3L, 1L), ("orders", 0L, 0L)))
    assertEquals(counts(other), Vector(("orders", 0L, 0L)))
    // Another instance adds to it, and the same one told again does not.
    assertEquals(tells("core", "b", total(both.id, 2))._1, 204)
    assertEquals(tells("core", "b", total(both.id, 2))._1, 204)
    assertEquals(counts(both).head, ("core", 5L, 1L))
    // A read-only leave has none, as a leave that never existed.
    val none = cp.send("GET", s"/leaves/${"0" * 64}/changes", as = "ada")
    assertEquals(none._1, 404)
    assertEquals(cp.send("GET", s"/leaves/${reads.id}/changes", as = "ada"), none)
  }

  test("what was changed under a leave may be told for ten minutes after it ended") {
    val leave = changeLeave(coreOf)
    assertEquals(world.end("ada", leave.id)._1, 204)
    world.advance(Duration.ofMinutes(9))
    assertEquals(tells("core", "a", total(leave.id, 2))._1, 204)
    assertEquals(counts(leave), Vector(("core", 2L, 0L)))
    world.advance(Duration.ofMinutes(2))
    assertEquals(tells("core", "a", total(leave.id, 4))._1, 204)
    assertEquals(counts(leave), Vector(("core", 2L, 0L)))
  }

  test("one service's reports are written one at a time, and hold up no other's") {
    import ankka.runtime.{AnkkaExecutors, Database, SqlFragment}
    import scala.concurrent.{Await, ExecutionContext, Future, Promise}
    given ExecutionContext = AnkkaExecutors.virtual
    val leave              = changeLeave(coreOf, ServiceName("meetings", "orders"))
    assertEquals(tells("core", "a", total(leave.id, 1))._1, 204)
    val locked  = Promise[Unit]()
    val release = Promise[Unit]()
    // Whatever writes this service's row waits until it is let go.
    val holding = Database()(using cp.system).inTransaction { tx =>
      val taken = tx.execute(
        SqlFragment.raw(s"SELECT 1 FROM leave_changes WHERE leave_id = '${leave.id}' FOR UPDATE")
      )
      locked.completeWith(taken.map(_ => ()))
      taken.flatMap(_ => release.future)
    }
    try
      Await.result(locked.future, 10.seconds)
      val both = Vector.fill(2)(Future(tells("core", "a", total(leave.id, 2))))
      assertEquals(tells("orders", "a", total(leave.id, 4))._1, 204)
      val refused = Await.result(Future.firstCompletedOf(both), 20.seconds)
      assertEquals(refused._1, 503)
      assert(refused._2.contains("is still being written"), refused._2)
      release.success(())
      Await.result(Future.sequence(both), 20.seconds): Unit
    finally
      release.trySuccess(()): Unit
      Await.result(holding, 10.seconds)
    // The one told to come back sends its totals again, and they count once.
    assertEquals(tells("core", "a", total(leave.id, 2))._1, 204)
    assertEquals(counts(leave), Vector(("core", 2L, 0L), ("orders", 4L, 0L)))
  }

  test("only a service reports, within the bounds of a report") {
    val leave = changeLeave(coreOf)
    val body  = Some("""{"instance":"a","counts":[]}""")
    assert(Set(401, 403)(cp.send("POST", "/leaves/changes", body, as = "ada")._1))
    assertEquals(tells("core", "", total(leave.id, 1))._1, 400)
    assertEquals(tells("core", "a", total(leave.id, -1))._1, 400)
    assertEquals(tells("core", "a", Vector.fill(1001)(total(leave.id, 1))*)._1, 400)
    assertEquals(tells("core", "a", Vector.fill(1000)(total(leave.id, 1))*)._1, 204)
    assertEquals(counts(leave), Vector(("core", 1L, 0L)))
  }

  test("a service reports six hundred times a minute, apart from the leaves it asks for") {
    val sent = (1 to LeaveEndpoint.ReportsAMinute).map(_ => tells("busy", "a")._1).toSet
    assertEquals(sent, Set(204))
    assertEquals(tells("busy", "a")._1, 429)
    assertEquals(tells("core", "a")._1, 204)
    world.deploy("meetings", "busy", "olga")
    assertEquals(world.ask("meetings", "busy", LeaveTerms(reference = "m"))._1, 201)
    world.advance(Duration.ofMinutes(1))
    assertEquals(tells("busy", "a")._1, 204)
  }
