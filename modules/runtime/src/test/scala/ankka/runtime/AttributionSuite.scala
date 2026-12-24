package ankka.runtime

import ankka.core.Metadata
import ankka.sdk.ActingAttribution

/** Who acted, and for whom (spec 057; feature 073), as a call carries it from hop to hop. */
class AttributionSuite extends munit.FunSuite:

  private val smith   = ActingAttribution("meetings", "smith", "leave-1", "meeting 42, room 3")
  private val encoded = ActingAttribution.encode(smith)

  private def called: Metadata = Trace.outbound(Metadata.empty)

  test("an acting service is written and read back, whatever its reference holds") {
    assertEquals(encoded, "service:meetings/smith leave-1 meeting 42, room 3")
    assertEquals(ActingAttribution.decode(encoded), Some(smith))
    for other <- Vector("", "service:meetings/smith", "machine:acme/robot l r", "service:/x l r") do
      assertEquals(ActingAttribution.decode(other), None, other)
  }

  test("a call made for a person by an acting service names both; the person's own, the person") {
    val both = Attribution.within("ada", Some(encoded))(called)
    assertEquals(Attribution.from(both), Some("ada"))
    assertEquals(Attribution.actingFrom(both), Some(encoded))
    val own = Attribution.within("ada")(called)
    assertEquals((Attribution.from(own), Attribution.actingFrom(own)), (Some("ada"), None))
  }

  test("a scope entered inside keeps both, and a component called goes on naming both") {
    val inside = Attribution.within("ada", Some(encoded)) {
      Trace.within(1L, 2L, CallOrigin("cart", "add"))(called)
    }
    val onward = Attribution.continuing(inside)(called)
    assertEquals(
      (Attribution.from(onward), Attribution.actingFrom(onward)),
      (Some("ada"), Some(encoded))
    )
  }

  test("a call already naming who acted is left as it is, and gains no acting service") {
    val forwarded = Metadata.empty.set(Attribution.MetadataKey, "grace")
    val out       = Attribution.within("ada", Some(encoded))(Trace.outbound(forwarded))
    assertEquals((Attribution.from(out), Attribution.actingFrom(out)), (Some("grace"), None))
  }

  test("an acting service with nobody it acts for is read as none") {
    assertEquals(Attribution.actingFrom(Metadata.empty.set(Attribution.ActingKey, encoded)), None)
    assertEquals(Attribution.from(Attribution.continuing(Metadata.empty)(called)), None)
  }
