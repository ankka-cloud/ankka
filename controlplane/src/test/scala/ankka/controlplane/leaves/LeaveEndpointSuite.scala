package ankka.controlplane.leaves

import ankka.controlplane.api.*
import ankka.controlplane.api.Wire.given
import ankka.testkit.LogCapturing

import java.time.Duration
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
