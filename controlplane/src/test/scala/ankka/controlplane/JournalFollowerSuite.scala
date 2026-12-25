package ankka.controlplane

import ankka.controlplane.api.DeployTokenCreated
import ankka.controlplane.api.LeaveEnd
import ankka.controlplane.api.Wire.given
import ankka.controlplane.application.DeployTokenEntity
import ankka.controlplane.leaves.{LeaveEntity, LeavesHarness}
import ankka.core.EntityId
import ankka.testkit.LogCapturing
import com.github.plokhotnyuk.jsoniter_scala.core.readFromString

import scala.concurrent.duration.DurationInt

/**
 * What every node learns from the journal alone, once the journal's live query has begun to look
 * back over what it read. It does so some ten seconds after an event, so an index that cannot take
 * what it then finds passes every shorter test and hears nothing for the rest of the node's life.
 */
class JournalFollowerSuite extends munit.FunSuite with LogCapturing:

  override val munitTimeout = 3.minutes

  private val world = LeavesHarness()
  import world.cp

  override def beforeAll(): Unit =
    cp.start()
    cp.organization("acme", "olga")
    cp.project("meetings", "acme", "olga")
    cp.member("ada", "acme", "olga")
    world.deploy("meetings", "smith", "olga")
  override def afterAll(): Unit = cp.stop()

  private val lookedBack = 15.seconds

  test("a deploy token revoked on another node is refused here, however long this one has run") {
    val made = cp.send(
      "POST",
      "/organizations/acme/tokens",
      Some("""{"label":"ci"}"""),
      as = "olga"
    )
    val token = readFromString[DeployTokenCreated](made._2)
    assert(cp.deployTokens.lookup(token.id).isDefined)
    Thread.sleep(lookedBack.toMillis)
    // The entity and not the route, which would tell this node's index itself.
    cp.components
      .forEventSourcedEntity(EntityId(token.id))
      .call(DeployTokenEntity.revoke)
      .invoke(): Unit
    cp.eventually("the token is forgotten")(
      Option.when(cp.deployTokens.lookup(token.id).isEmpty)(())
    )
  }

  test("a leave ended on another node opens nothing here, however long this one has run") {
    val leave = world.granted("meetings", "smith", "ada", "meeting-42")
    val token = world.tokenUnder(leave)
    assertEquals(world.under(token, "GET", "/projects")._1, 200)
    Thread.sleep(lookedBack.toMillis)
    cp.components
      .forEventSourcedEntity(EntityId(leave.id))
      .call(LeaveEntity.end)
      .invoke(LeaveEnd.ByPerson): Unit
    cp.eventually("the token under it is refused")(
      Option.when(world.under(token, "GET", "/projects")._1 == 401)(())
    )
  }
