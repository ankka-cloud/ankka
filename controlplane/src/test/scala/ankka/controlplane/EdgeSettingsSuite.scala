package ankka.controlplane

import ankka.controlplane.tenancy.EdgeSettings
import com.typesafe.config.{Config, ConfigFactory}

/**
 * The installation's request limits (feature 070): the shipped `reference.conf` is the shipped
 * settings, a key overrides one, and what is not a limit stops the control plane naming the key and
 * the variable.
 */
class EdgeSettingsSuite extends munit.FunSuite:

  private def withEdge(settings: String): Config =
    ConfigFactory
      .parseString(s"ankka.controlplane.edge { $settings }")
      .withFallback(ConfigFactory.defaultReference())
      .resolve()

  private def refusal(settings: String): String =
    intercept[IllegalArgumentException](EdgeSettings.from(withEdge(settings))).getMessage

  test("the shipped reference.conf is the shipped settings") {
    assertEquals(
      EdgeSettings.from(ConfigFactory.defaultReference().resolve()),
      EdgeSettings.default
    )
    assertEquals(EdgeSettings.default, EdgeSettings(1200, 12000))
  }

  test("a key overrides its default, a number or the text a variable gives") {
    assertEquals(
      EdgeSettings.from(withEdge("""default-limit = 5, limit-ceiling = "50"""")),
      EdgeSettings(5, 50)
    )
  }

  test("what is not a limit stops the control plane, naming the key and the variable") {
    for text <- Vector("none", "0", "-5", "1.5") do
      val said = refusal(s"""default-limit = "$text"""")
      assert(
        said.startsWith(
          s"ankka.controlplane.edge.default-limit (ANKKA_REQUEST_LIMIT_DEFAULT) is '$text'"
        ),
        said
      )
  }

  test("a ceiling under the default stops the control plane, naming both") {
    val said = refusal("default-limit = 100, limit-ceiling = 99")
    assert(said.contains("ANKKA_REQUEST_LIMIT_CEILING"), said)
    assert(said.contains("ANKKA_REQUEST_LIMIT_DEFAULT"), said)
    assertEquals(
      EdgeSettings.from(withEdge("default-limit = 9, limit-ceiling = 9")).ceilingPerMinute,
      9
    )
  }
