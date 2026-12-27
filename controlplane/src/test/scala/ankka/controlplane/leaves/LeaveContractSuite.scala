package ankka.controlplane.leaves

import ankka.controlplane.api.*
import ankka.controlplane.api.Wire.given
import ankka.http.{Caller, LocalCallers, LeaveTokens, PlatformTokens}
import ankka.runtime.leaves.LeaveDesk
import ankka.testkit.LogCapturing
import com.github.plokhotnyuk.jsoniter_scala.core.{readFromString, writeToString, JsonValueCodec}
import munit.FunSuite

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}

/**
 * The routes a service calls, asked of the control plane and of the desk that stands in for it
 * (feature 073, contracts/local.md): one set of cases, so what a service is told on a developer's
 * machine is what it is told in a cluster.
 */
abstract class LeaveContract extends FunSuite with LogCapturing:

  protected def send(
      method: String,
      path: String,
      body: Option[String],
      service: String
  ): (Int, String)

  /** Gives the leave under `code`, as "ada"; answers its id. */
  protected def give(code: String): String
  protected def decline(code: String): Unit
  protected def endAsPerson(leave: String): Unit

  /** What the verifier every service has makes of a token, by this side's own keys. */
  protected def verifier: LeaveTokens

  private def read[A: JsonValueCodec](answer: (Int, String), status: Int): A =
    assertEquals(answer._1, status, answer._2)
    readFromString[A](answer._2)

  private def refused(answer: (Int, String), status: Int, words: String): Unit =
    assertEquals(answer._1, status, answer._2)
    assert(answer._2.contains(words), answer._2)

  private def ask(terms: LeaveTerms, service: String = "smith") =
    send("POST", "/leaves", Some(writeToString(terms)), service)

  private def asked(): LeaveRequested = read(ask(LeaveTerms(reference = "meeting-42")), 201)

  private def outcome(code: String, service: String = "smith") =
    send("GET", s"/leaves/requests/$code", None, service)

  test("a leave is asked for under a code that is open for ten minutes") {
    val request = asked()
    assert(request.code.matches("[B-Z]{4}-[B-Z]{4}"), request.code)
    assertEquals(
      read[LeaveOutcome](outcome(request.code), 200),
      LeaveOutcome(LeaveRequestState.Open)
    )
  }

  test("terms that cannot be asked for are refused in the same words") {
    val ok = LeaveTerms(reference = "m")
    for (terms, words) <- Vector(
        ok.copy(allows = "write")                   -> "a leave allows 'read' or 'change'",
        ok.copy(reference = " ")                    -> "a leave needs a reference",
        ok.copy(reference = "a" * 201)              -> "a reference is at most 200 characters",
        ok.copy(reference = "a\nb")                 -> "a reference has no line break",
        ok.copy(reference = "a\u202eb")             -> "a reference has no line break",
        ok.copy(organizations = Some(Vector.empty)) -> "name at least one organization",
        ok.copy(organizations = Some(Vector("a\u001b[2K"))) -> "an organization is named by its id",
        ok.copy(organizations = Some(Vector("a, b")))       -> "an organization is named by its id",
        ok.copy(organizations = Some(Vector.fill(101)("a"))) -> "at most 100 organizations",
        ok.copy(lasts = Some(0))                             -> "a leave lasts longer than no time",
        ok.copy(lasts = Some(12 * 3600))                     -> "a leave lasts at most 8h"
      )
    do refused(ask(terms), 400, words)
  }

  test("terms a person may well write are asked for, and an id of any path's letters") {
    for terms <- Vector(
        LeaveTerms(reference =
          "\ud83d\udc69\u200d\ud83d\udcbb \u0645\u06cc\u200c\u062e\u0648\u0627\u0647\u0645"
        ),
        LeaveTerms(reference = "m", organizations = Some(Vector("acme:eu", "a@b", "caf%C3%A9")))
      )
    do assertEquals(ask(terms)._1, 201)
  }

  test("a leave given is learned with its id, its person and its bound, by its own service alone") {
    val code  = asked().code
    val leave = give(code)
    val said  = read[LeaveOutcome](outcome(code.toLowerCase), 200)
    assertEquals(said.state, LeaveRequestState.Given)
    assertEquals(said.leave, Some(leave))
    assertEquals(said.person.map(_.subject), Some("ada"))
    assert(said.bound.isDefined)
    refused(outcome(code, "other"), 404, "no leave request is open to you under that code")
    refused(outcome("BBBB-BBBB"), 404, "no leave request is open to you under that code")
  }

  test("a leave declined says so, and nothing is issued under it") {
    val code = asked().code
    decline(code)
    assertEquals(read[LeaveOutcome](outcome(code), 200), LeaveOutcome(LeaveRequestState.Declined))
  }

  test("a token under a leave is one every service's verifier admits, for the person") {
    val leave = give(asked().code)
    val token = read[LeaveToken](send("POST", s"/leaves/$leave/token", None, "smith"), 200)
    val known = verifier.verify(token.token).fold(why => fail(why), identity)
    assertEquals(known.subject, "ada")
    assertEquals((known.acting.project, known.acting.service), ("meetings", "smith"))
    assertEquals((known.acting.leave, known.acting.reference), (leave, "meeting-42"))
    assertEquals(known.acting.allows, "read")
    assertEquals(known.expiresAt, token.expiresAt)
    // The broker trusts the same issuer, keys and audience, and refuses a token with no such claim.
    val claims = String(java.util.Base64.getUrlDecoder.decode(token.token.split('.')(1)), "UTF-8")
    assert(!claims.contains("broker_user"), claims)
    assert(!token.toString.contains(token.token), "the token is printed")
  }

  test("a token is refused to another service, with a body, and under a leave that is none") {
    val leave = give(asked().code)
    refused(send("POST", s"/leaves/$leave/token", None, "other"), 404, "no such leave")
    refused(send("POST", s"/leaves/${"0" * 64}/token", None, "smith"), 404, "no such leave")
    refused(
      send("POST", s"/leaves/$leave/token", Some("""{"subject":"grace"}"""), "smith"),
      400,
      "send no body"
    )
  }

  test("a leave its service ends takes no more tokens, and is ended again without complaint") {
    val leave = give(asked().code)
    refused(send("POST", s"/leaves/$leave/end", None, "other"), 404, "no such leave")
    for _ <- 1 to 2 do assertEquals(send("POST", s"/leaves/$leave/end", None, "smith")._1, 204)
    refused(
      send("POST", s"/leaves/$leave/token", None, "smith"),
      409,
      "the leave was ended by the service"
    )
  }

  test("a leave its person ends says who ended it") {
    val leave = give(asked().code)
    endAsPerson(leave)
    refused(
      send("POST", s"/leaves/$leave/token", None, "smith"),
      409,
      "the leave was ended by the person"
    )
  }

  // ── A leave that allows changes (feature 074) ─────────────────────────────

  // Asked for by a service of its own: one asks for so many leaves a minute and no more.
  private val core = ServiceName("meetings", "core")

  private def changing(services: ServiceName*) =
    LeaveTerms(allows = "change", reference = "meeting-42", services = services.toVector)

  private def granted(services: ServiceName*): String =
    give(read[LeaveRequested](ask(changing(services*), "scribe"), 201).code)

  private def report(instance: String, answered: Long, refused: Long, leave: String): Int =
    val at    = java.time.Instant.parse("2026-12-01T10:00:00Z")
    val total = LeaveTotals(leave, answered, refused, at, at.plusSeconds(answered))
    val body  = writeToString(ChangeReport(instance, Vector(total)))
    send("POST", "/leaves/changes", Some(body), "core")._1

  private def counts(leave: String): LeaveChangeCounts =
    read(send("GET", s"/leaves/$leave/changes", None, "scribe"), 200)

  test("terms that allow changes and cannot be asked for are refused in the same words") {
    val ok = changing(core)
    for (terms, words) <- Vector(
        LeaveTerms(reference = "m", services = Vector(core)) ->
          "a read-only leave names no service",
        changing() -> "a leave that allows changes names the services it allows them at",
        changing((1 to 11).map(n => ServiceName("meetings", s"s$n"))*) ->
          "a leave names at most 10 services",
        changing(ServiceName("platform", "controlplane")) ->
          "a leave cannot name the control plane",
        changing(ServiceName("meetings", "Core/x")) ->
          "a service is named by its project's id and its name",
        ok.copy(organizations = Some(Vector("acme"))) ->
          "a leave that allows changes states no reach",
        ok.copy(lasts = Some(7200)) -> "a leave that allows changes lasts at most 1h",
        ok.copy(reference = " ")    -> "a leave needs a reference"
      )
    do refused(ask(terms, "scribe"), 400, words)
  }

  test("a leave that allows changes says so where it is learned, a service named twice once") {
    val code  = read[LeaveRequested](ask(changing(core, core), "scribe"), 201).code
    val leave = give(code)
    val said  = read[LeaveOutcome](outcome(code, "scribe"), 200)
    assertEquals(said.leave, Some(leave))
    assertEquals((said.allows, said.services), (Some("change"), Vector(core)))
  }

  test("a token under a leave that allows changes names its services and lives a minute") {
    val leave = granted(core)
    val token = read[LeaveToken](send("POST", s"/leaves/$leave/token", None, "scribe"), 200)
    val known = verifier.verify(token.token).fold(why => fail(why), identity)
    assertEquals(known.acting.allows, "change")
    assertEquals(known.acting.services.map(_.toString), Vector("meetings/core"))
    val claims = String(java.util.Base64.getUrlDecoder.decode(token.token.split('.')(1)), "UTF-8")
    def at(claim: String) = s""""$claim":(\\d+)""".r.findFirstMatchIn(claims).get.group(1).toLong
    assertEquals(at("exp") - at("iat"), 60L)
    assert(!claims.contains("organizations"), claims)
  }

  test("what a named service reports is counted once, and by nobody who is not named") {
    val leave = granted(core)
    assertEquals(
      counts(leave),
      LeaveChangeCounts(leave, Vector(ServiceChanges("meetings", "core", 0, 0)))
    )
    // The control plane's own index hears of a leave a moment after it is given.
    val until = System.nanoTime() + 20_000_000_000L
    while
      assertEquals(report("one", 3, 1, leave), 204)
      counts(leave).services.forall(_.answered == 0) && System.nanoTime() < until
    do Thread.sleep(100)
    assertEquals(report("one", 3, 1, leave), 204)
    assertEquals(report("one", 2, 0, leave), 204)
    assertEquals(report("two", 4, 0, leave), 204)
    assertEquals(
      counts(leave).services.map(s => (s.answered, s.refused)),
      Vector((7L, 1L))
    )
    val elsewhere = granted(ServiceName("meetings", "other"))
    assertEquals(report("one", 9, 9, elsewhere), 204)
    assertEquals(counts(elsewhere).services.map(_.answered), Vector(0L))
  }

  test("change counts are refused of a read-only leave, and to another service") {
    val reads =
      give(read[LeaveRequested](ask(LeaveTerms(reference = "m"), "scribe"), 201).code)
    refused(send("GET", s"/leaves/$reads/changes", None, "scribe"), 404, "no such leave")
    refused(send("GET", s"/leaves/${granted(core)}/changes", None, "other"), 404, "no such leave")
  }

  test("a report names its instance and tells of a thousand leaves at most") {
    def sent(body: ChangeReport) =
      send("POST", "/leaves/changes", Some(writeToString(body)), "core")
    val at = java.time.Instant.EPOCH
    refused(sent(ChangeReport("")), 400, "a report names its instance")
    refused(sent(ChangeReport("i" * 65)), 400, "a report names its instance")
    refused(sent(ChangeReport("a b")), 400, "a report names its instance")
    refused(
      sent(ChangeReport("one", Vector(LeaveTotals("0" * 64, -1, 0, at, at)))),
      400,
      "a count is a number of requests"
    )
    refused(
      sent(ChangeReport("one", Vector.fill(1001)(LeaveTotals("0" * 64, 1, 0, at, at)))),
      400,
      "a report tells of at most"
    )
  }

/** The desk's side. */
final class LeaveContractOnTheDeskSuite extends LeaveContract:
  private lazy val serving = LeaveDesk.serve("127.0.0.1", 0)
  private lazy val client  = HttpClient.newHttpClient()

  override def afterAll(): Unit = serving.stop()

  protected def send(method: String, path: String, body: Option[String], service: String) =
    val (name, value) = LocalCallers.header(Caller.Service("meetings", service))
    val request       = HttpRequest
      .newBuilder(URI(serving.url + path))
      .header(name, value)
      .method(
        method,
        body.fold(HttpRequest.BodyPublishers.noBody())(HttpRequest.BodyPublishers.ofString(_))
      )
    val answer = client.send(request.build(), HttpResponse.BodyHandlers.ofString())
    (answer.statusCode, answer.body)

  protected def give(code: String)         = serving.desk.give(code, "ada").id
  protected def decline(code: String)      = serving.desk.decline(code)
  protected def endAsPerson(leave: String) = serving.desk.end(leave)
  protected lazy val verifier              =
    val jwks = client
      .send(
        HttpRequest.newBuilder(URI(s"${serving.url}/.well-known/jwks.json")).build(),
        HttpResponse.BodyHandlers.ofString()
      )
      .body
    LeaveTokens(PlatformTokens.withKeys(serving.desk.issuer, PlatformTokens.keysOf(jwks)))

/** The control plane's side. */
final class LeaveContractOnTheControlPlaneSuite extends LeaveContract:
  private val world = LeavesHarness()
  import world.cp

  override def beforeAll(): Unit =
    cp.start()
    cp.organization("acme", "olga")
    cp.project("meetings", "acme", "olga")
    world.deploy("meetings", "smith", "olga")
    world.deploy("meetings", "scribe", "olga")
    cp.member("ada", "acme", "olga")

  override def afterAll(): Unit = cp.stop()

  protected def send(method: String, path: String, body: Option[String], service: String) =
    cp.sendAsService(method, path, body, "meetings", service)

  protected def give(code: String)         = world.read[LeaveView](world.give("ada", code)).id
  protected def decline(code: String)      = assertEquals(world.decline("ada", code)._1, 204)
  protected def endAsPerson(leave: String) = assertEquals(world.end("ada", leave)._1, 204)
  protected lazy val verifier              =
    val jwks = cp.request("GET", "/.well-known/jwks.json", None, None)._2
    LeaveTokens(
      PlatformTokens.withKeys(
        cp.machineSettings.issuer,
        PlatformTokens.keysOf(jwks),
        cp.identity.clock
      )
    )
