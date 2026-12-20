package ankka.controlplane

import ankka.controlplane.api.ControlPlaneAcl
import ankka.controlplane.application.ServiceEntity
import ankka.controlplane.auth.DeployTokenIndex
import ankka.controlplane.deploy.{DeployConfig, ProjectTopicsReader, RehearsalNamespaces}
import ankka.controlplane.domain.{ServiceKey, ServiceObservation}
import ankka.core.EntityId
import ankka.crd.{
  AnkkaProjectStatus,
  BackupsStatus,
  LineStatus,
  ProjectClusterStatus,
  ProjectDatabaseStatus,
  RestoreStatus,
  ServiceVerification
}
import ankka.http.HttpServer
import ankka.runtime.ProjectionRuntime
import ankka.testkit.{AnkkaTestKit, LogCapturing}

import java.net.URI
import java.net.http.{HttpClient, HttpRequest as JdkRequest, HttpResponse as JdkResponse}
import java.time.Duration
import scala.collection.concurrent.TrieMap
import scala.concurrent.duration.{DurationInt, FiniteDuration}

/**
 * The control plane's routes over real HTTP on a managed installation (feature 071): alice owns the
 * organization, bob is a member, root is a platform administrator. What the operator reports of
 * each project is scripted, as the projector would read it, and so are the installation's settings.
 */
trait ManagedDatabaseRoutes extends munit.FunSuite with LogCapturing:

  override val munitTimeout: FiniteDuration = 4.minutes

  private lazy val identity        = TestIdentity()
  protected lazy val alice: String = token("alice")
  protected lazy val bob: String   = token("bob")
  protected lazy val root: String  =
    identity.token(
      "root",
      Some("root@example.test"),
      roles = Set("platform-admin"),
      expiresIn = 2.hours
    )
  private def token(name: String) =
    identity.token(name, Some(s"$name@example.test"), expiresIn = 2.hours)

  protected val Managed: DatabaseConfig = DatabaseConfig(managed = true, cloud = true)

  @volatile protected var databases: DatabaseConfig           = Managed
  @volatile protected var backups: BackupConfig               = BackupConfig.default
  protected val reported: TrieMap[String, AnkkaProjectStatus] = TrieMap.empty

  /** Projects whose status the cluster will not give. */
  @volatile protected var unreadable: Set[String] = Set.empty

  /** Each project's status is given once, and then no more. */
  private val read                = java.util.concurrent.ConcurrentHashMap.newKeySet[String]()
  @volatile private var once      = false
  protected def readOnce: Boolean = once
  protected def readOnce_=(v: Boolean): Unit =
    read.clear()
    once = v

  protected var testKit: AnkkaTestKit = null
  private var baseUrl: String         = ""
  private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()

  protected val First = "2026-12-01T00:00:00Z"
  protected val Last  = "2026-12-18T10:00:00Z"

  protected def line(name: String = "ankka-db"): LineStatus =
    LineStatus(
      name,
      name,
      "BackingUp",
      lastBaseBackup = Some(First),
      firstRestorable = Some(First),
      lastRestorable = Some(Last)
    )

  protected def database(backend: String, host: Option[String]): Option[ProjectDatabaseStatus] =
    Some(ProjectDatabaseStatus("ankka-db", 1, 1, backend = Some(backend), host = host))

  /** A project with a database, as the operator reports it. */
  protected def onHost(host: String, services: String*): AnkkaProjectStatus =
    AnkkaProjectStatus(
      backups = Some(BackupsStatus("none", List(line()))),
      database = database("managed", Some(host)),
      clusters = List(ProjectClusterStatus("ankka-db", "ankka-db", "live", services.toList))
    )

  protected def checked(name: String, present: String*): RestoreStatus =
    RestoreStatus(
      name,
      "ankka-db",
      "2026-12-10T00:00:00Z",
      "Verified",
      reachedAt = Some("2026-12-10T00:00:00Z"),
      services = present.toList.map(s => ServiceVerification(s, present = true, journalRows = 3L))
    )

  override def beforeAll(): Unit =
    val reader: ProjectTopicsReader = projectId =>
      val again = readOnce && !read.add(projectId)
      if unreadable(projectId) || again then throw IllegalStateException("the API server is away")
      reported.get(projectId)
    val rehearse: RehearsalNamespaces = _ => ()
    val server                        = HttpServer.at("127.0.0.1", 0)(
      ControlPlane.endpoints(
        ControlPlaneAcl.composite(
          new DeployTokenIndex(identity.clock),
          identity.acl(),
          identity.config()
        ),
        DeployConfig.default,
        auth = Some(identity.config()),
        clock = identity.clock,
        topics = Some(reader),
        backups = backups,
        rehearsals = Some(rehearse),
        databases = databases
      )*
    )
    testKit = AnkkaTestKit.start(ControlPlane.components, Seq(ProjectionRuntime(), server))
    baseUrl = s"http://127.0.0.1:${server.boundPort.getOrElse(fail("server did not bind"))}"
    assertEquals(send("POST", "/organizations/acme", alice, Some("""{"name":"Acme"}"""))._1, 204)
    makeProject("shop")
    assertEquals(
      send(
        "POST",
        "/organizations/acme/members",
        alice,
        Some("""{"email":"bob@example.test"}""")
      )._1,
      204
    )
    // Bob's first listing claims the invitation; he is a member, not an owner.
    waitUntil("bob is a member") {
      send("GET", "/organizations", bob): Unit
      send("GET", "/projects/shop", bob)._1 == 200
    }

  override def afterAll(): Unit =
    if testKit != null then
      testKit.stop()
      identity.stop()

  protected def waitUntil(what: String)(check: => Boolean): Unit =
    val deadline = System.nanoTime() + 30.seconds.toNanos
    var passed   = check
    while !passed && System.nanoTime() < deadline do
      Thread.sleep(200)
      passed = check
    assert(passed, what)

  protected def makeProject(id: String): Unit =
    val (code, body) =
      send("POST", s"/projects/$id", alice, Some(s"""{"name":"$id","organizationId":"acme"}"""))
    assertEquals(code, 204, body)

  protected def deploy(project: String, service: String, env: String = ""): Unit =
    val (code, body) = send(
      "PUT",
      s"/services/$project/$service",
      alice,
      Some(s"""{"name":"$service","service":{"image":"$service:1"$env}}""")
    )
    assertEquals(code, 200, body)

  /** The operator's report of one service, as the projector folds it in. */
  protected def observe(
      project: String,
      service: String,
      phase: String,
      managed: Boolean,
      detail: Option[String] = None
  ): Unit =
    testKit.componentClient
      .forEventSourcedEntity(EntityId(ServiceKey(project, service).id))
      .call(ServiceEntity.observe)
      .invoke(
        ServiceObservation(
          generation = 99L,
          lifecycle = ankka.controlplane.api.ServiceLifecycle.Ready,
          readyInstances = 1,
          desiredInstances = 1,
          detail = detail,
          database = Some(phase),
          databaseManaged = managed
        )
      ): Unit

  protected def send(
      method: String,
      path: String,
      token: String,
      body: Option[String] = None
  ): (Int, String) =
    val builder = JdkRequest
      .newBuilder(URI.create(baseUrl + path))
      .timeout(Duration.ofSeconds(30))
      .header("Authorization", s"Bearer $token")
    body match
      case Some(json) =>
        builder.header("Content-Type", "application/json")
        builder.method(method, JdkRequest.BodyPublishers.ofString(json)): Unit
      case None => builder.method(method, JdkRequest.BodyPublishers.noBody()): Unit
    val response = http.send(builder.build(), JdkResponse.BodyHandlers.ofString())
    (response.statusCode, response.body)

  protected def refused(answer: (Int, String), code: Int, words: String): Unit =
    assertEquals(answer._1, code, answer._2)
    assert(answer._2.contains(words), s"'$words' is not in ${answer._2}")
