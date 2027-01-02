package ankka.javasdk

import ankka.javasdk.client.Publishers
import ankka.javasdk.http.SseEvent

import java.util.concurrent.Flow
import scala.collection.mutable.ListBuffer

/** A mapped publisher, signal by signal, and an event written from a value. */
class PublishersSuite extends munit.FunSuite:

  /** A source the test signals by hand, which keeps what was asked of it. */
  private final class Source extends Flow.Publisher[String]:
    var to: Flow.Subscriber[? >: String]                          = null
    var requested                                                 = 0L
    var cancelled                                                 = false
    def subscribe(subscriber: Flow.Subscriber[? >: String]): Unit =
      to = subscriber
      subscriber.onSubscribe(new Flow.Subscription:
        def request(n: Long): Unit = requested += n
        def cancel(): Unit         = cancelled = true)

  private final class Seen extends Flow.Subscriber[Int]:
    val signals                                 = ListBuffer.empty[String]
    def onSubscribe(s: Flow.Subscription): Unit = s.request(3)
    def onNext(value: Int): Unit                = signals += value.toString: Unit
    def onError(t: Throwable): Unit             = signals += s"failed: ${t.getMessage}": Unit
    def onComplete(): Unit                      = signals += "done": Unit

  private def lengths(change: String => Integer = _.length) =
    val source = Source()
    val seen   = Seen()
    Publishers.map[String, Int](source, s => change(s).asInstanceOf[Int]).subscribe(seen)
    source -> seen

  test("each element is changed, and the subscriber's demand reaches the source") {
    val (source, seen) = lengths()
    source.to.onNext("one")
    source.to.onNext("three")
    source.to.onComplete()
    assertEquals(seen.signals.toList, List("3", "5", "done"))
    assertEquals(source.requested, 3L)
    assert(!source.cancelled)
  }

  test("a source's failure is the subscriber's") {
    val (source, seen) = lengths()
    source.to.onError(RuntimeException("gone"))
    assertEquals(seen.signals.toList, List("failed: gone"))
  }

  test("a change that throws cancels the source, and nothing follows the failure") {
    val (source, seen) = lengths(_ => throw IllegalStateException("no"))
    source.to.onNext("one")
    source.to.onNext("two")
    source.to.onComplete()
    assertEquals(seen.signals.toList, List("failed: no"))
    assert(source.cancelled)
  }

  test("an event written from a value is named, and a value that is not JSON is refused") {
    val event = SseEvent.json("problem", ankka.javasdk.http.Problem.notFound("no cart"))
    assertEquals(event.name.get, "problem")
    assert(event.json.get.contains("no cart"), event.json.get)
    val refused = intercept[IllegalArgumentException](SseEvent.json("text", "hello"))
    assert(refused.getMessage.contains("String"), refused.getMessage)
  }
