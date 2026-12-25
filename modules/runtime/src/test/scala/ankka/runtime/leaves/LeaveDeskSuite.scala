package ankka.runtime.leaves

import ankka.runtime.LocalCallerToken
import com.github.plokhotnyuk.jsoniter_scala.core.readFromString
import munit.FunSuite

import java.time.{Clock, Duration, Instant, ZoneOffset}
import java.util.Base64

/** The desk's own routes and what it signs. What it shares is held by `LeaveContractSuite`. */
final class LeaveDeskSuite extends FunSuite:
  import LeaveWire.given

  private final class Moving extends Clock:
    @volatile var at: Instant                            = Instant.parse("2026-12-24T10:00:00Z")
    def advance(by: Duration): Unit                      = at = at.plus(by)
    def instant(): Instant                               = at
    def getZone                                          = ZoneOffset.UTC
    override def withZone(zone: java.time.ZoneId): Clock = this

  private val clock                                                 = Moving()
  private val token                                                 = "local-secret"
  private def desk(people: Option[Vector[LeaveDesk.Person]] = None) =
    LeaveDesk("http://desk.test", people, clock = clock, callerToken = token)

  private def as(
      desk: LeaveDesk,
      method: String,
      path: String,
      body: String = "",
      who: String = "smith"
  ) =
    desk.answer(
      method,
      path,
      name => Option.when(name == LocalCallerToken.CallerHeader)(s"$token service:meetings/$who"),
      body.getBytes
    )
  private def control(
      desk: LeaveDesk,
      method: String,
      path: String,
      body: String = "",
      bearer: String = token
  ) =
    desk.answer(
      method,
      s"/_ankka/desk$path",
      n => Option.when(n == "Authorization")(s"Bearer $bearer"),
      body.getBytes
    )

  private def asked(desk: LeaveDesk): String =
    val answer = as(desk, "POST", "/leaves", """{"reference":"meeting-42"}""")
    assertEquals(answer.status, 201, answer.json)
    readFromString[LeaveWire.Requested](answer.json).code

  private def claims(token: String): String =
    String(Base64.getUrlDecoder.decode(token.split('.')(1)), "UTF-8")

  test("a request is listed, given by a person, and listed as a leave until it is ended") {
    val d     = desk()
    val code  = asked(d)
    val shown = readFromString(control(d, "GET", "/requests").json)(using openAsks)
    assertEquals(
      shown.map(a => (a.code, a.service.name, a.reference)),
      Vector((code, "smith", "meeting-42"))
    )
    val granted = control(d, "POST", s"/requests/$code/give", """{"subject":"ada"}""")
    assertEquals(granted.status, 200, granted.json)
    val leave = readFromString[LeaveWire.View](granted.json)
    assertEquals(leave.person.subject, "ada")
    assertEquals(control(d, "GET", "/requests").json, "[]")
    assertEquals(control(d, "POST", s"/leaves/${leave.id}/end").status, 204)
    val all = readFromString(control(d, "GET", "/leaves").json)(using views)
    assertEquals(all.map(_.ended.map(_.how)), Vector(Some("person")))
    val refused = as(d, "POST", s"/leaves/${leave.id}/token")
    assertEquals(refused.status, 409)
    assert(refused.json.contains("the leave was ended by the person"), refused.json)
  }

  test("the desk's own routes answer nobody without the local caller token") {
    val d    = desk()
    val code = asked(d)
    for (method, path) <- Vector(
        "GET"  -> "/requests",
        "GET"  -> "/leaves",
        "POST" -> "/tokens",
        "POST" -> s"/requests/$code/give"
      )
    do
      assertEquals(
        control(d, method, path, """{"subject":"ada"}""", bearer = "wrong").status,
        403,
        path
      )
    assertEquals(d.requests.map(_.code), Vector(code))
  }

  test("where people are named, nobody else is") {
    val d       = desk(Some(Vector(LeaveDesk.Person("ada", Some("Ada"), Some("ada@example.com")))))
    val code    = asked(d)
    val refused = control(d, "POST", s"/requests/$code/give", """{"subject":"grace"}""")
    assertEquals(refused.status, 404)
    assert(refused.json.contains("no person 'grace' is named"), refused.json)
    assertEquals(control(d, "POST", "/tokens", """{"subject":"grace"}""").status, 404)
    val own =
      readFromString[LeaveWire.Token](control(d, "POST", "/tokens", """{"subject":"ada"}""").json)
    val said = claims(own.token)
    assert(
      said.contains(""""email":"ada@example.com"""") && said.contains(""""aud":["local"]"""),
      said
    )
    assert(!said.contains("ankka_leave"), said)
  }

  test("a token under a leave names the person, the service and the leave, and no email") {
    val d     = desk(Some(Vector(LeaveDesk.Person("ada", Some("Ada"), Some("ada@example.com")))))
    val code  = asked(d)
    val leave = d.give(code, "ada")
    val taken = readFromString[LeaveWire.Token](as(d, "POST", s"/leaves/${leave.id}/token").json)
    val said  = claims(taken.token)
    for part <- Vector(
        """"sub":"ada"""",
        """"aud":["ankka"]""",
        """"typ":"Bearer"""",
        """"act":{"sub":"service:meetings/smith"}""",
        s""""id":"${leave.id}"""",
        """"reference":"meeting-42"""",
        """"issuer":"http://desk.test""""
      )
    do assert(said.contains(part), s"$part in $said")
    assert(!said.contains("example.com"), said)
    assertEquals(taken.expiresAt, clock.at.plusSeconds(300))
  }

  test("a control plane read is refused: a local project has none") {
    val refused =
      desk().answer("GET", "/projects/shop", _ => Some("Bearer anything"), Array.emptyByteArray)
    assertEquals(refused.status, 403)
    assert(refused.json.contains("a local project has no control plane"), refused.json)
  }

  test("a leave and a request end by the clock") {
    val d     = desk()
    val stale = asked(d)
    clock.advance(Duration.ofMinutes(10))
    assertEquals(d.requests, Vector.empty)
    assert(as(d, "GET", s"/leaves/requests/$stale").json.contains("lapsed"))
    val leave = d.give(asked(d), "ada")
    clock.advance(Duration.ofHours(8))
    val refused = as(d, "POST", s"/leaves/${leave.id}/token")
    assert(refused.json.contains("the leave was ended at its bound"), refused.json)
  }

  test("a desk served answers over HTTP at the address it names as its issuer") {
    val serving = LeaveDesk.serve("127.0.0.1", 0)
    try
      val client = java.net.http.HttpClient.newHttpClient()
      val got    = client.send(
        java.net.http.HttpRequest
          .newBuilder(java.net.URI(s"${serving.url}/.well-known/openid-configuration"))
          .build(),
        java.net.http.HttpResponse.BodyHandlers.ofString()
      )
      assertEquals(got.statusCode, 200)
      assert(got.body.contains(s""""issuer":"${serving.url}""""), got.body)
      assertEquals(serving.desk.issuer, serving.url)
    finally serving.stop()
  }
