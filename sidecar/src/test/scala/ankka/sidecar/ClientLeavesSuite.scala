package ankka.sidecar

import ankka.protocol.v1.client.*
import ankka.protocol.v1.payload as pb
import ankka.runtime.CallOrigin
import ankka.testkit.{AnkkaTestKit, LogCapturing}
import org.apache.pekko.actor.typed.ActorSystem

import scala.concurrent.duration.*
import scala.concurrent.{Await, Future}

/** The six calls by which a process acts for a person (protocol 1.25), against the kit's desk. */
class ClientLeavesSuite extends munit.FunSuite with LogCapturing:

  override val munitTimeout = 3.minutes

  private var kit: AnkkaTestKit = null
  private val settings          =
    Settings("127.0.0.1:0", 0, "127.0.0.1", 5.seconds, 1.second, 5.seconds, 5.seconds)

  override def beforeAll(): Unit =
    kit = AnkkaTestKit.start(Seq(ClientRequestLedger.descriptor, ClientRequestFlow.descriptor))
  override def afterAll(): Unit = if kit != null then kit.stop()

  private def logic: ClientLogic =
    given ActorSystem[?] = kit.service.system
    ClientLogic(kit.service, settings, () => None, None)

  private def await[A](f: Future[A]): A = Await.result(f, 30.seconds)

  private def ask(metadata: Option[pb.Metadata] = None, allows: String = "read"): AskLeaveReply =
    await(logic.askLeave(AskLeaveRequest(allows, Nil, "meeting-42", Some(3600), metadata)))

  private def code(): String = ask().reply.asked.getOrElse(fail("not asked")).code

  private def standing(code: String): LeaveStanding =
    await(logic.leaveOutcome(LeaveOutcomeRequest(code))).reply.standing.getOrElse(fail("no answer"))

  test("a process asks for a leave, learns it was given, takes a token and ends it") {
    val asked = ask().reply.asked.getOrElse(fail("not asked"))
    assert(asked.openUntilMillis > System.currentTimeMillis())
    assertEquals(standing(asked.code), LeaveStanding(LeaveState.LEAVE_OPEN))

    val leave   = kit.leaves.give(asked.code, "ada")
    val granted = standing(asked.code)
    assertEquals((granted.state, granted.leave), (LeaveState.LEAVE_GIVEN, Some(leave)))
    assertEquals(granted.person.map(_.subject), Some("ada"))
    val hour = granted.boundMillis.get - System.currentTimeMillis()
    assert(hour > 3500_000 && hour <= 3600_000, hour.toString)

    val token = await(logic.leaveToken(LeaveTokenRequest(leave))).reply.token.get
    assertEquals(token.token.count(_ == '.'), 2)
    assert(token.expiresAtMillis > System.currentTimeMillis())
    assertEquals(await(logic.leaveReads(LeaveReadsRequest(leave))), LeaveReadsReply())

    assertEquals(await(logic.endLeave(EndLeaveRequest(leave))), EndLeaveReply())
    val refused = await(logic.leaveToken(LeaveTokenRequest(leave))).reply.error.get
    assertEquals(
      (refused.code, refused.message),
      (pb.ErrorCode.CONFLICT, "the leave was ended by the service")
    )
  }

  test("a request declined says so, and what cannot be asked for is refused in words") {
    val asked = code()
    kit.leaves.decline(asked)
    assertEquals(standing(asked).state, LeaveState.LEAVE_DECLINED)
    val refused = ask(allows = "write").reply.error.get
    assertEquals(
      (refused.code, refused.message),
      (pb.ErrorCode.BAD_REQUEST, "a leave allows 'read' or 'change'")
    )
    val unknown = await(logic.leaveOutcome(LeaveOutcomeRequest("BBBB-BBBB"))).reply.error.get
    assertEquals(unknown.code, pb.ErrorCode.NOT_FOUND)
  }

  test("the control plane is read under a leave, and its refusal is the answer") {
    val leave  = kit.leaves.give(code(), "ada")
    val answer = await(logic.controlPlaneRead(ControlPlaneReadRequest(leave, "/projects/shop")))
    val said   = answer.reply.response.getOrElse(fail(answer.toString))
    assertEquals(said.status, 403)
    assert(said.body.toStringUtf8.contains("a local project has no control plane"))
    val bad = await(logic.controlPlaneRead(ControlPlaneReadRequest(leave, "projects")))
    assertEquals(bad.reply.error.map(_.code), Some(pb.ErrorCode.BAD_REQUEST))
  }

  test("a process asks to change at a service, learns where, and reads no control plane under it") {
    val at      = pb.ServiceRef("shop", "core")
    val request = AskLeaveRequest("change", Nil, "meeting-42", services = Seq(at))
    val code    = await(logic.askLeave(request)).reply.asked.getOrElse(fail("not asked")).code
    val leave   = kit.leaves.give(code, "ada")
    val learned = standing(code)
    assertEquals((learned.allows, learned.services), ("change", Seq(at)))
    val read = await(logic.controlPlaneRead(ControlPlaneReadRequest(leave, "/projects/shop")))
    assertEquals(
      read.reply.error.map(e => (e.code, e.message)),
      Some(
        (pb.ErrorCode.FORBIDDEN, "a leave that allows changes opens nothing of the control plane")
      )
    )
    assertEquals(
      await(logic.leaveChanges(LeaveChangesRequest(leave))),
      LeaveChangesReply(Seq(ServiceChanges("shop", "core")))
    )
    val none = await(logic.askLeave(request.copy(services = Nil))).reply.error.get
    assertEquals(none.message, "a leave that allows changes names the services it allows them at")
  }

  test("a leave given before 1.26 knew of changes reads, and has no change counts") {
    val asked = code()
    val leave = kit.leaves.give(asked, "ada")
    assertEquals((standing(asked).allows, standing(asked).services), ("read", Nil))
    val refused = await(logic.leaveChanges(LeaveChangesRequest(leave))).error.get
    assertEquals((refused.code, refused.message), (pb.ErrorCode.NOT_FOUND, "no such leave"))
  }

  test("an entity's handler, and a workflow's command, ask for no leave") {
    def from(component: String, handler: String) =
      Some(pb.Metadata(Seq(pb.Metadata.Entry(CallOrigin.MetadataKey, s"$component#$handler"))))
    for (component, handler, says) <- Vector(
        ("request-ledger", "add", "may not call"),
        ("request-flow", "go", "in a step")
      )
    do
      val refused = ask(from(component, handler)).reply.error.getOrElse(fail("it was asked"))
      assertEquals(refused.code, pb.ErrorCode.BAD_REQUEST)
      assert(refused.message.contains(says), refused.message)
    assert(ask(from("request-flow", "pay")).reply.isAsked)
  }
