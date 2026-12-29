package ankka.controlplane.leaves

import ankka.controlplane.api.*
import ankka.controlplane.api.Wire.given
import ankka.testkit.LogCapturing

import scala.concurrent.duration.DurationInt

/**
 * What ends a leave nobody ended (feature 073): its service going, or no longer declaring that it
 * acts for people, and the installation coming to refuse it.
 */
class LeaveLifecycleSuite extends munit.FunSuite with LogCapturing:

  override val munitTimeout = 3.minutes

  private val world = LeavesHarness()
  import world.cp

  override def beforeAll(): Unit =
    cp.start()
    cp.organization("acme", "olga")
    cp.project("meetings", "acme", "olga")
    cp.member("ada", "acme", "olga")
    cp.member("bob", "acme", "olga")
  override def afterAll(): Unit = cp.stop()

  override def beforeEach(context: BeforeEach): Unit =
    world.settings = LeavesHarness.withConsole
    world.advance(java.time.Duration.ofMinutes(2))

  private def endOf(person: String, leave: LeaveView): LeaveEnd =
    cp.eventually(s"${leave.reference} has ended") {
      world.listed(person).find(_.id == leave.id).flatMap(_.ended).map(_.how)
    }

  /**
   * As `endOf`, with time passing: the second look is set for a minute after the consumer first
   * looked, which is some moment after the service went and not one this case can know.
   */
  private def endOfInTime(person: String, leave: LeaveView): LeaveEnd =
    cp.eventually(s"${leave.reference} has ended") {
      world.advance(java.time.Duration.ofSeconds(10))
      world.listed(person).find(_.id == leave.id).flatMap(_.ended).map(_.how)
    }

  private def listed(person: String, leave: LeaveView): Unit =
    cp.eventually(s"${leave.reference} is listed")(
      world.listed(person).find(_.id == leave.id)
    ): Unit

  private def token(leave: LeaveView) =
    world.token(leave.service.project, leave.service.name, leave.id)

  private def delete(service: String): Unit =
    assertEquals(cp.send("DELETE", s"/services/meetings/$service", as = "olga")._1 / 100, 2)

  test("every standing leave of a deleted service ends with it, and no other service's does") {
    world.deploy("meetings", "smith", "olga")
    world.deploy("meetings", "scribe", "olga")
    val hers   = world.granted("meetings", "smith", "ada", "a")
    val his    = world.granted("meetings", "smith", "bob", "b")
    val others = world.granted("meetings", "scribe", "ada", "c")
    listed("ada", hers)
    listed("bob", his)
    delete("smith")
    // At once, though the consumer that records it follows a moment behind.
    Vector(hers, his).foreach { leave =>
      val refused = token(leave)
      assertEquals(refused._1, 409, refused._2)
      assert(refused._2.contains("ended with its service"), refused._2)
    }
    assertEquals(endOf("ada", hers), LeaveEnd.WithService)
    assertEquals(endOf("bob", his), LeaveEnd.WithService)
    assertEquals(token(others)._1, 200)
  }

  test("a leave given in the moment before its service went is ended by the second look") {
    world.deploy("meetings", "quick", "olga")
    val leave = world.granted("meetings", "quick", "ada", "d")
    // Not waiting for the listing: the consumer may look before the leave is in it.
    delete("quick")
    assertEquals(endOfInTime("ada", leave), LeaveEnd.WithService)
  }

  test(
    "a service applied again holds none of the leaves it had, and keeps those it is then given"
  ) {
    world.deploy("meetings", "again", "olga")
    val before = world.granted("meetings", "again", "ada", "e")
    listed("ada", before)
    delete("again")
    assertEquals(endOf("ada", before), LeaveEnd.WithService)
    world.advance(java.time.Duration.ofSeconds(1))
    world.deploy("meetings", "again", "olga")
    assertEquals(token(before)._1, 409)
    val after = world.granted("meetings", "again", "ada", "f")
    cp.eventually("the new leave is listed")(world.listed("ada").find(_.id == after.id)): Unit
    // The second look the deletion set, which finds the new leave standing and lets it stand.
    cp.leaveEnding.withService(
      ServiceGone("meetings", "again", world.clock.instant().minusSeconds(1))
    )
    assertEquals(token(after)._1, 200)
  }

  test("an apply that still declares it ends nothing") {
    world.deploy("meetings", "steady", "olga")
    val leave = world.granted("meetings", "steady", "ada", "g")
    listed("ada", leave)
    world.deploy("meetings", "steady", "olga")
    world.deploy("meetings", "marker", "olga")
    val marker = world.granted("meetings", "marker", "ada", "h")
    listed("ada", marker)
    delete("marker")
    // Both services' events are behind the consumer once the second one's leave has ended.
    assertEquals(endOf("ada", marker), LeaveEnd.WithService)
    assertEquals(token(leave)._1, 200)
  }

  test("an organization that refuses acting for people ends what its services were given before") {
    def admits(admitted: Boolean): Unit =
      val body = Some(s"""{"admitted":$admitted}""")
      assertEquals(cp.send("PUT", "/organizations/initech/acting", body, as = "ivy")._1, 204)
    cp.organization("initech", "ivy")
    cp.project("desk", "initech", "ivy")
    cp.member("ada", "initech", "ivy")
    world.deploy("desk", "scribe", "ivy")
    world.deploy("meetings", "beside", "olga")
    val own    = world.granted("desk", "scribe", "ada", "j")
    val others = world.granted("meetings", "beside", "ada", "k")
    val open   = world.read[LeaveRequested](
      world.ask("desk", "scribe", LeaveTerms(reference = "open")),
      201
    )
    listed("ada", own)
    admits(false)
    // At once, by the organization itself: no token, and nothing more is given.
    assertEquals(token(own)._1, 409)
    assertEquals(world.give("ada", open.code)._1, 404)
    assertEquals(endOf("ada", own), LeaveEnd.Refused)
    assertEquals(token(others)._1, 200)
    // Admitted again, the leave that ended stays ended, and one given since stands through the
    // second look the refusal set.
    world.advance(java.time.Duration.ofSeconds(1))
    admits(true)
    assertEquals(token(own)._1, 409)
    val since = world.granted("desk", "scribe", "ada", "l")
    listed("ada", since)
    cp.leaveEnding.withRefusal(ActingEnded("initech", world.clock.instant().minusSeconds(1)))
    assertEquals(token(since)._1, 200)
  }

  test("a leave given in the moment before the organization refused is ended by the second look") {
    cp.organization("umbrella", "uma")
    cp.project("hive", "umbrella", "uma")
    cp.member("ada", "umbrella", "uma")
    world.deploy("hive", "quick", "uma")
    val leave = world.granted("hive", "quick", "ada", "n")
    // Not waiting for the listing: the consumer may look before the leave is in it.
    assertEquals(
      cp.send(
        "PUT",
        "/organizations/umbrella/acting",
        Some("""{"admitted":false}"""),
        as = "uma"
      )._1,
      204
    )
    assertEquals(endOfInTime("ada", leave), LeaveEnd.Refused)
  }

  test("a leave given while the organization's refusal was being written is ended too") {
    cp.organization("hooli", "gavin")
    cp.project("nucleus", "hooli", "gavin")
    cp.member("ada", "hooli", "gavin")
    world.deploy("nucleus", "box", "gavin")
    val leave = world.granted("nucleus", "box", "ada", "o")
    listed("ada", leave)
    // Its time is after the refusal's, as when the two cross or two instances' clocks differ.
    world.advance(java.time.Duration.ofSeconds(-5))
    val body = Some("""{"admitted":false}""")
    assertEquals(cp.send("PUT", "/organizations/hooli/acting", body, as = "gavin")._1, 204)
    try assertEquals(endOf("ada", leave), LeaveEnd.Refused)
    finally world.advance(java.time.Duration.ofSeconds(5))
  }

  private def changing(project: String, service: String, reference: String): LeaveView =
    val terms = LeaveTerms(
      allows = "change",
      reference = reference,
      services = Vector(ServiceName("meetings", "core"))
    )
    val asked = world.read[LeaveRequested](world.ask(project, service, terms), 201)
    world.read[LeaveView](world.give("ada", asked.code))

  private def ofChanges(leave: LeaveView): Boolean =
    world.listed("ada").exists(l => l.id == leave.id && l.ended.exists(_.of.contains("changes")))

  test("an organization that refuses leaves that allow changes ends those, and no read-only one") {
    cp.organization("tyrell", "tess")
    cp.project("nexus", "tyrell", "tess")
    cp.member("ada", "tyrell", "tess")
    world.deploy("nexus", "scribe", "tess")
    val reads  = world.granted("nexus", "scribe", "ada", "p")
    val before = changing("nexus", "scribe", "q")
    val open   = world.read[LeaveRequested](
      world.ask(
        "nexus",
        "scribe",
        LeaveTerms("change", None, "r", None, Vector(ServiceName("meetings", "core")))
      ),
      201
    )
    // Not waiting for the listing: the first look may be made before the leaves are in it.
    val body = Some("""{"admitted":false}""")
    assertEquals(cp.send("PUT", "/organizations/tyrell/acting/changes", body, "tess")._1, 204)
    // At once, by the organization itself: no token, and nothing more is given.
    val refused = token(before)
    assertEquals(refused._1, 409)
    assert(refused._2.contains("ended by a refusal of leaves that allow changes"), refused._2)
    assertEquals(world.give("ada", open.code)._1, 404)
    assertEquals(endOfInTime("ada", before), LeaveEnd.Refused)
    assert(ofChanges(before))
    assertEquals(token(reads)._1, 200)
    listed("ada", reads)
    // Told again, as by the second look, it still ends no read-only leave.
    cp.leaveEnding.withChangesRefused(ActingEnded("tyrell", world.clock.instant()))
    assertEquals(token(reads)._1, 200)
  }

  test("an installation that comes to refuse leaves that allow changes ends those alone") {
    world.deploy("meetings", "both", "olga")
    val reads  = world.granted("meetings", "both", "ada", "s")
    val change = changing("meetings", "both", "t")
    Vector(reads, change).foreach(listed("ada", _))
    world.settings = world.settings.copy(changing = false)
    assertEquals(token(change)._1, 409)
    cp.leaveEnding.pass()
    assertEquals(endOf("ada", change), LeaveEnd.Refused)
    assert(ofChanges(change))
    // Ended as it was: a second refusal, of everything, does not write over how.
    world.settings = world.settings.copy(admitted = false)
    cp.leaveEnding.pass()
    assertEquals(endOf("ada", reads), LeaveEnd.Refused)
    assert(ofChanges(change) && !ofChanges(reads))
  }

  test("an installation that comes to refuse acting for people ends every standing leave") {
    world.deploy("meetings", "last", "olga")
    val leave = world.granted("meetings", "last", "ada", "i")
    val under = world.tokenUnder(leave)
    listed("ada", leave)
    cp.leaveEnding.pass()
    assertEquals(token(leave)._1, 200)
    world.settings = world.settings.copy(admitted = false)
    assertEquals(token(leave)._1, 409)
    cp.leaveEnding.pass()
    assertEquals(endOf("ada", leave), LeaveEnd.Refused)
    assertEquals(world.under(under, "GET", "/projects")._1, 401)
  }
