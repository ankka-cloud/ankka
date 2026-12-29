package ankka.controlplane.leaves

import ankka.controlplane.api.*
import ankka.controlplane.api.Wire.given
import ankka.controlplane.application.{OrganizationEntity, ProjectEntity, ServiceEntity}
import ankka.controlplane.auth.{Authorization, TokenBucket}
import ankka.controlplane.domain.{Actor, Attribution, ServiceKey}
import ankka.core.{CommandError, Done, EntityId, ErrorCode, Metadata}
import ankka.http.*
import ankka.runtime.leaves.LeaveCodes

import java.time.{Clock, Duration, Instant}
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

/**
 * `/leaves` (feature 073, contracts/control-plane.md): a service asks for a leave, a person gives
 * it or declines, the service takes tokens under it, and either ends it.
 *
 * Two kinds of caller share the prefix, and each route takes one or both. A service is who its
 * certificate says and presents no token; a person presents their own. A token under a leave is
 * neither, and is refused on all of it: a leave gives no leave, ends none and lists none.
 */
final class LeaveEndpoint(
    clients: EndpointClients,
    people: Acl,
    /** The URL of the issuer that signs people in here, which a token under a leave names. */
    issuer: String,
    settings: => LeaveSettings,
    tokens: LeaveSigner,
    index: Option[LeaveIndex],
    reads: LeaveReads,
    changes: LeaveChanges,
    clock: Clock = Clock.systemUTC(),
    /** How soon every instance has heard of a leave another was given: none, where there is one. */
    heardWithin: Duration = Duration.ZERO
) extends HttpEndpoint("/leaves"):

  import LeaveEndpoint.*

  val acl: Acl = Acl.anyOf(people, Acl.allowCallers(Callers.anyService))

  override def refusesActing: Boolean = true

  private val answers   = TokenBucket(AnswersAMinute, clock)
  private val issued    = TokenBucket(TokensAMinute, clock)
  private val requests  = TokenBucket(RequestsAMinute, clock)
  private val reports   = TokenBucket(ReportsAMinute, clock)
  private val writing   = ConcurrentHashMap[String, ReentrantLock]()
  private lazy val rows = clients.viewClient.forView(LeaveRows)

  // ── the service's ─────────────────────────────────────────────────────────

  postBody("/") { (sent: LeaveTerms) =>
    val (project, name) = service()
    // A service named twice is named once. One that does not exist is not looked for: the answer
    // would tell whoever asks which services there are.
    val terms = sent.folded
    // Each request is an entity, a timer and a row: a loop in one service would fill them for all.
    requests.take(s"$project/$name").foreach(wait => throw tooMany("leaves asked for", wait))
    if !settings.admitted then throw forbidden(LeaveSettings.Refusal)
    if !declares(project, name) then
      throw forbidden(s"service '$name' does not declare that it acts for people")
    val organization = organizationOf(project).getOrElse(
      throw forbidden(s"service '$name' does not declare that it acts for people")
    )
    val standing = membership(organization, "")
    if standing.actingRefused then throw forbidden(Authorization.actingRefused(organization))
    if terms.allowsChanges then
      if !settings.changesAdmitted then throw forbidden(LeaveSettings.ChangesRefusal)
      if standing.changesRefused then throw forbidden(Authorization.changesRefused(organization))
    terms.problems.headOption.foreach(problem => throw CommandError(problem))
    val longest = settings.boundOf(terms)
    if terms.lasts.exists(_ > longest.toSeconds) then
      val leave = if terms.allowsChanges then "a leave that allows changes" else "a leave"
      throw CommandError(s"$leave lasts at most ${LeaveSettings.text(longest)}")
    val asked         = AskLeave(LeaveService(project, name, organization), terms)
    val (code, leave) = ask(asked, actorOf(project, name))
    Respond(
      LeaveRequested(
        code,
        leave.openUntil.getOrElse(clock.instant()),
        settings.addressOf(code)
      ),
      201
    )
  }

  get("/requests/{code}") { (code: String) =>
    val (project, name) = service()
    val leave           = byCode(code).filter(_.service.is(project, name)).getOrElse(throw notOpen)
    val state           = leave.state match
      case Some(LeaveState.Asked)                          => LeaveRequestState.Open
      case Some(LeaveState.Given) | Some(LeaveState.Ended) => LeaveRequestState.Given
      case Some(LeaveState.Declined)                       => LeaveRequestState.Declined
      case Some(LeaveState.Lapsed) | None                  => LeaveRequestState.Lapsed
    if state == LeaveRequestState.Given then
      LeaveOutcome(
        state,
        Some(leave.id),
        leave.person.map(p => LeavePerson(p.subject, p.display)),
        leave.bound,
        Some(leave.terms.allows),
        leave.terms.services
      )
    else LeaveOutcome(state)
  }

  postBody("/{leaveId}/token") { (leaveId: String, body: String) =>
    val (project, name) = service()
    // The leave says who the token is for. A body could only name somebody else.
    if body.trim.nonEmpty then
      throw CommandError("a token is taken under a leave, for the person who gave it: send no body")
    // The leave decides, not this node's index: an end recorded anywhere is final everywhere.
    def standing = entity(leaveId)
      .call(LeaveEntity.standing)
      .invoke(StandingAsk(project, name, clock.instant()))
    // A token opens the control plane by the index of the instance it is sent to, which for a leave
    // given a moment ago may not know it yet. The token waits for that, and nothing refuses it.
    val leave = unheard(standing.givenAt, clock.instant(), heardWithin) match
      case Duration.ZERO => standing
      case wait          =>
        Thread.sleep(wait)
        standing
    // The installation or the service's organization refuses, or the service no longer declares it,
    // and what ends leaves for that has not reached this one yet.
    val organization = organizationOf(project).map(membership(_, ""))
    if !settings.admitted || organization.exists(_.actingRefused) then
      throw CommandError(LeaveEnd.Refused.sentence, ErrorCode.Conflict)
    if leave.terms.allowsChanges &&
      (!settings.changing || organization.exists(_.changesRefused))
    then
      throw CommandError(
        LeaveEnd.sentence(LeaveEnd.Refused, Some(LeaveEnd.OfChanges)),
        ErrorCode.Conflict
      )
    if !declares(project, name) then
      throw CommandError(LeaveEnd.WithService.sentence, ErrorCode.Conflict)
    issued.take(leaveId).foreach(wait => throw tooMany("tokens asked for under this leave", wait))
    Respond(tokens.issue(leave), 200, Vector("Cache-Control" -> "no-store"))
  }

  // What an instance of a named service was asked to change under leaves. An entry of a leave that
  // does not name the caller is dropped and not said: the answer would tell it which leaves stand.
  postBody("/changes") { (report: ChangeReport) =>
    val (project, name) = service()
    reports.take(s"$project/$name").foreach(wait => throw tooMany("reports of changes", wait))
    LeaveChanges.problem(report).foreach(why => throw CommandError(why))
    val caller = ServiceName(project, name)
    val named  = report.counts.filter(c => index.exists(_.names(c.leave, caller)))
    if named.nonEmpty then
      // One of a service's reports is written at a time on a node: a service that sends many at once
      // waits on itself, and does not hold every connection the journal needs.
      val turn = writing.computeIfAbsent(s"$project/$name", _ => ReentrantLock())
      turn.lock()
      try
        changes.record(caller, report.instance, named.map(LeaveChanges.within(_, clock.instant())))
      finally turn.unlock()
    Done: Done
  }

  // ── the person's ──────────────────────────────────────────────────────────

  get("/answer/{code}") { (code: String) =>
    val leave = openTo(person(), code)
    LeaveAsked(
      service = leave.service.name,
      project = leave.service.project,
      organization = leave.service.organization,
      allows = leave.terms.allows,
      reference = leave.terms.reference,
      until = clock.instant().plusSeconds(lengthOf(leave)),
      openUntil = leave.openUntil.getOrElse(clock.instant()),
      organizations = leave.terms.organizations,
      services = leave.terms.services
    )
  }

  post("/answer/{code}/give") { (code: String) =>
    val who     = person()
    val leave   = openTo(who, code)
    val granted = entity(leave.id)
      .call(LeaveEntity.give)
      .withMetadata(by(who))
      .invoke(GiveLeave(giver(who), lengthOf(leave)))
    // Lapsed in the moment between: recorded, and answered as any code that is not open.
    if !granted.state.contains(LeaveState.Given) then throw notOpen
    index.foreach(_.admit(granted))
    granted.view.getOrElse(throw notOpen)
  }

  post("/answer/{code}/decline") { (code: String) =>
    val who      = person()
    val leave    = openTo(who, code)
    val declined =
      entity(leave.id).call(LeaveEntity.decline).withMetadata(by(who)).invoke(giver(who))
    if !declined.state.contains(LeaveState.Declined) then throw notOpen
    Done: Done
  }

  get("/") { () =>
    val who   = person()
    val now   = clock.instant()
    val since = now.minus(Leave.KeptFor)
    rows
      .ask(LeaveRows.byPerson, "person" -> who.subject, "since" -> since.toString)
      .toVector
      // The listing follows the leaves: one still standing in it is read from the leave itself, so
      // one ended a moment ago is shown as ended.
      .map(row => if row.ended.isEmpty then find(row.id).getOrElse(row) else row)
      .flatMap(_.asOf(now).view)
  }

  // ── either ────────────────────────────────────────────────────────────────

  post("/{leaveId}/end") { (leaveId: String) =>
    val leave     = mine(leaveId)
    val (how, as) = request.principal match
      case Some(p) => (LeaveEnd.ByPerson, by(p))
      case None    => (LeaveEnd.ByService, actorOf(leave.service.project, leave.service.name))
    entity(leaveId).call(LeaveEntity.end).withMetadata(as).invoke(how): Unit
    index.foreach(_.evict(leaveId))
    Done: Done
  }

  get("/{leaveId}/reads") { (leaveId: String) =>
    val leave = mine(leaveId)
    LeaveReadCounts(leave.id, reads.of(leave.id))
  }

  get("/{leaveId}/changes") { (leaveId: String) =>
    val leave = mine(leaveId)
    // A read-only leave changes nothing anywhere: there is no such thing to read of one.
    if !leave.terms.allowsChanges then throw CommandError(Leave.NoSuchLeave, ErrorCode.NotFound)
    val told = changes.of(leave.id)
    LeaveChangeCounts(
      leave.id,
      leave.terms.services.map(s =>
        told
          .find(t => t.project == s.project && t.name == s.name)
          .getOrElse(ServiceChanges(s.project, s.name, 0, 0))
      )
    )
  }

  // ── who asks ──────────────────────────────────────────────────────────────

  /** The calling service. A request that presents a person's token is the person's. */
  private def service(): (String, String) =
    (request.principal, request.caller) match
      case (None, Caller.Service(project, name)) => (project, name)
      case _ => throw forbidden("only a service asks for a leave and takes tokens under it")

  /** The person asking: signed in here, and neither a deploy token nor a machine. */
  private def person(): Principal =
    request.principal match
      case Some(p) if p.acting.isEmpty && !p.claims.contains("kind") => p
      case _ => throw forbidden("only a person signed in gives, declines or lists leaves")

  /** The leave, for the service it was given to or the person who gave it; no leave for others. */
  private def mine(leaveId: String): Leave =
    find(leaveId)
      .filter(_.givenAt.isDefined)
      .filter { leave =>
        request.principal match
          case Some(_) => leave.person.exists(_.subject == person().subject)
          case None    =>
            request.caller match
              case Caller.Service(project, name) => leave.service.is(project, name)
              case _                             => false
      }
      .getOrElse(throw CommandError(Leave.NoSuchLeave, ErrorCode.NotFound))

  /**
   * The request under a code, when it is open and this person may answer it. Every other case is
   * one answer, that of a code never issued: a refusal shows nothing of a request.
   */
  private def openTo(who: Principal, code: String): Leave =
    answers.take(who.subject).foreach(wait => throw tooMany("codes entered", wait))
    byCode(code)
      .filter(_.state.contains(LeaveState.Asked))
      .filter { leave =>
        val organization = membership(leave.service.organization, "")
        settings.admitted && !organization.actingRefused &&
        (!leave.terms.allowsChanges || settings.changing && !organization.changesRefused)
      }
      .filter(leave => mayGive(who, leave.service))
      .filter(leave => declares(leave.service.project, leave.service.name))
      .getOrElse(throw notOpen)

  /**
   * A person gives a leave to a service of a project they are a member of, or to one of the
   * installation's own. Membership is read as it stands: answering claims no invitation. A member
   * of named projects is shown nothing of the others, so a request from one is not open to them.
   */
  private def mayGive(who: Principal, to: LeaveService): Boolean =
    settings.ownServices.contains(ServiceName(to.project, to.name)) || {
      val answer = membership(to.organization, who.subject)
      answer.role.isDefined && answer.projects.forall(_.contains(to.project))
    }

  private def membership(organization: String, subject: String) =
    clients.componentClient
      .forEventSourcedEntity(EntityId(organization))
      .call(OrganizationEntity.roleOf)
      .invoke(subject)

  // ── what is read ──────────────────────────────────────────────────────────

  private def entity(id: String) =
    if !LeaveCodes.isLeave(id) then throw CommandError(Leave.NoSuchLeave, ErrorCode.NotFound)
    clients.componentClient.forEventSourcedEntity(EntityId(id))

  private def find(id: String): Option[Leave] =
    try Some(entity(id).call(LeaveEntity.get).invoke().asOf(clock.instant()))
    catch case e: CommandError if e.code == ErrorCode.NotFound => None

  /** A path parameter arrives as it was sent, and a person may type a code with a space in it. */
  private def byCode(code: String): Option[Leave] =
    LeaveCodes.leaveOf(code.replace("%20", " ")).flatMap(find)

  /** Whether the service exists and its descriptor declares that it acts for people. */
  private def declares(project: String, name: String): Boolean =
    clients.componentClient
      .forEventSourcedEntity(EntityId(ServiceKey(project, name).id))
      .call(ServiceEntity.desiredState)
      .invoke()
      .flatMap(_.descriptor)
      .exists(_.service.actsForPeople)

  private def organizationOf(project: String): Option[String] =
    try
      Some(
        clients.componentClient
          .forEventSourcedEntity(EntityId(project))
          .call(ProjectEntity.get)
          .invoke()
          .organizationId
      )
    catch case e: CommandError if e.code == ErrorCode.NotFound => None

  /**
   * Asks under a new code; a code already used, one in twenty-five thousand million, is another.
   */
  private def ask(request: AskLeave, as: Metadata): (String, Leave) =
    Iterator
      .continually(LeaveCodes.next())
      .take(5)
      .flatMap { code =>
        try
          LeaveCodes
            .leaveOf(code)
            .map(id => code -> entity(id).call(LeaveEntity.ask).withMetadata(as).invoke(request))
        catch case e: CommandError if e.code == ErrorCode.Conflict => None
      }
      .nextOption()
      .getOrElse(throw CommandError("no code is free; ask again", ErrorCode.Unavailable))

  /** How long the leave lasts, given now: as asked, and never past what the installation allows. */
  private def lengthOf(leave: Leave): Long =
    val longest = settings.boundOf(leave.terms).toSeconds
    leave.terms.lasts.fold(longest)(_.min(longest))

  private def giver(who: Principal) = LeaveGiver(who.subject, displayOf(who), issuer)

  private def by(who: Principal): Metadata =
    Attribution(Actor(who.subject, displayOf(who)), clock.instant()).metadata

  private def actorOf(project: String, name: String): Metadata =
    Attribution(
      Actor(s"ankka://$project/$name", Some(s"service $name of $project")),
      clock.instant()
    ).metadata

object LeaveEndpoint:

  /** How many codes one person may enter a minute, on one node. */
  val AnswersAMinute: Int = 20

  /** How many leaves one service may ask for a minute, on one node. */
  val RequestsAMinute: Int = 30

  /**
   * How many reports of changes one service may make a minute, on one node: a hundred instances of
   * it, each reporting every ten seconds.
   */
  val ReportsAMinute: Int = 600

  /** How many tokens may be taken under one leave a minute, on one node. */
  val TokensAMinute: Int = 60

  /** What is left of the time every instance takes to hear of a leave given at `givenAt`. */
  private[leaves] def unheard(
      givenAt: Option[Instant],
      now: Instant,
      heardWithin: Duration
  ): Duration =
    givenAt.fold(Duration.ZERO) { given_ =>
      val left = Duration.between(now, given_.plus(heardWithin))
      // Never longer than the whole of it, whatever the instance that recorded it thinks the time is.
      if left.isNegative then Duration.ZERO
      else if left.compareTo(heardWithin) > 0 then heardWithin
      else left
    }

  /** A person's name as a leave holds it: never an email address, though an issuer may send one. */
  private def displayOf(who: Principal): Option[String] =
    who.name.map(_.trim).filter(n => n.nonEmpty && !n.contains('@'))

  private def notOpen = CommandError(Leave.NotOpen, ErrorCode.NotFound)

  private def forbidden(why: String) = CommandError(why, ErrorCode.Forbidden)

  private def tooMany(what: String, wait: Long) =
    HttpProblem(429, s"too many $what; try again in $wait seconds")
