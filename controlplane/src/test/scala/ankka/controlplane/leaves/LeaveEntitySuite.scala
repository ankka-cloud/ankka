package ankka.controlplane.leaves

import ankka.runtime.leaves.LeaveCodes
import ankka.controlplane.api.{LeaveEnd, LeaveTerms}
import ankka.controlplane.domain.{Actor, Attribution}
import ankka.controlplane.leaves.LeaveEvent.*
import ankka.core.{ErrorCode, Metadata}
import ankka.testkit.{EventSourcedTestKit, LogCapturing}

import java.time.{Duration, Instant}

/**
 * A leave's whole life (feature 073, data-model.md): every row of its state table, and every order
 * of give, decline, lapse and end, which is what makes "answered at most once" and "no token under
 * an ended leave" hold.
 */
class LeaveEntitySuite extends munit.FunSuite with LogCapturing:

  private val start  = Instant.parse("2026-12-24T09:00:00Z")
  private val smith  = LeaveService("meetings", "smith", "acme")
  private val ada    = LeaveGiver("ada", Some("Ada"), "https://auth.example.test/realms/ankka")
  private val terms  = LeaveTerms(reference = "meeting-42")
  private val eight  = Duration.ofHours(8)
  private val lapses = start.plus(Leave.OpenFor)

  private def by(subject: String, at: Instant): Metadata =
    Attribution(Actor(subject, Some(subject)), at).metadata

  private def kit(code: String = "WDJB-MJHT") =
    EventSourcedTestKit.of(LeaveEntity, LeaveCodes.leaveOf(code).get)

  private type Kit = EventSourcedTestKit[LeaveEntity, Leave, LeaveEvent]

  private def asked(): Kit =
    val k = kit()
    k.call(LeaveEntity.ask, by("service:meetings/smith", start))(AskLeave(smith, terms)): Unit
    k

  private def give(k: Kit, at: Instant = start, who: LeaveGiver = ada) =
    k.call(LeaveEntity.give, by(who.subject, at))(GiveLeave(who, eight.toSeconds))
  private def decline(k: Kit, at: Instant = start) =
    k.call(LeaveEntity.decline, by("ada", at))(ada)
  private def lapse(k: Kit, at: Instant) = k.call(LeaveEntity.lapse, by("platform", at))
  private def end(k: Kit, how: LeaveEnd, at: Instant = start) =
    k.call(LeaveEntity.end, by("someone", at))(how)
  private def standing(k: Kit, at: Instant, project: String = "meetings", name: String = "smith") =
    k.call(LeaveEntity.standing)(StandingAsk(project, name, at))

  private def granted(): Kit = { val k = asked(); give(k): Unit; k }

  test("asked, a leave is open for ten minutes and is under no code twice") {
    val k = asked()
    assertEquals(k.currentState.state, Some(LeaveState.Asked))
    assertEquals(k.currentState.openUntil, Some(lapses))
    assertEquals(k.currentState.askedAt, Some(start))
    val again = k.call(LeaveEntity.ask, by("x", start))(AskLeave(smith, terms))
    assertEquals(again.error.code, ErrorCode.Conflict)
    // No token under a request nobody has answered.
    assertEquals(standing(k, start).error.code, ErrorCode.NotFound)
  }

  test("terms that cannot be asked for are refused, whoever asks") {
    Vector(
      terms.copy(allows = "write")      -> "a leave allows 'read' or 'change'",
      terms.copy(allows = "change")     -> "a leave that allows changes names the services",
      terms.copy(reference = " ")       -> "a leave needs a reference",
      terms.copy(reference = "x" * 201) -> "a reference is at most 200 characters",
      terms.copy(lasts = Some(0))       -> "a leave lasts longer than no time",
      terms.copy(organizations = Some(Vector.empty)) -> "name at least one organization"
    ).foreach { (wrong, words) =>
      val result = kit().call(LeaveEntity.ask, by("x", start))(AskLeave(smith, wrong))
      assert(result.errorMessage.startsWith(words), result.errorMessage)
      assert(!result.persisted)
    }
  }

  test("given, it holds who gave it and ends by itself its length after") {
    val k = granted()
    val l = k.currentState
    assertEquals(
      (l.state, l.person, l.givenAt, l.bound),
      (Some(LeaveState.Given), Some(ada), Some(start), Some(start.plus(eight)))
    )
    assertEquals(standing(k, start.plus(eight).minusSeconds(1)).replyValue.person, Some(ada))
    val late = standing(k, start.plus(eight))
    assertEquals(
      (late.error.code, late.errorMessage),
      (ErrorCode.Conflict, "the leave was ended at its bound")
    )
  }

  test("a request is answered once: any later answer is one to a code never issued") {
    val never = give(kit()).error
    assertEquals((never.code, never.message), (ErrorCode.NotFound, Leave.NotOpen))
    val answered = Vector(
      granted(),
      { val k = asked(); decline(k): Unit; k },
      { val k = asked(); lapse(k, lapses): Unit; k },
      { val k = granted(); end(k, LeaveEnd.ByPerson): Unit; k }
    )
    answered.foreach { k =>
      val before = k.currentState
      Vector(give(k, who = ada.copy(subject = "bob")), decline(k)).foreach { again =>
        assertEquals((again.error.code, again.errorMessage), (never.code, never.message))
        assert(!again.persisted)
      }
      assertEquals(k.currentState, before)
    }
  }

  test("an answer after the open time is a lapse, recorded once, whichever came first") {
    Vector[Kit => ankka.testkit.CommandResult[Leave, LeaveEvent, Leave]](
      give(_, lapses),
      decline(_, lapses),
      lapse(_, lapses)
    ).foreach { late =>
      val k      = asked()
      val result = late(k)
      assertEquals(result.replyValue.state, Some(LeaveState.Lapsed))
      assertEquals(result.events.size, 1)
      assertEquals(k.currentState.person, None)
      assert(!lapse(k, lapses.plusSeconds(60)).persisted)
    }
    // Read before anything recorded it.
    assertEquals(asked().currentState.asOf(lapses).state, Some(LeaveState.Lapsed))
  }

  test("the timer records nothing before its time, and nothing on an answered request") {
    val k     = asked()
    val early = lapse(k, lapses.minusSeconds(1))
    assert(!early.persisted)
    assertEquals(early.replyValue.due, Some(lapses))
    give(k): Unit
    // The timer set for the open time, late: the leave stands, and is due at its bound.
    val stale = lapse(k, lapses)
    assert(!stale.persisted)
    assertEquals(stale.replyValue.due, Some(start.plus(eight)))
    val declined = asked()
    decline(declined): Unit
    assert(!lapse(declined, lapses).persisted)
    assertEquals(declined.currentState.due, None)
  }

  test("at its bound the end is recorded once, at the bound and by nobody") {
    val k      = granted()
    val result = lapse(k, start.plus(eight).plusSeconds(30))
    assertEquals(result.events, Vector(LeaveEnded(LeaveEnd.AtBound, None, Some(start.plus(eight)))))
    assert(!lapse(k, start.plus(eight).plusSeconds(60)).persisted)
    assert(!end(k, LeaveEnd.ByPerson, start.plus(eight).plusSeconds(90)).persisted)
  }

  test("ended, however it was, no token is issued and the refusal says how") {
    LeaveEnd.values.foreach { how =>
      val k = granted()
      end(k, how, start.plusSeconds(5)): Unit
      assertEquals(k.currentState.ended.map(e => (e.how, e.at)), Some((how, start.plusSeconds(5))))
      val refused = standing(k, start.plusSeconds(6))
      assertEquals((refused.error.code, refused.errorMessage), (ErrorCode.Conflict, how.sentence))
    }
  }

  test("ending an ended leave changes nothing and answers how it ended") {
    val k = granted()
    end(k, LeaveEnd.ByPerson): Unit
    val again = end(k, LeaveEnd.ByService, start.plusSeconds(60))
    assert(!again.persisted)
    assertEquals(again.replyValue.ended.map(_.how), Some(LeaveEnd.ByPerson))
  }

  test("ended by someone after its bound, it was ended at its bound") {
    val k = granted()
    val r = end(k, LeaveEnd.ByPerson, start.plus(eight).plusSeconds(1))
    assertEquals(
      r.replyValue.ended.map(e => (e.how, e.at)),
      Some((LeaveEnd.AtBound, start.plus(eight)))
    )
  }

  test("only a leave that was given can be ended") {
    Vector(kit(), asked(), { val k = asked(); decline(k): Unit; k }).foreach { k =>
      val r = end(k, LeaveEnd.ByPerson)
      assertEquals((r.error.code, r.errorMessage), (ErrorCode.NotFound, Leave.NoSuchLeave))
    }
  }

  test("a leave given to one service is no leave to another, ended or not") {
    val k = granted()
    Vector(("meetings", "scribe"), ("shop", "smith")).foreach { (project, name) =>
      assertEquals(standing(k, start, project, name).errorMessage, Leave.NoSuchLeave)
    }
    end(k, LeaveEnd.ByPerson): Unit
    assertEquals(standing(k, start, "meetings", "scribe").error.code, ErrorCode.NotFound)
  }

  test("a leave that is over is forgotten ninety days after, and no other is") {
    val kept                        = Leave.KeptFor
    def forget(k: Kit, at: Instant) = k.call(LeaveEntity.forget, by("platform", at))
    val over                        = Vector(
      { val k = granted(); end(k, LeaveEnd.ByPerson, start.plusSeconds(60)): Unit; k } ->
        start.plusSeconds(60),
      { val k = asked(); decline(k): Unit; k }       -> lapses,
      { val k = asked(); lapse(k, lapses): Unit; k } -> lapses
    )
    over.foreach { (k, ended) =>
      assertEquals(k.currentState.keptUntil, Some(ended.plus(kept)))
      forget(k, ended.plus(kept).minusSeconds(1)): Unit
      assert(!k.isDeleted, k.currentState.toString)
      forget(k, ended.plus(kept)): Unit
      assert(k.isDeleted, k.currentState.toString)
    }
    // One in hand is not over, however long ago it was asked for or given: its times decide first.
    Vector(asked(), granted()).foreach { k =>
      assertEquals(k.currentState.keptUntil, None)
      forget(k, start.plus(kept).plus(kept)): Unit
      assert(!k.isDeleted, k.currentState.toString)
    }
  }

  test("two leaves of one person to one service are two leaves, each ended alone") {
    val first  = granted()
    val second = kit("BCDF-GHJK")
    second.call(LeaveEntity.ask, by("s", start))(
      AskLeave(smith, terms.copy(reference = "meeting-43"))
    ): Unit
    give(second): Unit
    assertNotEquals(first.entityId, second.entityId)
    end(first, LeaveEnd.ByPerson): Unit
    assertEquals(standing(second, start).replyValue.terms.reference, "meeting-43")
  }

  test("a code is eight letters that spell nothing, and is read however it is typed") {
    val codes = Vector.fill(200)(LeaveCodes.next())
    codes.foreach(c => assert(c.matches("[BCDFGHJKLMNPQRSTVWXZ]{4}-[BCDFGHJKLMNPQRSTVWXZ]{4}"), c))
    assertEquals(codes.distinct.size, 200)
    val leave = LeaveCodes.leaveOf("WDJB-MJHT")
    assert(leave.exists(LeaveCodes.isLeave), leave.toString)
    Vector("wdjbmjht", " wdjb mjht ", "WDJBMJHT").foreach(t =>
      assertEquals(LeaveCodes.leaveOf(t), leave)
    )
    Vector("", "WDJB-MJH", "WDJB-MJHA", "WDJB-MJHTT", "../../..").foreach(t =>
      assertEquals(LeaveCodes.leaveOf(t), None)
    )
  }
