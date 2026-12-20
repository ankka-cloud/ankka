package ankka.sidecar.wasm

import ankka.core.{ComponentId, ComponentKind, EntityId, Metadata, MethodName}
import ankka.protocol.v1.payload as pb
import ankka.protocol.v1.payload.Outcome as PbOutcome
import ankka.protocol.v1.wasm.{HandleReply, StepReply as PbStepReply}
import ankka.protocol.v1.workflow.{StepOutcome as PbStepOutcome, WorkflowOut}
import ankka.runtime.remote.*
import ankka.sidecar.Discovery.Shape
import ankka.sidecar.Settings
import ankka.testkit.LogCapturing
import com.dylibso.chicory.wabt.Wat2Wasm
import com.google.protobuf.ByteString
import scalapb.GeneratedMessage

import java.nio.file.Files
import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.concurrent.duration.*
import scala.concurrent.{Await, Future}

/**
 * A workflow's step runs while its commands are answered, so one of each can be under way at once,
 * each handed the state as it was when it began. Whichever wrote nothing must leave what the other
 * wrote. The guest is written here by hand, and the clock it reads holds one call open for as long
 * as a case needs, so the overlap happens every time rather than on a slow machine.
 */
class WorkflowOverlapSuite extends munit.FunSuite with LogCapturing:

  override val munitTimeout = 1.minute

  private val settings =
    Settings("127.0.0.1:0", 0, "127.0.0.1", 5.seconds, 1.second, 5.seconds, 5.seconds)

  private val Written = "NEWS"

  private def payload(text: String) =
    pb.Payload(Payload.Json, "Text", ByteString.copyFromUtf8(text))

  private def answered(text: String, newState: Option[String], state: String): HandleReply =
    HandleReply(
      reply = HandleReply.Reply.Workflow(
        WorkflowOut.Reply(
          commandId = 1,
          newState = newState.map(payload),
          outcome = Some(
            PbOutcome(PbOutcome.Outcome.Reply(PbOutcome.Reply(Some(payload(text)), None)))
          )
        )
      ),
      state = Some(payload(state))
    )

  private def stepped(newState: Option[String], state: String): PbStepReply =
    PbStepReply(
      reply = Some(
        WorkflowOut.StepReply(
          commandId = 1,
          newState = newState.map(payload),
          next = Some(PbStepOutcome(PbStepOutcome.Outcome.End(PbStepOutcome.End())))
        )
      ),
      state = Some(payload(state))
    )

  /**
   * What the guest answers a request holding each four-letter word, the first that is there. A
   * handler that writes nothing carries back the state it was handed, as the crate's do.
   */
  private val answers: Vector[(String, GeneratedMessage)] = Vector(
    "STEP"  -> stepped(Some(Written), Written),
    "IDLE"  -> stepped(None, "old"),
    "SAVE"  -> answered("saved", Some(Written), Written),
    Written -> answered(Written, None, Written)
  )
  private val otherwise: GeneratedMessage = answered("old", None, "old")

  private lazy val module: LoadedModule =
    def hex(bytes: Array[Byte]) = bytes.map(b => f"\\${b & 0xff}%02x").mkString
    def word(text: String)      = java.nio.ByteBuffer
      .wrap(text.getBytes("US-ASCII"))
      .order(java.nio.ByteOrder.LITTLE_ENDIAN)
      .getInt
    val replies        = (answers.map(_._2) :+ otherwise).map(_.toByteArray)
    def at(i: Int)     = 1024 * (i + 1)
    def packed(i: Int) = (at(i).toLong << 32) | replies(i).length.toLong
    val data           = replies.zipWithIndex
      .map((bytes, i) => s"""(data (i32.const ${at(i)}) "${hex(bytes)}")""")
      .mkString("\n  ")
    val chosen = answers.zipWithIndex
      .map { case ((text, _), i) =>
        s"""(if (call $$holds (local.get 0) (local.get 1) (i32.const ${word(text)}))
           |      (then (return (i64.const ${packed(i)}))))""".stripMargin
      }
      .mkString("\n    ")
    val functions = (ModuleLoader.Exports - "ankka1_alloc" - "ankka1_free").toVector.sorted
      .map { name =>
        s"""(func (export "$name") (param i32 i32) (result i64)
           |    (drop (call $$now))
           |    $chosen
           |    (i64.const ${packed(answers.size)}))""".stripMargin
      }
      .mkString("\n  ")
    val text =
      s"""(module
         |  (import "ankka1" "now" (func $$now (result i64)))
         |  (memory (export "memory") 2)
         |  (global $$next (mut i32) (i32.const 16384))
         |  (func (export "ankka1_alloc") (param $$len i32) (result i32)
         |    (local $$ptr i32)
         |    (local.set $$ptr (global.get $$next))
         |    (global.set $$next (i32.add (global.get $$next) (local.get $$len)))
         |    (local.get $$ptr))
         |  (func (export "ankka1_free") (param i32 i32))
         |  (func $$holds (param $$ptr i32) (param $$len i32) (param $$word i32) (result i32)
         |    (local $$end i32)
         |    (local.set $$end (i32.sub (i32.add (local.get $$ptr) (local.get $$len)) (i32.const 4)))
         |    (loop $$scan
         |      (if (i32.gt_s (local.get $$ptr) (local.get $$end)) (then (return (i32.const 0))))
         |      (if (i32.eq (i32.load align=1 (local.get $$ptr)) (local.get $$word))
         |        (then (return (i32.const 1))))
         |      (local.set $$ptr (i32.add (local.get $$ptr) (i32.const 1)))
         |      (br $$scan))
         |    (unreachable))
         |  $data
         |  $functions)""".stripMargin
    val file = Files.createTempFile("workflow-overlap-suite", ".wasm")
    Files.write(file, Wat2Wasm.parse(text))
    file.toFile.deleteOnExit()
    ModuleLoader.load(file).fold(problems => fail(problems.mkString("; ")), identity)

  /** A session whose first call of `function` waits, inside the guest, until it is let go. */
  private final class Held(function: String, shape: Shape):
    private val inside        = CountDownLatch(1)
    private val go            = CountDownLatch(1)
    private def clock(): Long =
      if CallSite.current.exists(_.function == function) && inside.getCount > 0 then
        inside.countDown()
        go.await(10, TimeUnit.SECONDS): Unit
      0L
    private val host = HostImports(5.seconds, 5.seconds, _ => None, 5.seconds, () => clock())
    val session: InstanceSession = WasmConversation(module, settings, host, _ => shape).open(
      Init(
        ComponentKind.Workflow,
        ComponentId("checkout"),
        EntityId("w1"),
        Some(Snapshot(0, Payload(Payload.Json, "Text", "old".getBytes)))
      )
    )
    def waitUntilInside(): Unit =
      assert(inside.await(10, TimeUnit.SECONDS), s"$function was never called")
    def letGo(): Unit = go.countDown()

  private def await[A](answer: Future[A]): A = Await.result(answer, 10.seconds)

  private def ask(session: InstanceSession, name: String): Future[String] =
    val unit = Payload(Payload.Json, "unit", Array.emptyByteArray)
    session
      .command(Command(1, MethodName(name), unit, Metadata.empty, snapshotRequested = false))
      .map {
        case Right(Reply(_, _, _, _, _, RemoteOutcome.Reply(p, _), _, _)) => String(p.data, "UTF-8")
        case other => fail(s"not answered: $other")
      }(using scala.concurrent.ExecutionContext.parasitic)

  for shape <- Seq(Shape.Stateless, Shape.Stateful) do
    test(s"a query answered across the end of a step leaves the step's state ($shape)") {
      val held  = Held("ankka1_handle", shape)
      val query = ask(held.session, "status")
      held.waitUntilInside()
      // A stateful workflow's step lets go of the pinned instance, which waits for the query on
      // it; so the step is only known to have written its state, not to have been answered.
      val step = held.session.runStep(1, "STEP", None, Metadata.empty)
      if shape == Shape.Stateless then assert(await(step).isRight) else Thread.sleep(500)
      held.letGo()
      assertEquals(await(query), "old", "the query was handed the state before the step")
      assert(await(step).isRight)
      assertEquals(await(ask(held.session, "status")), Written)
    }

    test(s"a step that writes nothing leaves what a command wrote while it ran ($shape)") {
      val held = Held("ankka1_run_step", shape)
      val step = held.session.runStep(1, "IDLE", None, Metadata.empty)
      held.waitUntilInside()
      assertEquals(await(ask(held.session, "SAVE")), "saved")
      held.letGo()
      assert(await(step).isRight)
      assertEquals(await(ask(held.session, "status")), Written)
    }
