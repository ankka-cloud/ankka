package shoppingcart.javasdk

import ankka.testkit.LogCapturing
import org.junit.platform.engine.discovery.DiscoverySelectors.selectClass
import org.junit.platform.launcher.core.{LauncherDiscoveryRequestBuilder, LauncherFactory}
import org.junit.platform.launcher.listeners.SummaryGeneratingListener

import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*

/**
 * The documented Cucumber suite of a Java service (`features/CartItemsTest`), run by JUnit as a
 * Java build runs it: sbt runs munit's suites alone, so this is what holds the sample to passing.
 */
class CucumberJavaSuite extends munit.FunSuite with LogCapturing:

  override val munitTimeout = 3.minutes

  test("a Java service's features run through Cucumber's own JUnit engine") {
    val summary = SummaryGeneratingListener()
    LauncherFactory
      .create()
      .execute(
        LauncherDiscoveryRequestBuilder
          .request()
          .selectors(selectClass(classOf[features.CartItemsTest]))
          .build(),
        summary
      )
    val ran = summary.getSummary
    assertEquals(
      ran.getFailures.asScala.toVector.map(f =>
        s"${f.getTestIdentifier.getDisplayName}: ${f.getException}"
      ),
      Vector.empty
    )
    // Every scenario of the file, an outline's rows each on their own: none skipped, none missed.
    assertEquals((ran.getTestsFoundCount, ran.getTestsSucceededCount), (6L, 6L))
  }
