package ankka.controlplane.leaves

import ankka.controlplane.api.{LeaveEnd, LeaveTerms, ServiceName}
import ankka.controlplane.leaves.LeaveEvent.*
import ankka.http.{Acting, VerifiedLeave}
import ankka.testkit.LogCapturing

import java.time.{Clock, Duration, Instant, ZoneOffset}

/**
 * The standing leaves of one node (feature 073): what its fold keeps, and that a leave given or
 * ended on this node is known here at once, whatever the live query has yet to say.
 */
class LeaveIndexSuite extends munit.FunSuite with LogCapturing:

  private val now   = Instant.parse("2026-12-24T09:00:00Z")
  private val bound = now.plus(Duration.ofHours(8))
  private val smith = LeaveService("meetings", "smith", "acme")
  private val ada   = LeaveGiver("ada", None, "https://auth.example.test/realms/ankka")
  private val asked = LeaveAsked(smith, LeaveTerms(reference = "meeting-42"), now.plusSeconds(600))
  private val answered = LeaveGiven(ada, bound)

  private def index(at: Instant = now) = new LeaveIndex(Clock.fixed(at, ZoneOffset.UTC))

  private def token(
      leave: String = "l1",
      subject: String = "ada",
      service: String = "smith",
      expires: Instant = now.plusSeconds(300)
  ) = VerifiedLeave(
    subject,
    None,
    ada.issuer,
    Acting("meetings", service, leave, "meeting-42"),
    None,
    expires
  )

  test("a given leave admits its service, for its person, and nobody else") {
    val i = index()
    i.applyEvent("l1", asked)
    assert(!i.admits(token()), "asked and not answered")
    i.applyEvent("l1", answered)
    assert(i.admits(token()))
    assert(!i.admits(token(leave = "l2")))
    assert(!i.admits(token(subject = "bob")))
    assert(!i.admits(token(service = "scribe")))
  }

  test("a token is refused from its own end, with no minute's grace, and at the leave's bound") {
    val late = index(now.plusSeconds(300))
    late.applyEvent("l1", asked)
    late.applyEvent("l1", answered)
    assert(!late.admits(token()))
    val over = index(bound)
    over.applyEvent("l1", asked)
    over.applyEvent("l1", answered)
    assert(!over.admits(token(expires = bound.plusSeconds(60))))
  }

  test("declined, lapsed and ended leaves admit nothing") {
    Vector(
      Vector(asked, LeaveDeclined(ada)),
      Vector(asked, LeaveLapsed()),
      Vector(asked, answered, LeaveEnded(LeaveEnd.ByPerson))
    ).foreach { events =>
      val i = index()
      events.foreach(i.applyEvent("l1", _))
      assert(!i.admits(token()), events.toString)
    }
  }

  test("given on this node, it is admitted before the journal says so") {
    val i = index()
    i.admit(
      Leave("l1", Some(LeaveState.Given), smith, person = Some(ada), bound = Some(bound))
    )
    assert(i.admits(token()))
  }

  test("ended on this node, it stays refused though its giving is still on the way") {
    val i = index()
    i.applyEvent("l1", asked)
    i.evict("l1")
    i.applyEvent("l1", answered)
    assert(!i.admits(token()))
    val whole = Leave("l1", Some(LeaveState.Given), smith, person = Some(ada), bound = Some(bound))
    i.admit(whole)
    assert(!i.admits(token()))
  }

  test("a node is not ready until it has replayed the leaves") {
    val i = index()
    assertEquals(i.readiness.map(_()), Some(false))
    i.markCaughtUp()
    assertEquals(i.readiness.map(_()), Some(true))
  }

  test(
    "a standing leave names the services it allows changes at, and a read-only one none"
  ) {
    val core  = ServiceName("instance", "core")
    val other = ServiceName("shop", "core")
    val terms = LeaveTerms(allows = "change", reference = "m", services = Vector(core))
    val i     = index()
    i.applyEvent("l1", LeaveAsked(smith, terms, now.plusSeconds(600)))
    assert(!i.names("l1", core), "asked and not answered")
    i.applyEvent("l1", answered)
    assert(i.names("l1", core))
    assert(!i.names("l1", other))
    assert(!i.names("l2", core))
    i.applyEvent("l3", asked)
    i.applyEvent("l3", answered)
    assert(!i.names("l3", core))
  }

  test("a leave names its services for ten minutes after it is over, and no longer") {
    val core  = ServiceName("instance", "core")
    val terms = LeaveTerms(allows = "change", reference = "m", services = Vector(core))
    def given_(i: LeaveIndex, id: String): Unit =
      i.applyEvent(id, LeaveAsked(smith, terms, now.plusSeconds(600)))
      i.applyEvent(id, answered)
    var at    = now
    val clock = new java.time.Clock:
      def instant()                                                  = at
      def getZone                                                    = java.time.ZoneOffset.UTC
      override def withZone(zone: java.time.ZoneId): java.time.Clock = this
    val i = LeaveIndex(clock)
    given_(i, "ended")
    given_(i, "evicted")
    given_(i, "left")
    i.applyEvent("ended", LeaveEnded(LeaveEnd.ByPerson, None, Some(now)))
    i.evict("evicted")
    at = now.plusSeconds(599)
    Vector("ended", "evicted", "left").foreach(id => assert(i.names(id, core), id))
    assert(!i.names("ended", ServiceName("shop", "core")))
    at = now.plusSeconds(600)
    Vector("ended", "evicted").foreach(id => assert(!i.names(id, core), id))
    // One nothing has ended is over at its bound.
    at = bound.plusSeconds(599)
    assert(i.names("left", core))
    at = bound.plusSeconds(600)
    assert(!i.names("left", core))
    // Replayed by a node that starts later: the end is when it was, not when it was read.
    at = now.plusSeconds(601)
    val later = LeaveIndex(clock)
    given_(later, "ended")
    later.applyEvent("ended", LeaveEnded(LeaveEnd.ByPerson, None, Some(now)))
    assert(!later.names("ended", core))
  }
