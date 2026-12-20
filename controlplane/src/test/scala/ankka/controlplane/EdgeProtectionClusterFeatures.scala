package ankka.controlplane

import com.github.plokhotnyuk.jsoniter_scala.core.{readFromString, writeToString}
import ankka.cli.Main
import ankka.controlplane.EdgeClients.{waitUntil, Reply}
import ankka.controlplane.api.*
import ankka.controlplane.api.Wire.given
import ankka.controlplane.deploy.{DeployConfig, Fabric8AnkkaServiceClient, ServiceProjector}
import ankka.controlplane.tenancy.EdgeSettings
import ankka.crd.AnkkaSerialization
import ankka.http.HttpServer
import ankka.operator.{
  ClusterImages,
  EdgeAddresses,
  GatewayStack,
  Operator,
  PkiStack,
  ServiceReconciler,
  Settings as OperatorSettings
}
import ankka.runtime.ProjectionRuntime
import ankka.testkit.{AnkkaTestKit, GherkinSuite, LogCapturing}
import io.fabric8.kubernetes.client.{Config, KubernetesClient, KubernetesClientBuilder}
import org.testcontainers.k3s.K3sContainer
import org.testcontainers.utility.DockerImageName

import java.io.{ByteArrayOutputStream, PrintStream}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import scala.collection.mutable
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Try

/**
 * `features/edge-protection/` on k3s (feature 070): the pinned Envoy Gateway in front, the operator
 * and the control plane in this JVM, the real command line, and services a member deploys with it.
 * What the platform's own hostnames answer is `EdgePlatformClusterFeatures`'s.
 *
 * A client address is a pod's (`EdgeClients`). The features name addresses of the documentation
 * ranges; each scenario gets pods of its own for them, so no scenario meets an allowance another
 * spent, and a range that holds a named address is written as the one address of its pod.
 *
 * The services are web-hosted: a process behind the platform's proxy, with no database, which says
 * so on every answer it gives. An answer without that mark is the gateway's, and a request the
 * process never printed is one no instance saw.
 */
class EdgeProtectionClusterFeatures
    extends GherkinSuite("../features/edge-protection")
    with LogCapturing:

  override val munitTimeout: FiniteDuration = 10.minutes
  override def munitIgnore: Boolean         = sys.props.get("ankka.cluster.tests").contains("off")

  override protected def ranElsewhere: Map[String, String] =
    EdgeScenarios.allBut("platform-hostnames", Set.empty, "EdgePlatformClusterFeatures") ++ Map(
      "a gRPC call from outside is counted as a request is" -> "GrpcClusterSuite",
      "the installation reports its default request limit and its limit ceiling" ->
        "InstallationLimitsFeatures",
      "an installation that states no limits has the platform's" -> "InstallationLimitsFeatures",
      "a local platform has a default request limit no developer's own use reaches" ->
        "RemoteOverlaySuite",
      "a request limit above the installation's limit ceiling is refused when applied" ->
        "EdgeCeilingSuite",
      "a path rule's request limit above the limit ceiling is refused when applied" ->
        "EdgeCeilingSuite",
      "a lowered limit ceiling leaves a service's request limit until its descriptor is next applied" ->
        "EdgeCeilingSuite",
      "a descriptor whose protection is malformed is refused when applied" -> "EdgeRulesSuite",
      "a descriptor whose admitted ranges are malformed is refused when applied" -> "EdgeRulesSuite",
      "a range may be of either family of addresses" -> "EdgeRulesSuite"
    )

  private val Tag        = ankka.core.BuildInfo.imageTag
  private val ProxyImage = s"ankka-proxy:$Tag"
  private val Image      = s"edge-echo:$Tag"
  private val BaseDomain = "edge.example.test"
  private val Project    = "shop"
  private val Namespace  = s"ankka-$Project"
  private val Roomy      = GatewayStack.DefaultLimit

  private lazy val identity = TestIdentity()
  private lazy val token    = identity.token(
    "ada",
    Some("ada@example.test"),
    roles = Set("platform-admin"),
    expiresIn = 3.hours
  )

  private var k3s: K3sContainer      = null
  private var k8s: KubernetesClient  = null
  private var operator: Operator     = null
  private var denied: Vector[String] = Vector.empty
  private var testKit: AnkkaTestKit  = null
  private var url: String            = ""
  private var config: Path           = null
  private var clients: EdgeClients   = null
  @volatile private var limits       = EdgeSettings(Roomy, Roomy)
  private var gatewayLimit: Int      = Roomy

  // ── the installation ──────────────────────────────────────────────────────

  override def beforeAll(): Unit =
    if !munitIgnore then
      buildImage()
      k3s = new K3sContainer(DockerImageName.parse("rancher/k3s:v1.35.1-k3s1"))
      k3s.withExposedPorts(6443, GatewayStack.HttpsNodePort, GatewayStack.HttpNodePort)
      k3s.start()
      for image <- Vector(ProxyImage, Image) do ClusterImages.importInto(k3s, image)
      k8s = new KubernetesClientBuilder()
        .withConfig(Config.fromKubeconfig(k3s.getKubeConfigYaml))
        .withKubernetesSerialization(AnkkaSerialization())
        .build()
      for crd <- Vector("/ankka/crd/ankkaservice.yaml", "/ankka/crd/ankkaproject.yaml") do
        k8s.load(getClass.getResourceAsStream(crd)).serverSideApply(): Unit
      GatewayStack.install(k3s, k8s, PkiStack.repoRoot, BaseDomain)
      clients = EdgeClients(k3s, Vector("warm"))
      clients.start()
      startOperator(Vector.empty)

      val deployConfig = DeployConfig.default.copy(
        namespacePrefix = "ankka",
        sweepInterval = 2.seconds,
        baseDomain = Some(BaseDomain),
        hostnameIssuer = Some("ankka-ca")
      )
      val projector = ServiceProjector.withClient(
        deployConfig,
        new Fabric8AnkkaServiceClient(k8s, "ankka", resyncMillis = 2000L)
      )
      val proofs: ProofLookup = _ => Right(Vector(ProofLookup.recordValue(Project)))
      val server              = HttpServer.at("127.0.0.1", 0)(
        ControlPlane.endpoints(
          identity.acl(),
          deployConfig,
          auth = Some(identity.config()),
          proofs = Some(proofs),
          // The one that ships reads pods through the machine's own kubeconfig: somebody's cluster
          // on a laptop, and on a runner nothing, which costs every read of a service its retries.
          topology = Some(new ScriptedTopologies),
          edge = limits
        )*
      )
      testKit = AnkkaTestKit.start(
        ControlPlane.componentsWith(projector),
        Seq(ProjectionRuntime(), projector, server)
      )
      url = s"http://127.0.0.1:${server.boundPort.getOrElse(fail("server did not bind"))}"
      config = Files.createTempFile("ankka-edge-cluster", ".json")
      Files.delete(config)
      sys.props("ankka.config") = config.toString
      ok(cli("organizations", "create", "acme", "--name", "Acme")): Unit
      ok(cli("projects", "create", Project, "--name", "Shop", "--organization", "acme")): Unit

  override def afterAll(): Unit =
    if testKit != null then identity.stop()
    sys.props.remove("ankka.config"): Unit
    if config != null then Files.deleteIfExists(config): Unit
    if testKit != null then testKit.stop()
    if operator != null then operator.close()
    if k8s != null then k8s.close()
    if k3s != null then k3s.stop()

  private def buildImage(): Unit =
    val dir = PkiStack.repoRoot.resolve("controlplane/src/test/docker/echo-process").toString
    val p   = new ProcessBuilder("docker", "build", "-q", "-t", Image, dir)
      .redirectErrorStream(true)
      .start()
    val said = new String(p.getInputStream.readAllBytes(), StandardCharsets.UTF_8)
    if p.waitFor() != 0 then fail(s"docker build of $Image failed:\n$said")

  /** The operator as an installation that denies these ranges starts it. */
  private def startOperator(deny: Vector[String]): Unit =
    if operator != null then operator.close()
    denied = deny
    val settings = OperatorSettings.default.copy(
      resyncInterval = 2.seconds,
      proxyImage = ProxyImage,
      baseDomain = Some(BaseDomain),
      hostnameIssuer = Some("ankka-ca"),
      edge = EdgeAddresses.none.copy(denied = deny)
    )
    operator = new Operator(k8s, settings, ServiceReconciler(k8s, settings))
    operator.start()
    val wanted = deny.map(_ => "Deny").mkString(" ")
    waitUntil(60.seconds, "the installation's denied ranges are the gateway's") {
      PkiStack.jsonPath(
        k3s,
        "-n",
        "ankka-gateway",
        "securitypolicy",
        "ankka-denied",
        "{.spec.authorization.rules[*].action}"
      ) == wanted
    }
    settle()

  /** What the overlay's replacement does, in the cluster. */
  private def setGatewayLimit(requests: Int): Unit =
    if requests != gatewayLimit then
      val patch = (0 to 1)
        .map(i =>
          s"""{"op":"replace","path":"/spec/rateLimit/local/rules/$i/limit/requests","value":$requests}"""
        )
        .mkString("[", ",", "]")
      kubectl(
        "-n",
        "ankka-gateway",
        "patch",
        "backendtrafficpolicy",
        "ankka-default-limit",
        "--type",
        "json",
        "-p",
        patch
      ): Unit
      gatewayLimit = requests
      waitUntil(60.seconds, "the gateway has the default limit") {
        accepted("ankka-gateway", "backendtrafficpolicy", "ankka-default-limit")
      }
      settle()

  private def accepted(ns: String, kind: String, name: String): Boolean =
    val condition =
      """{.status.ancestors[0].conditions[?(@.type=="Accepted")].observedGeneration}"""
    PkiStack.jsonPath(k3s, "-n", ns, kind, name, condition) ==
      PkiStack.jsonPath(k3s, "-n", ns, kind, name, "{.metadata.generation}")

  /** The proxies have what the controller accepted a moment after it did. */
  private def settle(): Unit = Thread.sleep(3000)

  private def kubectl(args: String*): String = PkiStack.kubectl(k3s, args*)

  // ── client addresses ──────────────────────────────────────────────────────

  private val pods  = mutable.Map.empty[String, String]
  private var fresh = 0

  private def newClient(): String =
    fresh += 1
    val name = s"client-$fresh"
    EdgeClients(k3s, Vector(name)).start()
    name

  /** The pod that stands for an address a feature names, this scenario's own. */
  private def client(address: String): String = pods.getOrElseUpdate(address, newClient())

  /**
   * A range as the installation is given it: the documentation range the features write holds the
   * addresses it would, so it becomes the pods' that stand for them.
   */
  private def range(written: String): String =
    if written.startsWith("203.0.113.") then s"${clients.address(client("203.0.113.9"))}/32"
    else written

  // ── the command line ──────────────────────────────────────────────────────

  private final case class Run(code: Int, out: String, err: String):
    def all: String = out + err

  private def cli(args: String*): Run =
    val (out, err) = (ByteArrayOutputStream(), ByteArrayOutputStream())
    val code       = Main.run(
      args ++ Seq("--url", url, "--token", token),
      PrintStream(out, true, StandardCharsets.UTF_8),
      PrintStream(err, true, StandardCharsets.UTF_8)
    )
    Run(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8))

  private def ok(run: Run): Run =
    assertEquals(run.code, 0, run.all)
    run

  private def read(name: String): ServiceStatus =
    readFromString[ServiceStatus](
      ok(cli("services", "get", name, "-p", Project, "-o", "json")).out
    )

  private def statusOf(name: String): Option[ServiceStatus] = Try(read(name)).toOption

  private def protection(name: String): EdgeStatus =
    read(name).edge.getOrElse(fail(s"no protection shown for $name"))

  /** What each service was last applied with, so a step can change one thing of it. */
  private val stated    = mutable.Map.empty[String, Option[EdgeSpec]]
  private var tokenPath = Option.empty[String]

  private def apply(name: String, edge: Option[EdgeSpec]): Unit =
    val descriptor = ServiceDescriptor(
      name,
      ServiceSpec(
        Image,
        hosting = "web",
        callers = Vector("*"),
        env = tokenPath.toVector.map(p => EnvVar("TOKEN_PATH", Some(p))),
        edge = edge
      )
    )
    val file = Files.createTempFile(name, ".json")
    try
      Files.writeString(file, writeToString(descriptor))
      ok(cli("services", "apply", "-f", file.toString, "-p", Project)): Unit
      stated(name) = edge
    finally Files.deleteIfExists(file): Unit

  private def host(name: String): String = s"$name-$Project.$BaseDomain"

  private def holding(name: String): Unit =
    waitUntil(90.seconds, s"the protection of $name holds; ${diagnosis(name)}") {
      val s = read(name)
      s.exposed && s.edge.exists(_.state == EdgeStatus.Holding) && routeAccepted(name)
    }
    settle()

  private def routeAccepted(name: String): Boolean =
    PkiStack.jsonPath(k3s, "-n", Namespace, "ankkaservice", name, "{.status.route}") == "accepted"

  private def diagnosis(name: String): String =
    val shown = statusOf(name).map(s => s"${s.lifecycle} ${s.edge} ${s.detail}").getOrElse("-")
    val seen  = Try(
      kubectl(
        "-n",
        Namespace,
        "get",
        "securitypolicy,backendtrafficpolicy,httproute",
        "-o",
        "jsonpath={range .items[*]}{.kind}/{.metadata.name} {.metadata.generation} {.status}{\"\\n\"}{end}"
      )
    ).getOrElse("")
    s"shown: $shown\n$seen"

  private def applied(name: String, edge: Option[EdgeSpec]): Unit =
    apply(name, edge)
    if read(name).exposed then holding(name)

  private def deployed(name: String, exposed: Boolean): Unit =
    val already = statusOf(name).exists(_.exposed)
    apply(name, None)
    ok(cli("services", if exposed then "expose" else "unexpose", name, "-p", Project)): Unit
    waitUntil(180.seconds, s"$name is ready; ${diagnosis(name)}") {
      statusOf(name).exists(s => s.lifecycle == ServiceLifecycle.Ready && s.readyInstances == 1)
    }
    if exposed then
      holding(name)
      // One just exposed answers 503 until its route has its backend TLS policy (see `probe`).
      if !already then probe(1, name): Unit
    else
      waitUntil(60.seconds, s"the gateway holds nothing of $name") {
        kubectl(
          "-n",
          Namespace,
          "get",
          "httproute",
          "-l",
          s"ankka.cloud/service=$name",
          "-o",
          "name"
        ).isBlank
      }

  // ── what the service saw ──────────────────────────────────────────────────

  private def podOf(name: String) =
    k8s
      .pods()
      .inNamespace(Namespace)
      .withLabel("app.kubernetes.io/name", name)
      .list()
      .getItems
      .asScala
      .toVector
      .filter(_.getMetadata.getDeletionTimestamp == null)

  /**
   * Each request the process printed, from its own container beside the proxy's, as `GET /path`,
   * the platform's own probes left out.
   */
  private def printed(name: String): Vector[String] =
    podOf(name).flatMap { pod =>
      kubectl(
        "-n",
        Namespace,
        "logs",
        pod.getMetadata.getName,
        "-c",
        s"$name-app",
        "--tail=-1"
      ).linesIterator
        .filter(_.startsWith("request "))
        .map(_.stripPrefix("request "))
    }

  private def instances(name: String): Map[String, Int] =
    podOf(name)
      .map(p =>
        p.getMetadata.getUid ->
          p.getStatus.getContainerStatuses.asScala.map(_.getRestartCount.intValue).sum
      )
      .toMap

  // ── the scenario ──────────────────────────────────────────────────────────

  private var replies: Vector[(String, String, Reply)] = Vector.empty
  private var shown: EdgeStatus                        = EdgeStatus()
  private var shownBy: String                          = "cart"
  private var logged: Vector[String]                   = Vector.empty
  private var before: Map[String, Int]                 = Map.empty
  private var called: Vector[String]                   = Vector.empty
  private var controllerStopped                        = false

  override def beforeEach(context: BeforeEach): Unit =
    if !munitIgnore then
      pods.clear()
      replies = Vector.empty
      tokenPath = None
      limits = EdgeSettings(Roomy, Roomy)
      if controllerStopped then controller(running = true)
      if denied.nonEmpty then startOperator(Vector.empty)

  private def send(
      from: String,
      to: String,
      path: String,
      times: Int,
      method: String = "GET"
  ): Unit =
    logged = printed("cart")
    replies ++= clients
      .replies(client(from), to, path, times, method)
      .map(r => (path, method, r))

  private def answered              = replies.filter(_._3.served)
  private def overLimit(r: Reply)   = r.status == 429 && !r.served
  private def notAdmitted(r: Reply) = r.status == 403 && !r.served

  private def perMinute(requests: String)             = Some(RequestLimit(requests.toInt, "minute"))
  private def limited(path: String, requests: String) =
    EdgeRule(path, rateLimit = perMinute(requests))
  private def closed(path: String, to: String) =
    EdgeRule(path, allowFrom = Some(Vector(range(to))))
  private def rules(r: EdgeRule*) = Some(EdgeSpec(rules = r.toVector))

  // ── the installation, as a scenario finds it ──────────────────────────────

  Given("an installation")(() => setGatewayLimit(Roomy))

  Given("an installation whose default request limit is {string} requests a minute") {
    (requests: String) =>
      limits = EdgeSettings(requests.toInt, Roomy)
      setGatewayLimit(requests.toInt)
  }

  Given(
    "an installation whose default request limit is {string} requests a minute and whose limit ceiling is {string} requests a minute"
  ) { (requests: String, ceiling: String) =>
    limits = EdgeSettings(requests.toInt, ceiling.toInt)
    setGatewayLimit(requests.toInt)
  }

  Given("the installation's denied ranges hold {string}") { (written: String) =>
    startOperator(Vector(range(written)))
    if stated.get("cart").flatten.isDefined then holding("cart")
  }

  // ── services ──────────────────────────────────────────────────────────────

  Given("a deployed service {string} that is exposed and states no protection") { (name: String) =>
    deployed(name, exposed = true)
  }
  Given("a deployed service {string} that is exposed") { (name: String) =>
    deployed(name, exposed = true)
  }
  Given("a deployed service {string} that is not exposed") { (name: String) =>
    deployed(name, exposed = false)
  }
  Given("a deployed service {string} of the same project") { (name: String) =>
    deployed(name, exposed = false)
  }
  Given("a deployed service {string} of the same project that the ACL of {string} admits") {
    (name: String, _: String) => deployed(name, exposed = false) // every service here admits `*`
  }

  Given("{string} holds the custom hostname {string} and it is serving") {
    (name: String, hostname: String) =>
      if !read(name).customHostnames.exists(_.hostname == hostname) then
        ok(cli("services", "hostnames", "add", name, hostname, "-p", Project)): Unit
      waitUntil(180.seconds, s"$hostname is serving; ${diagnosis(name)}") {
        read(name).customHostnames.exists(h => h.hostname == hostname && h.state == "serving")
      }
      holding(name)
  }

  Given("{string} serves {string} by a handler of a route under {string}") {
    (_: String, _: String, _: String) => () // the process answers every path it is asked for
  }

  Given("the route {string} of {string} has an ACL that admits only a caller with a token") {
    (path: String, name: String) =>
      tokenPath = Some(path)
      val was = instances(name).keySet
      apply(name, stated(name))
      waitUntil(180.seconds, s"$name runs with the rule; ${diagnosis(name)}") {
        read(name).lifecycle == ServiceLifecycle.Ready && instances(name).keySet
          .intersect(was)
          .isEmpty
      }
      holding(name)
  }

  // ── descriptors a member has applied ──────────────────────────────────────

  Given(
    "a member has applied a descriptor of {string} that states a request limit of {string} requests a minute"
  ) { (name: String, requests: String) =>
    applied(name, Some(EdgeSpec(perMinute(requests))))
  }
  Given(
    "a member has applied a descriptor of {string} with a path rule for {string} that states a request limit of {string} requests a minute"
  ) { (name: String, path: String, requests: String) =>
    applied(name, rules(limited(path, requests)))
  }
  Given(
    "a member has applied a descriptor of {string} with a path rule for {string} and the method {string} that states a request limit of {string} requests a minute"
  ) { (name: String, path: String, method: String, requests: String) =>
    applied(name, rules(limited(path, requests).copy(methods = Some(Vector(method)))))
  }
  Given(
    "a member has applied a descriptor of {string} with a path rule for {string} that states a request limit of {string} requests a minute and a path rule for {string} that states a request limit of {string} requests a minute"
  ) { (name: String, path: String, requests: String, other: String, more: String) =>
    applied(name, rules(limited(path, requests), limited(other, more)))
  }
  Given(
    "a member has applied a descriptor of {string} that states a request limit of {string} requests a minute and a path rule for {string} that states a request limit of {string} requests a minute"
  ) { (name: String, requests: String, path: String, more: String) =>
    applied(name, Some(EdgeSpec(perMinute(requests), Vector(limited(path, more)))))
  }
  Given(
    "a member has applied a descriptor of {string} with a path rule for {string} whose admitted ranges are {string}"
  )((name: String, path: String, to: String) => applied(name, rules(closed(path, to))))
  Given(
    "a member has applied a descriptor of {string} with a path rule for {string} whose admitted ranges are {string} and that states a request limit of {string} requests a minute"
  ) { (name: String, path: String, to: String, requests: String) =>
    applied(name, rules(closed(path, to).copy(rateLimit = perMinute(requests))))
  }
  Given(
    "a member has applied a descriptor of {string} that states a request limit of {string} requests a minute and a path rule for {string} whose admitted ranges are {string}"
  ) { (name: String, requests: String, path: String, to: String) =>
    applied(name, Some(EdgeSpec(perMinute(requests), Vector(closed(path, to)))))
  }

  // ── what a member does ────────────────────────────────────────────────────

  When(
    "a member applies a descriptor of {string} that differs only in stating a request limit of {string} requests a minute"
  ) { (name: String, requests: String) =>
    before = instances(name)
    apply(name, stated(name).map(_.copy(rateLimit = perMinute(requests))))
  }
  When("a member applies a descriptor of {string} that states no protection") { (name: String) =>
    apply(name, None)
  }
  When(
    "a member applies a descriptor of {string} with a path rule for {string} whose admitted ranges are {string}"
  )((name: String, path: String, to: String) => apply(name, rules(closed(path, to))))
  When("a member unexposes {string}") { (name: String) =>
    ok(cli("services", "unexpose", name, "-p", Project)): Unit
  }
  When("a member exposes {string}")((name: String) => exposed(name))
  When("a member reads the service {string}") { (name: String) =>
    shownBy = name
    shown = protection(name)
  }

  /**
   * A service is asked for its root, without stopping, from before it is exposed until what it
   * states holds: the moment a closed path would be open, if there were one, is in there.
   */
  private def exposed(name: String): Unit =
    // Nothing is refused for a spent allowance here, which would look like a path that is closed.
    if stated.get(name).flatten.exists(_.rules.nonEmpty) then setGatewayLimit(Roomy)
    val outside = client("198.51.100.7")
    // Its instance may have answered an earlier scenario: what it prints from here is this one's.
    logged = printed(name)
    clients.hammer(outside, host(name), "/")
    ok(cli("services", "expose", name, "-p", Project)): Unit
    holding(name)

  // ── requests ──────────────────────────────────────────────────────────────

  Given("the client address {string} is over the limit at {string}") {
    (from: String, name: String) =>
      val sent = clients.replies(client(from), host(name), "/", gatewayLimit + 1)
      assert(overLimit(sent.last), sent.toString)
  }
  Given("the client address {string} has sent a request to {string} within the minute") {
    (from: String, path: String) =>
      assert(clients.replies(client(from), host("cart"), path).forall(_.served))
  }
  When("the client address {string} sends {string} requests to the hostname of {string} at once") {
    (from: String, times: String, name: String) => send(from, host(name), "/", times.toInt)
  }
  When("the client address {string} sends {string} requests to {string} at once") {
    (from: String, times: String, hostname: String) => send(from, hostname, "/", times.toInt)
  }
  When("the client address {string} sends a request to the hostname of {string}") {
    (from: String, name: String) => send(from, host(name), "/", 1)
  }
  When("the client address {string} sends a request to {string}") { (from: String, path: String) =>
    send(from, host("cart"), path, 1)
  }
  When("the client address {string} sends a request to {string} of {string}") {
    (from: String, path: String, name: String) => send(from, host(name), path, 1)
  }
  When("the client address {string} sends a request with no token to {string} of {string}") {
    (from: String, path: String, name: String) => send(from, host(name), path, 1)
  }
  When("the client address {string} sends a request to {string} at {string}") {
    (from: String, path: String, hostname: String) => send(from, hostname, path, 1)
  }
  When("the client address {string} sends {string} requests under {string} at once") {
    (from: String, times: String, path: String) => send(from, host("cart"), s"$path/a", times.toInt)
  }
  When(
    "the client address {string} sends {string} requests under {string} and {string} requests under {string} at once"
  ) { (from: String, times: String, path: String, more: String, other: String) =>
    send(from, host("cart"), path, times.toInt)
    send(from, host("cart"), other, more.toInt)
  }
  When(
    "the client address {string} sends {string} requests with the method {string} and {string} with the method {string} under {string} at once"
  ) { (from: String, times: String, method: String, more: String, other: String, path: String) =>
    send(from, host("cart"), path, times.toInt, method)
    send(from, host("cart"), path, more.toInt, other)
  }
  When("a minute has passed")(() => Thread.sleep(61000))

  /** From inside the caller's own pod, as its process calls another service: never the gateway. */
  private def callsFrom(caller: String, path: String, times: Int): Vector[String] =
    val pod = podOf(caller).head.getMetadata.getName
    val one = s"curl -s 'http://127.0.0.1:8080/call?path=$path'"
    kubectl(
      "-n",
      Namespace,
      "exec",
      pod,
      "-c",
      s"$caller-app",
      "--",
      "sh",
      "-c",
      s"for i in $$(seq $times); do $one; echo; done"
    ).linesIterator.filter(_.nonEmpty).toVector

  When("{string} calls {string} {string} times at once") {
    (caller: String, name: String, times: String) =>
      called = callsFrom(caller, s"/$name/", times.toInt)
  }
  When("{string} calls a route under {string} of {string}") {
    (caller: String, path: String, name: String) =>
      logged = printed(name)
      called = callsFrom(caller, s"/$name$path/accounts", 1)
  }
  Then("every call is answered by {string}") { (_: String) =>
    assertEquals(called.size, 8)
    assert(called.forall(_.contains("\"status\":200")), called.toString)
  }
  Then("the call is answered by {string}") { (name: String) =>
    // The process has no such page and says so itself, which is an answer of its own.
    assertEquals(called.size, 1)
    assert(called.head.contains("\"status\":404") && called.head.contains("not found"), called.head)
    assertEquals(printed(name).drop(logged.size).size, 1)
  }

  // ── what came back ────────────────────────────────────────────────────────

  Then("{string} of the requests are answered by {string}") { (times: String, _: String) =>
    assertEquals(answered.size, times.toInt, replies.toString)
  }
  Then("{string} of the requests are refused as over the limit") { (times: String) =>
    assertEquals(replies.count(r => overLimit(r._3)), times.toInt, replies.toString)
  }
  Then("the request is refused as over the limit") { () =>
    assert(overLimit(replies.last._3), replies.toString)
  }
  Then("the third request is refused as over the limit") { () =>
    assertEquals(replies.map(_._3.served), Vector(true, true, false), replies.toString)
    assert(overLimit(replies(2)._3), replies.toString)
  }
  Then("the third request under {string} is refused as over the limit") { (path: String) =>
    val under = replies.filter(_._1 == path).map(_._3)
    assertEquals(under.map(_.served), Vector(true, true, false), replies.toString)
    assert(overLimit(under(2)), replies.toString)
  }
  Then("the third request with the method {string} is refused as over the limit") {
    (method: String) =>
      val of = replies.filter(_._2 == method).map(_._3)
      assertEquals(of.map(_.served), Vector(true, true, false), replies.toString)
      assert(overLimit(of(2)), replies.toString)
  }
  Then("every request with the method {string} is answered by {string}") {
    (method: String, _: String) =>
      val of = replies.filter(_._2 == method)
      assert(of.nonEmpty && of.forall(_._3.served), replies.toString)
  }
  Then("every other request is answered by {string}") { (_: String) =>
    assertEquals(answered.size, replies.size - 1, replies.toString)
  }
  Then("every request is answered by {string}") { (_: String) =>
    assert(replies.nonEmpty && replies.forall(_._3.served), replies.toString)
  }
  Then("the request is answered by {string}") { (_: String) =>
    assert(replies.last._3.served, replies.toString)
  }
  Then(
    "a request from the client address {string} to the hostname of {string} is answered by {string}"
  ) { (from: String, name: String, _: String) =>
    assert(clients.replies(client(from), host(name), "/").forall(_.served))
  }
  Then("the request is refused as not admitted") { () =>
    assert(notAdmitted(replies.last._3), replies.toString)
  }
  Then("the request is refused by {string} as it is without the path rule") { (_: String) =>
    assertEquals(replies.last._3, Reply(401, served = true))
  }
  Then("no handler runs") { () =>
    Thread.sleep(1000)
    assertEquals(printed("cart"), logged)
  }
  Then("the request reaches no instance of {string}") { (name: String) =>
    Thread.sleep(1000)
    assert(!replies.last._3.served, replies.toString)
    assertEquals(printed(name), logged)
  }
  Then("no handler of a route under {string} runs") { (path: String) =>
    Thread.sleep(1000)
    val reached = printed("cart").drop(logged.size)
    assert(!reached.exists(_.split(' ').last.startsWith(path)), reached.toString)
  }
  Then("the refusal says when the client address may try again") { () =>
    val said = clients.show(client("198.51.100.7"), host("cart"), "/").toLowerCase
    assert(said.contains("x-ratelimit-reset: "), said)
  }

  /**
   * Each probe is an address of its own, so a probe never meets what the one before it spent. A
   * service exposed again answers 503 for some seconds, until the gateway has its route's backend
   * TLS policy: the limit counts those requests too, and they say nothing of it.
   */
  private def probe(nth: Int, name: String): Vector[Reply] =
    var sent = Vector.empty[Reply]
    waitUntil(60.seconds, s"$name is reached; last: $sent") {
      sent = clients.replies(newClient(), host(name), "/", nth)
      sent.size == nth && !sent.exists(_.status == 503)
    }
    sent

  private def refusedAt(nth: Int, name: String): Boolean =
    val sent = probe(nth, name)
    sent.init.forall(_.served) && overLimit(sent.last)

  for (word, nth) <- Vector("third" -> 3, "sixth" -> 6) do
    Then(
      s"within {string} seconds the $word request sent at once from the client address {string} to the hostname of {string} is refused as over the limit"
    ) { (seconds: String, _: String, name: String) =>
      waitUntil(seconds.toInt.seconds, s"the new limit of $name holds; ${diagnosis(name)}") {
        refusedAt(nth, name)
      }
    }
  Then(
    "the third request sent at once from the client address {string} to the hostname of {string} is refused as over the limit"
  ) { (from: String, name: String) =>
    clients.stopHammering(client(from))
    val sent = probe(3, name)
    assertEquals(sent.map(_.served), Vector(true, true, false), sent.toString)
    assert(overLimit(sent.last), sent.toString)
  }

  Then("no instance of {string} is restarted") { (name: String) =>
    assertEquals(instances(name), before)
  }
  Then("the gateway holds nothing for {string}") { (name: String) =>
    waitUntil(60.seconds, s"nothing is left of $name; ${diagnosis(name)}") {
      kubectl(
        "-n",
        Namespace,
        "get",
        "securitypolicy,backendtrafficpolicy,httproute",
        "-l",
        s"ankka.cloud/service=$name",
        "-o",
        "name"
      ).isBlank
    }
  }

  Then(
    "no request from the client address {string} to the hostname of {string} is ever answered by {string}"
  ) { (from: String, name: String, _: String) =>
    Thread.sleep(3000)
    val outside = client(from)
    clients.stopHammering(outside)
    val seen = clients.hammered(outside)
    assert(!seen.exists(_.served), s"answered ${seen.count(_.served)} times of ${seen.size}")
    // The loop asked while there was nothing, while the service was held, and once it was closed.
    assert(seen.exists(_.status == 403), seen.map(_.status).distinct.toString)
    assert(seen.size > 20, seen.size.toString)
    assertEquals(printed(name).drop(logged.size), Vector.empty, "the instance saw a request")
    // And it is the range that keeps it out: an address inside it is answered.
    assert(clients.replies(client("203.0.113.9"), host(name), "/").forall(_.served))
  }

  // ── a connection that says nothing ────────────────────────────────────────

  private var silent: java.net.Socket = null

  Given("a connection from the internet to the gateway that has sent no complete request") { () =>
    silent = new java.net.Socket("127.0.0.1", k3s.getMappedPort(GatewayStack.HttpNodePort))
    silent.getOutputStream.write(s"GET / HTTP/1.1\r\nHost: ${host("cart")}\r\n".getBytes)
    silent.getOutputStream.flush()
  }
  When("the gateway's wait for a request has passed")(() => Thread.sleep(11000))
  // Not the one above: the wait for a request's headers begins at its first byte, and a connection
  // that sends none would be held for an hour.
  Given("a connection from the internet to the gateway that has sent nothing") { () =>
    silent = new java.net.Socket("127.0.0.1", k3s.getMappedPort(GatewayStack.HttpNodePort))
  }
  When("the gateway's wait for a connection with no request has passed")(() => Thread.sleep(61000))
  Then("the gateway closes the connection") { () =>
    silent.setSoTimeout(10000)
    try while silent.getInputStream.read() != -1 do ()
    finally silent.close()
  }

  // ── what a member is shown ────────────────────────────────────────────────

  Then("the member is shown the request limit of {string} requests a minute") { (n: String) =>
    assertEquals((shown.rateLimit, shown.default), (perMinute(n), false))
  }
  Then(
    "the member is shown the request limit of {string} requests a minute, as the installation's default"
  ) { (n: String) =>
    assertEquals((shown.rateLimit, shown.default), (perMinute(n), true))
    assertEquals(shown.state, EdgeStatus.Holding)
  }
  Then("the member is shown the path rule for {string} and its admitted ranges") { (path: String) =>
    assertEquals(shown.rules, Vector(closed(path, "203.0.113.0/24")))
  }
  Then("the member is shown that the protection holds") { () =>
    assertEquals(shown.state, EdgeStatus.Holding)
    val said = ok(cli("services", "get", shownBy, "-p", Project)).out
    assert(
      said.linesIterator.exists(l => l.startsWith("protection") && l.contains("holding")),
      said
    )
  }
  Then("the member is shown that it holds once {string} is exposed") { (_: String) =>
    assertEquals(shown.state, EdgeStatus.NotExposed)
    assert(shown.reason.exists(_.contains("once the service is exposed")), shown.toString)
  }

  Given("the gateway has refused the protection of {string}") { (name: String) =>
    // Something in the policy the gateway cannot honour, put there as no writer of ours would: the
    // operator applies its own fields and leaves this one.
    kubectl(
      "-n",
      Namespace,
      "patch",
      "securitypolicy",
      s"$name-edge",
      "--type",
      "merge",
      "-p",
      """{"spec":{"basicAuth":{"users":{"name":"missing"}}}}"""
    ): Unit
    waitUntil(60.seconds, s"the refusal is reported; ${diagnosis(name)}") {
      protection(name).state == EdgeStatus.Rejected
    }
  }
  Then("the member is shown that the protection does not hold") { () =>
    assertEquals(shown.state, EdgeStatus.Rejected)
  }
  Then("the member is shown the gateway's reason") { () =>
    assert(shown.reason.exists(_.contains("missing")), shown.toString)
  }

  /** Stops or starts the gateway's controller; its proxies go on with what they were given. */
  private def controller(running: Boolean): Unit =
    val replicas = if running then 1 else 0
    k8s
      .apps()
      .deployments()
      .inNamespace("envoy-gateway-system")
      .withName("envoy-gateway")
      .scale(replicas): Unit
    waitUntil(120.seconds, s"the gateway's controller has $replicas instances") {
      val d =
        k8s.apps().deployments().inNamespace("envoy-gateway-system").withName("envoy-gateway").get()
      Option(d.getStatus.getReadyReplicas).fold(0)(_.intValue) == replicas &&
      Option(d.getStatus.getReplicas).fold(0)(_.intValue) == replicas
    }
    controllerStopped = !running

  Given("the gateway has not yet accepted anything new for {string}") { (_: String) =>
    controller(running = false)
  }
  Then(
    "a member who reads the service {string} is shown that the protection is waiting for the gateway"
  ) { (name: String) =>
    // Long enough for the operator to have written the rule and read what is said of it.
    waitUntil(60.seconds, "the operator has reported on it") {
      PkiStack.jsonPath(k3s, "-n", Namespace, "ankkaservice", name, "{.status.edge}") == "pending"
    }
    shownBy = name
    for _ <- 1 to 5 do
      shown = protection(name)
      assertEquals(shown.state, EdgeStatus.Pending)
      Thread.sleep(1000)
  }
  Then("the member is not shown that the protection holds") { () =>
    assertNotEquals(shown.state, EdgeStatus.Holding)
    controller(running = true)
    holding(shownBy)
  }

  // ── what no scenario says ─────────────────────────────────────────────────

  test("a service first exposed while the gateway's controller is away is closed when it returns") {
    setGatewayLimit(Roomy)
    deployed("late", exposed = false)
    apply("late", rules(closed("/", "203.0.113.0/24")))
    controller(running = false)
    val outside = client("198.51.100.7")
    clients.hammer(outside, host("late"), "/")
    ok(cli("services", "expose", "late", "-p", Project)): Unit
    waitUntil(60.seconds, "the route is written, and held") {
      PkiStack.jsonPath(k3s, "-n", Namespace, "httproute", "late", "{.metadata.name}") == "late"
    }
    assertEquals(
      PkiStack.jsonPath(k3s, "-n", Namespace, "httproute", "late", "{.spec.rules[*].backendRefs}"),
      ""
    )
    assertEquals(protection("late").state, EdgeStatus.Pending)
    controller(running = true)
    holding("late")
    Thread.sleep(3000)
    clients.stopHammering(outside)
    val seen = clients.hammered(outside)
    assert(!seen.exists(_.served), s"answered ${seen.count(_.served)} times of ${seen.size}")
    assert(seen.exists(_.status == 403), seen.map(_.status).distinct.toString)
    assert(clients.replies(client("203.0.113.9"), host("late"), "/").forall(_.served))
  }
