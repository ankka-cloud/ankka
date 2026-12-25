package ankka.controlplane.leaves

import ankka.controlplane.api.*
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
