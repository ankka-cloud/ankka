package ankka.sdk

import java.time.Instant

/** A token under a leave opens what the leave opens, so it is never written where it is logged. */
class LeaveTokenSuite extends munit.FunSuite:

  test("a token is printed without its value, alone and inside what holds it") {
    val token = LeaveToken("eyJhbGciOi.secret.signature", Instant.parse("2026-12-25T10:05:00Z"))
    Vector(token.toString, Some(token).toString, s"$token", Vector(token).toString).foreach {
      printed =>
        assert(!printed.contains("secret"), printed)
        assert(printed.contains("2026-12-25T10:05:00Z"), printed)
    }
  }
