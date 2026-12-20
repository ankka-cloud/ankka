package ankka.core

/** What the platform takes for an address range, in a descriptor and in its own settings. */
final class AddressRangesSuite extends munit.FunSuite:

  test("a range of either family is taken as written, and an address alone is its own range") {
    for (written, range) <- Vector(
        "203.0.113.0/24"    -> "203.0.113.0/24",
        "0.0.0.0/0"         -> "0.0.0.0/0",
        "203.0.113.9"       -> "203.0.113.9/32",
        " 203.0.113.9 "     -> "203.0.113.9/32",
        "2001:db8::/32"     -> "2001:db8::/32",
        "::/0"              -> "::/0",
        "2001:db8::1"       -> "2001:db8::1/128",
        "::1"               -> "::1/128",
        "1:2:3:4:5:6:7:8"   -> "1:2:3:4:5:6:7:8/128",
        "2001:DB8:0:1::/64" -> "2001:DB8:0:1::/64"
      )
    do assertEquals(AddressRanges.parse(written), Some(range), written)
  }

  test("what is not a range is refused, and a name is never looked up") {
    for written <- Vector(
        "",
        "office",
        "localhost",
        "203.0.113.0/33",
        "203.0.113.0/",
        "203.0.113.0/-1",
        "203.0.113.0/24/8",
        "203.0.113",
        "203.0.113.256",
        "203.0.113.09",
        "2001:db8::/129",
        "2001:db8::1::2",
        "2001:db8",
        ":::",
        "1:2:3:4:5:6:7:8:9",
        "1:2:3:4:5:6:7::8",
        "12345::",
        "fe80::1%eth0"
      )
    do assertEquals(AddressRanges.parse(written), None, written)
  }

  test("a list is every range in it, or every item that is not one") {
    assertEquals(AddressRanges.list(""), Right(Vector.empty))
    assertEquals(
      AddressRanges.list("203.0.113.0/24, 2001:db8::/32,,203.0.113.0/24"),
      Right(Vector("203.0.113.0/24", "2001:db8::/32"))
    )
    assertEquals(
      AddressRanges.list("203.0.113.0/24,office,10.0.0.0/99"),
      Left(Vector("office", "10.0.0.0/99"))
    )
  }
