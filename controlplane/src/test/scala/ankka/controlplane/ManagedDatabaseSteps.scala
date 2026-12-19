package ankka.controlplane

import com.github.plokhotnyuk.jsoniter_scala.core.readFromString
import ankka.cli.Main
import ankka.controlplane.api.Wire.given
import ankka.controlplane.api.{
  ProjectStatus,
  RehearsalView,
  RestoreView,
  ServiceLifecycle,
  ServiceStatus,
  SharedRestoreView
}
import ankka.controlplane.deploy.{DeployConfig, Fabric8AnkkaServiceClient, ServiceProjector}
import ankka.crd.{AnkkaProject, AnkkaSerialization, AnkkaService, CloudResource, Databases}
import ankka.http.HttpServer
import ankka.operator.cloud.{
  CloudProviderStack,
  PostgresInCluster,
  ScriptedCloudProvider,
  ScriptedDatabaseAccount,
  ScriptedFulfilment
}
import ankka.operator.cnpg.PostgresCluster
import ankka.operator.{
  BrokerSettings,
  BrokerStack,
  CloudSettings,
  ClusterImages,
  DatabaseBackend,
  InPod,
  Labels,
  ManagedDatabaseSettings,
  Names,
  Operator,
  PkiStack,
  SchemaInit,
  ServiceReconciler,
  Settings as OperatorSettings
}
import ankka.runtime.{Gauges, ProjectionRuntime}
import ankka.testkit.{AnkkaTestKit, GherkinSuite, LogCapturing}
import io.fabric8.kubernetes.api.model.Pod
import io.fabric8.kubernetes.client.{Config, KubernetesClient, KubernetesClientBuilder}
import org.testcontainers.k3s.K3sContainer
import org.testcontainers.utility.DockerImageName

import java.io.{ByteArrayOutputStream, PrintStream}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.duration.{DurationInt, FiniteDuration}
import scala.jdk.CollectionConverters.*
import scala.util.Try

/** Every step of `features/databases-managed/`, and the installation they run on. */
abstract class ManagedDatabaseSteps(directory: String)
    extends GherkinSuite(directory)
    with LogCapturing:

  protected val external: Option[String] =
    sys.props.get("ankka.cloud.external").filter(_.nonEmpty)

  private val K3sImage    = "rancher/k3s:v1.35.1-k3s1"
  private val Tag         = ankka.core.BuildInfo.version.replace('+', '-')
  private val SampleImage = s"sample-shopping-cart:$Tag"
  private val Prefix      = "ankka"
  private val Grace       = 20.seconds
  private val Topic       = "cart-checkouts"

  private val Shared = "the shared database host"
  private val Own    = "a database host of its own"

  // ── the installation ──────────────────────────────────────────────────────

  private lazy val identity = TestIdentity()
  private lazy val root     = identity.token(
    "root",
    Some("root@example.test"),
    roles = Set("platform-admin"),
    expiresIn = 3.hours
  )
  private lazy val olive = identity.token("olive", Some("olive@example.test"), expiresIn = 3.hours)
  private lazy val mia   = identity.token("mia", Some("mia@example.test"), expiresIn = 3.hours)

  private val baseCloud: CloudSettings = external match
    case None    => CloudSettings("gcp", "scripted-account", "london", None, 30.seconds, Grace)
    case Some(_) =>
      CloudSettings
        .read((_, variable) => sys.env.get(variable).filter(_.nonEmpty))
        .getOrElse(fail("-Dankka.cloud.external needs ANKKA_CLOUD_PROVIDER and its settings"))

  /** What a scenario's Givens change of the installation, before its first service. */
  private final case class Installed(
      kmsKey: Option[String] = None,
      sharedReplicas: Int = 0,
      ownHosts: Boolean = true,
      managed: Boolean = true,
      broker: Boolean = false
  )
  @volatile private var installed: Installed = Installed()

  private var k3s: K3sContainer                       = null
  private var k8s: KubernetesClient                   = null
  private var providerClient: KubernetesClient        = null
  private var operator: Operator                      = null
  private var servers: PostgresInCluster              = null
  private var account: ScriptedDatabaseAccount        = null
  private var fulfilment: ScriptedFulfilment          = null
  private var provider: Option[ScriptedCloudProvider] = None
  private var testKit: AnkkaTestKit                   = null
  private var url: String                             = ""
  private var config: Path                            = null
  private var broker: Option[BrokerSettings]          = None
  private var cnpg: Boolean                           = false

  private def databaseConfig: DatabaseConfig =
    DatabaseConfig(managed = installed.managed, ownHosts = installed.ownHosts, cloud = true)

  private def operatorSettings: OperatorSettings = OperatorSettings.default.copy(
    resyncInterval = 3.seconds,
    cloud = Some(baseCloud.copy(kmsKey = installed.kmsKey.orElse(baseCloud.kmsKey))),
    broker = if installed.broker then broker else None,
    databases = ManagedDatabaseSettings(
      if installed.managed then DatabaseBackend.Managed else DatabaseBackend.Cluster,
      sharedReplicas = installed.sharedReplicas,
      ownHosts = installed.ownHosts
    )
  )

  private def startOperator(): Unit =
    if operator != null then operator.close()
    operator = new Operator(k8s, operatorSettings, ServiceReconciler(k8s, operatorSettings))
    operator.start()

  /** The installation says otherwise from now on: the operator is told as a restart tells it. */
  private def install(change: Installed => Installed): Unit =
    val next = change(installed)
    if next != installed then
      installed = next
      startOperator()

  override def beforeAll(): Unit =
    if !munitIgnore then
      external match
        case Some(kubeconfig) =>
          k8s = new KubernetesClientBuilder()
            .withConfig(Config.fromKubeconfig(Files.readString(Paths.get(kubeconfig))))
            .withKubernetesSerialization(AnkkaSerialization())
            .build()
        case None =>
          k3s = new K3sContainer(DockerImageName.parse(K3sImage))
          // The sample is only on this node: a kubelet that clears images from a full disk between
          // two scenarios leaves the next one nothing to pull.
          k3s.setCommand(
            "server",
            "--disable=traefik",
            s"--tls-san=${k3s.getHost}",
            "--kubelet-arg=image-gc-high-threshold=100"
          )
          k3s.start()
          ClusterImages.importInto(k3s, SampleImage)
          k8s = new KubernetesClientBuilder()
            .withConfig(Config.fromKubeconfig(k3s.getKubeConfigYaml))
            .withKubernetesSerialization(AnkkaSerialization())
            .build()
          for crd <- Vector("ankkaservice.yaml", "ankkaproject.yaml") do
            k8s.load(getClass.getResourceAsStream(s"/ankka/crd/$crd")).serverSideApply(): Unit
          k8s
            .load(getClass.getResourceAsStream("/ankka/install/operator.yaml"))
            .items()
            .asScala
            .filter(o =>
              Set("Namespace", "ServiceAccount", "ClusterRole", "ClusterRoleBinding")
                .contains(o.getKind)
            )
            .foreach(o => k8s.resource(o).serverSideApply(): Unit)
          CloudProviderStack.install(k3s, k8s)
          PkiStack.install(k3s, k8s)
          servers = PostgresInCluster(k3s, k8s)
          servers.install()
          account = ScriptedDatabaseAccount(servers)
          fulfilment = ScriptedFulfilment(
            baseCloud.provider,
            baseCloud.account,
            baseCloud.location,
            Grace,
            databaseAccount = account,
            reportEvery = 5.seconds
          )
          providerClient = CloudProviderStack.client(k8s, CloudProviderStack.token(k3s))
          val p = ScriptedCloudProvider(providerClient, fulfilment)
          p.start()
          provider = Some(p)
      startOperator()

      val deployConfig = DeployConfig.default.copy(
        namespacePrefix = Prefix,
        sweepInterval = 2.seconds,
        progressDeadline = 300.seconds
      )
      val projector = ServiceProjector.withClient(
        deployConfig,
        new Fabric8AnkkaServiceClient(k8s, Prefix, resyncMillis = 2000L),
        databases = databaseConfig
      )
      val server = HttpServer.at("127.0.0.1", 0)(
        ControlPlane.endpoints(
          identity.acl(),
          deployConfig,
          auth = Some(identity.config()),
          topics = Some(projector),
          platform = Some(projector),
          rehearsals = Some(projector),
          databases = databaseConfig
        )*
      )
      testKit = AnkkaTestKit.start(
        ControlPlane.componentsWith(projector),
        Seq(ProjectionRuntime(), projector, server)
      )
      url = s"http://127.0.0.1:${server.boundPort.getOrElse(fail("server did not bind"))}"
      config = Files.createTempFile("ankka-managed", ".json")
      Files.delete(config)
      sys.props("ankka.config") = config.toString
      ok(run("organizations", "create", "acme", "--name", "Acme"))
      ok(run("organizations", "members", "add", "acme", "--email", "mia@example.test")): Unit

  override def afterAll(): Unit =
    writing.set(false)
    if testKit != null then identity.stop()
    sys.props.remove("ankka.config"): Unit
    if config != null then Files.deleteIfExists(config): Unit
    if testKit != null then testKit.stop()
    if operator != null then operator.close()
    provider.foreach(_.stop())
    if providerClient != null then providerClient.close()
    if k8s != null then k8s.close()
    if k3s != null then k3s.stop()

  /** The scripted provider's records and its script, which a real provider has none of. */
  private def scripted: ScriptedFulfilment =
    assume(external.isEmpty, "this step reads or scripts the scripted cloud provider")
    fulfilment

  private def postgres: PostgresInCluster =
    assume(external.isEmpty, "this step is inside the scripted cloud's own Postgres")
    servers

  // ── a scenario ────────────────────────────────────────────────────────────

  private var scenario: Int                         = 0
  private var projects: Vector[String]              = Vector.empty
  private var deployed: Vector[(String, String)]    = Vector.empty
  private var projectOfService: Map[String, String] = Map.empty
  private var cartId: String                        = ""
  private var podsBefore: Map[String, Set[String]]  = Map.empty
  private var requestsBefore: Set[String]           = Set.empty
  private var answer: Run                           = Run(0, "", "")
  private var appliedAt: Instant                    = Instant.EPOCH
  private var moment: Instant                       = Instant.EPOCH
  private var restoreName: String                   = ""
  private var loginBefore: (String, String)         = ("", "")
  private var idBefore: Set[String]                 = Set.empty
  private var removalsBefore: Map[String, Int]      = Map.empty
  private var factsBefore: ProjectStatus            = null
  private var connection: (Boolean, String)         = (false, "")
  private var handWritten: (String, String)         = ("", "")
  private var reissuedAt: Instant                   = Instant.EPOCH
  private val writing                               = new AtomicBoolean(false)
  private val written = new java.util.concurrent.ConcurrentLinkedQueue[String]()

  override def beforeEach(context: BeforeEach): Unit =
    if !munitIgnore then
      writing.set(false)
      clean()
      scenario += 1
      projects = Vector.empty
      deployed = Vector.empty
      projectOfService = Map.empty
      cartId = s"c-$scenario"
      podsBefore = Map.empty
      answer = Run(0, "", "")
      restoreName = ""
      written.clear()
      removalsBefore = if external.isEmpty then account.removalsByPurpose else Map.empty
      val needsBroker = context.test.name.contains("message id") ||
        context.test.name.contains("begins a line of history")
      if needsBroker && broker.isEmpty && external.isEmpty then
        broker = Some(BrokerStack.install(k3s))
      install(_ => Installed(broker = needsBroker))

  /** Takes away everything an earlier scenario made, the pretend cloud's hosts among them. */
  private def clean(): Unit =
    for (project, service) <- deployed do run("services", "delete", service, "-p", project): Unit
    for project <- projects do waitQuietly(60.seconds)(run("projects", "delete", project).code == 0)
    as(root, "installation", "database", "switch", "--back"): Unit
    for project <- projects; suffix <- Vector("", "-rehearsal") do
      Try(k8s.namespaces().withName(s"$Prefix-$project$suffix").delete()): Unit
    if external.isEmpty then
      fulfilment.proceed()
      // Every request, a deleted project's too: one still there when its host is forgotten is
      // reported on again, and the host made again.
      val requests = k8s.resources(classOf[CloudResource]).inAnyNamespace()
      waitQuietly(90.seconds) {
        requests.list().getItems.asScala.foreach(r => k8s.resource(r).delete(): Unit)
        Thread.sleep(1500)
        requests.list().getItems.isEmpty
      }
      account.forget()

  private def waitQuietly(timeout: FiniteDuration)(check: => Boolean): Unit =
    val deadline = System.nanoTime() + timeout.toNanos
    while !Try(check).getOrElse(false) && System.nanoTime() < deadline do Thread.sleep(500)

  // ── the CLI ───────────────────────────────────────────────────────────────

  private final case class Run(code: Int, out: String, err: String):
    def all: String = out + err

  private def as(token: String, args: String*): Run =
    val out  = ByteArrayOutputStream()
    val err  = ByteArrayOutputStream()
    val code = Main.run(
      args ++ Seq("--url", url, "--token", token),
      PrintStream(out, true, StandardCharsets.UTF_8),
      PrintStream(err, true, StandardCharsets.UTF_8)
    )
    Run(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8))

  /** As the organization's owner, unless a step says who. */
  private def run(args: String*): Run = as(olive, args*)

  private def ok(run: Run): Run =
    assertEquals(run.code, 0, run.all)
    run

  private def waitFor(timeout: FiniteDuration, what: => String)(check: => Boolean): Unit =
    val deadline = System.nanoTime() + timeout.toNanos
    var passed   = false
    var last     = Option.empty[Throwable]
    while !passed && System.nanoTime() < deadline do
      passed =
        try check
        catch
          case e: Throwable =>
            last = Some(e)
            false
      if !passed then Thread.sleep(1000)
    if !passed then
      fail(
        s"$what did not happen within $timeout" +
          last.fold("")(e => s"\nthe check last threw: $e") + s"\n$state"
      )

  /** What the cluster holds, for a wait that timed out. */
  private def state: String =
    if k3s == null then ""
    else
      def kubectl(args: String*) =
        Try(PkiStack.exec(k3s, 30.seconds, ("kubectl" +: args)*)).fold(_.toString, _.getStdout)
      val pods = kubectl("get", "pods,jobs", "-A", "-o", "wide").linesIterator
        .filter(l => l.contains("ankka-") || l.contains("scripted-cloud"))
        .mkString("\n")
      val requests = k8s
        .resources(classOf[CloudResource])
        .inAnyNamespace()
        .list()
        .getItems
        .asScala
        .map(r =>
          s"${r.getMetadata.getNamespace}/${r.getMetadata.getName}: " +
            Option(r.getStatus).fold("no status")(s =>
              s"${s.phase} ${s.detail.getOrElse("")} observed ${s.observedGeneration} of " +
                r.getMetadata.getGeneration
            )
        )
        .mkString("\n")
      val failing = kubectl(
        "get",
        "pods",
        "-A",
        "-o",
        "jsonpath={range .items[*]}{.metadata.namespace} {.metadata.name} {.status.phase}{\"\\n\"}{end}"
      ).linesIterator
        .map(_.split(' '))
        .collect {
          case Array(ns, name, phase) if ns.startsWith("ankka-") && phase != "Succeeded" =>
            s"== $ns/$name\n" + kubectl("logs", "-n", ns, name, "--all-containers", "--tail", "25")
        }
        .take(4)
        .mkString("\n")
      s"$pods\n$requests\n$failing"

  // ── projects and services ─────────────────────────────────────────────────

  private def real(project: String): String       = s"$project-$scenario"
  private def namespace(project: String): String  = s"$Prefix-${real(project)}"
  private def projectFor(service: String): String =
    projectOfService.getOrElse(
      service,
      if Set("ledger", "wallet", "rewards")(service) then "bank"
      else if service == "lobby" then "games"
      else "shop"
    )

  private def ensureProject(project: String): Unit =
    if !projects.contains(real(project)) then
      ok(
        run(
          "projects",
          "create",
          real(project),
          "--name",
          real(project),
          "--organization",
          "acme"
        )
      )
      projects = projects :+ real(project)

  private def askOwnHost(project: String, more: String*): Unit =
    ensureProject(project)
    ok(
      run((Vector("projects", "database", "set", real(project), "--host", "own") ++ more)*)
    ): Unit

  private def ensureOn(project: String, where: String, more: String*): Unit =
    if where == Own then askOwnHost(project, more*) else ensureProject(project)

  private def descriptor(service: String): String =
    val env = Vector(
      Option.when(service == "supplied")(
        """{"name":"ANKKA_DB_HOST","value":"db.example.test"}"""
      ),
      Some("""{"name":"CART_REMINDERS","value":"on"}""")
    ).flatten
    s"""{"name":"$service","service":{"image":"$SampleImage","env":[${env.mkString(",")}]}}"""

  private def apply(project: String, service: String, json: String = ""): Unit =
    projectOfService += service -> project
    ensureProject(project)
    val file = Files.createTempFile("ankka-managed", ".json")
    try
      Files.writeString(file, if json.isEmpty then descriptor(service) else json): Unit
      appliedAt = Instant.now()
      ok(run("services", "apply", "-f", file.toString, "-p", real(project))): Unit
    finally Files.deleteIfExists(file): Unit
    if !deployed.contains(real(project) -> service) then
      deployed = deployed :+ (real(project) -> service)

  private def statusOf(service: String): Option[ServiceStatus] =
    val got = run("services", "get", service, "-p", real(projectFor(service)), "-o", "json")
    Option.when(got.code == 0)(readFromString[ServiceStatus](got.out))

  private def isReady(service: String): Boolean =
    statusOf(service).exists(s => s.lifecycle == ServiceLifecycle.Ready && s.confirmed)

  private def awaitReady(service: String): Unit =
    waitFor(6.minutes, s"$service being ready: ${statusOf(service)}")(isReady(service))

  private def deploy(project: String, service: String): Unit =
    if !deployed.contains(real(project) -> service) then
      if installed.broker && service == "cart" || installed.broker && service == "wallet" then
        ensureProject(project)
        ok(
          run("projects", "topics", "set", Topic, "--partitions", "1", "-p", real(project))
        ): Unit
      apply(project, service)
    awaitReady(service)

  private def projectStatus(project: String): ProjectStatus =
    readFromString[ProjectStatus](
      ok(run("projects", "status", real(project), "-o", "json")).out
    )

  private def pods(service: String): Vector[Pod] =
    k8s
      .pods()
      .inNamespace(namespace(projectFor(service)))
      .withLabel("app.kubernetes.io/name", service)
      .list()
      .getItems
      .asScala
      .toVector
      .filter(_.getMetadata.getDeletionTimestamp == null)

  private def ids(service: String): Set[String] = pods(service).map(_.getMetadata.getUid).toSet

  private def resource(service: String): Option[AnkkaService] =
    Option(
      k8s
        .resources(classOf[AnkkaService])
        .inNamespace(namespace(projectFor(service)))
        .withName(service)
        .get()
    )

  /** A service's own HTTP API, from inside one of its ready pods with its own certificate. */
  private def call(
      service: String,
      method: String,
      path: String,
      body: Option[String] = None
  ): (Int, String) =
    val ns  = namespace(projectFor(service))
    val pod = pods(service)
      .filter(p =>
        p.getStatus.getConditions.asScala
          .exists(c => c.getType == "Ready" && c.getStatus == "True")
      )
      .sortBy(_.getMetadata.getCreationTimestamp)
      .lastOption
      .getOrElse(fail(s"$service has no ready pod"))
    InPod.curl(
      k3s,
      ns,
      pod.getMetadata.getName,
      s"https://$service.$ns.svc.cluster.local:9000$path",
      method = method,
      body = body,
      container = Some(service)
    )

  private def record(service: String, product: String, cart: String = ""): Unit =
    val id           = if cart.isEmpty then cartId else cart
    val (code, body) = call(
      service,
      "POST",
      s"/carts/$id/items",
      Some(s"""{"productId":"$product","name":"$product","quantity":1}""")
    )
    assert(Set(200, 204)(code), s"adding $product to $service answered $code: $body")

  private def holds(service: String, product: String): Boolean =
    val (code, body) = call(service, "GET", s"/carts/$cartId")
    assertEquals(code, 200, body)
    body.contains(s"\"$product\"")

  private def awaitHolds(service: String, product: String): Unit =
    waitFor(2.minutes, s"$service holding $product")(holds(service, product))

  // ── requests and hosts ────────────────────────────────────────────────────

  private def request(ns: String, name: String): Option[CloudResource] =
    Option(k8s.resources(classOf[CloudResource]).inNamespace(ns).withName(name).get())

  private def databaseRequests(ns: String): Vector[CloudResource] =
    k8s
      .resources(classOf[CloudResource])
      .inNamespace(ns)
      .list()
      .getItems
      .asScala
      .toVector
      .filter(_.getSpec.kind.startsWith("database"))

  private def ownRequest(project: String, line: String = Databases.Line): String =
    Databases.projectHostRequest(real(project), line)

  private def hostRequest(where: String, project: String): CloudResource =
    val (ns, name) =
      if where == Shared then Names.OperatorNamespace -> Databases.sharedHostRequest(Databases.Line)
      else namespace(project)                         -> ownRequest(project)
    waitFor(60.seconds, s"the request $name")(request(ns, name).isDefined)
    request(ns, name).get

  private def outputsOf(r: CloudResource): Map[String, String] =
    Option(r.getStatus).map(_.outputs).getOrElse(Map.empty)

  /** Where a project's database is, as the project's own status says it. */
  private def whereIs(project: String): String =
    if projectStatus(project).database.flatMap(_.host).contains("own") then Own else Shared

  private def hostId(project: String): String =
    outputsOf(hostRequest(whereIs(project), project))("hostId")

  private def databaseName(service: String): String =
    Databases.name(real(projectFor(service)), service)

  private def login(service: String, line: String = Databases.Line): (String, String) =
    val data = k8s
      .secrets()
      .inNamespace(namespace(projectFor(service)))
      .withName(Databases.loginSecret(service, line))
      .get()
      .getData
      .asScala
    def entry(name: String) =
      new String(java.util.Base64.getDecoder.decode(data(name)), StandardCharsets.UTF_8)
    entry("ANKKA_DB_USER") -> entry("ANKKA_DB_PASSWORD")

  private def noInstanceStarts(service: String, seconds: Int = 12): Unit =
    for _ <- 1 to seconds do
      assert(
        k8s
          .apps()
          .deployments()
          .inNamespace(namespace(projectFor(service)))
          .withName(service)
          .get() == null,
        s"$service has a Deployment"
      )
      Thread.sleep(1000)

  private def rows(project: String, database: String, table: String): Int =
    postgres.query(hostId(project), database, s"select count(*) from $table").trim.toInt

  /** What the scripted cloud keeps now is what a restore to a moment after it holds. */
  private def mark(project: String): Unit =
    Thread.sleep(1500)
    // What a service recorded is there once it answered; how far its views have read it, a moment
    // later. A mark is of both.
    val held = postgres.databases(hostId(project)).filter { name =>
      Try(rows(project, name, "event_journal")).getOrElse(0) > 0
    }
    waitQuietly(60.seconds) {
      held.forall(rows(project, _, "projection_timestamp_offset_store") > 0)
    }
    postgres.mark(hostId(project), Instant.now())
    Thread.sleep(500)
    moment = Instant.now()
    waitFor(2.minutes, s"${real(project)} restorable to $moment") {
      projectStatus(project).lines
        .find(_.line == Databases.Line)
        .flatMap(_.lastRestorable)
        .exists(_.isAfter(moment))
    }

  // ── Background ────────────────────────────────────────────────────────────

  Given("an installation whose database backend is managed") { () =>
    assert(installed.managed)
  }

  Given("a project {string} with no services")((project: String) => ensureProject(project))

  Given("a project {string} with no services, for which no database host of its own was asked") {
    (project: String) => ensureProject(project)
  }

  Given("an owner of the organization {string} is in") { (_: String) =>
    assert(ok(run("organizations", "list")).out.linesIterator.exists(_.contains("owner")))
  }

  private def memberIsIn(): Unit =
    val _ = as(mia, "whoami")
    waitFor(1.minute, "mia being a member") {
      as(mia, "organizations", "list").out.contains("acme")
    }

  Given("a member of the organization {string} is in")((_: String) => memberIsIn())

  Given("a member of the organization {string} who is not an owner is in")((_: String) =>
    memberIsIn()
  )

  Given("a platform administrator is in") { () =>
    assertEquals(as(root, "installation", "database", "restores").code, 0)
  }

  // ── provisioning.feature ──────────────────────────────────────────────────

  When(
    "a member applies a descriptor for the service {string} in the project {string} that says nothing of a database"
  ) { (service: String, project: String) =>
    requestsBefore = Set.empty
    apply(project, service)
  }

  Then(
    "the operator writes a database request for {string} and a database credential request for {string}"
  ) { (service: String, _: String) =>
    val ns = namespace(projectFor(service))
    waitFor(3.minutes, "both requests") {
      request(ns, s"$service-database").isDefined &&
      request(ns, s"$service-database-credential").isDefined
    }
    val asked = request(ns, s"$service-database").get
    assertEquals(asked.getSpec.parameters("name"), databaseName(service))
    assertEquals(
      asked.getMetadata.getOwnerReferences.asScala.map(o => o.getKind -> o.getName).toVector,
      Vector("AnkkaService" -> service)
    )
  }

  private def provisionedOn(service: String, where: String): Unit =
    val project = projectFor(service)
    awaitReady(service)
    val host = outputsOf(hostRequest(where, project))("hostId")
    val db   = request(namespace(project), s"$service-database").getOrElse(fail("no request"))
    assertEquals(db.getSpec.parameters("host"), host)
    assert(Set("Ready", "Recovered")(db.getStatus.phase), db.getStatus.toString)
    if external.isEmpty then
      assert(servers.databases(host).contains(databaseName(service)), servers.databases(host))

  Then("a database is provisioned for {string} on a database host") { (service: String) =>
    provisionedOn(service, Shared)
  }

  Then("a database is provisioned for {string} on the database host of {string}") {
    (service: String, project: String) =>
      awaitReady(service)
      provisionedOn(service, whereIs(project))
  }

  Then("the database of {string} is provisioned on the shared database host") { (service: String) =>
    provisionedOn(service, Shared)
  }

  Then("the database of {string} is provisioned on the database host of {string}") {
    (service: String, _: String) => provisionedOn(service, Own)
  }

  Then("every instance of {string} is ready, connected to the database of {string}") {
    (service: String, _: String) =>
      awaitReady(service)
      record(service, "pen")
      awaitHolds(service, "pen")
      if external.isEmpty then
        // Its own answer came from that database: the event is there and nowhere else.
        val events = servers
          .query(
            hostId(projectFor(service)),
            databaseName(service),
            s"select count(*) from event_journal where persistence_id like '%$cartId'"
          )
          .trim
        assert(events.toInt > 0, events)
  }

  Then("the report of {string} says that its database was provisioned and that it is managed") {
    (service: String) =>
      assertEquals(statusOf(service).flatMap(_.database), Some("provisioned (managed)"))
      assert(
        ok(run("services", "get", service, "-p", real(projectFor(service)))).out
          .contains("(managed)")
      )
  }

  Given("a deployed service {string} with a managed database")((service: String) =>
    deploy(projectFor(service), service)
  )

  Given("a deployed service {string} in the project {string} with a managed database") {
    (service: String, project: String) =>
      projectOfService += service -> project
      deploy(project, service)
  }

  Given("{string} has recorded an event") { (service: String) =>
    record(service, "pen")
    awaitHolds(service, "pen")
  }

  private def restarted(service: String): Unit =
    val before = ids(service)
    ok(run("services", "restart", service, "-p", real(projectFor(service)))): Unit
    waitFor(5.minutes, s"$service replaced") {
      val now = ids(service)
      now.nonEmpty && now.intersect(before).isEmpty && isReady(service)
    }

  When("{string} is restarted")((service: String) => restarted(service))

  Then("{string} still holds the event")((service: String) => awaitHolds(service, "pen"))

  Then("the database of {string} is not the database of {string}") { (one: String, two: String) =>
    awaitReady(one)
    record(one, "only-here")
    awaitHolds(one, "only-here")
    assert(!holds(two, "only-here"))
    assertNotEquals(databaseName(one), databaseName(two))
  }

  When("a member applies the same descriptor for {string} again") { (service: String) =>
    requestsBefore = databaseRequests(namespace(projectFor(service)))
      .map(r => s"${r.getMetadata.getUid} ${r.getMetadata.getGeneration}")
      .toSet
    apply(projectFor(service), service)
    Thread.sleep(8000)
    awaitReady(service)
  }

  Then("no cloud request is written that was not written before") { () =>
    val project = projectFor(deployed.last._2)
    assertEquals(
      databaseRequests(namespace(project))
        .map(r => s"${r.getMetadata.getUid} ${r.getMetadata.getGeneration}")
        .toSet,
      requestsBefore
    )
  }

  Given("{string} has since been deleted") { (service: String) =>
    val ns = namespace(projectFor(service))
    ok(run("services", "delete", service, "-p", real(projectFor(service))))
    waitFor(2.minutes, s"$service and its requests going away") {
      resource(service).isEmpty && request(ns, s"$service-database").isEmpty &&
      pods(service).isEmpty
    }
  }

  When("a member applies a descriptor for the service {string} in the same project") {
    (service: String) =>
      apply(projectFor(service), service)
      awaitReady(service)
  }

  Then("the fulfilment of the database request for {string} is {string}") {
    (service: String, phase: String) =>
      waitFor(60.seconds, s"the database request $phase") {
        request(namespace(projectFor(service)), s"$service-database")
          .exists(_.getStatus.phase == phase)
      }
  }

  Then("the report of {string} says that its database was recovered") { (service: String) =>
    waitFor(30.seconds, "the report saying recovered") {
      statusOf(service).flatMap(_.database).contains("recovered existing data (managed)")
    }
  }

  Given("a project {string} whose database host is not yet made") { (project: String) =>
    scripted.stalling("platform.database-host", "making the database host, about 8 minutes")
    ensureProject(project)
  }

  Then(
    "within 1 minute the report of {string} says that it waits for its database host, with the detail of the fulfilment"
  ) { (service: String) =>
    val left = 60 - java.time.Duration.between(appliedAt, Instant.now()).toSeconds
    waitFor(left.max(1L).toInt.seconds, "the wait being said") {
      statusOf(service).exists(s =>
        s.database.contains(
          "waiting for its database host: making the database host, about 8 minutes"
        ) && s.detail.exists(_.contains("about 8 minutes"))
      )
    }
  }

  Then("no instance of {string} starts until the database of {string} is provisioned") {
    (service: String, _: String) =>
      noInstanceStarts(service)
      scripted.proceed()
      val proceeded = Instant.now()
      awaitReady(service)
      info(
        s"SC-002: ready ${java.time.Duration.between(proceeded, Instant.now()).toSeconds}s after " +
          "the host was let be made"
      )
  }

  /** CloudNativePG, for the one scenario with a project database in the cluster. */
  private def installCnpg(): Unit =
    if !cnpg then
      PkiStack.kubectl(
        k3s,
        "apply",
        "--server-side",
        "--force-conflicts",
        "-f",
        ankka.operator.BackupStack.Cnpg
      ): Unit
      PkiStack.kubectl(
        k3s,
        "-n",
        "cnpg-system",
        "rollout",
        "status",
        "deployment/cnpg-controller-manager",
        "--timeout=240s"
      ): Unit
      // The webhook serves a moment after its Deployment has rolled out.
      Thread.sleep(15000)
      cnpg = true

  Given(
    "a deployed service {string} in the project {string} whose project database was made in the cluster"
  ) { (service: String, project: String) =>
    assume(external.isEmpty, "this scenario puts CloudNativePG in the suite's own cluster")
    installCnpg()
    install(_.copy(managed = false))
    startOperator() // whose informers now find CNPG's types
    deploy(project, service)
    install(_.copy(managed = true))
  }

  Then(
    "a database is provisioned for {string} in the project database of {string} in the cluster"
  ) { (service: String, project: String) =>
    awaitReady(service)
    assertEquals(statusOf(service).flatMap(_.database), Some("provisioned"))
    assert(
      k8s
        .resources(classOf[PostgresCluster])
        .inNamespace(namespace(project))
        .withName("ankka-db")
        .get() != null
    )
  }

  private def nothingAsked(project: String): Unit =
    assertEquals(databaseRequests(namespace(project)).map(_.getMetadata.getName), Vector.empty)
    assertEquals(
      databaseRequests(Names.OperatorNamespace).map(_.getMetadata.getName),
      Vector.empty
    )

  Then("no cloud request is written for a database of {string}") { (name: String) =>
    Thread.sleep(8000)
    nothingAsked(if name == "cart" then projectFor("supplied") else name)
  }

  Given("a descriptor for the service {string} that declares a database of its own") { (_: String) =>
    projectOfService += "supplied" -> "shop"
  }

  Given("a descriptor for a service {string} that says nothing of a database")((_: String) => ())

  Given("the operator of the installation")(() => assert(operator != null))

  When("a member applies the descriptor") { () =>
    if projectOfService.contains("supplied") then apply("shop", "supplied")
    else apply("shop", "cart")
  }

  Then("the report of {string} says that its database was supplied") { (_: String) =>
    waitFor(60.seconds, "the report saying supplied") {
      statusOf("supplied").flatMap(_.database).exists(_.startsWith("supplied"))
    }
  }

  // ── credential.feature ────────────────────────────────────────────────────

  Given(
    "a deployed service {string} in the project {string} with a managed database on the same database host"
  ) { (service: String, project: String) =>
    projectOfService += service -> project
    deploy(project, service)
    assertEquals(hostId(project), hostId(projectFor("cart")))
  }

  When("{string} connects to the database of {string} with its own database credential") {
    (one: String, two: String) =>
      val (user, password) = login(one)
      val host             = hostId(projectFor(one))
      assert(postgres.connect(host, user, password, databaseName(one))._1, "its own lets it in")
      connection = postgres.connect(host, user, password, databaseName(two))
  }

  Then("the database of {string} refuses {string}") { (_: String, _: String) =>
    assert(!connection._1, "it was let in")
    assert(connection._2.contains("permission denied for database"), connection._2)
  }

  When("{string} connects to its database") { (service: String) =>
    record(service, "pen")
    awaitHolds(service, "pen")
  }

  Then(
    "{string} checked the certificate of the database against the authority the fulfilment named before it sent its database credential"
  ) { (service: String) =>
    val project   = projectFor(service)
    val container = pods(service).head.getSpec.getContainers.asScala.find(_.getName == service).get
    val env       =
      container.getEnv.asScala.filter(_.getValue != null).map(e => e.getName -> e.getValue).toMap
    val outputs = outputsOf(hostRequest(Shared, project))
    assertEquals(env("ANKKA_DB_SSL_MODE"), outputs("verification"))
    val authority = k8s
      .configMaps()
      .inNamespace(namespace(project))
      .withName(Databases.authorityConfigMap(Databases.Line))
      .get()
    assertEquals(authority.getData.get("ca.crt"), outputs("authority"))
    // Every connection it has is encrypted; that it would have sent nothing to a host it could not
    // check is the next scenario's.
    val clear = postgres
      .query(
        outputs("hostId"),
        "postgres",
        "select count(*) from pg_stat_activity a join pg_stat_ssl s using (pid) " +
          s"where a.datname = '${databaseName(service)}' and a.client_addr is not null and not s.ssl"
      )
      .trim
    assertEquals(clear, "0")
  }

  Given(
    "a deployed service {string} whose managed database shows a certificate the authority {string} trusts did not issue"
  ) { (service: String, _: String) =>
    deploy(projectFor(service), service)
    postgres.impersonate(hostId(projectFor(service)))
    podsBefore = Map(service -> ids(service))
  }

  When("{string} starts") { (service: String) =>
    ok(run("services", "restart", service, "-p", real(projectFor(service)))): Unit
    waitFor(2.minutes, "a new instance")(ids(service).exists(!podsBefore(service)(_)))
  }

  Then("{string} does not connect to the database") { (service: String) =>
    for _ <- 1 to 20 do
      val fresh = pods(service).filterNot(p => podsBefore(service)(p.getMetadata.getUid))
      assert(
        fresh.forall(p =>
          !Option(p.getStatus.getConditions).toVector
            .flatMap(_.asScala)
            .exists(c => c.getType == "Ready" && c.getStatus == "True")
        ),
        "an instance started over a connection it could not check"
      )
      Thread.sleep(1000)
  }

  Then("{string} reports that the certificate of the database did not verify") { (service: String) =>
    waitFor(4.minutes, "the report saying so: " + statusOf(service)) {
      statusOf(service).flatMap(_.detail).exists(_.contains(SchemaInit.NotVerified)) ||
      pods(service).exists(p =>
        Option(p.getStatus.getInitContainerStatuses).toVector
          .flatMap(_.asScala)
          .flatMap(c => Vector(Option(c.getState), Option(c.getLastState)).flatten)
          .flatMap(s => Option(s.getTerminated).flatMap(t => Option(t.getMessage)))
          .exists(_.contains(SchemaInit.NotVerified))
      )
    }
  }

  private def tokenOf(who: String): String =
    if who == "the cloud provider" then CloudProviderStack.token(k3s)
    else
      PkiStack
        .kubectl(
          k3s,
          "create",
          "token",
          "ankka-operator",
          "-n",
          Names.OperatorNamespace,
          "--duration=10m"
        )
        .trim

  private def readsLogin(who: String, service: String): Unit =
    assume(external.isEmpty, "a token is minted in the suite's own cluster")
    val client = CloudProviderStack.client(k8s, tokenOf(who))
    try
      val refused = intercept[io.fabric8.kubernetes.client.KubernetesClientException](
        client
          .secrets()
          .inNamespace(namespace(projectFor(service)))
          .withName(Databases.loginSecret(service, Databases.Line))
          .get()
      )
      answer = Run(refused.getCode, "", refused.getMessage)
    finally client.close()

  When("the operator tries to read the database credential of {string}") { (service: String) =>
    readsLogin("the operator", service)
  }
  When("the cloud provider tries to read the database credential of {string}") { (service: String) =>
    readsLogin("the cloud provider", service)
  }
  Then("the operator is refused")(() => assertEquals(answer.code, 403, answer.err))
  Then("the cloud provider is refused")(() => assertEquals(answer.code, 403, answer.err))

  When("a member asks for the database credential of {string} to be issued again") {
    (service: String) =>
      memberIsIn()
      loginBefore = login(service)
      podsBefore = Map(service -> ids(service))
      ok(
        as(mia, "services", "database", "reissue", service, "-p", real(projectFor(service)))
      ): Unit
  }

  Then("{string} is restarted once the fulfilment says the new database credential is in place") {
    (service: String) =>
      val ns      = namespace(projectFor(service))
      def inPlace =
        request(ns, s"$service-database-credential")
          .map(_.getStatus)
          .filter(
            _.credentialGeneration.contains(2L)
          )
      waitFor(2.minutes, "generation 2 in place") {
        // Nothing is replaced before it is.
        val before = inPlace.isEmpty
        if before && resource(service).isDefined then
          assert(ids(service).subsetOf(podsBefore(service)), "restarted before it was in place")
        inPlace.isDefined
      }
      reissuedAt = Instant.parse(inPlace.get.credentialReportedAt.get)
      waitFor(5.minutes, s"$service restarted onto it") {
        val now = pods(service)
        now.nonEmpty && isReady(service) && now.forall(p =>
          !podsBefore(service)(p.getMetadata.getUid) &&
            p.getMetadata.getAnnotations.get(Labels.DatabaseCredentialKey) == "2"
        )
      }
  }

  Then(
    "{string} connects to its database with a database credential that is not the one it had before, once it is restarted"
  ) { (service: String) =>
    assertNotEquals(login(service), loginBefore)
    record(service, "after")
    awaitHolds(service, "after")
    def connected = postgres
      .query(
        hostId(projectFor(service)),
        "postgres",
        s"select distinct usename from pg_stat_activity where datname = '${databaseName(service)}'" +
          " and client_addr is not null"
      )
      .linesIterator
      .map(_.trim)
      .toSet
    // An instance that was replaced closes its connections a moment after it is gone.
    waitFor(60.seconds, s"only the new login connected: $connected") {
      connected == Set(login(service)._1)
    }
  }

  Then(
    "the database credential {string} had before logs in until the rotation grace has passed since the fulfilment, and the database of {string} refuses it afterwards"
  ) { (service: String, _: String) =>
    val (user, password) = loginBefore
    val host             = hostId(projectFor(service))
    waitFor(5.minutes, "the old credential refused") {
      !postgres.connect(host, user, password, databaseName(service))._1
    }
    // The provider's own record of when: the rollout above may have outlasted this short grace.
    val ended = scripted.databases.ended
      .filter(e => e.why == "rotated" && e.secretName == s"$service-db-login")
      .lastOption
      .getOrElse(fail("the provider ended none"))
    assert(
      !ended.at.isBefore(reissuedAt.plusMillis(Grace.toMillis)),
      s"ended at ${ended.at}, before the grace from $reissuedAt had passed"
    )
    val late = java.time.Duration.between(reissuedAt.plusMillis(Grace.toMillis), ended.at)
    assert(late.toMinutes < 5, s"SC-004: ended $late after the grace")
    assert(
      postgres
        .connect(host, user, password, databaseName(service))
        ._2
        .contains("not permitted to log in")
    )
  }

  Then(
    "the operator asks the cloud provider for the database of {string} and reads what the cloud provider reports"
  ) { (service: String) =>
    awaitReady(service)
    val ns = namespace(projectFor(service))
    for name <- Vector(s"$service-database", s"$service-database-credential") do
      val asked = request(ns, name).getOrElse(fail(s"no request $name"))
      assertEquals(
        asked.getStatus.observedGeneration,
        Some(asked.getMetadata.getGeneration.longValue)
      )
  }

  Then(
    "the operator holds no client, credential or permission of the cloud's, and has no identity in the cloud account"
  ) { () =>
    // What its image carries is what its module depends on: read from the classes this JVM has of it.
    val build    = Files.readString(repoRoot.resolve("build.sbt"))
    val operator = build.substring(build.indexOf("lazy val operator = project"))
    val depends  = "libraryDependencies \\+\\+= Seq\\(([^)]*)\\)".r
      .findFirstMatchIn(operator)
      .map(_.group(1))
      .getOrElse(fail("the operator's dependencies"))
    val shipped = depends.split(',').map(_.trim).filterNot(_.endsWith("% Test")).toVector
    assertEquals(shipped, Vector("fabric8", "logback"))
    assume(external.isEmpty, "the operator's grant is read in the suite's own cluster")
    val account = k8s
      .serviceAccounts()
      .inNamespace(Names.OperatorNamespace)
      .withName("ankka-operator")
      .get()
    assertEquals(
      Option(account.getMetadata.getAnnotations)
        .map(_.asScala.keySet.toSet)
        .getOrElse(Set.empty)
        .filterNot(_.startsWith("kubectl.kubernetes.io")),
      Set.empty[String],
      "nothing binds it to an identity of a cloud's"
    )
  }

  private def repoRoot: Path =
    var dir = Paths.get("").toAbsolutePath
    while !Files.exists(dir.resolve("build.sbt")) do dir = dir.getParent
    dir

  Given("{string} and {string} have each set a timer") { (one: String, two: String) =>
    for service <- Vector(one, two) do
      val (code, body) = call(service, "POST", s"/reminders/$cartId")
      assert(Set(200, 204)(code), s"$service: $code $body")
  }

  When("the timers of both services are due")(() => Thread.sleep(6000))

  Then("the timer of {string} fires") { (service: String) =>
    waitFor(60.seconds, s"$service's timer") {
      val (code, body) = call(service, "GET", s"/reminders/$cartId")
      code == 200 && body.filter(_.isDigit).toLong > 0
    }
  }

  // ── hosts.feature ─────────────────────────────────────────────────────────

  Given("an owner has asked for a database host of its own for {string} with the class {string}") {
    (project: String, cls: String) => askOwnHost(project, "--class", cls)
  }

  Given("an owner has asked for a database host of its own for {string}") { (project: String) =>
    askOwnHost(project)
  }

  Then(
    "the operator writes a database host request for {string} with the purpose {string} and the class {string}"
  ) { (project: String, purpose: String, cls: String) =>
    val asked = hostRequest(Own, project).getSpec.parameters
    assertEquals(asked("purpose") -> asked("class"), purpose -> cls)
  }

  Then("no database of any other project is on the database host of {string}") {
    (project: String) =>
      val held = postgres
        .databases(outputsOf(hostRequest(Own, project))("hostId"))
        .filterNot(d => d == "postgres" || d.startsWith("template"))
      val own = deployed.filter(_._1 == real(project)).map((p, s) => Databases.name(p, s)).toSet
      assertEquals(held, own)
      assertEquals(
        databaseRequests(Names.OperatorNamespace),
        Vector.empty,
        "and the shared one was never asked for"
      )
  }

  Given("no project has a provisioned database") { () =>
    assertEquals(databaseRequests(Names.OperatorNamespace), Vector.empty)
  }

  When(
    "members apply descriptors for services in the projects {string} and {string} at the same moment"
  ) { (one: String, two: String) =>
    ensureProject(one)
    ensureProject(two)
    projectOfService ++= Map("cart" -> one, "lobby" -> two)
    val together = Vector(one -> "cart", two -> "lobby").map((project, service) =>
      val thread = new Thread(() => apply(project, service))
      thread.start()
      thread
    )
    together.foreach(_.join())
    deployed = Vector(real(one) -> "cart", real(two) -> "lobby")
  }

  Then("the operator writes one database host request with the purpose {string}") {
    (purpose: String) =>
      awaitReady("cart")
      awaitReady("lobby")
      val hosts = k8s
        .resources(classOf[CloudResource])
        .inAnyNamespace()
        .list()
        .getItems
        .asScala
        .filter(_.getSpec.kind == "database-host")
      assertEquals(hosts.map(_.getSpec.parameters("purpose")).toVector, Vector(purpose))
      if external.isEmpty then assertEquals(account.ids.size, 1)
  }

  Then("the databases of both services are provisioned on the shared database host") { () =>
    provisionedOn("cart", Shared)
    provisionedOn("lobby", Shared)
  }

  private def deployedOn(service: String, project: String, where: String): Unit =
    projectOfService += service -> project
    ensureOn(project, where)
    deploy(project, service)
    waitFor(30.seconds, s"${real(project)}'s status naming its host") {
      projectStatus(project).database.flatMap(_.host).isDefined && whereIs(project) == where
    }

  for where <- Vector(Shared, Own) do
    Given(
      s"a deployed service {string} in the project {string} with a managed database on $where"
    )((service: String, project: String) => deployedOn(service, project, where))
    Given(s"a deployed service in the project {string} with a managed database on $where") {
      (project: String) => deployedOn("cart", project, where)
    }
    Given(s"a project {string} that is backed up, on $where") { (project: String) =>
      deployedOn(if project == "bank" then "wallet" else "cart", project, where)
      waitFor(60.seconds, s"${real(project)} backed up")(projectStatus(project).backedUp)
    }
    Then(s"the status says that the project database of {string} is managed and is on $where") {
      (project: String) =>
        val database = projectStatus(project).database.getOrElse(fail("no database"))
        assertEquals(database.backend, Some("managed"))
        assertEquals(database.host, Some(if where == Own then "own" else "shared"))
        assert(ok(run("projects", "status", real(project))).out.contains(s"(managed, $where)"))
    }
    Then(s"the status says those of $where") { () =>
      val project = projects.last.stripSuffix(s"-$scenario")
      val said    = projectStatus(project).lines.head
      val facts   = outputsOf(hostRequest(where, project))
      assertEquals(said.lastBaseBackup.map(_.toString), Some(facts("lastBaseBackup")))
      assertEquals(said.firstRestorable.map(_.toString), Some(facts("firstRestorable")))
    }

  private def askFor(project: String, change: String, token: String = olive): Run = change match
    case "a database host of its own" =>
      as(token, "projects", "database", "set", real(project), "--host", "own")
    case "the shared database host" =>
      as(token, "projects", "database", "set", real(project), "--host", "shared")
    case "another class for its database host" =>
      as(token, "projects", "database", "set", real(project), "--host", "own", "--class", "small")
    case other => fail(other)

  for change <- Vector(
      "a database host of its own",
      "the shared database host",
      "another class for its database host"
    )
  do
    When(s"an owner asks for $change for {string}") { (project: String) =>
      answer = askFor(project, change)
    }

  Then("the owner is refused")(() => assertNotEquals(answer.code, 0, answer.all))
  Then("the member is refused") { () =>
    assertNotEquals(answer.code, 0, answer.all)
    assert(
      answer.all.contains("owner") || answer.all.contains("shared database host"),
      answer.all
    )
  }

  Then("the refusal says that a project database cannot be moved") { () =>
    assert(answer.all.contains("a project database cannot be moved"), answer.all)
  }

  Given("the installation allows no database host of a project's own") { () =>
    install(_.copy(ownHosts = false))
  }

  Then("the refusal says that the installation allows only the shared database host") { () =>
    assert(answer.all.contains("allows only the shared database host"), answer.all)
  }

  When("the member asks for a database host of its own for {string}") { (project: String) =>
    answer = askFor(project, Own, mia)
  }

  Given("a project {string} with no services that names the location {string}") {
    (project: String, location: String) =>
      ensureProject(project)
      ok(run("projects", "location", "set", location, "-p", real(project))): Unit
  }

  Then(
    "the operator writes a database host request for {string} with the purpose {string} and the location {string}"
  ) { (project: String, purpose: String, location: String) =>
    val asked = hostRequest(Own, project).getSpec.parameters
    assertEquals(asked("purpose") -> asked("location"), purpose -> location)
  }

  Given("the shared database host is in the location {string}") { (location: String) =>
    assertEquals(operatorSettings.cloud.map(_.location), Some(location))
  }

  Then("no database is provisioned for {string}") { (service: String) =>
    noInstanceStarts(service)
    nothingAsked(projectFor(service))
  }

  Then(
    "the status of the project {string} says that a project in a location of its own needs a database host of its own"
  ) { (project: String) =>
    waitFor(60.seconds, "the status saying so") {
      projectStatus(project).detail.exists(
        _.contains("a project in a location of its own needs a database host of its own")
      )
    }
  }

  Then("the fulfilment of the database host request for {string} is {string}") {
    (project: String, phase: String) =>
      waitFor(60.seconds, s"the host request $phase") {
        Option(hostRequest(Own, project).getStatus).exists(_.phase == phase)
      }
  }

  Then("the status of the project {string} says why, as the cloud provider said it") {
    (project: String) =>
      val why = hostRequest(Own, project).getStatus.detail.getOrElse(fail("no reason"))
      waitFor(60.seconds, s"the status saying '$why'")(projectStatus(project).detail.contains(why))
      waitFor(30.seconds, "the service saying it too") {
        statusOf(projectOfService.find(_._2 == project).get._1).flatMap(_.detail).contains(why)
      }
  }

  Then("no instance of {string} starts")((service: String) => noInstanceStarts(service))

  private val WrappingKey = "keys/installation"

  Given("the installation names a wrapping key") { () =>
    install(_.copy(kmsKey = Some(WrappingKey)))
  }

  When("the shared database host is made") { () =>
    deploy("shop", "cart")
  }

  Then("the database host request names the wrapping key") { () =>
    assertEquals(hostRequest(Shared, "shop").getSpec.parameters("kmsKey"), WrappingKey)
  }

  Then("the fulfilment says the database host is encrypted with it") { () =>
    assertEquals(outputsOf(hostRequest(Shared, "shop"))("encryptedWith"), WrappingKey)
  }

  When("a member reads the status of the project {string}") { (project: String) =>
    waitFor(60.seconds, s"${real(project)}'s status") {
      projectStatus(project).lines.nonEmpty && projectStatus(project).database.isDefined
    }
  }

  // ── backups.feature ───────────────────────────────────────────────────────

  Given("a project {string} with no services and a database host of its own asked for") {
    (project: String) => askOwnHost(project)
  }

  Then(
    "the database host request for {string} asks for backups and an archive for the retention window of the installation"
  ) { (project: String) =>
    assertEquals(hostRequest(Own, project).getSpec.parameters("retentionDays"), "30")
  }

  Then("the fulfilment says that the database host of {string} is backed up") { (project: String) =>
    waitFor(3.minutes, "the host backed up") {
      outputsOf(hostRequest(Own, project)).get("backups").contains("on")
    }
  }

  Then(
    "the status says that {string} is backed up, when its last base backup completed, the earliest moment it can be restored to and how far behind its archive is"
  ) { (project: String) =>
    val status = projectStatus(project)
    assert(status.backedUp, status.toString)
    val line = status.lines.head
    assert(
      line.lastBaseBackup.isDefined && line.firstRestorable.isDefined &&
        line.archiveLagSeconds.isDefined,
      line.toString
    )
  }

  private val Broke = "the archive's bucket is full"

  When(
    "the fulfilment of the database host request for {string} says that its backups are failing"
  ) { (project: String) =>
    scripted.databases.backupsFailing(ownRequest(project), Some(Broke))
    waitFor(60.seconds, "the fulfilment saying so") {
      outputsOf(hostRequest(Own, project)).get("backups").contains("failing")
    }
    appliedAt = Instant.now()
  }

  Then(
    "within 5 minutes the status of the project {string} says that its backups are failing, and why"
  ) { (project: String) =>
    waitFor(5.minutes, "the status saying so") {
      val status = projectStatus(project)
      !status.backedUp && status.lines.exists(l =>
        l.phase == "failing" && l.failing.contains(Broke)
      )
    }
    info(
      s"SC-006: on the status ${java.time.Duration.between(appliedAt, Instant.now()).toSeconds}s " +
        "after the fulfilment said so"
    )
  }

  Then("the metric the platform exports for the backups of {string} reports the failure") {
    (project: String) =>
      waitFor(60.seconds, "the gauge") {
        Gauges.global
          .snapshot(BackupMetrics.Failing)
          .exists((attributes, value) =>
            attributes.get("ankka.project").contains(real(project)) && value == 1.0
          )
      }
  }

  Given("an installation with no backup target") { () =>
    assertEquals(operatorSettings.backups.target, None)
  }

  Then("the status says that {string} is backed up") { (project: String) =>
    waitFor(60.seconds, "the status saying backed up")(projectStatus(project).backedUp)
  }

  Then("no bucket request with the purpose {string} is written for {string}") {
    (purpose: String, project: String) =>
      val buckets = k8s
        .resources(classOf[CloudResource])
        .inNamespace(namespace(project))
        .list()
        .getItems
        .asScala
        .filter(_.getSpec.parameters.get("purpose").contains(purpose))
      assertEquals(buckets.map(_.getMetadata.getName).toVector, Vector.empty)
  }

  Given("a project {string} on a database host of its own") { (project: String) =>
    deployedOn("wallet", project, Own)
  }

  Given("a project {string} on the shared database host") { (project: String) =>
    deployedOn("cart", project, Shared)
  }

  When("an owner sets the retention window of {string} to {string}") {
    (project: String, window: String) =>
      val days = window.takeWhile(_.isDigit)
      val host = if whereIs(project) == Own then Vector("--host", "own") else Vector.empty
      answer = run(
        (Vector("projects", "database", "set", real(project), "--retention-days", days) ++ host)*
      )
  }

  Then("the database host request for {string} asks for a retention window of {string}") {
    (project: String, window: String) =>
      assertEquals(answer.code, 0, answer.all)
      waitFor(60.seconds, "the request asking for it") {
        hostRequest(Own, project).getSpec.parameters("retentionDays") ==
          window.takeWhile(_.isDigit)
      }
  }

  Then(
    "the status of the project {string} says the earliest moment it can be restored to as the cloud provider reports it"
  ) { (project: String) =>
    waitFor(60.seconds, "the status agreeing with the fulfilment") {
      projectStatus(project).lines.head.firstRestorable.map(_.toString) ==
        outputsOf(hostRequest(Own, project)).get("firstRestorable")
    }
  }

  Then(
    "the refusal says that the shared database host keeps the retention window of the installation"
  ) { () =>
    assert(answer.all.contains("keeps the retention window of the installation"), answer.all)
  }

  // ── replicas.feature ──────────────────────────────────────────────────────

  private def replicas(project: String, count: String, token: String, more: String*): Run =
    val host = if whereIs(project) == Own then Vector("--host", "own") else Vector.empty
    as(
      token,
      (Vector("projects", "database", "set", real(project), "--replicas", count) ++ host ++ more)*
    )

  When("an owner asks for {string} replica for {string}") { (count: String, project: String) =>
    answer = replicas(project, count, olive)
  }

  When("the member asks for {string} replica for {string}") { (count: String, project: String) =>
    answer = replicas(project, count, mia)
  }

  Then("the database host request for {string} asks for {string} replica") {
    (project: String, count: String) =>
      assertEquals(answer.code, 0, answer.all)
      waitFor(60.seconds, "the request asking for it") {
        hostRequest(Own, project).getSpec.parameters("replicas") == count
      }
  }

  private def awaitInstances(project: String, instances: Int): Unit =
    waitFor(5.minutes, s"$instances instances ready") {
      projectStatus(project).database.exists(d =>
        d.instances == instances && d.readyInstances == instances
      )
    }

  Then(
    "the status of the project {string} says how many of the primary and its replicas are ready, as the fulfilment reports"
  )((project: String) => awaitInstances(project, 2))

  Given("a project {string} on a database host of its own with {string} replica") {
    (project: String, count: String) =>
      askOwnHost(project, "--replicas", count, "--synchronous")
  }

  Given("a deployed service {string} in the project {string} that is writing") {
    (service: String, project: String) =>
      projectOfService += service -> project
      deploy(project, service)
      awaitInstances(project, 2)
      podsBefore = Map(service -> ids(service))
      writing.set(true)
      val thread = new Thread(() =>
        var n = 0
        while writing.get() do
          n += 1
          // Only what the cart answered for: a write refused or lost on the way was never
          // acknowledged, and is asked for again under another name.
          try
            record(service, s"w$n")
            written.add(s"w$n"): Unit
          catch case _: Throwable => ()
          Thread.sleep(300)
      )
      thread.setDaemon(true)
      thread.start()
      waitFor(60.seconds, "a few writes")(written.size >= 3)
  }

  When("the primary of the database host of {string} is lost") { (project: String) =>
    postgres.losePrimary(hostId(project)): Unit
    written.add("lost"): Unit
  }

  Then("a replica is promoted") { () =>
    waitFor(60.seconds, "the promoted instance writing") {
      postgres.query(hostId("bank"), "postgres", "select pg_is_in_recovery()").trim == "f"
    }
  }

  Then("{string} goes on writing with no instance replaced by a member") { (service: String) =>
    def afterTheLoss = written.asScala.toVector.dropWhile(_ != "lost").size - 1
    waitFor(4.minutes, "writes after the loss")(afterTheLoss >= 5)
    assertEquals(ids(service), podsBefore(service))
  }

  Then("{string} holds every write the database acknowledged") { (service: String) =>
    writing.set(false)
    Thread.sleep(2000)
    val acknowledged = written.asScala.filter(_ != "lost").toVector
    waitFor(60.seconds, "the cart answering") {
      val (code, body) = call(service, "GET", s"/carts/$cartId")
      val missing      = acknowledged.filterNot(w => body.contains(s"\"$w\""))
      assert(code == 200 && missing.isEmpty, s"missing $missing of ${acknowledged.size}")
      true
    }
  }

  When(
    "an owner asks for {string} replicas for {string} and the fulfilment says {string} was made"
  ) { (asked: String, project: String, made: String) =>
    answer = replicas(project, asked, olive)
    assertEquals(answer.code, 0, answer.all)
    waitFor(5.minutes, s"$made made") {
      outputsOf(hostRequest(Own, project)).get("instances").contains((made.toInt + 1).toString)
    }
  }

  Then(
    "the status of the project {string} says that {string} were asked for and {string} was made, as the cloud provider said it"
  ) { (project: String, asked: String, made: String) =>
    waitFor(2.minutes, "the status saying both") {
      ok(run("projects", "status", real(project))).out
        .contains(s"$asked replicas asked for and $made made, as the cloud provider says")
    }
  }

  Then(
    "the refusal says that the shared database host runs the replicas the installation asks for"
  ) { () =>
    assert(answer.all.contains("runs the replicas the installation asks for"), answer.all)
  }

  Given("the installation asks for {string} replica for the shared database host") {
    (count: String) => install(_.copy(sharedReplicas = count.toInt))
  }

  Then("the database host request with the purpose {string} asks for {string} replica") {
    (purpose: String, count: String) =>
      val asked = hostRequest(Shared, "shop").getSpec.parameters
      assertEquals(asked("purpose") -> asked("replicas"), purpose -> count)
  }

  // ── restoring.feature ─────────────────────────────────────────────────────

  private def writeAroundAMoment(project: String, services: Vector[String]): Unit =
    for service <- services do
      record(service, "A")
      awaitHolds(service, "A")
    mark(project)
    for service <- services do
      record(service, "B")
      awaitHolds(service, "B")
    podsBefore = services.map(s => s -> ids(s)).toMap

  private def servicesOf(project: String): Vector[String] =
    deployed.filter(_._1 == real(project)).map(_._2)

  private def restoreView(project: String): RestoreView =
    readFromString[RestoreView](
      ok(run("projects", "restores", "get", real(project), restoreName, "-o", "json")).out
    )

  private def restoreToMoment(project: String): Unit =
    writeAroundAMoment(project, servicesOf(project))
    restoreName = readFromString[RestoreView](
      ok(run("projects", "restore", real(project), moment.toString, "-o", "json")).out
    ).name

  private def completeRestore(project: String): Unit =
    if restoreName.isEmpty then restoreToMoment(project)
    waitFor(6.minutes, s"$restoreName verified: ${Try(restoreView(project))}") {
      Set("Verified", "InUse")(restoreView(project).phase)
    }

  When("the owner restores {string} to a moment inside its retention window") { (project: String) =>
    restoreToMoment(project)
  }

  Then(
    "the operator writes a database host request for {string} with the purpose {string}, naming the database host of {string} and that moment"
  ) { (project: String, purpose: String, _: String) =>
    val name = ownRequest(project, restoreName)
    waitFor(60.seconds, s"the request $name")(request(namespace(project), name).isDefined)
    val asked = request(namespace(project), name).get.getSpec.parameters
    assertEquals(asked("purpose"), purpose)
    assertEquals(asked("fromHost"), hostId(project))
    assertEquals(Instant.parse(asked("moment")), moment)
  }

  Then("a restore of {string} is made on a database host beside the database host of {string}") {
    (project: String, _: String) =>
      completeRestore(project)
      val made = outputsOf(request(namespace(project), ownRequest(project, restoreName)).get)
      assertNotEquals(made("hostId"), hostId(project))
      assert(postgres.serves(made("hostId")) && postgres.serves(hostId(project)))
      for service <- servicesOf(project) do
        // A, and not B, which the host it was made from still has.
        val held = restoreView(project).services.find(_.name == service).getOrElse(fail(service))
        val live = postgres
          .query(hostId(project), databaseName(service), "select count(*) from event_journal")
          .trim
          .toLong
        assert(held.present && held.journalRows < live, s"$held, live $live")
  }

  Then("the project database of {string} is unchanged") { (project: String) =>
    for service <- servicesOf(project) do
      if podsBefore.contains(service) then assertEquals(ids(service), podsBefore(service), service)
      if restoreName.nonEmpty then assert(holds(service, "A") && holds(service, "B"), service)
  }

  private def firstMoment(project: String): Instant =
    projectStatus(project).lines.head.firstRestorable.getOrElse(fail("no window"))

  for (words, at) <- Vector[(String, String => Instant)](
      "before its retention window"       -> (p => firstMoment(p).minusSeconds(40L * 86400)),
      "in the future"                     -> (_ => Instant.now().plusSeconds(86400)),
      "before its database host was made" -> (p => firstMoment(p).minusSeconds(60))
    )
  do
    When(s"the owner restores {string} to a moment $words") { (project: String) =>
      answer = run("projects", "restore", real(project), at(project).toString)
    }

  Then(
    "the refusal names the earliest and the latest moments the cloud provider reports {string} can be restored to"
  ) { (project: String) =>
    assert(answer.all.contains("can be restored between"), answer.all)
    assert(answer.all.contains(firstMoment(project).toString), answer.all)
  }

  Given("a completed restore of {string}")((project: String) => completeRestore(project))

  When("the owner reads the restore")(() => restoreView("bank"): Unit)

  Then("the restore reports the moment it reached") { () =>
    val reached =
      if sharedView.isDefined then sharedView.get.reachedAt else restoreView("bank").reachedAt
    assert(reached.exists(!_.isAfter(moment)), s"$reached for $moment")
  }

  Then("for each service of {string} the restore reports that its database is present") {
    (project: String) =>
      val held = restoreView(project).services
      for service <- servicesOf(project) do
        assert(held.exists(v => v.name == service && v.present), held.toString)
  }

  Then(
    "for each service of {string} the restore reports the number of rows in its journal, its states, its read positions and its timers"
  ) { (project: String) =>
    for v <- restoreView(project).services do
      // The cart's view has read the journal, so positions are there as well as rows.
      assert(v.journalRows > 0 && v.offsetRows > 0, v.toString)
      assert(v.stateRows >= 0 && v.timerRows >= 0, v.toString)
  }

  Then(
    "for each service of {string} the restore reports the highest sequence number its journal holds"
  ) { (project: String) =>
    for v <- restoreView(project).services do assert(v.highestSequence > 0, v.toString)
  }

  private def awaitOn(service: String, line: String): Unit =
    waitFor(6.minutes, s"$service on $line") {
      val running = pods(service)
      running.nonEmpty && isReady(service) && running.forall { pod =>
        val env = pod.getSpec.getContainers.asScala
          .find(_.getName == service)
          .toVector
          .flatMap(_.getEnv.asScala)
        env.find(_.getName == "ANKKA_DB_LINE").map(_.getValue).getOrElse(Databases.Line) == line
      }
    }

  private def switched(service: String, to: String): Unit =
    ok(
      run("services", "switch", service, "-p", real(projectFor(service)), "--to", to)
    ): Unit
    awaitOn(service, to)

  When("the owner switches {string} to the restore") { (service: String) =>
    switched(service, restoreName)
  }

  Then("{string} is restarted onto the restore and holds what it held at the restore point") {
    (service: String) =>
      assert(ids(service).intersect(podsBefore(service)).isEmpty)
      awaitHolds(service, "A")
      assert(!holds(service, "B"), "it holds what was recorded after the moment")
  }

  Then("{string} is on the project database it was on, with no instance replaced") {
    (service: String) =>
      assertEquals(ids(service), podsBefore(service))
      assert(holds(service, "A") && holds(service, "B"))
  }

  Then(
    "the audit of {string} records who switched {string}, when, and from and to which project database"
  ) { (project: String, service: String) =>
    val history = ok(run("services", "history", service, "-p", real(project))).out
    assert(
      history.linesIterator.exists(l =>
        l.contains("switched") && l.contains(restoreName) && l.contains("ankka-db") &&
          l.contains("olive")
      ),
      history
    )
  }

  Given("{string} was switched to a restore of {string}") { (service: String, project: String) =>
    completeRestore(project)
    if installed.broker then rewindNotifier(service)
    switched(service, restoreName)
  }

  When("the owner switches {string} back to the project database it left") { (service: String) =>
    switched(service, Databases.Line)
  }

  Then("{string} holds every event it had recorded before the switch") { (service: String) =>
    awaitHolds(service, "A")
    awaitHolds(service, "B")
  }

  Given(
    "a completed restore of {string} whose restore point is before the database credential of {string} was last issued"
  ) { (project: String, service: String) =>
    loginBefore = login(service)
    restoreToMoment(project)
    ok(run("services", "database", "reissue", service, "-p", real(project))): Unit
    waitFor(3.minutes, "the new credential") {
      login(service) != loginBefore && isReady(service)
    }
    completeRestore(project)
  }

  Then(
    "the operator writes a database credential request for {string} on the database host of the restore"
  ) { (service: String) =>
    val ns    = namespace(projectFor(service))
    val asked = request(ns, s"$service-${Databases.credentialRequest(restoreName)}")
      .getOrElse(fail("no request"))
    val host = outputsOf(request(ns, ownRequest(projectFor(service), restoreName)).get)("hostId")
    assertEquals(asked.getSpec.parameters("host"), host)
  }

  Then("the database credential {string} had at the restore point is refused by the restore") {
    (service: String) =>
      val project          = projectFor(service)
      val (user, password) = loginBefore
      val host             =
        outputsOf(request(namespace(project), ownRequest(project, restoreName)).get)("hostId")
      val (admitted, told) = postgres.connect(host, user, password, databaseName(service))
      assert(!admitted && told.contains("not permitted to log in"), told)
      val (now, secret) = login(service, restoreName)
      assert(postgres.connect(host, now, secret, databaseName(service))._1, "the one it was given")
  }

  When("the owner asks to restore {string}") { (project: String) =>
    answer = run("projects", "restore", real(project), Instant.now().toString)
  }
  When("the owner asks to switch a service of {string}") { (project: String) =>
    answer =
      run("services", "switch", "cart", "-p", real(project), "--to", "ankka-db-r202612190000")
  }

  Then("the refusal says that a platform administrator restores the shared database host") { () =>
    assert(
      answer.all.contains("a platform administrator restores the shared database host"),
      answer.all
    )
  }

  Then("the refusal says that a project restores itself only on a database host of its own") { () =>
    assert(
      answer.all.contains("a project restores itself only on a database host of its own"),
      answer.all
    )
  }

  Given("every service of {string} was switched to a restore of {string}") {
    (project: String, _: String) =>
      completeRestore(project)
      for service <- servicesOf(project) do switched(service, restoreName)
  }

  When("the owner reads the status of the project {string}") { (project: String) =>
    waitFor(60.seconds, "the status saying the host was left") {
      projectStatus(project).clusters.exists(_.phase == "left")
    }
  }

  Then(
    "the database host the services left is listed as left, with when each service left it"
  ) { () =>
    val clusters = projectStatus("bank").clusters
    val left     = clusters.find(_.phase == "left").getOrElse(fail(clusters.toString))
    assertEquals(left.name, Databases.Line)
    assert(left.leftAt.isDefined && left.services.isEmpty, left.toString)
    assertEquals(
      clusters.find(_.name == restoreName).map(_.services.toSet),
      Some(servicesOf("bank").toSet)
    )
  }

  Then("the cloud provider is not asked to remove it") { () =>
    Thread.sleep(10000)
    assert(!hostRequest(Own, "bank").getSpec.parameters.contains("remove"))
    assert(postgres.serves(outputsOf(hostRequest(Own, "bank"))("hostId")))
    assertEquals(account.removalsByPurpose, removalsBefore)
  }

  // ── The message ids, with a broker ────────────────────────────────────────

  /** Every checkout message on the project's topic, as (the cart it is about, its id). */
  private def published(service: String): Vector[(String, String)] =
    val project = real(projectFor(service))
    BrokerProbe
      .holding(k3s, namespace(projectFor(service)), service)
      .readWithHeaders(
        s"$project.$Topic",
        s"ankka.$project.$service.probe-${java.util.UUID.randomUUID().toString.take(8)}",
        waitMs = 15000
      )
      .messages
      .flatMap { line =>
        val id   = "ce-id:([^,\\t]*)".r.findFirstMatchIn(line).map(_.group(1))
        val cart = "\"cartId\":\"([^\"]*)\"".r.findFirstMatchIn(line).map(_.group(1))
        for i <- id; c <- cart yield c -> i
      }

  private def checkout(service: String, cart: String): Unit =
    record(service, "pen", cart)
    val (code, body) = call(service, "POST", s"/carts/$cart/checkout")
    assertEquals(code, 200, body)

  private def idsOf(service: String, cart: String): Set[String] =
    published(service).filter(_._1 == cart).map(_._2).toSet

  /**
   * In the restore, the notifier reads the journal from its start again, as a restore made just
   * before it caught up would have left it: so "publishes that event again" is not left to timing.
   */
  private def rewindNotifier(service: String): Unit =
    val project    = projectFor(service)
    val (ns, name) =
      if whereIs(project) == Own then namespace(project) -> ownRequest(project, restoreName)
      else Names.OperatorNamespace                       -> Databases.sharedHostRequest(restoreName)
    val host = outputsOf(request(ns, name).get)("hostId")
    postgres.query(
      host,
      databaseName(service),
      "delete from projection_timestamp_offset_store where projection_name like " +
        "'ankka-consumer-checkout-notifier%'; delete from projection_offset_store where " +
        "projection_name like 'ankka-consumer-checkout-notifier%'"
    ): Unit

  Given("{string} published an event to a topic before the restore point") { (service: String) =>
    checkout(service, s"before-$scenario")
    waitFor(3.minutes, "its message")(idsOf(service, s"before-$scenario").nonEmpty)
    idBefore = published(service).map(_._2).toSet
  }

  When("{string} publishes that event again") { (service: String) =>
    waitFor(4.minutes, "the message published again") {
      published(service).count(_._1 == s"before-$scenario") >= 2
    }
  }

  Then("the message carries the message id it carried before") { () =>
    assertEquals(idsOf("wallet", s"before-$scenario").size, 1)
    assert(idsOf("wallet", s"before-$scenario").subsetOf(idBefore))
  }

  private def freshId(service: String): Unit =
    checkout(service, s"after-$scenario")
    waitFor(3.minutes, "the new event's message")(idsOf(service, s"after-$scenario").nonEmpty)
    val now = idsOf(service, s"after-$scenario")
    assert(now.intersect(idBefore).isEmpty, s"$now was carried before")
    assert(now.forall(_.startsWith(s"$restoreName/")), s"$now is not of the line $restoreName")

  Then(
    "an event {string} records after the switch carries a message id no message published before it carried"
  )((service: String) => freshId(service))

  // ── rehearsals.feature ────────────────────────────────────────────────────

  private def rehearsals: Vector[RehearsalView] =
    readFromString[Vector[RehearsalView]](
      ok(run("projects", "rehearsals", real("bank"), "-o", "json")).out
    )

  private def rehearsalRequest(project: String): CloudResource =
    request(namespace(project), ownRequest(project, restoreName))
      .getOrElse(fail(s"no request for $restoreName"))

  When("the member rehearses a restore of {string} to a moment") { (project: String) =>
    memberIsIn()
    writeAroundAMoment(project, servicesOf(project))
    factsBefore = projectStatus(project)
    restoreName = readFromString[RehearsalView](
      ok(as(mia, "projects", "rehearse", real(project), moment.toString, "-o", "json")).out
    ).name
  }

  Then("the operator writes a database host request for {string} with the purpose {string}") {
    (project: String, purpose: String) =>
      waitFor(60.seconds, "the request") {
        rehearsalRequest(project).getSpec.parameters("purpose") == purpose
      }
  }

  Then("no service is switched to the database host made for the rehearsal") { () =>
    for service <- servicesOf("bank") do
      assertEquals(resource(service).flatMap(_.getSpec.databaseCluster), None)
  }

  Then("it is checked as a restore is checked") { () =>
    waitFor(6.minutes, s"the rehearsal's report: $rehearsals") {
      Option(
        k8s
          .resources(classOf[AnkkaProject])
          .inNamespace(namespace("bank"))
          .withName(real("bank"))
          .get()
          .getStatus
      ).toVector
        .flatMap(_.rehearsals)
        .find(_.name == restoreName)
        .exists(r => r.services.nonEmpty && r.services.forall(s => s.present && s.journalRows > 0))
    }
  }

  private def awaitCompleted(): RehearsalView =
    waitFor(6.minutes, s"the rehearsal completing: $rehearsals") {
      rehearsals.exists(r => r.name == restoreName && r.outcome == "Completed")
    }
    rehearsals.find(_.name == restoreName).get

  Then("the rehearsal records how long it took") { () =>
    assert(awaitCompleted().elapsedSeconds.exists(_ > 0))
  }

  Then("the cloud provider then removes the database host made for the rehearsal") { () =>
    awaitCompleted(): Unit
    assertEquals(rehearsalRequest("bank").getStatus.phase, "Removed")
    val host = ankka.operator.cloud.ScriptedDatabases.hostId(ownRequest("bank", restoreName))
    assert(!postgres.serves(host))
    onlyRehearsalsRemoved(1)
  }

  /** Every other purpose stays at none, however many rehearsals were run (SC-008). */
  private def onlyRehearsalsRemoved(now: Int): Unit =
    val removed = account.removalsByPurpose
    assertEquals(
      removed.getOrElse("rehearsal", 0) - removalsBefore.getOrElse("rehearsal", 0),
      now
    )
    assertEquals(removed.removed("rehearsal"), Map.empty[String, Int])
    assertEquals(fulfilment.reached.get, 0)

  Then("no instance of {string} is replaced") { (service: String) =>
    if restoreName.contains("-x") then awaitCompleted(): Unit
    assertEquals(ids(service), podsBefore(service))
  }

  Then("the status of the project {string} says of its backups what it said before") {
    (project: String) =>
      val now = projectStatus(project)
      assertEquals(now.backedUp, factsBefore.backedUp)
      assertEquals(
        now.lines.map(l => (l.line, l.phase, l.lastBaseBackup, l.firstRestorable)),
        factsBefore.lines.map(l => (l.line, l.phase, l.lastBaseBackup, l.firstRestorable))
      )
  }

  /** A database host request written by hand, as no operator would: what the refusal is for. */
  private def writeByHand(project: String, purpose: String, more: Map[String, String]): Unit =
    handWritten = namespace(project) -> s"hand.database-host-$purpose"
    val r = CloudResource(
      handWritten._1,
      handWritten._2,
      ankka.crd.CloudResourceSpec(
        baseCloud.provider,
        "database-host",
        ankka.crd.CloudSubject(real(project)),
        parameters = Map(
          "purpose"       -> purpose,
          "location"      -> baseCloud.location,
          "class"         -> "",
          "replicas"      -> "0",
          "synchronous"   -> "false",
          "retentionDays" -> "30",
          "kmsKey"        -> ""
        ) ++ more
      )
    )
    k8s.resource(r).forceConflicts().serverSideApply(): Unit

  private def handWrittenPhase: Option[String] =
    request(handWritten._1, handWritten._2).flatMap(r => Option(r.getStatus)).map(_.phase)

  private def rehearsalHost(project: String, expiresIn: FiniteDuration, remove: String): Unit =
    if moment == Instant.EPOCH || !moment.isAfter(firstMoment(project)) then mark(project)
    writeByHand(
      project,
      "rehearsal",
      Map(
        "fromHost"  -> hostId(project),
        "moment"    -> moment.toString,
        "expiresAt" -> Instant.now().plusMillis(expiresIn.toMillis).toString,
        "remove"    -> remove
      )
    )

  Given("a rehearsal of {string} whose database host was not removed when the rehearsal ended") {
    (project: String) =>
      rehearsalHost(project, 60.seconds, "false")
      waitFor(2.minutes, "the host being made")(handWrittenPhase.contains("Ready"))
  }

  When("the time to live of that database host passes")(() => Thread.sleep(30000))

  Then("the cloud provider removes it") { () =>
    waitFor(2.minutes, "the host removed")(handWrittenPhase.contains("Removed"))
    onlyRehearsalsRemoved(1)
  }

  Given(
    "a database host request for {string} with the purpose {string} that asks for its removal"
  ) { (project: String, purpose: String) =>
    if purpose == "rehearsal" then
      rehearsalHost(project, 1.hour, "false")
      waitFor(2.minutes, "the host being made")(handWrittenPhase.contains("Ready"))
      rehearsalHost(project, 1.hour, "true")
    else
      val origin =
        if purpose == "restore" then
          Map("fromHost" -> hostId(project), "moment" -> Instant.now().toString)
        else Map.empty
      writeByHand(project, purpose, origin + ("remove" -> "true"))
  }

  When("the cloud provider reads the database host request") { () =>
    waitFor(60.seconds, "an answer to the request as it is") {
      request(handWritten._1, handWritten._2).exists(r =>
        Option(r.getStatus)
          .flatMap(_.observedGeneration)
          .contains(r.getMetadata.getGeneration.longValue) && r.getStatus.phase != "Waiting"
      )
    }
  }

  Then("the cloud provider removes the database host") { () =>
    assertEquals(handWrittenPhase, Some("Removed"))
    onlyRehearsalsRemoved(1)
  }

  Then(
    "the cloud provider removes nothing, and the fulfilment says it removes only a rehearsal's"
  ) { () =>
    val status = request(handWritten._1, handWritten._2).get.getStatus
    assertEquals(
      status.phase -> status.detail,
      "Failed"     -> Some("only a database host made for a rehearsal is removed")
    )
    assert(postgres.serves(hostId("bank")))
    onlyRehearsalsRemoved(0)
  }

  When("a member of the organization {string} rehearses a restore of {string} to a moment") {
    (_: String, project: String) =>
      memberIsIn()
      answer = as(mia, "projects", "rehearse", real(project), Instant.now().toString)
  }

  // ── shared-host.feature ───────────────────────────────────────────────────

  private val OnShared                              = Vector("cart", "lobby")
  private var sharedView: Option[SharedRestoreView] = None

  private def readShared(): SharedRestoreView =
    val view = readFromString[SharedRestoreView](
      ok(as(root, "installation", "database", "restores", restoreName, "-o", "json")).out
    )
    sharedView = Some(view)
    view

  private def restoreShared(): Unit =
    if installed.broker then
      checkout("cart", s"before-$scenario")
      waitFor(3.minutes, "its message")(idsOf("cart", s"before-$scenario").nonEmpty)
      idBefore = published("cart").map(_._2).toSet
    writeAroundAMoment("shop", OnShared)
    podsBefore += "ledger" -> ids("ledger")
    waitFor(1.minute, s"games restorable to $moment") {
      projectStatus("games").lines.exists(_.lastRestorable.exists(_.isAfter(moment)))
    }
    restoreName = readFromString[SharedRestoreView](
      ok(
        as(root, "installation", "database", "restore", "--to", moment.toString, "-o", "json")
      ).out
    ).name

  private def completeShared(): Unit =
    if restoreName.isEmpty then
      loginBefore = login("cart")
      restoreShared()
    waitFor(6.minutes, s"the shared restore verified: ${Try(readShared())}") {
      Set("Verified", "InUse")(readShared().phase)
    }

  When(
    "the platform administrator restores the shared database host to a moment inside its retention window"
  )(() => restoreShared())

  Then(
    "the operator writes a database host request with the purpose {string}, naming the shared database host and that moment"
  ) { (purpose: String) =>
    val name = Databases.sharedHostRequest(restoreName)
    waitFor(60.seconds, s"the request $name")(request(Names.OperatorNamespace, name).isDefined)
    val asked = request(Names.OperatorNamespace, name).get.getSpec.parameters
    assertEquals(asked("purpose"), purpose)
    assertEquals(asked("fromHost"), hostId("shop"))
    assertEquals(Instant.parse(asked("moment")), moment)
    assertEquals(
      databaseRequests(Names.OperatorNamespace).count(_.getSpec.parameters("purpose") == "restore"),
      1,
      "one host, for two projects"
    )
  }

  Then("the shared database host is unchanged") { () =>
    completeShared()
    for service <- OnShared do assert(holds(service, "A") && holds(service, "B"), service)
  }

  Then("no instance of {string} or of {string} is replaced") { (one: String, two: String) =>
    for service <- Vector(one, two) do assertEquals(ids(service), podsBefore(service), service)
  }

  Given("a completed restore of the shared database host")(() => completeShared())

  When("the platform administrator reads the restore")(() => readShared(): Unit)

  Then(
    "for each service of {string} and of {string} the restore reports that its database is present and the number of rows in its journal"
  ) { (one: String, two: String) =>
    val view = readShared()
    assertEquals(view.projects.map(_.project).toSet, Set(real(one), real(two)))
    for project <- view.projects do
      assert(
        project.services.nonEmpty && project.services.forall(s => s.present && s.journalRows > 0),
        project.toString
      )
  }

  private def switchShared(args: String*): Unit =
    val done = ok(as(root, (Vector("installation", "database", "switch") ++ args)*))
    assert(!done.out.contains("not switched"), done.out)
    for service <- OnShared do
      awaitOn(service, if args.contains("--back") then Databases.Line else restoreName)

  When("the platform administrator switches the shared database host to the restore") { () =>
    if installed.broker then rewindNotifier("cart")
    switchShared("--to", restoreName)
  }

  Given("the shared database host was switched to a restore") { () =>
    completeShared()
    switchShared("--to", restoreName)
  }

  When("the platform administrator switches the shared database host back") { () =>
    switchShared("--back")
  }

  Then(
    "{string} and {string} are restarted onto the restore and hold what they held at the restore point"
  ) { (one: String, two: String) =>
    for service <- Vector(one, two) do
      assert(ids(service).intersect(podsBefore(service)).isEmpty, service)
      awaitHolds(service, "A")
      assert(!holds(service, "B"), service)
  }

  Then(
    "each of {string} and {string} is given a database credential for the restore, and the one it had at the restore point is refused"
  ) { (one: String, two: String) =>
    val host = outputsOf(
      request(Names.OperatorNamespace, Databases.sharedHostRequest(restoreName)).get
    )("hostId")
    for service <- Vector(one, two) do
      val (user, password) = login(service, restoreName)
      assert(postgres.connect(host, user, password, databaseName(service))._1, service)
      val (old, secret) = login(service)
      val (admitted, _) = postgres.connect(host, old, secret, databaseName(service))
      assert(!admitted, s"$service's login of the moment is let in")
  }

  Then(
    "the audit of the installation and the audit of each project record who switched, when, and from and to which database host"
  ) { () =>
    val moved = readShared().switches.headOption.getOrElse(fail("no switch recorded"))
    assertEquals(moved.from -> moved.to, Databases.Line -> restoreName)
    assert(moved.by.isDefined && moved.at.isDefined, moved.toString)
    for service <- OnShared do
      val history =
        ok(run("services", "history", service, "-p", real(projectFor(service)))).out
      assert(
        history.linesIterator.exists(l => l.contains("switched") && l.contains(restoreName)),
        history
      )
      val ofProject = ok(run("projects", "history", real(projectFor(service)))).out
      assert(
        ofProject.linesIterator.exists(l =>
          l.contains("database-switched") && l.contains(s"from ${Databases.Line} to $restoreName")
        ),
        ofProject
      )
  }

  Then("{string} and {string} hold every event they had recorded before the switch") {
    (one: String, two: String) =>
      for service <- Vector(one, two) do
        awaitHolds(service, "A")
        awaitHolds(service, "B")
  }

  for person <- Vector("an owner", "a member") do
    for act <- Vector("restore", "switch") do
      When(s"$person of the organization {string} asks to $act the shared database host") {
        (_: String) =>
          memberIsIn()
          val token = if person == "a member" then mia else olive
          answer =
            if act == "restore" then
              as(
                token,
                "installation",
                "database",
                "restore",
                "--to",
                Instant.now().minusSeconds(5).toString
              )
            else as(token, "installation", "database", "switch", "--back")
      }
    Then(s"$person of the organization {string} is refused") { (_: String) =>
      assertNotEquals(answer.code, 0, answer.all)
      assert(answer.all.contains("platform administrator"), answer.all)
    }

  Given("{string} has recorded an event since the restore point") { (service: String) =>
    podsBefore += service -> ids(service)
    record(service, "pen")
    awaitHolds(service, "pen")
  }

  private def info(words: String): Unit = println(s"[managed databases] $words")
