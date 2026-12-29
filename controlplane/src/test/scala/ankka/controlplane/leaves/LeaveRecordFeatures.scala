package ankka.controlplane.leaves

import ankka.controlplane.api.*
import ankka.controlplane.api.Wire.given
import ankka.controlplane.application.ServiceEntity
import ankka.controlplane.domain.{ActingRecord, Actor, Attribution, ServiceKey}
import ankka.core.EntityId
import ankka.runtime.JournalRecord
import ankka.runtime.leaves.LeaveCodes
import com.github.plokhotnyuk.jsoniter_scala.core.readFromString
import org.apache.pekko.persistence.query.PersistenceQuery
import org.apache.pekko.persistence.r2dbc.query.scaladsl.R2dbcReadJournal
import org.apache.pekko.stream.scaladsl.Sink

import scala.concurrent.Await
import scala.concurrent.duration.DurationInt

/** `features/leaves/record.feature`, over the control plane in this JVM (`LeavesHarness`). */
class LeaveRecordFeatures extends LeaveSteps("../features/leaves/record.feature"):

  private val named = NamedServices(world)

  override def beforeAll(): Unit =
    super.beforeAll()
    named.start()

  override def afterAll(): Unit =
    named.stop()
    super.afterAll()

  override def beforeEach(context: BeforeEach): Unit =
    super.beforeEach(context)
    named.begin()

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

  // ── a leave that allows changes (feature 074) ─────────────────────────────

  private def serves(name: String, proj: String): Unit =
    service(name, proj, acts = false)
    named.is(name, id(proj))

  Given(
    "a deployed service {string} in {string} with an authenticated route {string} that is marked as changing for a person and an authenticated route {string}"
  ) { (name: String, proj: String, marked: String, other: String) =>
    serves(name, proj)
    assert(named.declared(name, marked).changesForPerson)
    assert(!named.declared(name, other).changesForPerson)
  }
  Given(
    "a deployed service {string} in {string} with an authenticated route {string} that is marked as changing for a person"
  ) { (name: String, proj: String, marked: String) =>
    serves(name, proj)
    assert(named.declared(name, marked).changesForPerson)
  }
  Given("a deployed service {string} in {string} with an authenticated route {string}") {
    (name: String, proj: String, route: String) =>
      serves(name, proj)
      assert(named.declared(name, route).reads)
  }
  Given(
    "a deployed service {string} in {string} with an authenticated route {string} that is marked as changing for a person and whose handler records an event"
  ) { (name: String, proj: String, marked: String) =>
    serves(name, proj)
    assert(named.declared(name, marked).changesForPerson)
    named.recording = true
  }

  private def sent(from: String, times: Int, route: String, to: String, reference: String) =
    val under = world.tokenUnder(leaveFor(reference))
    (1 to times).map { _ =>
      named.send(to, route, under, ankka.http.Caller.Service(id(projectOf(from)), from))._1
    }.toVector

  Given(
    "{string} has sent {string} requests to the route {string} and {string} requests to the route {string} of {string} with a token under the leave with the reference \"meeting-43\""
  ) {
    (
        from: String,
        times: String,
        route: String,
        others: String,
        other: String,
        to: String
    ) =>
      // A step takes six values at most, so the one leave of the scenario is named in its words.
      val reference = "meeting-43"
      assertEquals(sent(from, times.toInt, route, to, reference).toSet, Set(200))
      assertEquals(sent(from, others.toInt, other, to, reference).toSet, Set(403))
  }
  Given(
    "{string} has sent {string} requests to the route {string} of {string} with a token under the leave with the reference {string}"
  ) { (from: String, times: String, route: String, to: String, reference: String) =>
    assertEquals(sent(from, times.toInt, route, to, reference).toSet, Set(200))
  }
  When(
    "{string} sends a request to the route {string} of {string} with a token under the leave with the reference {string}"
  ) { (from: String, route: String, to: String, reference: String) =>
    assertEquals(sent(from, 1, route, to, reference), Vector(200))
  }
  Given("{string} has ended the leave with the reference {string}") {
    (who: String, reference: String) => endsOne(who, leaveFor(reference))
  }

  private var changesOf = ""

  private def readChanges(who: String, reference: String): (Int, String) =
    changesOf = reference
    val path   = s"/leaves/${leaveFor(reference).id}/changes"
    val answer =
      if services.contains(who) then cp.sendAsService("GET", path, None, id(projectOf(who)), who)
      else cp.send("GET", path, as = id(who))
    shown += who -> answer
    answered = answer
    answer

  /** What the counts are once every service has told what it counted, after the read above. */
  private def changed(reference: String): Vector[(String, String, Long, Long)] =
    named.report()
    world
      .read[LeaveChangeCounts](readChanges("smith", reference))
      .services
      .map(s => (s.project, s.name, s.answered, s.refused))

  When("{string} reads the change counts of the leave with the reference {string}") {
    (who: String, reference: String) => readChanges(who, reference): Unit
  }
  Then(
    "within {string} seconds the change counts show the service {string} of {string} answered {string} times"
  )((_: String, name: String, proj: String, times: String) => answers(name, proj, times))
  Then("the change counts show the service {string} of {string} answered {string} times") {
    (name: String, proj: String, times: String) => answers(name, proj, times)
  }
  private def answers(name: String, proj: String, times: String): Unit =
    assertEquals(
      changed(changesOf).map(c => (c._1, c._2, c._3)),
      Vector((id(proj), name, times.toLong))
    )
  Then("the change counts show the service {string} of {string} refused {string} times") {
    (name: String, proj: String, times: String) =>
      assertEquals(
        changed(changesOf).map(c => (c._1, c._2, c._4)),
        Vector((id(proj), name, times.toLong))
      )
  }
  When(
    "{string}, {string} and {string} each read the change counts of the leave with the reference {string}"
  ) { (a: String, b: String, c: String, reference: String) =>
    Vector(a, b, c).foreach(readChanges(_, reference): Unit)
  }
  Then("{string} and {string} are shown the change counts") { (a: String, b: String) =>
    Vector(a, b).foreach { who =>
      val counts = world.read[LeaveChangeCounts](shown(who))
      assertEquals(counts.leave, leaveFor(changesOf).id)
      // Named, and nothing told of it yet.
      assertEquals(counts.services, Vector(ServiceChanges(id("shop"), "core", 0, 0)))
    }
  }
  When("{string} seconds have passed") { (seconds: String) =>
    world.advance(java.time.Duration.ofSeconds(seconds.toLong))
  }
  Then("the change counts of the leave with the reference {string} show nothing") {
    (reference: String) =>
      assertEquals(changed(reference).map(c => (c._3, c._4)), Vector((0L, 0L)))
  }

  Then("the attribution of the event names {string}") { (person: String) =>
    assert(named.recorded.last.startsWith(s"${id(person)} by "), named.recorded.toString)
  }
  Then("the attribution names the acting service {string} of {string} and the reference {string}") {
    (name: String, proj: String, reference: String) =>
      assert(
        named.recorded.last.endsWith(s" by ${id(proj)}/$name for $reference"),
        named.recorded.toString
      )
  }

  Then("the record names the service {string} of {string} and that the leave allows changes") {
    (name: String, proj: String) =>
      val services = Vector(ServiceName(id(proj), name))
      val leave    = LeaveCodes.leaveOf(code).get
      // The journal, which is the record, and what the person is shown of it.
      journal(LeaveEntity.componentId.toString, leave)
        .map(r => LeaveEntity.eventSerializer.fromBytes(r.payload))
        .head match
        case LeaveEvent.LeaveAsked(_, terms, _, _, _) =>
          assertEquals((terms.allows, terms.services), (LeaveTerms.Change, services))
        case other => fail(other.toString)
      val listed = cp.eventually("it is listed") {
        world.listed(id("ada")).find(_.id == leave)
      }
      assertEquals((listed.allows, listed.services), (LeaveTerms.Change, services))
  }
