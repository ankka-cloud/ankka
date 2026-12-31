package ankka.controlplane.leaves

import ankka.core.{CommandError, ErrorCode}
import ankka.runtime.AnkkaExecutors
import ankka.testkit.LogCapturing

import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.DurationInt
import scala.concurrent.{Await, ExecutionContext, Future}

/** One service's reports are written one at a time on a node (feature 074). */
class TurnsSuite extends munit.FunSuite with LogCapturing:

  private given ExecutionContext = AnkkaExecutors.virtual

  test("one key's work is done one at a time, and all of it") {
    val turns  = Turns(Duration.ofSeconds(20))
    val inside = AtomicInteger()
    val most   = AtomicInteger()
    val all    = (1 to 20).map(_ =>
      Future(turns.taking("shop/core") {
        most.accumulateAndGet(inside.incrementAndGet(), math.max(_, _))
        Thread.sleep(10)
        inside.decrementAndGet()
      })
    )
    assertEquals(Await.result(Future.sequence(all), 30.seconds).size, 20)
    assertEquals(most.get, 1)
  }

  test("work that waits too long is told to come back, and another key's does not wait") {
    val turns = Turns(Duration.ofMillis(50))
    val begun = CountDownLatch(1)
    val done  = CountDownLatch(1)
    val first = Future(turns.taking("shop/core") { begun.countDown(); done.await() })
    begun.await()
    assertEquals(
      intercept[CommandError](turns.taking("shop/core")(fail("two at once"))).code,
      ErrorCode.Unavailable
    )
    assertEquals(turns.taking("shop/orders")("written"), "written")
    done.countDown()
    Await.result(first, 10.seconds)
    assertEquals(turns.taking("shop/core")("written"), "written")
  }

  test("a failure gives the turn back") {
    val turns = Turns(Duration.ofMillis(50))
    intercept[IllegalStateException](turns.taking("shop/core")(throw IllegalStateException("no")))
    // Taken from another thread: the one that failed could take a turn it still held.
    val next = Future(turns.taking("shop/core")("written"))
    assertEquals(Await.result(next, 10.seconds), "written")
  }
