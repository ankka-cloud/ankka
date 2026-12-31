package ankka.javasdk.testkit

import ankka.javasdk.SurfaceChecks

/** The Java test kit's surface, held to the same rule as the SDK's (R12). */
class TestkitSurfaceSuite extends SurfaceChecks(classOf[AnkkaTestKit], "ankka.javasdk.testkit"):

  // `LogCapturing` is a JUnit extension, so it implements JUnit's own interfaces, Java's like ours.
  override protected def allowed: Vector[String] =
    super.allowed :+ "org.junit.jupiter.api.extension."
