package ankka.http

import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.http.scaladsl.model.*
import org.apache.pekko.stream.scaladsl.{Sink, Source}

import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.duration.DurationInt
import scala.concurrent.{Await, ExecutionContext}

/**
 * What the server knows of an answer, and when (feature 073): the status of a plain, a streamed and
 * a server-sent event answer is settled before a byte of it is written, which is what lets an
 * answer be counted before it is given.
 */
class HttpServerSuite extends munit.FunSuite:

  private given system: ActorSystem[Nothing] = ActorSystem(Behaviors.empty, "http-server-suite")
  private given ExecutionContext             = system.executionContext

  override def afterAll(): Unit =
    system.terminate()
    Await.ready(system.whenTerminated, 10.seconds): Unit

  private def refusal(problem: HttpProblem): String = throw problem

  private val streamedRead = AtomicBoolean(false)
  private val eventPulled  = AtomicBoolean(false)

  private final class Held extends ByteArrayInputStream("held".getBytes):
    override def read(into: Array[Byte], from: Int, length: Int): Int =
      streamedRead.set(true)
      super.read(into, from, length)

  private final class Answers extends HttpEndpoint("/answers"):
    val acl: Acl = Acl.AllowAll
    get("/plain")(() => Respond("made", 201))
    get("/streamed")(() => Streamed("text/plain", Some(4L), new Held))
    get("/failed")(() => refusal(HttpProblem.conflict("no")))
    withAcl(Acl.DenyAll) {
      get("/shut")(() => "never")
    }
    sse("/events")(() => Source.lazySingle { () => eventPulled.set(true); "one" })

  private val router = Router(Vector(new Answers), 5.seconds)

  private def fetch(path: String): HttpResponse =
    Await.result(router.handle(HttpRequest(uri = path)), 10.seconds)

  test("a plain, a streamed and an event answer have their status before a byte is written") {
    assertEquals(fetch("/answers/plain").status.intValue, 201)

    val streamed = fetch("/answers/streamed")
    assertEquals(streamed.status.intValue, 200)
    assert(!streamedRead.get, "the body was read before the response was handed over")
    Await.result(streamed.entity.dataBytes.runWith(Sink.ignore), 5.seconds): Unit
    assert(streamedRead.get)

    val events = fetch("/answers/events")
    assertEquals(events.status.intValue, 200)
    assert(!eventPulled.get, "an event was pulled before the response was handed over")
    Await.result(events.entity.dataBytes.runWith(Sink.ignore), 5.seconds): Unit
    assert(eventPulled.get)
  }

  test("an observer is told of an answer, a failure and a refusal before anything is written") {
    val told    = java.util.concurrent.ConcurrentLinkedQueue[(String, Int, Boolean)]()
    val watched = Router(
      Vector(new Answers),
      5.seconds,
      observer = Some((_, route, status) =>
        told.add((route.name, status, Thread.currentThread.isVirtual)): Unit
      )
    )
    val answers = Vector(
      "/answers/plain"    -> 201,
      "/answers/streamed" -> 200,
      "/answers/events"   -> 200,
      "/answers/failed"   -> 409,
      "/answers/shut"     -> 403
    )
    streamedRead.set(false)
    eventPulled.set(false)
    for (path, status) <- answers do
      val response = Await.result(watched.handle(HttpRequest(uri = path)), 10.seconds)
      assertEquals(response.status.intValue, status, path)
      assertEquals(told.poll(), (s"GET $path", status, true))
      assert(told.isEmpty, "once each")
      response.discardEntityBytes(): Unit
  }

  test("an answer its observer cannot account for is not given") {
    val failing = Router(
      Vector(new Answers),
      5.seconds,
      observer = Some((_, _, _) => throw IllegalStateException("no store"))
    )
    for path <- Vector("/answers/plain", "/answers/streamed", "/answers/events", "/answers/shut") do
      val response = Await.result(failing.handle(HttpRequest(uri = path)), 10.seconds)
      assertEquals(response.status.intValue, 503, path)
      val body = Await.result(response.entity.toStrict(5.seconds), 5.seconds).data.utf8String
      assert(!body.contains("made") && !body.contains("no store"), body)
  }
