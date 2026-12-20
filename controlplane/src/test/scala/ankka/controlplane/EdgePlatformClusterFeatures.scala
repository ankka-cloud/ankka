package ankka.controlplane

import ankka.controlplane.EdgeClients.waitUntil
import ankka.crd.AnkkaSerialization
import ankka.operator.{
  EdgeAddresses,
  EdgeReconciler,
  Fabric8Executor,
  GatewayStack,
  KeycloakStack,
  PkiStack,
  Settings as OperatorSettings
}
import ankka.testkit.{GherkinSuite, LogCapturing}
import io.fabric8.kubernetes.client.{Config, KubernetesClient, KubernetesClientBuilder}
import org.testcontainers.k3s.K3sContainer
import org.testcontainers.utility.DockerImageName

import java.nio.file.{Files, Path}
import scala.concurrent.duration.*

/**
 * `features/edge-protection/platform-hostnames.feature` on k3s (feature 070): the manifests the
 * platform's components ship, the pinned gateway, the real Keycloak behind its three routes, and
 * the part of the operator that fills in the installation's address ranges.
 *
 * The control plane and the telemetry store are stood in for by a process that says it answered:
 * what is asked of them is whether a request reached them. An address is a pod's (`EdgeClients`).
 */
class EdgePlatformClusterFeatures
    extends GherkinSuite("../features/edge-protection/platform-hostnames.feature")
    with LogCapturing:

  override val munitTimeout: FiniteDuration = 10.minutes
  override def munitIgnore: Boolean         = sys.props.get("ankka.cluster.tests").contains("off")

  override protected def ranElsewhere: Map[String, String] = Map(
    "a member outside the trusted ranges signs in through the console" ->
      "ControlPlaneClusterSuite, whose closed paths answer nobody at all",
    "a local platform trusts the developer's machine" -> "RemoteOverlaySuite",
    "a cluster without an issuer has no sign-in host and nothing left over for one" ->
      "RemoteOverlaySuite"
  )

  private val BaseDomain = "edge.example.test"
  private val Auth       = s"auth.$BaseDomain"
  private val Api        = s"api.$BaseDomain"
  private val Grafana    = s"grafana.$BaseDomain"
  private val Trusted    = "trusted"
  private val Own        = "own"
  private val User       = "ada"
  private val Password   = "ada-password"

  private var k3s: K3sContainer          = null
  private var k8s: KubernetesClient      = null
  private var clients: EdgeClients       = null
  private var reconciler: EdgeReconciler = null
  private var addresses: EdgeAddresses   = EdgeAddresses.none
  private var outsiders                  = 0
  private var outside                    = ""

  override def beforeAll(): Unit =
    if !munitIgnore then
      k3s = new K3sContainer(DockerImageName.parse("rancher/k3s:v1.35.1-k3s1"))
      k3s.withExposedPorts(6443, GatewayStack.HttpsNodePort, GatewayStack.HttpNodePort)
      k3s.start()
      k8s = new KubernetesClientBuilder()
        .withConfig(Config.fromKubeconfig(k3s.getKubeConfigYaml))
        .withKubernetesSerialization(AnkkaSerialization())
        .build()
      PkiStack.kubectl(
        k3s,
        "apply",
        "--server-side",
        "-f",
        "https://raw.githubusercontent.com/cloudnative-pg/cloudnative-pg/release-1.30/releases/cnpg-1.30.0.yaml"
      ): Unit
      PkiStack.kubectl(
        k3s,
        "-n",
        "cnpg-system",
        "rollout",
        "status",
        "deployment/cnpg-controller-manager",
        "--timeout=180s"
      ): Unit
      GatewayStack.install(k3s, k8s, PkiStack.repoRoot, BaseDomain)
      // 443: every client here is inside the cluster, where the gateway's own port is the one used.
      KeycloakStack.install(k3s, k8s, PkiStack.repoRoot, BaseDomain, 443)
      KeycloakStack.createUser(k3s, User, Password, platformAdmin = false)
      clients = EdgeClients(k3s, Vector(Trusted, Own))
      clients.start()
      standIn("ankka-controlplane", "ankka-controlplane", 9000, "controlplane", "token-limit.yaml")
      standIn("ankka-telemetry", "lgtm", 3000, "telemetry-store", "closed.yaml")
      fill(
        EdgeAddresses(
          trusted = Vector(s"${clients.address(Trusted)}/32"),
          own = Vector(s"${clients.address(Own)}/32"),
          denied = Vector.empty
        )
      )

  override def afterAll(): Unit =
    if reconciler != null then reconciler.close()
    if k8s != null then k8s.close()
    if k3s != null then k3s.stop()

  /** The component's own route and policy, in front of a process that marks what it answers. */
  private def standIn(
      namespace: String,
      service: String,
      port: Int,
      component: String,
      policy: String
  ): Unit =
    val dir: Path = PkiStack.repoRoot.resolve(s"kustomization/components/$component")
    clients.apply(
      s"""apiVersion: v1
         |kind: Namespace
         |metadata: { name: $namespace, labels: { app.kubernetes.io/managed-by: ankka } }
         |---
         |apiVersion: v1
         |kind: ConfigMap
         |metadata: { name: stand-in, namespace: $namespace }
         |data:
         |  default.conf: |
         |    server { listen 8080; location / { add_header X-Instance $service always; return 200 "ok"; } }
         |---
         |apiVersion: apps/v1
         |kind: Deployment
         |metadata: { name: $service, namespace: $namespace }
         |spec:
         |  selector: { matchLabels: { app: $service } }
         |  template:
         |    metadata: { labels: { app: $service } }
         |    spec:
         |      containers:
         |        - name: stand-in
         |          image: nginx:1.29-alpine
         |          volumeMounts: [{ name: conf, mountPath: /etc/nginx/conf.d }]
         |      volumes: [{ name: conf, configMap: { name: stand-in } }]
         |---
         |apiVersion: v1
         |kind: Service
         |metadata: { name: $service, namespace: $namespace }
         |spec: { selector: { app: $service }, ports: [{ port: $port, targetPort: 8080 }] }
         |---
         |""".stripMargin +
        Vector("httproute.yaml", policy)
          .map(f => Files.readString(dir.resolve(f)).replace("BASE_DOMAIN", BaseDomain))
          .mkString("\n---\n")
    )
    PkiStack.kubectl(
      k3s,
      "-n",
      namespace,
      "rollout",
      "status",
      s"deployment/$service",
      "--timeout=180s"
    ): Unit

  /** The operator's part in it, started with these addresses as its settings give them. */
  private def fill(with_ : EdgeAddresses): Unit =
    if reconciler != null then reconciler.close()
    addresses = with_
    reconciler = new EdgeReconciler(
      k8s,
      OperatorSettings.default.copy(resyncInterval = 2.seconds, edge = with_),
      new Fabric8Executor(k8s),
      _ => ()
    )
    reconciler.start()
    val wanted = (with_.trusted ++ with_.own).mkString(" ")
    for (ns, policy) <- Vector(
        "ankka-auth"      -> "ankka-keycloak-closed",
        "ankka-telemetry" -> "grafana"
      )
    do
      waitUntil(60.seconds, s"$policy admits '$wanted'") {
        PkiStack.jsonPath(
          k3s,
          "-n",
          ns,
          "securitypolicy",
          policy,
          "{.spec.authorization.rules[*].principal.clientCIDRs[*]}"
        ) == wanted
      }
    Thread.sleep(4000)

  override def beforeEach(context: BeforeEach): Unit =
    if !munitIgnore then
      // An address that has spent nothing, for each scenario.
      outsiders += 1
      outside = s"outside-$outsiders"
      EdgeClients(k3s, Vector(outside)).start()

  private def client(address: String): String = address match
    case "203.0.113.9" => Trusted
    case "192.0.2.10"  => Own
    case _             => outside

  // ── what is asked for ─────────────────────────────────────────────────────

  private val Keys = "/protocol/openid-connect/certs"

  private val asked = Map(
    "the installation's issuer's keys" -> s"/realms/ankka$Keys",
    "the issuer's administration"      -> "/admin/master/console/",
    "another issuer"                   -> s"/realms/master$Keys",
    "a path the issuer does not serve" -> "/nothing/here",
    "the path \"/\""                   -> "/"
  )

  /** Every row of the outline, by its words. */
  private val written = Map(
    "with a parameter after its first element"             -> "/admin;x=1/master/console/",
    "with a parameter after its name"                      -> s"/realms/master;x=1$Keys",
    "as a public path, a parameter and a climbing element" -> s"/realms/ankka;x=1/../master$Keys",
    "as a public path and a climbing element with a parameter" -> s"/realms/ankka/..;/master$Keys",
    "as a public path and a climbing element"                  -> s"/realms/ankka/../master$Keys",
    "as a public path and an encoded climbing element" -> s"/realms/ankka/%2e%2e/master$Keys",
    "as a public path and a climbing element with encoded slashes" -> s"/realms/ankka/..%2fmaster$Keys",
    "with a doubled slash before its name"                  -> s"/realms//master$Keys",
    "with a doubled slash before it"                        -> "//admin/master/console/",
    "whose name begins with the name of the installation's" -> s"/realms/ankkax$Keys",
    "as what the issuer's pages load and a climbing element" -> "/resources/../admin/master/console/"
  )

  /** With the outline's, the published set SC-001 asks for. */
  private val more = Vector(
    s"/./realms/master$Keys",
    s"/realms/ankka/..;a=b/master$Keys",
    s"/realms/ankka/%2e%2e%2fmaster$Keys",
    s"/realms/ankka%2f..%2fmaster$Keys",
    s"/realms/ankka/..%3b/master$Keys",
    s"/realms/ankka/%252e%252e/master$Keys",
    s"/%72ealms/master$Keys",
    "/%61dmin/master/console/",
    "/resources/%2e%2e/admin/master/console/",
    "/resources/..;/admin/master/console/",
    "/resources/..%2fadmin/master/console/",
    "/realms/ankka/../../admin/master/console/",
    "/admin/ankka/console/",
    "/metrics",
    "/health"
  )

  private var last: String          = ""
  private var statuses: Vector[Int] = Vector.empty
  private var seconds: Long         = 0

  private def statusOf(answer: String): Int =
    answer.linesIterator
      .filter(_.startsWith("HTTP/"))
      .toVector
      .lastOption
      .flatMap(_.split(' ').lift(1))
      .flatMap(_.toIntOption)
      .getOrElse(0)

  /** The gateway's own words for a request it does not admit; Keycloak has none like them. */
  private def refused(answer: String): Boolean =
    statusOf(answer) == 403 && answer.contains("RBAC: access denied")

  Given("an installation whose trusted ranges are {string} and whose own addresses are {string}") {
    (_: String, _: String) =>
      if addresses.trusted.isEmpty then
        fill(addresses.copy(trusted = Vector(s"${clients.address(Trusted)}/32")))
  }
  Given("an installation that states no trusted ranges") { () =>
    fill(addresses.copy(trusted = Vector.empty))
  }
  Given("the installation has a telemetry store")(() => ())

  for (what, path) <- asked do
    val words = what.replace("\"/\"", "{string}")
    if what == words then
      When(s"the client address {string} asks the sign-in host for $words") { (from: String) =>
        last = clients.show(client(from), Auth, path)
      }
    else
      When(s"the client address {string} asks the sign-in host for $words") {
        (from: String, _: String) => last = clients.show(client(from), Auth, path)
      }

  for
    (how, path) <- written
    what        <- Vector("the issuer's administration", "another issuer")
  do
    When(s"the client address {string} asks the sign-in host for $what, written $how") {
      (from: String) => last = follow(client(from), path)
    }

  /** The gateway sends an escaped slash to what it says; what matters is where that ends. */
  private def follow(from: String, path: String): String =
    val answer = clients.show(from, Auth, path)
    answer.linesIterator.find(_.startsWith("location: /")) match
      case Some(to) if statusOf(answer) == 307 =>
        clients.show(from, Auth, to.stripPrefix("location: ").trim)
      case _ => answer

  Then("the request is answered by the installation's issuer") { () =>
    assertEquals(statusOf(last), 200, last.take(600))
  }
  Then("the request is refused as not admitted")(() => assert(refused(last), last.take(600)))
  Then("the request does not reach the installation's issuer") { () =>
    assert(refused(last), last.take(600))
  }
  Then("the request is not answered by the installation's issuer as a public path") { () =>
    assertNotServed(last, "")
  }

  /**
   * Refused by the gateway, or a page the issuer says it does not have; never what was asked for.
   */
  private def assertNotServed(answer: String, path: String): Unit =
    assert(
      refused(answer) || Set(400, 404).contains(statusOf(answer)),
      s"$path: ${answer.take(600)}"
    )

  test("no spelling of the published set is served from outside, and each is closed not missing") {
    val all = (written.values.toVector ++ more).distinct
    assert(all.size >= 20, s"${all.size}")
    val answers = all.map(p => p -> follow(outside, p))
    for (path, answer) <- answers do assertNotServed(answer, path)
    // Most never get as far as the issuer: a set in which every one did would prove nothing closed.
    assert(
      answers.count(a => refused(a._2)) >= 15,
      answers.map((p, a) => p -> statusOf(a)).toString
    )
    // And what they are spellings of is there, for an address that is trusted.
    for path <- Vector(s"/realms/master$Keys", "/admin/master/console/") do
      assertEquals(statusOf(clients.show(Trusted, Auth, path)), 200, path)
  }

  // ── posts ─────────────────────────────────────────────────────────────────

  private def posts(from: String, host: String, path: String, each: Int => String, times: Int) =
    // One command, one connection, a body of its own for each.
    val started = System.nanoTime()
    val request = (1 to times)
      .map(i =>
        s"next\nsilent\ninsecure\nresolve = \"$host:443:${clients.gateway}\"\n" +
          s"output = /dev/null\nwrite-out = \"%{http_code}\\n\"\ndata = \"${each(i)}\"\n" +
          s"url = \"https://$host$path\""
      )
      .mkString("\n")
      .stripPrefix("next\n")
    val out = clients.exec(
      from,
      Vector("sh", "-c", s"cat > /tmp/posts <<'END'\n$request\nEND\ncurl -K /tmp/posts")
    )
    seconds = (System.nanoTime() - started).nanos.toSeconds + 1
    statuses = out.linesIterator.flatMap(_.trim.toIntOption).toVector
    assertEquals(statuses.size, times, out.take(400))

  When("the client address {string} makes {string} sign-in attempts at once") {
    (from: String, times: String) =>
      posts(
        client(from),
        Auth,
        "/realms/ankka/protocol/openid-connect/token",
        _ => "grant_type=client_credentials&client_id=nobody&client_secret=wrong",
        times.toInt
      )
  }
  When(
    "the client address {string} asks the token route for {string} machine tokens at once, each with a different client id"
  ) { (from: String, times: String) =>
    posts(
      client(from),
      Api,
      "/oauth/token",
      i => s"grant_type=client_credentials&client_id=acme/m$i&client_secret=wrong",
      times.toInt
    )
  }

  test("the sign-in forms are limited as the token endpoint is, and counted apart from it") {
    // Where a password is posted. No session is behind these posts: the issuer refuses each itself.
    posts(
      outside,
      Auth,
      "/realms/ankka/login-actions/authenticate",
      i => s"username=$User&password=guess$i",
      200
    )
    through("120")
    turnedAway("80")
    posts(
      outside,
      Auth,
      "/realms/ankka/protocol/openid-connect/token",
      _ => "grant_type=client_credentials&client_id=nobody&client_secret=wrong",
      1
    )
    assertNotEquals(statuses, Vector(429), "the token endpoint has an allowance of its own")
  }

  /** The limit at once, and what it gave back, two a second, while the posts were being made. */
  private def through(wanted: String): Unit =
    val reached = statuses.count(_ != 429)
    assert(
      reached >= wanted.toInt && reached <= wanted.toInt + 2 * seconds,
      s"$reached of ${statuses.size} in $seconds s"
    )
  private def turnedAway(wanted: String): Unit =
    val refusals = statuses.count(_ == 429)
    assert(
      refusals <= wanted.toInt && refusals >= wanted.toInt - 2 * seconds && refusals > 0,
      s"$refusals of ${statuses.size} in $seconds s"
    )

  Then("{string} of the sign-in attempts reach the installation's issuer")((n: String) =>
    through(n)
  )
  Then("{string} of the sign-in attempts are refused as over the limit")((n: String) =>
    turnedAway(n)
  )
  Then("{string} of the requests reach the control plane")((n: String) => through(n))
  Then("{string} of the requests are refused as over the limit")((n: String) => turnedAway(n))

  // ── the telemetry store ───────────────────────────────────────────────────

  When("the client address {string} sends a request to the hostname of the telemetry store") {
    (from: String) => last = clients.show(client(from), Grafana, "/")
  }
  Then("the request is answered by the telemetry store") { () =>
    assert(last.toLowerCase.contains("x-instance: lgtm"), last)
  }

  // ── a sign-in ─────────────────────────────────────────────────────────────

  private var member                   = ""
  private var signedIn: Option[String] = None

  Given("a member whose client address is {string}") { (from: String) => member = client(from) }

  /**
   * What `ankka login` and the browser it opens do between them: a code for the device, the page it
   * names, the sign-in form, the consent, and the token the command line waits for. All of it from
   * an address the closed paths refuse, so a step that needed one would fail here.
   */
  When("the member signs in from the command line") { () =>
    val realm = s"https://$Auth/realms/ankka"
    val curl  = s"curl -sk -c /tmp/jar -b /tmp/jar --resolve $Auth:443:${clients.gateway}"
    def sh(script: String): String                = clients.exec(member, Vector("sh", "-c", script))
    def field(json: String, name: String): String =
      s""""$name":"([^"]+)"""".r
        .findFirstMatchIn(json)
        .map(_.group(1))
        .getOrElse(fail(s"no $name in: ${json.take(400)}"))
    def action(page: String): String =
      val to = """action="([^"]+)"""".r
        .findFirstMatchIn(page)
        .map(_.group(1).replace("&amp;", "&"))
        .getOrElse(fail(s"no form in: ${page.take(600)}"))
      if to.startsWith("/") then s"https://$Auth$to" else to

    assert(
      refused(clients.show(member, Auth, "/admin/")),
      "the member is outside the trusted ranges"
    )
    val endpoints = sh(s"$curl $realm/.well-known/openid-configuration")
    assertEquals(field(endpoints, "issuer"), realm)
    val device = sh(
      s"$curl -d client_id=ankka-cli -d 'scope=openid' ${field(endpoints, "device_authorization_endpoint")}"
    )
    val page    = sh(s"$curl -L '${field(device, "verification_uri_complete")}'")
    val consent = sh(
      s"$curl -L --data-urlencode username=$User --data-urlencode password=$Password -d credentialId= '${action(page)}'"
    )
    val done = sh(s"$curl -L -d accept=Yes '${action(consent)}'")
    assert(!done.contains("error"), done.take(600))
    val token = sh(
      s"$curl -d client_id=ankka-cli -d device_code=${field(device, "device_code")} " +
        s"-d grant_type=urn:ietf:params:oauth:grant-type:device_code ${field(endpoints, "token_endpoint")}"
    )
    signedIn = Some(field(token, "access_token"))
    // And a service checks the token against keys anyone may read.
    assert(sh(s"$curl ${field(endpoints, "jwks_uri")}").contains("\"keys\""))
  }
  Then("the member is signed in")(() => assert(signedIn.exists(_.count(_ == '.') == 2)))
