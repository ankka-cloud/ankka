package ankka.controlplane.leaves

import ankka.auth.oidc.{Oidc, OidcConfig}
import ankka.cli.Main
import ankka.cli.local.{Desk, LocalProject, LocalState}
import ankka.http.*
import ankka.runtime.leaves.LeaveDesk
import ankka.runtime.{LocalCallerToken, ServiceIdentity}
import ankka.sdk.{LeaveOutcome, LeaveRefused, LeaveTerms}
import ankka.testkit.{AnkkaTestKit, LogCapturing}
import com.typesafe.config.ConfigFactory

import java.io.{ByteArrayOutputStream, PrintStream}
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.util.concurrent.ConcurrentLinkedQueue
import scala.jdk.CollectionConverters.*

/**
 * `features/leaves/local.feature`, its scenarios of a project on a developer's machine: the real
 * command line against the desk `ankka local up` runs, and two real services given exactly the
 * variables the plan gives them. Here because only the control plane's tests see both the command
 * line and the runtime; that Docker starts the desk this way is `LocalUpSuite`'s.
 */
final class LocalProjectLeavesSuite extends munit.FunSuite with LogCapturing:

  private def write(root: Path, path: String, text: String): Unit =
    val file = root.resolve(path)
    Files.createDirectories(file.getParent)
    Files.writeString(file, text, UTF_8): Unit

  private lazy val root: Path =
    val dir     = Files.createTempDirectory("meetings")
    def service = (name: String) =>
      s"""{"name":"$name","owns":"$name","boundary":{"criterion":"ownership","why":"its team"}}"""
    write(
      dir,
      "context-map.json",
      s"""{"project":"meetings","services":[${service("smith")},${service(
          "orders"
        )}],"crossings":[]}"""
    )
    write(
      dir,
      "services/smith/service.json",
      """{"name":"smith","service":{"image":"smith:1","port":9000,"actsForPeople":true}}"""
    )
    write(
      dir,
      "services/orders/service.json",
      """{"name":"orders","service":{"image":"orders:1","port":9001}}"""
    )
    write(dir, "local.json", """{"people":[{"subject":"ada","name":"Ada"}]}""")
    dir

  private lazy val project = LocalProject.read(root).fold(p => fail(p.mkString("; ")), identity)

  private lazy val desk = LeaveDesk.serve(
    "127.0.0.1",
    0,
    issuer = Some(Desk.Issuer),
    people = Some(project.local.people.map(p => LeaveDesk.Person(p.subject, p.name, p.email))),
    project = project.name
  )

  private lazy val state = LocalState(
    deskPort = Some(URI.create(desk.url).getPort),
    // One JVM stands for both services, so the secret the plan would give them is this JVM's.
    callerToken = Some(LocalCallerToken.value)
  )

  /** What the plan gives each service, as the service run from its source reads it. */
  private lazy val variables: Map[String, String] =
    Desk.variables(project, state, onHost = true, declared = Map.empty)

  private lazy val settings = ConfigFactory.parseMap(
    Map(
      "ankka.controlplane.url"  -> variables("ANKKA_CONTROLPLANE_URL"),
      "ankka.machines.issuer"   -> variables("ANKKA_MACHINE_ISSUER"),
      "ankka.machines.jwks-url" -> variables("ANKKA_MACHINE_JWKS_URL")
    ).asJava
  )

  private val told = ConcurrentLinkedQueue[Principal]()

  private final class Orders(people: Acl) extends HttpEndpoint("/orders"):
    val acl: Acl = people
    get("/") { () =>
      told.add(principal)
      "orders"
    }

  private lazy val server = HttpServer.at("127.0.0.1", 0) { _ =>
    val config =
      OidcConfig.fromEnv(variables).fold(problems => fail(problems.mkString("; ")), identity)
    Orders(Oidc.authenticate(config))
  }

  private var orders: AnkkaTestKit = null
  private var smith: AnkkaTestKit  = null

  override def beforeAll(): Unit =
    LocalState.write(root, state)
    orders = AnkkaTestKit.start(
      Nil,
      Seq(server),
      serviceIdentity = ServiceIdentity.local("orders"),
      settings = settings
    )
    smith = AnkkaTestKit.start(
      Nil,
      Nil,
      serviceIdentity = ServiceIdentity.local("smith"),
      localServices = Map("orders" -> s"http://127.0.0.1:${server.boundPort.get}"),
      settings = settings
    )

  override def afterAll(): Unit =
    if smith != null then smith.stop()
    if orders != null then orders.stop()
    desk.stop()

  override def beforeEach(context: BeforeEach): Unit =
    super.beforeEach(context)
    told.clear()

  private def ankka(args: String*): (Int, String, String) =
    val out  = ByteArrayOutputStream()
    val err  = ByteArrayOutputStream()
    val code = Main.run(
      ("local" +: args) ++ Vector("--dir", root.toString),
      PrintStream(out, true, UTF_8),
      PrintStream(err, true, UTF_8)
    )
    (code, out.toString(UTF_8), err.toString(UTF_8))

  private def ok(args: String*): String =
    val (code, out, err) = ankka(args*)
    assertEquals(code, 0, err)
    out

  private def leaves                 = smith.service.services.leaves
  private def ask(reference: String) = leaves.ask(LeaveTerms(reference)).code

  private def givenLeave(code: String): LeaveOutcome.Given = leaves.outcome(code) match
    case g: LeaveOutcome.Given => g
    case other                 => fail(other.toString)

  test(
    "a local project names its people and a service's leave is given by one of them with no issuer set up"
  ) {
    val code  = ask("meeting-42")
    val asked = ok("leaves", "list")
    assert(asked.contains(code) && asked.contains("smith") && asked.contains("meeting-42"), asked)
    val said    = ok("leaves", "give", code, "--as", "ada")
    val outcome = givenLeave(code)
    assert(said.startsWith(s"ada gave smith leave ${outcome.leave}, until "), said)
    assertEquals((outcome.person.subject, outcome.person.display), ("ada", Some("Ada")))
    assert(outcome.bound.isAfter(java.time.Instant.now()))
  }

  test(
    "a token under a local leave is admitted by another service of the local project with the person as its principal"
  ) {
    val code = ask("meeting-42")
    ok("leaves", "give", code, "--as", "ada")
    val answer =
      leaves
        .acting(givenLeave(code).leave)
        .service("orders")
        .request("GET", "/orders", None, None, Nil)
    assertEquals(answer.status, 200, String(answer.body))
    assertEquals(told.asScala.map(_.subject).toVector, Vector("ada"))
    assertEquals(
      told.asScala.flatMap(_.acting).map(a => (a.project, a.service, a.reference)).toVector,
      Vector(("meetings", "smith", "meeting-42"))
    )
  }

  test("a developer declines and ends a local leave from the command line") {
    val declined = ask("meeting-42")
    val other    = ask("meeting-43")
    assertEquals(ok("leaves", "decline", declined, "--as", "ada").trim, "declined")
    ok("leaves", "give", other, "--as", "ada")
    val leave = givenLeave(other).leave
    assertEquals(ok("leaves", "end", leave).trim, s"ended leave $leave")
    assertEquals(leaves.outcome(declined), LeaveOutcome.Declined)
    val refused = intercept[LeaveRefused](leaves.token(leave))
    assert(refused.getMessage.contains("ended by the person"), refused.getMessage)
    assert(ok("leaves", "list").contains("ended by you"))
  }

  test("a person the project does not name gives, declines and is given nothing") {
    val code = ask("meeting-44")
    for words <- Vector(
        Vector("leaves", "give", code, "--as", "eve"),
        Vector("leaves", "decline", code, "--as", "eve"),
        Vector("token", "--as", "eve")
      )
    do
      val (exit, out, err) = ankka(words*)
      assertEquals((exit, out), (1, ""))
      assertEquals(err.trim, "error: no person 'eve' is named in this project")
    assertEquals(leaves.outcome(code), LeaveOutcome.Open)
  }

  test("a person's own token opens the route as them, with no acting service") {
    val token  = ok("token", "--as", "ada").trim
    val answer = HttpClient
      .newHttpClient()
      .send(
        HttpRequest
          .newBuilder(URI.create(s"http://127.0.0.1:${server.boundPort.get}/orders"))
          .header("Authorization", s"Bearer $token")
          .build(),
        HttpResponse.BodyHandlers.ofString()
      )
    assertEquals(answer.statusCode, 200, answer.body)
    assertEquals(told.asScala.map(p => (p.subject, p.acting)).toVector, Vector(("ada", None)))
  }
