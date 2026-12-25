package ankka.http

import java.security.PublicKey
import java.time.{Clock, Instant, ZoneId, ZoneOffset}
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}

/**
 * The tokens the control plane signs, as a service verifies them (feature 073): a token under a
 * leave proves the person, the acting service and the leave, or it proves nothing; and a machine's
 * is what it was.
 */
class PlatformTokensSuite extends munit.FunSuite:

  private val issuer   = "https://api.example.test"
  private val signer   = MachineTokenSigner()
  private val platform = PlatformTokens.withKeys(issuer, Map(signer.kid -> signer.publicKey))
  private val leaves   = LeaveTokens(platform)
  private val machines = MachineTokens(platform)

  private def signed(claims: String) = signer.sign(claims)

  test("a token under a leave proves the person, the acting service and the leave") {
    val now   = Instant.now()
    val token = signed(
      signer.leaveClaims(
        issuer,
        now = now,
        leave = Some(MachineTokenSigner.leave(organizations = Some(Vector("acme"))))
      )
    )
    val expected = VerifiedLeave(
      "ada",
      Some("Ada Owner"),
      MachineTokenSigner.PersonIssuer,
      Acting("meetings", "smith", "leave-1", "meeting-42", "read"),
      Some(Vector("acme")),
      Instant.ofEpochSecond(now.getEpochSecond + 300)
    )
    assertEquals(leaves.verify(token), Right(expected))
    assertEquals(leaves.leaveOf(token, Caller.Local), Some(expected))
  }

  test("a token under a leave proves nothing sent by anyone but the service it names") {
    val token = signed(signer.leaveClaims(issuer))
    assert(leaves.leaveOf(token, Caller.Service("meetings", "smith")).isDefined)
    Vector(
      Caller.Service("meetings", "scribe"),
      Caller.Service("shop", "smith"),
      Caller.Gateway,
      Caller.Machine("m-1", "ci")
    ).foreach(sender => assertEquals(leaves.leaveOf(token, sender), None, sender.toString))
  }

  test("a leave that names no organization reaches every one of the person's") {
    assertEquals(
      leaves.leaveOf(signed(signer.leaveClaims(issuer)), Caller.Local).map(_.organizations),
      Some(None)
    )
  }

  private val stranger = MachineTokenSigner()

  private def faults: Vector[(String, String, String)] =
    val now    = Instant.now()
    val claims = signer.leaveClaims(issuer)
    Vector(
      ("not three parts", "not.a", "not a signed token"),
      (
        "another issuer's",
        signed(signer.leaveClaims("https://elsewhere.test")),
        "issuer 'https://elsewhere.test' is not this installation's"
      ),
      ("another algorithm", signer.sign(claims, alg = "HS256"), "algorithm 'HS256' is not RS256"),
      ("no algorithm", signer.sign(claims, alg = "none"), "algorithm 'none' is not RS256"),
      (
        "a key not held",
        stranger.sign(claims, kidOf = "other"),
        "key 'other' is not one of the installation's"
      ),
      ("another's signature", stranger.sign(claims), "a bad signature"),
      (
        "an old one",
        signed(signer.leaveClaims(issuer, now = now.minusSeconds(361))),
        "expired"
      ),
      (
        "one not yet valid",
        signed(signer.leaveClaims(issuer, now = now.plusSeconds(120))),
        "not yet valid"
      ),
      (
        "no acting service",
        signed(signer.leaveClaims(issuer, act = None)),
        "no service acts in it"
      ),
      (
        "an actor that is no service",
        signed(signer.leaveClaims(issuer, act = Some("""{"sub":"machine:acme/smith"}"""))),
        "'machine:acme/smith' is not a service"
      ),
      ("no leave", signed(signer.leaveClaims(issuer, leave = None)), "it names no leave"),
      (
        "a leave with no issuer",
        signed(signer.leaveClaims(issuer, leave = Some(MachineTokenSigner.leave(issuer = "")))),
        "the leave it names is not whole"
      ),
      (
        "a leave with no id",
        signed(
          signer.leaveClaims(
            issuer,
            leave = Some("""{"reference":"r","allows":"read","issuer":"https://i"}""")
          )
        ),
        "the leave it names is not whole"
      ),
      (
        "a machine as the person",
        signed(signer.leaveClaims(issuer, subject = "machine:acme/robot")),
        "subject 'machine:acme/robot' is not a person"
      )
    )

  for (name, token, reason) <- faults do
    test(s"a token under a leave proves nothing: $name") {
      assertEquals(leaves.verify(token), Left(reason))
      assertEquals(leaves.leaveOf(token, Caller.Local), None)
    }

  test("a token under a leave for another audience, or of no bearer type, proves nothing") {
    val other = signer.leaveClaims(issuer).replace("""["ankka"]""", """["elsewhere"]""")
    assertEquals(leaves.verify(signed(other)), Left("audience is not 'ankka'"))
    val untyped = signer.leaveClaims(issuer).replace(""""typ":"Bearer",""", "")
    assertEquals(leaves.verify(signed(untyped)), Left("not a bearer token"))
  }

  test("a machine's token is a machine's still, and no leave; a leave's is no machine") {
    val machine = signer.token(issuer)
    assertEquals(
      machines.verify(machine),
      Right(Caller.Machine("eitheror", "affiliate-network"))
    )
    assertEquals(leaves.leaveOf(machine, Caller.Local), None)
    assertEquals(
      machines.verify(signed(signer.leaveClaims(issuer))),
      Left("subject 'ada' is not a machine")
    )
  }

  test("a token naming a key not held asks for the keys at most every thirty seconds") {
    val now     = AtomicReference(Instant.parse("2026-12-24T10:00:00Z"))
    val fetches = AtomicInteger()
    val served  = AtomicReference(Map[String, PublicKey](signer.kid -> signer.publicKey))
    val clock   = new Clock:
      def getZone: ZoneId              = ZoneOffset.UTC
      override def withZone(z: ZoneId) = this
      def instant(): Instant           = now.get
    val fetching = new PlatformTokens(
      issuer,
      () =>
        fetches.incrementAndGet(): Unit
        Some(served.get)
      ,
      clock,
      background = false
    )
    fetching.start()
    assertEquals(fetches.get, 1)
    val rotated = MachineTokenSigner("rotated")
    val token   = rotated.sign(rotated.leaveClaims(issuer, now = now.get))
    served.set(Map(signer.kid -> signer.publicKey, "rotated" -> rotated.publicKey))
    assertEquals(LeaveTokens(fetching).leaveOf(token, Caller.Local), None)
    assertEquals(LeaveTokens(fetching).leaveOf(token, Caller.Local), None)
    assertEquals(fetches.get, 1, "within thirty seconds of the last fetch, none is made")
    now.set(now.get.plusSeconds(30))
    assertEquals(LeaveTokens(fetching).leaveOf(token, Caller.Local).map(_.subject), Some("ada"))
    assertEquals(fetches.get, 2)
  }
