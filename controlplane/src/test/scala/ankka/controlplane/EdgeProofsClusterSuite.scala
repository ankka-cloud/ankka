package ankka.controlplane

import ankka.controlplane.EdgeClients.waitUntil
import ankka.crd.AnkkaSerialization
import ankka.operator.{GatewayStack, PkiStack}
import ankka.testkit.LogCapturing
import io.fabric8.kubernetes.client.{Config, KubernetesClient, KubernetesClientBuilder}
import org.testcontainers.k3s.K3sContainer
import org.testcontainers.utility.DockerImageName

import scala.concurrent.duration.*

/**
 * What the pinned Envoy Gateway does, where the platform's protection rests on it and the gateway's
 * own documentation is the only other authority (feature 070, research R14). No operator and no
 * control plane: the objects are the ones `contracts/gateway-objects.md` gives, written out, so a
 * failure here after a change of the pin is a change in the gateway and nothing else.
 */
class EdgeProofsClusterSuite extends munit.FunSuite with LogCapturing:

  override val munitTimeout: FiniteDuration = 15.minutes
  override def munitIgnore: Boolean         = sys.props.get("ankka.cluster.tests").contains("off")

  private val Base      = "example.test"
  private val Namespace = "ankka-proofs"
  private val One       = "one"
  private val Two       = "two"

  private var k3s: K3sContainer     = null
  private var k8s: KubernetesClient = null
  private var clients: EdgeClients  = null

  override def beforeAll(): Unit =
    if !munitIgnore then
      k3s = new K3sContainer(DockerImageName.parse("rancher/k3s:v1.35.1-k3s1"))
      k3s.withExposedPorts(6443, GatewayStack.HttpsNodePort, GatewayStack.HttpNodePort)
      k3s.start()
      k8s = new KubernetesClientBuilder()
        .withConfig(Config.fromKubeconfig(k3s.getKubeConfigYaml))
        .withKubernetesSerialization(AnkkaSerialization())
        .build()
      GatewayStack.install(k3s, k8s, PkiStack.repoRoot, Base)
      clients = EdgeClients(k3s, Vector(One, Two))
      clients.start()
      clients.apply(s"""apiVersion: v1
                       |kind: Namespace
                       |metadata:
                       |  name: $Namespace
                       |  labels: { app.kubernetes.io/managed-by: ankka }
                       |---
                       |apiVersion: apps/v1
                       |kind: Deployment
                       |metadata: { name: echo, namespace: $Namespace }
                       |spec:
                       |  selector: { matchLabels: { app: echo } }
                       |  template:
                       |    metadata: { labels: { app: echo } }
                       |    spec:
                       |      containers: [{ name: echo, image: "traefik/whoami:v1.10.3", ports: [{ containerPort: 80 }] }]
                       |---
                       |apiVersion: v1
                       |kind: Service
                       |metadata: { name: echo, namespace: $Namespace }
                       |spec: { selector: { app: echo }, ports: [{ port: 80 }] }
                       |""".stripMargin)
      clients.apply(limit("ankka-default-limit", "ankka-gateway", "Gateway", "ankka", 5))
      waitUntil(60.seconds, "the Gateway's limit is accepted") {
        accepted("ankka-gateway", "backendtrafficpolicy", "ankka-default-limit")
      }

  override def afterAll(): Unit =
    if k8s != null then k8s.close()
    if k3s != null then k3s.stop()

  // ── P1: the caller's address ──────────────────────────────────────────────

  test("the gateway sees the address a request came from, and believes no header about it") {
    val host = serve("seen")
    val body = clients.show(One, host, "/", Vector("-H", "X-Forwarded-For: 203.0.113.9"))
    assert(body.contains(s"X-Envoy-External-Address: ${clients.address(One)}"), body)
    clients.apply(
      authorization(
        "seen",
        Vector(rule("Allow", Vector("203.0.113.9/32"))),
        defaultAction = "Deny",
        route = "seen"
      )
    )
    waitUntil(60.seconds, "the claimed address is refused") {
      clients.send(One, host, "/", more = Vector("-H", "X-Forwarded-For: 203.0.113.9")) ==
        Vector(403)
    }
    clients.apply(
      authorization(
        "seen",
        Vector(rule("Allow", Vector(s"${clients.address(One)}/32"))),
        defaultAction = "Deny",
        route = "seen"
      )
    )
    waitUntil(60.seconds, "the connection's own address is admitted") {
      clients.send(One, host, "/") == Vector(200)
    }
    assertEquals(clients.send(Two, host, "/"), Vector(403))
  }

  // ── P4: a limit on the Gateway ────────────────────────────────────────────

  test("a limit on the Gateway counts each route and each address apart") {
    val (a, b) = (serve("apart-a"), serve("apart-b"))
    assertEquals(counts(clients.send(One, a, "/", times = 8)), Map(200 -> 5, 429 -> 3))
    assertEquals(clients.send(One, b, "/"), Vector(200))
    assertEquals(clients.send(Two, a, "/"), Vector(200))
  }

  // ── P2: a route's own limit ───────────────────────────────────────────────

  test("a route's limit replaces the Gateway's, and a longer path has a count of its own") {
    val host = serve("own")
    clients.apply(limit("own", Namespace, "HTTPRoute", "own", 10))
    clients.apply(route("own-login", host, matches = Vector(prefix("/login"))))
    clients.apply(limit("own-login", Namespace, "HTTPRoute", "own-login", 2))
    clients.apply(
      route(
        "own-login-write",
        host,
        matches = Vector(prefix("/login", Some("POST")), prefix("/login", Some("PUT")))
      )
    )
    clients.apply(limit("own-login-write", Namespace, "HTTPRoute", "own-login-write", 3))
    for name <- Vector("own", "own-login", "own-login-write") do
      waitUntil(60.seconds, s"$name is accepted") {
        accepted(Namespace, "backendtrafficpolicy", name)
      }
    settle()
    assertEquals(
      counts(clients.send(One, host, "/login/reset", times = 4)),
      Map(200 -> 2, 429 -> 2)
    )
    assertEquals(clients.send(One, host, "/login"), Vector(429))
    assertEquals(
      counts(clients.send(One, host, "/login", times = 5, method = "POST")),
      Map(200 -> 3, 429 -> 2)
    )
    // Each method a route names is an entry of its own in the proxy, with a count of its own.
    assertEquals(
      counts(clients.send(One, host, "/login", times = 5, method = "PUT")),
      Map(200 -> 3, 429 -> 2)
    )
    assertEquals(
      counts(
        clients.send(One, host, "/logins", times = 6) ++ clients.send(One, host, "/", times = 6)
      ),
      Map(200 -> 10, 429 -> 2)
    )
  }

  test("a second route with the same matches as the first is never reached") {
    val host = serve("tie")
    clients.apply(limit("tie", Namespace, "HTTPRoute", "tie", 10))
    clients.apply(route("tie-root", host, matches = Vector(prefix("/"))))
    clients.apply(limit("tie-root", Namespace, "HTTPRoute", "tie-root", 1))
    waitUntil(60.seconds, "both are accepted") {
      accepted(Namespace, "backendtrafficpolicy", "tie") &&
      accepted(Namespace, "backendtrafficpolicy", "tie-root")
    }
    settle()
    assertEquals(clients.send(One, host, "/", times = 4), Vector.fill(4)(200))
  }

  // ── P5: a closed path ─────────────────────────────────────────────────────

  test("a path closed by a label is closed however it is written, and on a route made later") {
    val host  = s"closed.$Base"
    val rules = Vector(
      rule("Allow", Vector(s"${clients.address(Two)}/32"), Some("/admin")),
      rule("Deny", Vector("0.0.0.0/0", "::/0"), Some("/admin")),
      rule("Deny", Vector("0.0.0.0/0", "::/0"), Some("/a-b_c.d~e")),
      rule("Deny", Vector("0.0.0.0/0", "::/0"), Some("/@me"))
    )
    clients.apply(authorization("closed", rules, defaultAction = "Allow"))
    clients.apply(roomy("closed"))

    // A route with no backend: nothing is served, and the gateway says what it made of the policy.
    clients.apply(route("closed", host, backend = false))
    waitUntil(60.seconds, "the policy over a route with no backend is accepted") {
      accepted(Namespace, "securitypolicy", "closed")
    }
    assertEquals(clients.send(Two, host, "/admin/x"), Vector(500))
    assertEquals(clients.send(One, host, "/items"), Vector(500))

    clients.apply(route("closed", host))
    waitUntil(60.seconds, "the route serves") {
      clients.send(One, host, "/items") == Vector(200)
    }
    assertEquals(clients.send(Two, host, "/admin/x"), Vector(200))
    for written <- Vector(
        "/admin",
        "/admin?x=1",
        "/admin/x",
        "/%61dmin/x",
        "//admin/x",
        "/admin//x",
        "/./admin/x",
        "/items/../admin/x",
        "/items/%2e%2e/admin/x",
        "/items/..;/admin/x",
        "/admin;x=1/y",
        "/a-b_c.d~e",
        "/a%2Db%5Fc%2Ed%7Ee",
        "/@me"
      )
    do assertEquals(clients.send(One, host, written), Vector(403), written)
    // An escaped slash is unescaped by a redirect, whose target is closed.
    for written <- Vector("/admin%2fx", "/items/..%2fadmin/x") do
      val answer = clients.show(One, host, written)
      assert(answer.linesIterator.next().contains("307"), s"$written: $answer")
      assert(answer.linesIterator.contains("location: /admin/x"), s"$written: $answer")
    // Why a path rule may not hold `@` or its like (`EdgeRules`): the gateway leaves `%40` as it is,
    // and the platform's server reads `@`. A red line here means the rule could be relaxed.
    assertEquals(clients.send(One, host, "/%40me"), Vector(200))
    // Other elements, to the gateway and to the platform's server alike.
    for written <- Vector("/administrator", "/ADMIN/x", "/admin%3bx/y") do
      assertEquals(clients.send(One, host, written), Vector(200), written)

    clients.apply(route("closed-deep", host, Vector(prefix("/admin/deep")), service = "closed"))
    waitUntil(60.seconds, "the later route serves an admitted address") {
      routeAccepted("closed-deep") && clients.send(Two, host, "/admin/deep/x") == Vector(200)
    }
    assertEquals(clients.send(One, host, "/admin/deep/x"), Vector(403))
  }

  test("a policy that states a default action and no rules is that action for everyone") {
    val host = serve("bare")
    for (action, status) <- Vector("Deny" -> 403, "Allow" -> 200) do
      clients.apply(authorization("bare", Vector.empty, defaultAction = action, route = "bare"))
      waitUntil(60.seconds, s"$action answers $status") {
        clients.send(One, host, "/") == Vector(status)
      }
  }

  test("a policy the gateway cannot read serves nothing and says why") {
    val host = serve("broken")
    clients.apply(roomy("broken"))
    clients.apply(
      authorization(
        "broken",
        Vector(rule("Deny", Vector("0.0.0.0/0", "::/0"), Some("/admin"))),
        defaultAction = "Allow"
      )
    )
    waitUntil(60.seconds, "/admin closes")(clients.send(One, host, "/admin") == Vector(403))
    PkiStack.kubectl(
      k3s,
      "-n",
      Namespace,
      "patch",
      "securitypolicy",
      "broken",
      "--type",
      "merge",
      "-p",
      """{"spec":{"basicAuth":{"users":{"name":"missing"}}}}"""
    ): Unit
    waitUntil(60.seconds, "the route fails closed") {
      clients.send(One, host, "/items") == Vector(500)
    }
    assertEquals(clients.send(One, host, "/admin"), Vector(403))
    val condition = policyCondition(Namespace, "securitypolicy", "broken", "status")
    assertEquals(condition, "False")
    assert(policyCondition(Namespace, "securitypolicy", "broken", "message").contains("missing"))
  }

  // ── P7: what a limit of 120 a minute lets through, and what a refusal says ─

  test("120 a minute is 120 at once and two a second after that, and a refusal says when") {
    val host = serve("burst")
    clients.apply(limit("burst", Namespace, "HTTPRoute", "burst", 120))
    waitUntil(60.seconds, "the limit is accepted") {
      accepted(Namespace, "backendtrafficpolicy", "burst")
    }
    settle()
    val started  = System.nanoTime()
    val answered = counts(clients.send(One, host, "/token", times = 200, method = "POST"))
    val seconds  = (System.nanoTime() - started).nanos.toSeconds + 1
    val through  = answered.getOrElse(200, 0)
    assert(through >= 120 && through <= 120 + 2 * seconds, s"$answered in $seconds s")
    assertEquals(answered.values.sum, 200)

    // One a minute, so nothing is given back between one command and the next.
    val told = serve("told")
    clients.apply(limit("told", Namespace, "HTTPRoute", "told", 1))
    waitUntil(60.seconds, "the limit is accepted") {
      accepted(Namespace, "backendtrafficpolicy", "told")
    }
    settle()
    assertEquals(clients.send(One, told, "/"), Vector(200))
    val refusal = clients.show(One, told, "/").toLowerCase
    assert(refusal.linesIterator.next().contains("429"), refusal)
    for header <- Vector("x-ratelimit-limit: 1", "x-ratelimit-remaining: 0", "x-ratelimit-reset:")
    do assert(refusal.contains(header), refusal)

    val call = clients
      .show(One, told, "/a.B/C", Vector("-X", "POST", "-H", "content-type: application/grpc"))
      .toLowerCase
    assert(call.contains("grpc-status: 14"), call)
  }

  // ── the objects ───────────────────────────────────────────────────────────

  /** A route of its own, at its own hostname, serving before the test goes on. */
  private def serve(name: String): String =
    val host = s"$name.$Base"
    clients.apply(route(name, host))
    waitUntil(60.seconds, s"$name is accepted")(routeAccepted(name))
    // One address of this suite asks whether it serves, so neither client's count is drawn on.
    waitUntil(60.seconds, s"$name serves") {
      fromHost(host) == 200
    }
    host

  /** A request from outside the cluster, whose address is neither client's. */
  private def fromHost(host: String): Int =
    val port = k3s.getMappedPort(GatewayStack.HttpsNodePort)
    val p    = new ProcessBuilder(
      "curl",
      "-sk",
      "-m",
      "10",
      "-o",
      "/dev/null",
      "-w",
      "%{http_code}",
      "--resolve",
      s"$host:$port:127.0.0.1",
      s"https://$host:$port/"
    ).start()
    val out = new String(p.getInputStream.readAllBytes())
    p.waitFor(): Unit
    out.trim.toIntOption.getOrElse(0)

  /** The proxies are programmed a moment after the controller accepts. */
  private def settle(): Unit = Thread.sleep(5000)

  private def prefix(path: String, method: Option[String] = None): String =
    s"{ path: { type: PathPrefix, value: $path }${method.map(m => s", method: $m").getOrElse("")} }"

  private def route(
      name: String,
      host: String,
      matches: Vector[String] = Vector.empty,
      backend: Boolean = true,
      service: String = ""
  ): String =
    val of   = if service.isEmpty then name else service
    val rule = Vector(
      Option.when(matches.nonEmpty)(s"matches: [${matches.mkString(", ")}]"),
      Option.when(matches.isEmpty)(s"matches: [${prefix("/")}]"),
      Option.when(backend)("backendRefs: [{ name: echo, port: 80 }]")
    ).flatten.mkString(", ")
    s"""apiVersion: gateway.networking.k8s.io/v1
       |kind: HTTPRoute
       |metadata: { name: $name, namespace: $Namespace, labels: { service: $of } }
       |spec:
       |  parentRefs:
       |    - { group: gateway.networking.k8s.io, kind: Gateway, name: ankka, namespace: ankka-gateway, sectionName: https }
       |  hostnames: [$host]
       |  rules: [{ $rule }]
       |""".stripMargin

  private def limit(
      name: String,
      namespace: String,
      kind: String,
      target: String,
      perMinute: Int
  ): String =
    def each(range: String) =
      s"""{ clientSelectors: [{ sourceCIDR: { type: Distinct, value: "$range" } }], limit: { requests: $perMinute, unit: Minute } }"""
    s"""apiVersion: gateway.envoyproxy.io/v1alpha1
       |kind: BackendTrafficPolicy
       |metadata: { name: $name, namespace: $namespace }
       |spec:
       |  targetRefs: [{ group: gateway.networking.k8s.io, kind: $kind, name: $target }]
       |  rateLimit: { local: { rules: [${each("0.0.0.0/0")}, ${each("::/0")}] } }
       |""".stripMargin

  /** A limit no case here reaches, so a closed path is told from a spent allowance. */
  private def roomy(name: String): String =
    limit(name, Namespace, "HTTPRoute", name, 60000)

  private var ruleNumber                                                                        = 0
  private def rule(action: String, ranges: Vector[String], path: Option[String] = None): String =
    ruleNumber += 1
    val operation =
      path.map(p => s"operation: { path: { type: PathPrefix, value: $p } }, ").getOrElse("")
    s"""{ name: rule-$ruleNumber, action: $action, ${operation}principal: { clientCIDRs: [${ranges
        .map(r => s"\"$r\"")
        .mkString(", ")}] } }"""

  /** Over one route by name, or over every route of a service by its label. */
  private def authorization(
      name: String,
      rules: Vector[String],
      defaultAction: String,
      route: String = ""
  ): String =
    val target =
      if route.nonEmpty then
        s"targetRefs: [{ group: gateway.networking.k8s.io, kind: HTTPRoute, name: $route }]"
      else
        s"targetSelectors: [{ group: gateway.networking.k8s.io, kind: HTTPRoute, matchLabels: { service: $name } }]"
    val stated = if rules.isEmpty then "" else s", rules: [${rules.mkString(", ")}]"
    s"""apiVersion: gateway.envoyproxy.io/v1alpha1
       |kind: SecurityPolicy
       |metadata: { name: $name, namespace: $Namespace }
       |spec:
       |  $target
       |  authorization: { defaultAction: $defaultAction$stated }
       |""".stripMargin

  private def policyCondition(ns: String, kind: String, name: String, field: String): String =
    PkiStack.jsonPath(
      k3s,
      "-n",
      ns,
      kind,
      name,
      s"""{.status.ancestors[0].conditions[?(@.type=="Accepted")].$field}"""
    )

  /** Accepted at the generation the object is at, not at an earlier one. */
  private def accepted(ns: String, kind: String, name: String): Boolean =
    policyCondition(ns, kind, name, "status") == "True" &&
      policyCondition(ns, kind, name, "observedGeneration") ==
      PkiStack.jsonPath(k3s, "-n", ns, kind, name, "{.metadata.generation}")

  private def routeAccepted(name: String): Boolean =
    PkiStack.jsonPath(
      k3s,
      "-n",
      Namespace,
      "httproute",
      name,
      """{.status.parents[0].conditions[?(@.type=="Accepted")].status}"""
    ) == "True"

  private def counts(statuses: Vector[Int]): Map[Int, Int] =
    statuses.groupMapReduce(identity)(_ => 1)(_ + _)
