package ankka.sidecar

import ankka.http.{Acl, HttpEndpoint, HttpServer, LocalCallers}
import ankka.sdk.LeaveTerms
import ankka.testkit.{AnkkaTestKit, LogCapturing}
import com.typesafe.config.ConfigFactory

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}

/** The desk a sidecar hosts for a process kit, answered at the sidecar's own address. */
class LocalDeskSuite extends munit.FunSuite with LogCapturing:

  private final class Home extends HttpEndpoint("/home"):
    val acl: Acl = Acl.AllowAll
    get("/")(() => "home")

  private lazy val desk = LocalDesk.from(Map(LocalDesk.Variable -> "local")).toOption.flatten.get
  private var kit: AnkkaTestKit = null

  override def beforeAll(): Unit =
    kit = AnkkaTestKit.start(
      Nil,
      Seq(HttpServer.at("127.0.0.1", 0)(_ => Home()).withDesk(desk.desk)),
      settings = LocalDesk.configured(ConfigFactory.empty, Some(desk))
    )
  override def afterAll(): Unit =
    if kit != null then kit.stop()
    desk.stop()

  private def send(
      method: String,
      path: String,
      body: String = "",
      token: String = LocalCallers.token
  ): (Int, String) =
    val base   = kit.service.boundAddresses.find(_.startsWith("http")).get
    val answer = HttpClient
      .newHttpClient()
      .send(
        HttpRequest
          .newBuilder(URI.create(base + path))
          .header("Authorization", s"Bearer $token")
          .method(method, HttpRequest.BodyPublishers.ofString(body))
          .build(),
        HttpResponse.BodyHandlers.ofString()
      )
    (answer.statusCode, answer.body)

  test("a kit answers, at the sidecar's address, the leave its service asked for") {
    val asked = kit.service.services.leaves.ask(LeaveTerms("meeting-42"))
    assert(send("GET", "/_ankka/desk/requests")._2.contains(asked.code))
    val (status, granted) =
      send("POST", s"/_ankka/desk/requests/${asked.code}/give", """{"subject":"ada"}""")
    assertEquals(status, 200, granted)
    val leave = desk.desk.leaves.head.id
    assert(kit.service.services.leaves.token(leave).value.nonEmpty)
    assertEquals(send("POST", s"/_ankka/desk/leaves/$leave/end")._1, 204)
    assertEquals(send("GET", "/home/")._2, "home")
  }

  test("nobody without the local caller token is answered, and only the desk's own routes are") {
    assertEquals(send("GET", "/_ankka/desk/requests", token = "wrong")._1, 403)
    // The routes a service calls are the desk's, on loopback: not at the service's address.
    assertEquals(send("POST", "/leaves", """{"reference":"m"}""")._1, 404)
  }

  test("a sidecar hosts a desk only when asked to, and never in a cluster") {
    assertEquals(LocalDesk.from(Map.empty), Right(None))
    val clustered = Map(LocalDesk.Variable -> "local", "ANKKA_CLUSTER_MODE" -> "kubernetes")
    assert(LocalDesk.from(clustered).left.exists(_.contains("cluster")))
    assert(LocalDesk.from(Map(LocalDesk.Variable -> "yes")).left.exists(_.contains("'yes'")))
    assertEquals(Main.run(clustered), 1)
  }

  test("the desk on its own is the issuer it is told to be, for the people it is told of") {
    val said = Vector(
      "--port",
      "0",
      "--issuer",
      "http://ankka-desk:7640",
      "--project",
      "meetings",
      "--people",
      """[{"subject":"ada","name":"Ada"}]"""
    )
    val alone = LocalDeskMain.serve(said).fold(fail(_), identity)
    try
      assertEquals(alone.desk.personToken("ada").token.split('.').length, 3)
      intercept[ankka.runtime.leaves.LeaveDesk.Refused](alone.desk.personToken("eve")): Unit
      val port     = java.net.URI.create(alone.url).getPort
      val document = HttpClient
        .newHttpClient()
        .send(
          HttpRequest
            .newBuilder(URI.create(s"http://127.0.0.1:$port/.well-known/openid-configuration"))
            .build(),
          HttpResponse.BodyHandlers.ofString()
        )
      assert(document.body.contains(""""issuer":"http://ankka-desk:7640""""), document.body)
    finally alone.stop()
    for (wrong, why) <- Vector(
        said.drop(2)           -> "--port is not given",
        said.updated(1, "far") -> "--port 'far' is not a port",
        said.updated(7, "ada") -> "--people is not a list of people",
        said.dropRight(1)      -> "cannot read --port 0"
      )
    do assert(LocalDeskMain.serve(wrong).left.exists(_.startsWith(why)), LocalDeskMain.serve(wrong))
  }
