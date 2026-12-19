package ankka.operator

import ankka.crd.{
  AnkkaSerialization,
  AnkkaService,
  AnkkaServiceSpec,
  EdgeResource,
  EdgeRuleResource,
  LimitResource
}
import io.fabric8.kubernetes.client.{
  Config,
  ConfigBuilder,
  KubernetesClient,
  KubernetesClientBuilder
}
import org.testcontainers.images.builder.Transferable
import org.testcontainers.k3s.K3sContainer
import org.testcontainers.utility.DockerImageName

import java.nio.charset.StandardCharsets
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * The operator's hands on the gateway's policies, on a real API server, under the role it ships
 * with and nothing more (feature 070). What the gateway then does with them is the control plane's
 * suites' to show.
 */
final class EdgeReconcilerClusterSuite extends munit.FunSuite:

  override val munitTimeout: FiniteDuration = 15.minutes
  override def munitIgnore: Boolean         = sys.props.get("ankka.cluster.tests").contains("off")

  private val Namespace = "ankka-checkout"

  private var k3s: K3sContainer          = null
  private var admin: KubernetesClient    = null
  private var operator: KubernetesClient = null

  private val settings = Settings.default.copy(
    baseDomain = Some("example.test"),
    resyncInterval = 5.seconds,
    edge = EdgeAddresses(
      trusted = Vector("203.0.113.0/24"),
      own = Vector("192.0.2.10/32"),
      denied = Vector("198.51.100.0/24")
    )
  )

  override def beforeAll(): Unit =
    if !munitIgnore then
      k3s = new K3sContainer(DockerImageName.parse("rancher/k3s:v1.35.1-k3s1"))
      k3s.start()
      admin = new KubernetesClientBuilder()
        .withConfig(Config.fromKubeconfig(k3s.getKubeConfigYaml))
        .withKubernetesSerialization(AnkkaSerialization())
        .build()
      PkiStack.kubectl(
        k3s,
        "apply",
        "--server-side",
        "--force-conflicts",
        "-f",
        GatewayStack.EnvoyGateway
      ): Unit
      admin
        .load(getClass.getResourceAsStream("/ankka/crd/ankkaservice.yaml"))
        .serverSideApply(): Unit
      admin
        .load(getClass.getResourceAsStream("/ankka/install/operator.yaml"))
        .items()
        .asScala
        .filter(o =>
          Set("Namespace", "ServiceAccount", "ClusterRole", "ClusterRoleBinding")
            .contains(o.getKind)
        )
        .foreach(o => admin.resource(o).serverSideApply(): Unit)
      apply(s"""apiVersion: v1
               |kind: Namespace
               |metadata: { name: $Namespace, labels: { app.kubernetes.io/managed-by: ankka } }
               |""".stripMargin)
      val token = k3s.execInContainer(
        "kubectl",
        "create",
        "token",
        "ankka-operator",
        "-n",
        "ankka-operator",
        "--duration=30m"
      )
      assertEquals(token.getExitCode, 0, token.getStderr)
      operator = new KubernetesClientBuilder()
        .withConfig(
          new ConfigBuilder()
            .withMasterUrl(admin.getConfiguration.getMasterUrl)
            .withTrustCerts(true)
            .withOauthToken(token.getStdout.trim)
            .build()
        )
        .withKubernetesSerialization(AnkkaSerialization())
        .build()

  override def afterAll(): Unit =
    for c <- Vector(operator, admin) if c != null do c.close()
    if k3s != null then k3s.stop()

  private def apply(yaml: String): Unit =
    k3s.copyFileToContainer(
      Transferable.of(yaml.getBytes(StandardCharsets.UTF_8)),
      "/tmp/edge.yaml"
    )
    // As an installer or Flux applies a manifest: under another field manager than the operator's.
    val r = k3s.execInContainer("kubectl", "apply", "--server-side", "-f", "/tmp/edge.yaml")
    assertEquals(r.getExitCode, 0, r.getStderr)

  private def shipped(name: String, label: String, action: String): String =
    s"""apiVersion: gateway.envoyproxy.io/v1alpha1
       |kind: SecurityPolicy
       |metadata: { name: $name, namespace: $Namespace$label }
       |spec:
       |  targetRefs: [{ group: gateway.networking.k8s.io, kind: HTTPRoute, name: $name }]
       |  authorization: { defaultAction: $action }
       |""".stripMargin

  private def field(kind: String, name: String, path: String): String =
    PkiStack.jsonPath(k3s, "-n", Namespace, kind, name, path)

  private def eventually(what: String)(check: => Boolean): Unit =
    val deadline = System.nanoTime() + 60.seconds.toNanos
    while !check && System.nanoTime() < deadline do Thread.sleep(500)
    assert(check, what)

  test(
    "a shipped policy gains the installation's ranges, and keeps them when it is applied again"
  ) {
    val executor   = new Fabric8Executor(operator)
    val reconciler = new EdgeReconciler(operator, settings, executor, _ => ())
    try
      reconciler.start()
      val closed = shipped("closed", ", labels: { ankka.cloud/edge-admits: trusted }", "Deny")
      apply(closed)
      apply(shipped("open", ", labels: { ankka.cloud/edge-admits: all }", "Allow"))
      apply(shipped("other", "", "Deny"))
      apply(shipped("odd", ", labels: { ankka.cloud/edge-admits: trused }", "Deny"))
      val actions = "{.spec.authorization.rules[*].action}"
      val ranges  = "{.spec.authorization.rules[*].principal.clientCIDRs[*]}"
      eventually("the closed one admits") {
        field("securitypolicy", "closed", actions) == "Deny Allow"
      }
      assertEquals(
        field("securitypolicy", "closed", ranges),
        "198.51.100.0/24 203.0.113.0/24 192.0.2.10/32"
      )
      eventually("the open one denies")(field("securitypolicy", "open", actions) == "Deny")
      apply(closed)
      assertEquals(field("securitypolicy", "closed", actions), "Deny Allow")
      assertEquals(
        field("securitypolicy", "closed", "{.spec.authorization.defaultAction}"),
        "Deny",
        "what the component states stays its own"
      )
      // Two resyncs later, what asked for nothing and what asked for something unknown have none.
      Thread.sleep(11000)
      for name <- Vector("other", "odd") do
        assertEquals(field("securitypolicy", name, actions), "", name)
      assertEquals(reconciler.problems, Vector.empty)
    finally reconciler.close()
  }

  test("a service's protection is written, read back and taken away under the operator's role") {
    val executor = new Fabric8Executor(operator)
    val spec     = AnkkaServiceSpec(
      projectId = "checkout",
      serviceName = "shop",
      image = "shop:1",
      port = Some(9000),
      exposed = true,
      paused = true,
      edge = Some(
        EdgeResource(
          Some(LimitResource(300, "minute")),
          List(
            EdgeRuleResource("/login", List("POST"), Some(LimitResource(10, "minute"))),
            EdgeRuleResource("/admin", allowFrom = List("203.0.113.0/24"))
          )
        )
      )
    )
    val services = admin.resources(classOf[AnkkaService]).inNamespace(Namespace)
    services
      .resource(AnkkaService(Namespace, "shop", spec))
      .fieldManager("ankka-test")
      .serverSideApply(): Unit
    val owner = services.withName("shop").get()
    assertEquals(owner.getSpec.edge, spec.edge, "the schema keeps every field")

    def pass(of: AnkkaServiceSpec): Vector[Action] =
      owner.setSpec(of)
      Rendering
        .render(
          owner,
          settings,
          ProvisioningPlan.Supplied,
          edgeView = executor.observeEdge(Namespace, "shop")
        )
        .fold(p => fail(p.mkString("; ")), identity)
        .filter {
          case _: Action.EnsureHttpRoute | _: Action.EnsureEdgePolicy | _: Action.PruneEdgeRoutes |
              _: Action.PruneEdgePolicies | _: Action.RemoveHttpRoute =>
            true
          case _ => false
        }

    def names(kind: String) =
      PkiStack
        .kubectl(k3s, "-n", Namespace, "get", kind, "-l", "ankka.cloud/service=shop", "-o", "name")
        .linesIterator
        .map(_.split("/").last)
        .toSet

    pass(spec).foreach(executor.execute)
    val ruled = Names.edgeRoute("shop", Names.edgeRuleId("/login", Vector("POST")))
    assertEquals(names("securitypolicy"), Set("shop-edge"))
    assertEquals(names("backendtrafficpolicy"), Set("shop", ruled))
    assertEquals(names("httproute"), Set("shop", ruled))

    val view = executor.observeEdge(Namespace, "shop")
    assertEquals(view.serving, false, "held: no gateway here has accepted anything")
    assertEquals(
      view.policies.keySet,
      Set(
        PolicyRef("SecurityPolicy", "shop-edge"),
        PolicyRef("BackendTrafficPolicy", "shop"),
        PolicyRef("BackendTrafficPolicy", ruled)
      )
    )
    assertEquals(view.routes.keySet, Set(ruled), "the service's own route is not a path rule's")
    assert(view.policies.values.forall(_.generation >= 1), view.toString)

    // Written again, nothing changes: no new generation, so nothing for the gateway to read again.
    pass(spec).foreach(executor.execute)
    assertEquals(executor.observeEdge(Namespace, "shop"), view)

    pass(spec.copy(edge = None)).foreach(executor.execute)
    assertEquals(names("securitypolicy") ++ names("backendtrafficpolicy"), Set.empty[String])
    assertEquals(names("httproute"), Set("shop"))

    pass(spec).foreach(executor.execute)
    pass(spec.copy(exposed = false)).foreach(executor.execute)
    assertEquals(
      names("securitypolicy") ++ names("backendtrafficpolicy") ++ names("httproute"),
      Set.empty[String]
    )
  }

  test("a service is looked at again when its policy changes or is taken away by hand") {
    val woken      = java.util.concurrent.ConcurrentLinkedQueue[ServiceRef]()
    val executor   = new Fabric8Executor(operator)
    val reconciler = new EdgeReconciler(
      operator,
      settings.copy(resyncInterval = 10.minutes),
      executor,
      ref => woken.add(ref): Unit
    )
    val cart = ServiceRef(Namespace, "cart")
    try
      reconciler.start()
      apply(
        shipped(
          "cart-edge",
          ", labels: { ankka.cloud/edge: cart, ankka.cloud/service: cart, app.kubernetes.io/managed-by: ankka }",
          "Allow"
        )
      )
      eventually("the service is woken by its policy")(woken.contains(cart))
      woken.clear()
      PkiStack.kubectl(k3s, "-n", Namespace, "delete", "securitypolicy", "cart-edge"): Unit
      eventually("and by its going")(woken.contains(cart))
    finally reconciler.close()
  }

  test("a policy of another owner's is never taken away") {
    val executor = new Fabric8Executor(operator)
    apply(shipped("theirs", ", labels: { ankka.cloud/edge: shop }", "Allow"))
    executor.execute(Action.PruneEdgePolicies(Namespace, "shop", "some-other-uid", Set.empty))
    assertEquals(field("securitypolicy", "theirs", "{.metadata.name}"), "theirs")
  }
