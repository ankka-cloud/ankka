package ankka.javasdk.testkit

import ankka.javasdk.testkit.kinds.CapturedTests
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.junit.platform.engine.discovery.DiscoverySelectors.selectClass
import org.junit.platform.launcher.core.{LauncherDiscoveryRequestBuilder, LauncherFactory}
import org.junit.platform.launcher.listeners.SummaryGeneratingListener
import org.slf4j.{Logger, LoggerFactory}

import scala.jdk.CollectionConverters.*

/**
 * The Java kit's JUnit extension, run by JUnit itself. It does not mix `LogCapturing` in, because
 * it reads what reaches the root logger's own appenders.
 */
class LogCapturingJavaSuite extends munit.FunSuite:

  /** What reached the root logger's appenders while JUnit ran `cls`, and how many tests failed. */
  private def printed(cls: Class[?]): (Vector[String], Long, Long) =
    assume(!sys.env.get("ANKKA_TEST_LOGS").contains("all"), "capture is off")
    assume(!sys.props.get("ankka.test.logs").contains("all"), "capture is off")
    val root = LoggerFactory.getILoggerFactory
      .asInstanceOf[LoggerContext]
      .getLogger(Logger.ROOT_LOGGER_NAME)
    val seen = ListAppender[ILoggingEvent]()
    seen.start()
    root.addAppender(seen)
    val summary = SummaryGeneratingListener()
    try
      LauncherFactory
        .create()
        .execute(
          LauncherDiscoveryRequestBuilder.request().selectors(selectClass(cls)).build(),
          summary
        )
      LoggerFactory.getLogger("captured").info("after")
    finally root.detachAppender(seen): Unit
    (
      seen.list.asScala.toVector.filter(_.getLoggerName == "captured").map(_.getFormattedMessage),
      summary.getSummary.getTestsSucceededCount,
      summary.getSummary.getTotalFailureCount
    )

  test("only a failing test's log is printed, and the log is the root logger's again afterwards") {
    val (lines, passed, failed) = printed(classOf[CapturedTests.Mixed])
    assertEquals((passed, failed), (3L, 2L))
    assertEquals(lines, Vector("from a failure", "from a failed setup", "after"))
  }

  test("a class whose setup failed prints what the setup logged") {
    val (lines, _, failed) = printed(classOf[CapturedTests.NeverStarts])
    assertEquals(failed, 1L)
    assertEquals(lines, Vector("from a failed class", "after"))
  }

  test("the documented test class passes") {
    val (_, passed, failed) = printed(Class.forName("ankka.javasdk.testkit.docs.QuietCartTest"))
    assertEquals((passed, failed), (1L, 0L))
  }
