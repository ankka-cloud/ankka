package ankka.operator

import ankka.crd.{
  AnkkaProject,
  AnkkaProjectSpec,
  AnkkaProjectStatus,
  AnkkaService,
  AnkkaServiceSpec,
  CloudKinds,
  CloudResource,
  CloudResourceStatus,
  ProjectDatabaseSpec,
  ProjectDatabaseStatus
}
import ankka.operator.cnpg.DatabaseObservation
import io.fabric8.kubernetes.api.model.apps.Deployment
import io.fabric8.kubernetes.client.KubernetesClientBuilder

import java.time.{Clock, Instant, ZoneOffset}
import scala.concurrent.duration.{DurationInt, FiniteDuration}
import scala.jdk.CollectionConverters.*

/**
 * What the operator renders for a service on a managed database (feature 071,
 * contracts/operator.md): the requests, what it writes itself, and the pod. The reconciler decides
 * from a cluster that is a map here, so each case is a moment of a deploy and what is applied then.
 */
class ManagedDatabaseRenderingSuite extends munit.FunSuite:

  private def named(project: String, service: String) = ankka.crd.Databases.name(project, service)

  private val now   = Instant.parse("2026-12-19T12:00:00Z")
  private val cloud =
    CloudSettings("gcp", "acct", "london", Some("keys/ankka"), 2.minutes, 1.hour)
  private val settings = Settings.default.copy(
    cloud = Some(cloud),
    databases = ManagedDatabaseSettings(
      DatabaseBackend.Managed,
      sharedClass = "medium",
      sharedReplicas = 1,
      sharedSynchronous = true
    )
  )

  /** A cluster that is what a case says it holds, and records what was asked of CNPG. */
  private final class World(
      requests: Map[(String, String), CloudObservation] = Map.empty,
      project: Option[AnkkaProject] = None,
      cluster: Boolean = false
  ) extends Executor:
    var cnpgReads: Int                                                         = 0
    def execute(action: Action): Unit                                          = ()
    def snapshot(namespace: String, name: String)                              = None
    def foreignObjectAt(namespace: String, name: String)                       = false
    def podProblems(namespace: String, serviceName: String, projectId: String) = Vector.empty
    def observeRoute(namespace: String, name: String)                          = None
    def observeDatabase(namespace: String, cluster: String, service: String)   =
      cnpgReads += 1
      DatabaseObservation.empty
    def resourceCreatedAt(namespace: String, name: String)       = None
    def observeBroker(namespace: String, user: String)           = BrokerObservation.empty
    def observeTopics(namespace: String, topics: Vector[String]) = Map.empty
    def podTemplateLabels(namespace: String, name: String)       = None
    def awaitNoPods(namespace: String, selector: Map[String, String], timeout: FiniteDuration) =
      true
    override def clusterExists(namespace: String, name: String)        = cluster
    override def projectResource(namespace: String, projectId: String) = project
    override def observeCloudResource(namespace: String, name: String) =
      requests.get(namespace -> name)
    override def observeCloudResources(namespace: String) =
      requests.collect { case ((`namespace`, name), seen) => name -> seen }

  private val base = AnkkaServiceSpec(
    projectId = "shop",
    serviceName = "cart",
    generation = 1L,
    image = "registry.example.test/cart:1",
    port = Some(9000)
  )

  private def service(spec: AnkkaServiceSpec = base): AnkkaService =
    val r = AnkkaService("ankka-shop", spec.serviceName, spec)
    r.getMetadata.setUid("service-uid")
    r

  private def project(
      database: Option[ProjectDatabaseSpec] = None,
      location: Option[String] = None,
      status: Option[ProjectDatabaseStatus] = None
  ): AnkkaProject =
    val p = AnkkaProject(
      "ankka-shop",
      "shop",
      AnkkaProjectSpec(projectId = "shop", database = database, bucketLocation = location)
    )
    p.getMetadata.setUid("project-uid")
    status.foreach(s => p.setStatus(AnkkaProjectStatus(database = Some(s))))
    p

  private def pass(
      world: World,
      of: AnkkaService = service(),
      settings: Settings = settings
  ): Option[ManagedDatabases.Pass] =
    val client = new KubernetesClientBuilder().build()
    try
      new ServiceReconciler(client, settings, world, Clock.fixed(now, ZoneOffset.UTC))
        .decideManagedDatabase(ServiceRef("ankka-shop", of.getSpec.serviceName), of, of.getSpec)
    finally client.close()

  private def render(
      managed: Option[ManagedDatabases.Pass],
      of: AnkkaService = service(),
      settings: Settings = settings
  ): Vector[Action] =
    Rendering
      .render(of, settings, ProvisioningPlan.Supplied, managedDatabase = managed)
      .fold(p => fail(p.toString), identity)

  private def requested(actions: Vector[Action]): Vector[CloudResource] =
    actions.collect { case Action.EnsureCloudResource(r) => r }
  private def names(actions: Vector[Action]): Vector[String] =
    requested(actions).map(_.getMetadata.getName)
  private def deployment(actions: Vector[Action]): Option[Deployment] =
    actions.collectFirst { case Action.ApplyDeployment(d) => d }

  private def answered(
      kind: String,
      outputs: Map[String, String] = Map.empty,
      phase: String = "Ready",
      generation: Option[Long] = None,
      detail: Option[String] = None
  ) = CloudObservation(
    1L,
    now.minusSeconds(5),
    Some(
      CloudResourceStatus(
        Some(1L),
        phase,
        detail = detail,
        outputs = outputs,
        credentialGeneration = generation
      )
    ),
    spec = Some(ankka.crd.CloudResourceSpec("gcp", kind))
  )

  private val hostOutputs = Map(
    "hostId"       -> "h-1",
    "host"         -> "10.0.0.5",
    "port"         -> "5433",
    "authority"    -> "PEM",
    "serverName"   -> "",
    "verification" -> "verify-ca"
  )
  private val SharedHost = ("ankka-operator", "platform.database-host")
  private val OwnHost    = ("ankka-shop", "shop.database-host")
  private val host       = SharedHost -> answered(CloudKinds.DatabaseHost, hostOutputs)
  private val database   =
    ("ankka-shop", "cart-database") -> answered(CloudKinds.Database)
  private def login(generation: Long = 1L) =
    ("ankka-shop", "cart-database-credential") ->
      answered(CloudKinds.DatabaseCredential, generation = Some(generation))

  // ── The requests ──────────────────────────────────────────────────────────

  test("a first service asks for the shared host alone, and starts nothing") {
    val seen    = pass(World()).getOrElse(fail("a managed project"))
    val actions = render(Some(seen))
    assertEquals(names(actions), Vector("platform.database-host"))
    val asked = requested(actions).head
    assertEquals(asked.getMetadata.getNamespace, "ankka-operator")
    assertEquals(
      asked.getSpec.parameters,
      Map(
        "purpose"       -> "shared",
        "location"      -> "london",
        "class"         -> "medium",
        "replicas"      -> "1",
        "synchronous"   -> "true",
        "retentionDays" -> "30",
        "kmsKey"        -> "keys/ankka"
      )
    )
    assertEquals(deployment(actions), None)
    assert(seen.unacknowledged)
  }

  test("two projects' first services ask for one shared host, in the same words") {
    val shop  = requested(render(pass(World()))).head
    val other = base.copy(projectId = "games", serviceName = "lobby")
    val games = requested(render(pass(World(), service(other)), service(other))).head
    assertEquals(shop.getMetadata.getName, games.getMetadata.getName)
    assertEquals(shop.getMetadata.getNamespace, games.getMetadata.getNamespace)
    assertEquals(shop.getSpec, games.getSpec)
    assertEquals(shop.getMetadata.getOwnerReferences.asScala.toVector, Vector.empty)
  }

  test("a ready host is asked for the service's database, and is told of where it is") {
    val actions = render(pass(World(Map(host))))
    assertEquals(names(actions), Vector("platform.database-host", "cart-database"))
    assertEquals(
      requested(actions).last.getSpec.parameters,
      Map("host" -> "h-1", "name" -> named("shop", "cart"))
    )
    val secrets = actions.collect { case Action.EnsureCredentials(s) => s }
    assertEquals(secrets.map(_.getMetadata.getName), Vector("cart-db"))
    assertEquals(
      secrets.head.getStringData.asScala.toMap,
      Map(
        "ANKKA_DB_HOST" -> "10.0.0.5",
        "ANKKA_DB_PORT" -> "5433",
        "ANKKA_DB_NAME" -> named("shop", "cart"),
        // What makes a message's id the event's own, which a service in the cluster has from its host.
        "ANKKA_DB_LINE" -> "ankka-db"
      ),
      "and no user or password: those are the cloud provider's to write"
    )
    val authority = actions.collectFirst { case Action.EnsureDatabaseAuthority(c) => c }.get
    assertEquals(authority.getMetadata.getName, "ankka-db-authority-ankka-db")
    assertEquals(authority.getData.asScala.toMap, Map("ca.crt" -> "PEM"))
    assert(actions.exists(_.isInstanceOf[Action.EnsureSchemaConfig]))
    assertEquals(deployment(actions), None)
  }

  test("a made database is asked for a login, into the Secret the service will read") {
    val actions = render(pass(World(Map(host, database))))
    val asked   = requested(actions).last
    assertEquals(asked.getMetadata.getName, "cart-database-credential")
    assertEquals(asked.getSpec.credentialGeneration, 1L)
    assertEquals(
      asked.getSpec.parameters,
      Map(
        "host"       -> "h-1",
        "database"   -> named("shop", "cart"),
        "access"     -> "own",
        "secretName" -> "cart-db-login"
      )
    )
    assertEquals(deployment(actions), None)
  }

  test("nothing of CNPG's is read or rendered for a managed project") {
    val world   = World(Map(host, database, login()))
    val actions = render(pass(world))
    assertEquals(world.cnpgReads, 0)
    actions.foreach {
      case a @ (_: Action.EnsureCluster | _: Action.EnsureDatabase | _: Action.EnsureDatabaseRole |
          _: Action.EnsureIssuer | _: Action.EnsureObjectStore) =>
        fail(a.describe)
      case Action.EnsureCertificate(c) =>
        assert(!c.getMetadata.getName.contains("database"), c.getMetadata.getName)
      case _ => ()
    }
  }

  // ── The pod ───────────────────────────────────────────────────────────────

  private def started(
      spec: AnkkaServiceSpec = base,
      requests: Map[(String, String), CloudObservation] = Map(host, database, login()),
      project: Option[AnkkaProject] = None
  ): Deployment =
    val of = service(spec)
    deployment(render(pass(World(requests, project), of), of)).getOrElse(fail("no Deployment"))

  private def environment(c: io.fabric8.kubernetes.api.model.Container): Map[String, String] =
    c.getEnv.asScala.filter(_.getValue != null).map(e => e.getName -> e.getValue).toMap
  private def secretsOf(c: io.fabric8.kubernetes.api.model.Container): Vector[String] =
    c.getEnvFrom.asScala.map(_.getSecretRef.getName).toVector

  test(
    "the platform's container and the schema step read the database, the login and the authority"
  ) {
    val pod    = started().getSpec.getTemplate.getSpec
    val schema = pod.getInitContainers.asScala.last
    assertEquals(schema.getName, "ankka-schema")
    for container <- Vector(pod.getContainers.get(0), schema) do
      assertEquals(secretsOf(container), Vector("cart-db", "cart-db-login"), container.getName)
      val env = environment(container)
      assertEquals(env.get("ANKKA_DB_SSL_MODE"), Some("verify-ca"))
      val path = env("ANKKA_DB_SSL_ROOT_CERT")
      val at   = container.getVolumeMounts.asScala.find(_.getName == "ankka-database-ca").get
      assertEquals(path, s"${at.getMountPath}/ca.crt")
      assertEquals(at.getReadOnly, java.lang.Boolean.TRUE)
      for absent <- Vector(
          "ANKKA_DB_SSL_CERT",
          "ANKKA_DB_SSL_KEY",
          "ANKKA_DB_HOST",
          "ANKKA_DB_LINE"
        )
      do assertEquals(env.get(absent), None, absent)
    val volume = pod.getVolumes.asScala.find(_.getName == "ankka-database-ca").get
    assertEquals(volume.getConfigMap.getName, "ankka-db-authority-ankka-db")
  }

  test("a service on a managed database holds no database client certificate") {
    val deployed = started()
    assert(
      !deployed.getSpec.getTemplate.getSpec.getVolumes.asScala
        .exists(_.getName == "ankka-database-tls")
    )
    val yaml = ankka.crd.AnkkaSerialization.mapper().writeValueAsString(deployed)
    assert(!yaml.contains("cart-database-tls"), yaml)
  }

  test("a process's program is given nothing of the database, which is its sidecar's") {
    val pod = started(base.copy(hosting = "process")).getSpec.getTemplate.getSpec
    val of  = pod.getContainers.asScala.map(c => c.getName -> secretsOf(c)).toMap
    assertEquals(of.size, 2, of.toString)
    assertEquals(of("cart"), Vector("cart-db", "cart-db-login"))
    assertEquals((of - "cart").values.head.filter(_.contains("-db")), Vector.empty)
  }

  test("the schema step says a certificate did not verify, rather than waiting for ever") {
    val schema = started().getSpec.getTemplate.getSpec.getInitContainers.asScala.last
    val script = schema.getCommand.asScala.last
    assert(script.contains("certificate verify failed"), script)
    assert(script.contains(SchemaInit.NotVerified), script)
    assert(
      !script.linesIterator.exists(_.trim.startsWith("until pg_isready")),
      "pg_isready waits for ever on a certificate it cannot check"
    )
    assertEquals(schema.getTerminationMessagePolicy, "FallbackToLogsOnError")
    assert(script.contains("REVOKE CONNECT"), "the schema is applied as in the cluster")
  }

  // ── A login issued again (R8) ─────────────────────────────────────────────

  private def generationOn(d: Deployment): Option[String] =
    Option(d.getSpec.getTemplate.getMetadata.getAnnotations.get(Labels.DatabaseCredentialKey))

  test("a login issued again restarts the service once it is in place, and not before") {
    assertEquals(generationOn(started()), Some("1"))
    val again   = base.copy(databaseCredentialGeneration = 1)
    val waiting = pass(World(Map(host, database, login(1L))), service(again)).get
    val actions = render(Some(waiting), service(again))
    assertEquals(
      requested(actions).last.getSpec.credentialGeneration,
      2L,
      "the second is asked of the cloud provider"
    )
    assertEquals(deployment(actions), None, "and nothing is restarted onto what is not written")
    assertEquals(generationOn(started(again, Map(host, database, login(2L)))), Some("2"))
  }

  // ── A service switched to a restore (R11) ─────────────────────────────────

  private val Restore  = "ankka-db-r202612191200"
  private val switched = base.copy(databaseCluster = Some(Restore))
  private val restored = Map(
    ("ankka-operator", "platform.database-host-r202612191200") -> answered(
      CloudKinds.DatabaseHost,
      hostOutputs ++ Map("hostId" -> "h-2", "host" -> "10.0.0.9", "port" -> "5434")
    ),
    ("ankka-shop", "cart-database-r202612191200") ->
      answered(CloudKinds.Database, phase = "Recovered"),
    host,
    database
  )
  private val restoredLogin =
    ("ankka-shop", "cart-database-credential-r202612191200") ->
      answered(CloudKinds.DatabaseCredential, generation = Some(1L))

  test("a switched service asks for a login on the restore's host, and waits for it") {
    val of      = service(switched)
    val actions = render(pass(World(restored), of), of)
    val asked   = requested(actions).last
    assertEquals(asked.getMetadata.getName, "cart-database-credential-r202612191200")
    assertEquals(asked.getSpec.parameters("host"), "h-2")
    assertEquals(asked.getSpec.parameters("secretName"), "cart-db-login-r202612191200")
    assertEquals(deployment(actions), None)
    assert(
      !names(actions).exists(_.startsWith("platform.")),
      "the restore's host is the project's pass to ask for"
    )
    assert(
      !actions.exists(_.isInstanceOf[Action.EnsureCredentials]),
      "where the project's database is was written once, and still says so"
    )
  }

  test("a switched service's pod is told the restore's address and line, and reads its login") {
    val pod = started(switched, restored + restoredLogin).getSpec.getTemplate.getSpec
    for container <- Vector(pod.getContainers.get(0), pod.getInitContainers.asScala.last) do
      val env = environment(container)
      assertEquals(env.get("ANKKA_DB_HOST"), Some("10.0.0.9"))
      assertEquals(env.get("ANKKA_DB_PORT"), Some("5434"))
      assertEquals(env.get("ANKKA_DB_LINE"), Some(Restore))
      assertEquals(secretsOf(container), Vector("cart-db", "cart-db-login-r202612191200"))
    val volume = pod.getVolumes.asScala.find(_.getName == "ankka-database-ca").get
    assertEquals(volume.getConfigMap.getName, s"ankka-db-authority-$Restore")
  }

  test("a service switched back is on the pod it had: its address from its Secret, its login") {
    val requests = restored + restoredLogin + login()
    val before   = started(requests = requests)
    val pod      = before.getSpec.getTemplate.getSpec.getContainers.get(0)
    assertEquals(environment(pod).get("ANKKA_DB_LINE"), None)
    assertEquals(secretsOf(pod), Vector("cart-db", "cart-db-login"))
  }

  // ── Which project is on it ────────────────────────────────────────────────

  test("a project whose database is in the cluster stays there on a managed installation") {
    assertEquals(pass(World(cluster = true)), None)
    assertEquals(
      pass(
        World(project =
          Some(project(status = Some(ProjectDatabaseStatus(backend = Some("cluster")))))
        )
      ),
      None
    )
  }

  test("a project on a managed database stays there when the installation turns back") {
    val back = settings.copy(databases = ManagedDatabaseSettings.inCluster)
    assert(pass(World(Map(host, database)), settings = back).isDefined)
    assertEquals(pass(World(), settings = back), None)
  }

  test("a managed project whose installation names no provider any more is held, not made again") {
    // Both settings turned back: an empty database in the cluster would be a service's data lost
    // to it, and the project reported as the cluster's for good.
    val gone  = settings.copy(cloud = None, databases = ManagedDatabaseSettings.inCluster)
    val named = Some(project(status = Some(ProjectDatabaseStatus(backend = Some("managed")))))
    for world <- Vector(World(Map(host, database)), World(project = named)) do
      val seen = pass(world, settings = gone).getOrElse(fail("taken for a project in the cluster"))
      assertEquals(
        seen.plan,
        ProvisioningPlan.Failed(Vector(ManagedDatabases.NoProvider)): ProvisioningPlan
      )
      val actions = render(Some(seen), settings = gone)
      assertEquals(deployment(actions), None)
      assertEquals(requested(actions), Vector.empty)
      assert(!actions.toString.contains("EnsureCluster"), actions.toString)
    assert(ManagedDatabases.NoProvider.contains("ANKKA_CLOUD_PROVIDER"))
    assertEquals(pass(World(), settings = gone), None, "one with no database yet is the cluster's")
  }

  test("a service with its login goes on while its host is changed, or a change is refused") {
    val asking  = asked(CloudKinds.DatabaseHost, answered(CloudKinds.DatabaseHost, hostOutputs))
    val behind  = asking.copy(generation = 2L)
    val refused =
      answered(CloudKinds.DatabaseHost, hostOutputs, phase = "Failed", detail = Some("no more"))
    for state <- Vector(behind, refused) do
      val on = pass(World(Map(SharedHost -> state, database, login()))).get
      assertEquals(on.plan, ProvisioningPlan.Ready(recovered = false): ProvisioningPlan)
      assertEquals(on.host.map(_.host), Some("10.0.0.5"))
      assert(deployment(render(Some(on))).isDefined)
      // One that has none yet waits for the host, or is told why it will not come.
      assert(!pass(World(Map(SharedHost -> state))).get.ready)
  }

  test("a service that has no database of the platform's is asked nothing for") {
    for spec <- Vector(
        base.copy(provisionDatabase = false),
        base.copy(database = "none"),
        base.copy(hosting = "web")
      )
    do assertEquals(pass(World(), service(spec)), None)
  }

  // ── A host of the project's own (R4) ──────────────────────────────────────

  private val ownAsked = ProjectDatabaseSpec(
    host = Some("own"),
    hostClass = Some("large"),
    replicas = 2,
    synchronous = true,
    retentionDays = Some(90)
  )

  test("a project that asked for a host of its own is asked one, its size and where it says") {
    val world   = World(project = Some(project(Some(ownAsked), location = Some("frankfurt"))))
    val actions = render(pass(world))
    assertEquals(names(actions), Vector("shop.database-host"), "and not the shared one")
    val asked = requested(actions).head
    assertEquals(
      asked.getMetadata.getOwnerReferences.asScala.map(_.getKind).toVector,
      Vector("AnkkaProject")
    )
    assertEquals(
      asked.getSpec.parameters,
      Map(
        "purpose"       -> "project",
        "location"      -> "frankfurt",
        "class"         -> "large",
        "replicas"      -> "2",
        "synchronous"   -> "true",
        "retentionDays" -> "90",
        "kmsKey"        -> "keys/ankka"
      )
    )
  }

  test("a project's database is placed on the host of its own, when that one is ready") {
    val world = World(
      Map(OwnHost -> answered(CloudKinds.DatabaseHost, hostOutputs + ("hostId" -> "h-own")), host),
      Some(project(Some(ownAsked)))
    )
    assertEquals(requested(render(pass(world))).last.getSpec.parameters("host"), "h-own")
  }

  test("a retention window is the installation's at the least, on a host of a project's own") {
    for (asked, kept) <- Vector(None -> "30", Some(7) -> "30", Some(90) -> "90") do
      val world = World(project = Some(project(Some(ownAsked.copy(retentionDays = asked)))))
      assertEquals(
        requested(render(pass(world))).head.getSpec.parameters("retentionDays"),
        kept,
        asked.toString
      )
  }

  test("a project in a location of its own with no host of its own is asked nothing for") {
    val seen = pass(World(Map(host), Some(project(location = Some("frankfurt"))))).get
    assertEquals(seen.plan, ProvisioningPlan.Failed(Vector(ManagedDatabases.NeedsOwnHost)))
    val actions = render(Some(seen))
    assertEquals(requested(actions), Vector.empty, "not even the shared host")
    assertEquals(deployment(actions), None)
    // Where the installation is, named by the project, is no location of its own.
    assert(pass(World(Map(host), Some(project(location = Some("london"))))).get.host.isDefined)
  }

  private def asked(kind: String, status: CloudObservation, parameters: (String, String)*) =
    status.copy(spec =
      Some(ankka.crd.CloudResourceSpec("gcp", kind, parameters = parameters.toMap))
    )

  test("a host that was made keeps its class and its location, whatever is set afterwards") {
    // A provider refuses either changed on a host it has made, and every service there would wait.
    val made = asked(
      CloudKinds.DatabaseHost,
      answered(CloudKinds.DatabaseHost, hostOutputs),
      "class"    -> "small",
      "location" -> "paris"
    )
    val shared = requested(render(pass(World(Map(SharedHost -> made))))).head.getSpec.parameters
    assertEquals(shared("class") -> shared("location"), "small" -> "paris")
    assertEquals(shared("replicas"), "1", "and what may change goes on being asked")
    val own = World(
      Map(OwnHost -> made),
      Some(project(Some(ownAsked), location = Some("frankfurt")))
    )
    val project1 = requested(render(pass(own))).head.getSpec.parameters
    assertEquals(project1("class") -> project1("location"), "small" -> "paris")
    assertEquals(project1("retentionDays"), "90")
  }

  test("a host that was never made may still be asked for otherwise") {
    val refused = asked(
      CloudKinds.DatabaseHost,
      answered(CloudKinds.DatabaseHost, phase = "Failed", detail = Some("no class 'colossal'")),
      "class"    -> "colossal",
      "location" -> "frankfurt"
    )
    val world = World(Map(OwnHost -> refused), Some(project(Some(ownAsked))))
    assertEquals(requested(render(pass(world))).head.getSpec.parameters("class"), "large")
  }

  test("a project on the shared host that names a location afterwards keeps its database") {
    val later = project(location = Some("frankfurt"))
    val seen  = pass(World(Map(host, database, login()), Some(later))).get
    assertEquals(seen.plan, ProvisioningPlan.Ready(recovered = false))
  }

  // ── What the service says ─────────────────────────────────────────────────

  test("a service says what it waits for, in the fulfilment's words, and that it is managed") {
    val making = SharedHost -> answered(
      CloudKinds.DatabaseHost,
      phase = "Waiting",
      detail = Some("making the host")
    )
    val seen   = pass(World(Map(making))).get
    val status =
      LifecycleRules.databaseStatus(seen.plan, seen.line, named("shop", "cart"), managed = true).get
    assertEquals(status.phase, "Waiting")
    assertEquals(status.detail, Some("waiting for its database host: making the host"))
    assert(status.managed)
  }

  // ── What wakes a service ──────────────────────────────────────────────────

  test("a host's backup facts wake no service, and everything a service waits for does") {
    def answer(outputs: Map[String, String], phase: String = "Ready") =
      val r = ManagedDatabases.sharedHost(settings, cloud)
      r.setStatus(CloudResourceStatus(Some(1L), phase, outputs = outputs))
      r
    val before = answer(hostOutputs ++ Map("reportedAt" -> "a", "backups" -> "on"))
    assert(
      !ManagedDatabases.changesForServices(
        before,
        answer(hostOutputs ++ Map("reportedAt" -> "b", "backups" -> "failing"))
      )
    )
    assert(
      ManagedDatabases.changesForServices(before, answer(hostOutputs + ("authority" -> "NEW")))
    )
    assert(ManagedDatabases.changesForServices(answer(Map.empty, "Waiting"), before))
  }
