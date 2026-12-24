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
