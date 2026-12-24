package ankka.controlplane.leaves

import ankka.controlplane.api.ServiceName
import ankka.testkit.LogCapturing
import com.typesafe.config.ConfigFactory

import java.time.Duration

/** The installation's settings for acting for people (feature 073), and what a typo is told. */
class LeaveSettingsSuite extends munit.FunSuite with LogCapturing:

  private def load(overrides: String = "") =
    LeaveSettings.from(ConfigFactory.parseString(overrides).withFallback(ConfigFactory.load()))

  test("as shipped: admitted, eight hours, no service of its own, no console") {
    assertEquals(load(), LeaveSettings.default)
    assertEquals(load().boundText, "8h")
    assertEquals(load().addressOf("WDJB-MJHT"), None)
  }

  test("each value is read") {
    val read = load(
      """ankka.controlplane {
        |  leaves { acting = "Refused", bound = "90m", own-services = "meetings/smith, ops/scribe" }
        |  console-url = "https://console.example.test/"
        |}""".stripMargin
    )
    assertEquals(read.admitted, false)
    assertEquals(read.boundText, "90m")
    assertEquals(
      read.ownServices,
      Set(ServiceName("meetings", "smith"), ServiceName("ops", "scribe"))
    )
    assertEquals(
      read.addressOf("WDJB-MJHT"),
      Some("https://console.example.test/leaves/answer?code=WDJB-MJHT")
    )
  }

  test("the bound is from 5 minutes to 24 hours, both included") {
    assertEquals(load("ankka.controlplane.leaves.bound = 5m").bound, Duration.ofMinutes(5))
    assertEquals(load("ankka.controlplane.leaves.bound = 24h").bound, Duration.ofHours(24))
  }

  test("any other value stops the control plane, naming the key, the variable and the value") {
    Vector(
      ("leaves.acting = maybe", "leaves.acting", "ANKKA_ACTING_FOR_PEOPLE", "maybe"),
      ("leaves.bound = 4m", "leaves.bound", "ANKKA_LEAVE_BOUND", "4m"),
      ("leaves.bound = 25h", "leaves.bound", "ANKKA_LEAVE_BOUND", "25h"),
      ("leaves.bound = long", "leaves.bound", "ANKKA_LEAVE_BOUND", "long"),
      ("leaves.own-services = smith", "leaves.own-services", "ANKKA_ACTING_OWN_SERVICES", "smith"),
      ("leaves.own-services = a/b/c", "leaves.own-services", "ANKKA_ACTING_OWN_SERVICES", "a/b/c"),
      ("console-url = console", "console-url", "ANKKA_CONSOLE_URL", "console")
    ).foreach { (setting, key, variable, value) =>
      val refused = intercept[IllegalArgumentException](load(s"ankka.controlplane.$setting"))
      Vector(s"ankka.controlplane.$key", variable, s"'$value'").foreach(part =>
        assert(refused.getMessage.contains(part), refused.getMessage)
      )
    }
  }
