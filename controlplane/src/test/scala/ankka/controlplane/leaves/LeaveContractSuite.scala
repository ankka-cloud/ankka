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
        ok.copy(allows = "write")                   -> "only a read-only leave can be asked for",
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
