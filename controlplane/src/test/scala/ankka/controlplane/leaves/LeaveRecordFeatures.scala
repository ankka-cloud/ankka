package ankka.controlplane.leaves

import ankka.controlplane.api.*
import ankka.controlplane.api.Wire.given
import ankka.controlplane.application.ServiceEntity
import ankka.controlplane.domain.{ActingRecord, Actor, Attribution, ServiceKey}
import ankka.core.EntityId
import ankka.runtime.JournalRecord
import com.github.plokhotnyuk.jsoniter_scala.core.readFromString
import org.apache.pekko.persistence.query.PersistenceQuery
import org.apache.pekko.persistence.r2dbc.query.scaladsl.R2dbcReadJournal
import org.apache.pekko.stream.scaladsl.Sink

import scala.concurrent.Await
import scala.concurrent.duration.DurationInt

/** `features/leaves/record.feature`, over the control plane in this JVM (`LeavesHarness`). */
class LeaveRecordFeatures extends LeaveSteps("../features/leaves/record.feature"):

  private var shown = Map.empty[String, (Int, String)]

  private def readCounts(who: String): (Int, String) =
    val path   = s"/leaves/${theLeave.id}/reads"
    val answer =
      if services.contains(who) then cp.sendAsService("GET", path, None, id(projectOf(who)), who)
      else cp.send("GET", path, as = id(who))
    shown += who -> answer
    answered = answer
    answer

  private def counted: Vector[(String, Long, Long)] =
    world
      .read[LeaveReadCounts](readCounts("smith"))
      .readings
      .map(r => (r.reading, r.answered, r.refused))

  private def reading(project: String): String = s"GET /projects/${id(project)}"

  private def readUnder(project: String, times: Int, status: Int): Unit =
    if token.isEmpty then takeToken(theLeave)
    (1 to times).foreach { _ =>
      assertEquals(world.under(token, "GET", s"/projects/${id(project)}?n=1")._1, status)
    }

  // ── counts ────────────────────────────────────────────────────────────────

  Given(
    "{string} has asked for the project {string} {string} times and for the project {string} {string} times with a token under the leave"
  ) { (_: String, one: String, times: String, other: String, otherTimes: String) =>
    readUnder(one, times.toInt, 200)
    readUnder(other, otherTimes.toInt, 404)
  }
  Given("{string} has asked for the project {string} {string} times with a token under the leave") {
    (_: String, project: String, times: String) => readUnder(project, times.toInt, 200)
  }
  When("{string} reads the read counts of the leave")((who: String) => readCounts(who): Unit)
  Then("within {string} seconds the read counts show the project {string} answered {string} times") {
    (_: String, project: String, times: String) =>
      // Counted before it is answered, so there is nothing to wait for; and exactly these reads.
      assert(counted.contains((reading(project), times.toLong, 0L)), counted.toString)
  }
  Then("the read counts show the project {string} refused {string} times") {
    (project: String, times: String) =>
      assert(counted.contains((reading(project), 0L, times.toLong)), counted.toString)
      assertEquals(counted.size, 2)
  }
  Then("the read counts show the project {string} answered {string} times") {
    (project: String, times: String) =>
      val counts = world.read[LeaveReadCounts](answered)
      assertEquals(
        counts.readings.map(r => (r.reading, r.answered, r.refused)),
        Vector((reading(project), times.toLong, 0L))
      )
  }

  When("{string}, {string} and {string} each read the read counts of the leave") {
    (a: String, b: String, c: String) =>
      readUnder("shop", 1, 200)
      Vector(a, b, c).foreach(readCounts(_): Unit)
  }
  Then("{string} and {string} are shown the read counts") { (a: String, b: String) =>
    Vector(a, b).foreach { who =>
      assertEquals(
        world.read[LeaveReadCounts](shown(who)).readings.map(_.reading),
        Vector(reading("shop")),
        who
      )
    }
  }
  Then("{string} is given the same answer as for a leave that never existed") { (who: String) =>
    assertEquals(shown(who)._1, 404)
    assertEquals(shown(who), cp.send("GET", s"/leaves/${"0" * 64}/reads", as = id(who)))
    // Nor another service of the same project.
    assertEquals(
      cp.sendAsService(
        "GET",
        s"/leaves/${theLeave.id}/reads",
        None,
        id("meetings"),
        "scribe"
      ),
      shown(who)
    )
  }

  Given("the read counts of the leave show nothing")(() => assertEquals(counted, Vector.empty))
  When("{string} asks for the project {string} with her own token") {
    (person: String, project: String) =>
      assertEquals(cp.send("GET", s"/projects/${id(project)}", as = id(person))._1, 200)
  }

  // ── the leave's own record ────────────────────────────────────────────────

  When("{string} gives the leave")((person: String) => gives(person))
  When("{string} declines the leave") { (person: String) =>
    assertEquals(world.decline(id(person), code)._1, 204)
  }
  When("{string} gives the leave and then ends it") { (person: String) =>
    gives(person)
    ends(person)
  }

  private def recorded(
      person: String,
      name: String,
      project: String,
      reference: String,
      state: LeaveState
  ): Leave =
    val held = cp.components
      .forEventSourcedEntity(EntityId(ankka.runtime.leaves.LeaveCodes.leaveOf(code).get))
      .call(LeaveEntity.get)
      .invoke()
    assertEquals(held.state, Some(state))
    assertEquals(held.person.map(_.subject), Some(id(person)))
    assert(held.service.is(id(project), name), held.service.toString)
    assertEquals(held.terms.reference, reference)
    held

  /** What was journalled last, with who and when, as an auditor of the journal reads it. */
  private def lastEvent(leave: Leave): LeaveEvent =
    val journal = PersistenceQuery(cp.system)
      .readJournalFor[R2dbcReadJournal](R2dbcReadJournal.Identifier)
    given org.apache.pekko.actor.typed.ActorSystem[?] = cp.system
    val events                                        = Await.result(
      journal
        .currentEventsByPersistenceId(s"${LeaveEntity.componentId}|${leave.id}", 0L, Long.MaxValue)
        .runWith(Sink.seq),
      30.seconds
    )
    events.last.event match
      case record: JournalRecord => LeaveEntity.eventSerializer.fromBytes(record.payload)
      case other                 => fail(s"not a record: $other")

  Then(
    "it is recorded that {string} gave a leave for {string} of {string} with the reference {string}, and when"
  ) { (person: String, name: String, project: String, reference: String) =>
    val held = recorded(person, name, project, reference, LeaveState.Given)
    assertEquals(held.givenAt, Some(now))
    lastEvent(held) match
      case LeaveEvent.LeaveGiven(_, _, actor, at) =>
        assertEquals((actor.map(_.subject), at), (Some(id(person)), Some(now)))
      case other => fail(other.toString)
  }
  Then(
    "it is recorded that {string} declined a leave for {string} of {string} with the reference {string}, and when"
  ) { (person: String, name: String, project: String, reference: String) =>
    lastEvent(recorded(person, name, project, reference, LeaveState.Declined)) match
      case LeaveEvent.LeaveDeclined(_, actor, at) =>
        assertEquals((actor.map(_.subject), at), (Some(id(person)), Some(now)))
      case other => fail(other.toString)
  }
  Then(
    "it is recorded that {string} ended a leave for {string} of {string} with the reference {string}, and when"
  ) { (person: String, name: String, project: String, reference: String) =>
    val held = recorded(person, name, project, reference, LeaveState.Ended)
    assertEquals(
      held.ended.map(e => (e.how, e.by.map(_.subject), e.at)),
      Some((LeaveEnd.ByPerson, Some(id(person)), now))
    )
  }

  // ── a history ─────────────────────────────────────────────────────────────

  private var history = Vector.empty[HistoryEntry]

  Given(
    "a line of history whose actor is {string}, acting under a leave given to {string} of {string} with the reference {string}"
  ) { (person: String, name: String, project: String, reference: String) =>
    // No leave changes anything yet, so the line is written as an endpoint would write one: with
    // the attribution of a request a service sent for the person.
    val acting = ActingRecord(id(project), name, reference, theLeave.id)
    cp.components
      .forEventSourcedEntity(EntityId(ServiceKey(id(project), name).id))
      .call(ServiceEntity.pause)
      .withMetadata(
        Attribution(Actor(id(person), Some(person), acting = Some(acting)), now).metadata
      )
      .invoke(): Unit
  }
  When("a member reads the history") { () =>
    history = readFromString[Vector[HistoryEntry]](
      cp.send("GET", s"/services/${id("meetings")}/smith/history", as = id("ada"))._2
    )
  }
  Then(
    "the line of history shows {string}, the acting service {string} of {string} and the reference {string}"
  ) { (person: String, name: String, project: String, reference: String) =>
    val line = history.find(_.kind == "paused").getOrElse(fail(history.toString))
    assertEquals(
      line.actor,
      Some(
        HistoryActor(
          id(person),
          Some(person),
          acting = Some(ActingService(id(project), name, reference, theLeave.id))
        )
      )
    )
    val printed = ankka.cli.Output.history(history, ankka.cli.Format.Table)
    assert(printed.contains(s"$person via $name of ${id(project)} ($reference)"), printed)
  }
