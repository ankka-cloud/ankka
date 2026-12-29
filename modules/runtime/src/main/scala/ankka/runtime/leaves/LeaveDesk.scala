package ankka.runtime.leaves

import ankka.runtime.{LocalCallerToken, ServiceIdentity}
import com.github.plokhotnyuk.jsoniter_scala.core.{
  readFromArray,
  writeToString,
  JsonReaderException,
  JsonValueCodec
}
import com.github.plokhotnyuk.jsoniter_scala.macros.{CodecMakerConfig, JsonCodecMaker, named}
import com.sun.net.httpserver.HttpServer

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets.{US_ASCII, UTF_8}
import java.security.interfaces.RSAPublicKey
import java.security.{KeyPairGenerator, SecureRandom, Signature}
import java.time.{Clock, Duration, Instant}
import java.util.Base64

/**
 * The desk (feature 073, contracts/local.md): what stands in for the control plane's leaves where
 * there is no control plane, on a developer's machine and in a test. It answers the routes a
 * service calls with the control plane's own bodies and refusals, signs real tokens with a key made
 * at start, and is the issuer that signs a person in. A person's answer comes through its own
 * routes, under `/_ankka/desk/`, from whoever holds the local caller token.
 *
 * It keeps nothing: a restart forgets every leave. It knows no organization, so every leave reaches
 * everything and anybody may answer any request.
 */
private[ankka] final class LeaveDesk(
    /** What its tokens name as their issuer, and where a service reads its keys. */
    val issuer: String,
    /** The people who may be named, or `None` for anybody. */
    people: Option[Vector[LeaveDesk.Person]] = None,
    bound: Duration = LeaveDesk.DefaultBound,
    clock: Clock = Clock.systemUTC(),
    callerToken: => String = LocalCallerToken.value,
    /** The project a service run locally is of, which cannot say so itself. */
    project: String = ServiceIdentity.LocalProject
):
  import LeaveDesk.*
  import LeaveWire.given

  /** Oldest first. Every change is one replacement of the whole, under the lock. */
  private var held = Vector.empty[Held]

  // ── over HTTP ─────────────────────────────────────────────────────────────

  /** Whether `path` is one of the desk's own: for a server that serves other things beside it. */
  def serves(path: String): Boolean = LeaveDesk.serves(path)

  /** Answers one request. `header` reads a header by name, whatever its case. */
  def answer(
      method: String,
      path: String,
      header: String => Option[String],
      body: Array[Byte]
  ): Answer =
    try
      (method, path.stripPrefix("/").stripSuffix("/").split('/').toList) match
        case ("GET", ".well-known" :: "jwks.json" :: Nil)            => Answer(200, jwks)
        case ("GET", ".well-known" :: "openid-configuration" :: Nil) => Answer(200, discovery)
        case (_, "_ankka" :: "desk" :: rest)                         =>
          if !header("Authorization").contains(s"Bearer $callerToken") then
            throw Refused(403, "the desk's own routes need the local caller token")
          control(method, rest, body)
        case (_, "leaves" :: rest) => ofService(method, rest, service(header), body)
        case _                     => throw Refused(403, NoControlPlane)
    catch
      case Refused(status, why)   => problem(status, why)
      case _: JsonReaderException => problem(400, "the body is not what this route takes")

  private def ofService(
      method: String,
      path: List[String],
      who: => LeaveWire.Service,
      body: Array[Byte]
  ): Answer =
    (method, path) match
      case ("POST", Nil) =>
        json(201, ask(who, readFromArray[LeaveWire.Terms](body)))
      case ("GET", "requests" :: code :: Nil) => json(200, outcome(who, code))
      case ("POST", leave :: "token" :: Nil)  =>
        if body.exists(b => !b.toChar.isWhitespace) then
          throw Refused(
            400,
            "a token is taken under a leave, for the person who gave it: send no body"
          )
        json(200, token(who, leave))
      case ("POST", leave :: "end" :: Nil) =>
        leaveOf(who, leave)
        close(leave, "service")
        Answer(204, "")
      case ("GET", leave :: "reads" :: Nil) =>
        // The desk stands in for no other route, so nothing was read here under any leave.
        json(200, LeaveWire.Reads(leaveOf(who, leave).id))
      case ("POST", "changes" :: Nil) =>
        report(who, readFromArray[LeaveWire.Report](body))
        Answer(204, "")
      case ("GET", leave :: "changes" :: Nil) => json(200, changes(leaveOf(who, leave)))
      case _                                  => throw Refused(404, "the desk has no such route")

  private def control(method: String, path: List[String], body: Array[Byte]): Answer =
    def subject = readFromArray[LeaveWire.Subject](body).subject
    (method, path) match
      case ("GET", "requests" :: Nil)                       => json(200, requests)
      case ("POST", "requests" :: code :: "give" :: Nil)    => json(200, give(code, subject))
      case ("POST", "requests" :: code :: "decline" :: Nil) =>
        // Said by whom, it is held to the people named, as giving is; a test kit says nobody.
        if body.nonEmpty then personOf(subject): Unit
        decline(code)
        Answer(204, "")
      case ("GET", "leaves" :: Nil)                    => json(200, leaves)
      case ("POST", "leaves" :: leave :: "end" :: Nil) =>
        end(leave)
        Answer(204, "")
      case ("POST", "tokens" :: Nil) => json(200, personToken(subject))
      case _                         => throw Refused(404, "the desk has no such route")

  /** The service that asks: named by the local caller header, as no certificate names it here. */
  private def service(header: String => Option[String]): LeaveWire.Service =
    header(LocalCallerToken.CallerHeader).map(_.split(' ')) match
      case Some(Array(token, s"service:$project/$name"))
          if token == callerToken && project.nonEmpty && name.nonEmpty =>
        LeaveWire.Service(
          if project == ServiceIdentity.LocalProject then this.project else project,
          name
        )
      case _ =>
        throw Refused(403, "only a service asks for a leave and takes tokens under it")

  // ── a service's ───────────────────────────────────────────────────────────

  private def ask(who: LeaveWire.Service, terms: LeaveWire.Terms): LeaveWire.Requested =
    problemOf(terms).foreach(why => throw Refused(400, why))
    val until = now.plus(OpenFor)
    synchronized {
      val code = Iterator
        .continually(LeaveCodes.next())
        .find(c => !held.exists(_.code == c))
        .get
      held :+= Held(LeaveCodes.leaveOf(code).get, code, who, terms, until)
      LeaveWire.Requested(code, until)
    }

  private def problemOf(terms: LeaveWire.Terms): Option[String] =
    val change  = terms.allows == "change"
    val named   = terms.named
    val longest = boundOf(terms)
    if terms.allows != "read" && !change then Some("a leave allows 'read' or 'change'")
    else if !change && named.nonEmpty then Some("a read-only leave names no service")
    else if change && named.isEmpty then
      Some("a leave that allows changes names the services it allows them at")
    else if named.size > 10 then Some("a leave names at most 10 services")
    else if named.exists(_.project == "platform") then Some("a leave cannot name the control plane")
    else if named.exists(s => !isName(s.project) || !isName(s.name)) then
      Some("a service is named by its project's id and its name")
    else if change && terms.organizations.isDefined then
      Some("a leave that allows changes states no reach")
    else if terms.reference.trim.isEmpty then
      Some("a leave needs a reference: the service's own word for what it is for")
    else if terms.reference.length > 200 then Some("a reference is at most 200 characters")
    else if terms.reference.codePoints.anyMatch(unprintable) then
      Some("a reference has no line break or control character")
    else if terms.organizations.exists(_.isEmpty) then
      Some("name at least one organization, or none at all for every organization of the person")
    else if terms.organizations.exists(_.size > 100) then
      Some("a leave names at most 100 organizations")
    else if terms.organizations.exists(_.exists(!OrganizationId.matches(_))) then
      Some("an organization is named by its id")
    else if terms.lasts.exists(_ <= 0) then Some("a leave lasts longer than no time")
    else if terms.lasts.exists(_ > longest.toSeconds) then
      val leave = if change then "a leave that allows changes" else "a leave"
      Some(s"$leave lasts at most ${textOf(longest)}")
    else None

  private def isName(text: String): Boolean = ankka.core.Names.ServiceNamePattern.matches(text)

  /** How long a leave may last: one that allows changes an hour, or less where any leave may. */
  private def boundOf(terms: LeaveWire.Terms): Duration =
    if terms.allows == "change" then Vector(bound, ChangeBound).min else bound

  // What the control plane allows of either, in its own copy: `LeaveContractSuite` holds the two to
  // the same answers.
  private val OrganizationId = "[A-Za-z0-9._~%:@-]{1,128}".r

  private def unprintable(c: Int): Boolean = c != 0x200c && c != 0x200d && {
    val of = Character.getType(c)
    of == Character.CONTROL || of == Character.FORMAT || of == Character.LINE_SEPARATOR ||
    of == Character.PARAGRAPH_SEPARATOR || of == Character.SURROGATE
  }

  private def outcome(who: LeaveWire.Service, code: String): LeaveWire.Outcome =
    val leave = byCode(code).filter(_.service == who).getOrElse(throw notOpen)
    leave.state match
      case State.Given | State.Ended =>
        LeaveWire.Outcome(
          "given",
          Some(leave.id),
          leave.person.map(_.wire),
          leave.bound,
          Some(leave.terms.allows),
          leave.terms.named
        )
      case State.Asked    => LeaveWire.Outcome("open")
      case State.Declined => LeaveWire.Outcome("declined")
      case State.Lapsed   => LeaveWire.Outcome("lapsed")

  private def token(who: LeaveWire.Service, id: String): LeaveWire.Token =
    val leave = leaveOf(who, id)
    leave.ended.foreach(e => throw Refused(409, sentence(e.how)))
    val person  = leave.person.get
    val change  = leave.terms.allows == "change"
    val expires =
      Vector(now.plus(if change then ChangeTokenLife else TokenLife), leave.bound.get).min
    LeaveWire.Token(
      signed(
        Claims(
          issuer,
          person.subject,
          Vector("ankka"),
          now.getEpochSecond,
          expires.getEpochSecond,
          name = person.name,
          act = Some(Actor(s"service:${who.project}/${who.name}")),
          leave = Some(
            LeaveClaim(
              leave.id,
              leave.terms.reference,
              leave.terms.allows,
              leave.terms.organizations,
              person.issuer.getOrElse(issuer),
              Option.when(change)(leave.terms.named.map(s => s"${s.project}/${s.name}"))
            )
          )
        )
      ),
      Instant.ofEpochSecond(expires.getEpochSecond)
    )

  // ── what was changed ──────────────────────────────────────────────────────

  /** By leave, by service, by instance: the greatest each has told. */
  private var told =
    Map.empty[String, Map[LeaveWire.Service, Map[String, LeaveWire.Counted]]]

  private def report(who: LeaveWire.Service, said: LeaveWire.Report): Unit =
    if said.instance.isEmpty || said.instance.length > 64 ||
      said.instance.exists(c => c <= ' ' || c > '~')
    then throw Refused(400, "a report names its instance, in at most 64 plain characters")
    if said.counts.size > 1000 then throw Refused(400, "a report tells of at most 1000 leaves")
    if said.counts.exists(c => c.answered < 0 || c.refused < 0) then
      throw Refused(400, "a count is a number of requests")
    val since = now.minus(TellableFor)
    val named = all
      .filter(l => l.givenAt.isDefined && l.terms.named.contains(who))
      .filter(_.ended.forall(_.at.isAfter(since)))
      .map(_.id)
      .toSet
    synchronized {
      said.counts.filter(c => named(c.leave)).foreach { next =>
        val of     = told.getOrElse(next.leave, Map.empty)
        val mine   = of.getOrElse(who, Map.empty)
        val merged = mine.get(said.instance).fold(next) { before =>
          before.copy(
            answered = before.answered.max(next.answered),
            refused = before.refused.max(next.refused),
            first = Vector(before.first, next.first).min,
            last = Vector(before.last, next.last).max
          )
        }
        told += next.leave -> (of + (who -> (mine + (said.instance -> merged))))
      }
    }

  private def changes(leave: Held): LeaveWire.Changes =
    if leave.terms.allows != "change" then throw noLeave
    val of = synchronized(told.getOrElse(leave.id, Map.empty))
    LeaveWire.Changes(
      leave.id,
      leave.terms.named.map { s =>
        val counts = of.getOrElse(s, Map.empty).values.toVector
        LeaveWire.Changed(
          s.project,
          s.name,
          counts.map(_.answered).sum,
          counts.map(_.refused).sum,
          counts.map(_.first).minOption,
          counts.map(_.last).maxOption
        )
      }
    )

  /** A leave given to this service, standing or ended. */
  private def leaveOf(who: LeaveWire.Service, id: String): Held =
    all.find(l => l.id == id && l.service == who && l.givenAt.isDefined).getOrElse(throw noLeave)

  // ── a person's, through the desk's own routes or a test kit ────────────────

  /** The requests nobody has answered yet, oldest first. */
  def requests: Vector[LeaveWire.Asked] =
    all
      .filter(_.state == State.Asked)
      .map(l =>
        LeaveWire.Asked(
          l.code,
          l.service,
          l.terms.allows,
          l.terms.reference,
          l.openUntil,
          l.terms.organizations,
          l.terms.lasts,
          l.terms.named
        )
      )

  /** Every leave given, standing or ended, newest first. */
  def leaves: Vector[LeaveWire.View] = all.reverse.flatMap(_.view)

  /**
   * Gives the leave asked for under `code`, as `subject`. `signedInWith` is the URL of the issuer
   * the person signed in with, which a service that answers them must list; the desk's own if none.
   */
  def give(code: String, subject: String, signedInWith: Option[String] = None): LeaveWire.View =
    val person = personOf(subject)
    val id     = open(code)
    changed(id) { leave =>
      val since = now
      leave.copy(
        person = Some(Giver(person.subject, person.name, signedInWith)),
        givenAt = Some(since),
        bound =
          Some(since.plus(leave.terms.lasts.fold(boundOf(leave.terms))(Duration.ofSeconds(_))))
      )
    }.view.get

  def decline(code: String): Unit = changed(open(code))(_.copy(declined = true)): Unit

  /** Ends a leave as the person who gave it. */
  def end(leave: String): Unit =
    if !all.exists(l => l.id == leave && l.givenAt.isDefined) then throw noLeave
    close(leave, "person")

  /** A person's own token, as an issuer gives one: what a service that lists the desk admits. */
  def personToken(subject: String): LeaveWire.Token =
    val person  = personOf(subject)
    val expires = now.plus(PersonTokenLife)
    LeaveWire.Token(
      signed(
        Claims(
          issuer,
          person.subject,
          Vector(PersonAudience),
          now.getEpochSecond,
          expires.getEpochSecond,
          name = person.name,
          email = person.email,
          emailVerified = person.email.map(_ => true)
        )
      ),
      Instant.ofEpochSecond(expires.getEpochSecond)
    )

  private def personOf(subject: String): Person =
    people match
      case None if subject.nonEmpty => Person(subject)
      case named                    =>
        named.toVector.flatten
          .find(_.subject == subject)
          .getOrElse(throw Refused(404, s"no person '$subject' is named in this project"))

  // ── what is held ──────────────────────────────────────────────────────────

  private def now: Instant = clock.instant()

  /** Every leave as its times have it now. */
  private def all: Vector[Held] =
    val at = now
    synchronized(held).map(_.asOf(at))

  private def byCode(code: String): Option[Held] =
    LeaveCodes.leaveOf(code.replace("%20", " ")).flatMap(id => all.find(_.id == id))

  private def open(code: String): String =
    byCode(code).filter(_.state == State.Asked).getOrElse(throw notOpen).id

  private def close(id: String, how: String): Unit =
    changed(id)(l =>
      if l.ended.isDefined then l else l.copy(ended = Some(LeaveWire.Ended(how, now)))
    ): Unit

  private def changed(id: String)(change: Held => Held): Held = synchronized {
    val at    = held.indexWhere(_.id == id)
    val after = change(held(at).asOf(now))
    held = held.updated(at, after)
    after
  }

  // ── tokens ────────────────────────────────────────────────────────────────

  private def discovery: String =
    s"""{"issuer":"$issuer","jwks_uri":"$issuer/.well-known/jwks.json",""" +
      """"id_token_signing_alg_values_supported":["RS256"],"response_types_supported":["code"],""" +
      """"subject_types_supported":["public"]}"""

private[ankka] object LeaveDesk:

  /** What a read of the control plane is told here, whatever is read. */
  val NoControlPlane: String = "a local project has no control plane"

  /** The audience a person's own token names: what a service lists the desk's issuer with. */
  val PersonAudience: String = "local"

  val DefaultBound: Duration            = Duration.ofHours(8)
  private val ChangeBound: Duration     = Duration.ofHours(1)
  private val OpenFor: Duration         = Duration.ofMinutes(10)
  private val TellableFor: Duration     = Duration.ofMinutes(10)
  private val ChangeTokenLife: Duration = Duration.ofMinutes(1)
  private val TokenLife: Duration       = Duration.ofMinutes(5)
  private val PersonTokenLife: Duration = Duration.ofHours(1)

  final case class Person(
      subject: String,
      name: Option[String] = None,
      email: Option[String] = None
  )

  final case class Answer(status: Int, json: String)

  /** Refuses a request, or a test's call, with what the control plane would answer. */
  final case class Refused(status: Int, reason: String) extends RuntimeException(reason)

  def serves(path: String): Boolean =
    path == "/leaves" || path.startsWith("/leaves/") || path.startsWith("/_ankka/desk/") ||
      path.startsWith("/.well-known/")

  private def notOpen = Refused(404, LeaveWords.NotOpen)
  private def noLeave = Refused(404, LeaveWords.NoSuchLeave)

  private enum State:
    case Asked, Given, Declined, Lapsed, Ended

  private final case class Giver(subject: String, name: Option[String], issuer: Option[String]):
    def wire: LeaveWire.Person = LeaveWire.Person(subject, name)

  private final case class Held(
      id: String,
      code: String,
      service: LeaveWire.Service,
      terms: LeaveWire.Terms,
      openUntil: Instant,
      person: Option[Giver] = None,
      givenAt: Option[Instant] = None,
      bound: Option[Instant] = None,
      declined: Boolean = false,
      lapsed: Boolean = false,
      ended: Option[LeaveWire.Ended] = None
  ):
    def state: State =
      if ended.isDefined then State.Ended
      else if givenAt.isDefined then State.Given
      else if declined then State.Declined
      else if lapsed then State.Lapsed
      else State.Asked

    def asOf(now: Instant): Held = state match
      case State.Asked if !openUntil.isAfter(now)            => copy(lapsed = true)
      case State.Given if bound.exists(b => !b.isAfter(now)) =>
        copy(ended = bound.map(LeaveWire.Ended("bound", _)))
      case _ => this

    def view: Option[LeaveWire.View] =
      for
        giver <- person
        since <- givenAt
        until <- bound
      yield LeaveWire.View(
        id,
        service,
        terms.allows,
        terms.reference,
        giver.wire,
        since,
        until,
        terms.organizations,
        ended,
        terms.named
      )

  private def sentence(how: String): String = how match
    case "bound" => "the leave was ended at its bound"
    case other   => s"the leave was ended by the $other"

  private def textOf(length: Duration): String =
    val seconds = length.toSeconds
    if seconds % 3600 == 0 then s"${seconds / 3600}h"
    else if seconds % 60 == 0 then s"${seconds / 60}m"
    else s"${seconds}s"

  private def json[A: JsonValueCodec](status: Int, value: A): Answer =
    Answer(status, writeToString(value))

  private def problem(status: Int, why: String): Answer =
    import LeaveWire.given
    json(status, LeaveWire.Problem(status, why))

  // ── tokens ────────────────────────────────────────────────────────────────

  private final case class Actor(sub: String)
  private final case class LeaveClaim(
      id: String,
      reference: String,
      allows: String,
      organizations: Option[Vector[String]],
      issuer: String,
      services: Option[Vector[String]] = None
  )
  private final case class Claims(
      iss: String,
      sub: String,
      aud: Vector[String],
      iat: Long,
      exp: Long,
      typ: String = "Bearer",
      jti: String = randomId(),
      name: Option[String] = None,
      email: Option[String] = None,
      @named("email_verified") emailVerified: Option[Boolean] = None,
      act: Option[Actor] = None,
      @named("ankka_leave") leave: Option[LeaveClaim] = None
  )

  // `typ` has a default and must be written all the same: a verifier asks for it.
  private given JsonValueCodec[Claims] =
    JsonCodecMaker.make(CodecMakerConfig.withTransientDefault(false))

  private val random = new SecureRandom()

  private def randomId(): String =
    val bytes = Array.ofDim[Byte](16)
    random.nextBytes(bytes)
    java.util.HexFormat.of().formatHex(bytes)

  /** One key for every desk in the process: made once, on the first use, and never written. */
  private lazy val key =
    val generator = KeyPairGenerator.getInstance("RSA")
    generator.initialize(2048)
    generator.generateKeyPair()
  private lazy val kid = s"desk-${randomId().take(8)}"

  private def b64(bytes: Array[Byte]): String =
    Base64.getUrlEncoder.withoutPadding.encodeToString(bytes)

  private def signed(claims: Claims): String =
    val head   = b64(s"""{"alg":"RS256","kid":"$kid","typ":"JWT"}""".getBytes(UTF_8))
    val body   = b64(writeToString(claims).getBytes(UTF_8))
    val signer = Signature.getInstance("SHA256withRSA")
    signer.initSign(key.getPrivate)
    signer.update(s"$head.$body".getBytes(US_ASCII))
    s"$head.$body.${b64(signer.sign())}"

  private def jwks: String =
    val public                          = key.getPublic.asInstanceOf[RSAPublicKey]
    def number(n: java.math.BigInteger) = b64(n.toByteArray.dropWhile(_ == 0))
    s"""{"keys":[{"kty":"RSA","use":"sig","alg":"RS256","kid":"$kid",""" +
      s""""n":"${number(public.getModulus)}","e":"${number(public.getPublicExponent)}"}]}"""

  // ── a server of its own ───────────────────────────────────────────────────

  /** A desk and the server it answers on. */
  final class Serving private[LeaveDesk] (val desk: LeaveDesk, val url: String, server: HttpServer):
    def stop(): Unit = server.stop(0)

    /** The settings by which a runtime finds this desk where a control plane would be. */
    def settings: Map[String, String] = Map(
      "ankka.controlplane.url"  -> url,
      "ankka.machines.issuer"   -> desk.issuer,
      "ankka.machines.jwks-url" -> s"$url/.well-known/jwks.json"
    )

  /**
   * Serves a desk on `host:port`, 0 for any free port. Its issuer is the address it is reached at,
   * unless another is given: a container is reached by a name it does not know.
   */
  def serve(
      host: String,
      port: Int,
      issuer: Option[String] = None,
      people: Option[Vector[Person]] = None,
      bound: Duration = DefaultBound,
      clock: Clock = Clock.systemUTC(),
      project: String = ServiceIdentity.LocalProject
  ): Serving =
    val server = HttpServer.create(InetSocketAddress(host, port), 0)
    val url    = s"http://$host:${server.getAddress.getPort}"
    val desk   = LeaveDesk(issuer.getOrElse(url), people, bound, clock, project = project)
    server.setExecutor(task => Thread.ofVirtual().name("leave-desk").start(task): Unit)
    server.createContext(
      "/",
      exchange =>
        try
          val said = desk.answer(
            exchange.getRequestMethod,
            exchange.getRequestURI.getRawPath,
            name => Option(exchange.getRequestHeaders.getFirst(name)),
            exchange.getRequestBody.readAllBytes()
          )
          val bytes = said.json.getBytes(UTF_8)
          if bytes.nonEmpty then exchange.getResponseHeaders.set("Content-Type", "application/json")
          exchange.sendResponseHeaders(
            said.status,
            if bytes.isEmpty then -1 else bytes.length.toLong
          )
          if bytes.nonEmpty then exchange.getResponseBody.write(bytes)
        finally exchange.close()
    )
    server.start()
    Serving(desk, url, server)
