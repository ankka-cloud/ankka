package ankka.controlplane

import ankka.controlplane.EdgeClients.waitUntil
import ankka.controlplane.api.*
import ankka.controlplane.api.Wire.given
import ankka.crd.AnkkaSerialization
import ankka.operator.{
  ClusterImages,
  GatewayStack,
  InPod,
  Operator,
  PkiStack,
  ServiceReconciler,
  Settings as OperatorSettings
}
import ankka.testkit.{GherkinSuite, LogCapturing}
import com.github.plokhotnyuk.jsoniter_scala.core.readFromString
import io.fabric8.kubernetes.api.model.apps.Deployment
import io.fabric8.kubernetes.api.model.{ConfigMapBuilder, EnvVarBuilder, ObjectMetaBuilder, Pod}
import io.fabric8.kubernetes.client.{Config, KubernetesClient, KubernetesClientBuilder}
import org.testcontainers.k3s.K3sContainer
import org.testcontainers.utility.DockerImageName

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.file.{Files, Path}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * `features/leaves/` on k3s: what only a cluster can answer (features 073 and 074). The control
 * plane is deployed from the shipped manifests at two instances, behind the shipped gateway and its
 * limits; `smith` and `results` are the shopping cart with `CART_ACTING=on`, deployed through it in
 * two projects of two organizations with no grant between them. So a service asks by the
 * certificate the platform issued it, through its own runtime, and what `results` refuses it
 * refuses from the file its project's ConfigMap mounts.
 *
 * People are signed in by an issuer of this suite's own, whose keys are served inside the cluster:
 * Keycloak is `ControlPlaneClusterSuite`'s. A client address is a pod's (`EdgeClients`).
 *
 * Every other scenario of the directory is run without a cluster, by the suite named beside it.
 * Disable with `-Dankka.cluster.tests=off`.
 */
class LeavesClusterFeatures extends GherkinSuite("../features/leaves") with LogCapturing:

  override val munitTimeout: FiniteDuration = 15.minutes
  override def munitIgnore: Boolean         = sys.props.get("ankka.cluster.tests").contains("off")

  /** The scenarios this suite is here for. */
  private lazy val here = Set(
    "guessing codes is slowed for each client address",
    "a service of an organization that refuses acting for people is refused a route to a token under a leave within \"120\" seconds",
    "a service of an organization that refuses leaves that allow changes is opened by none within \"120\" seconds, and still by a read-only leave",
    "an organization that refuses acting for people is opened by no leave that allows changes"
  )

  override protected def ranElsewhere: Map[String, String] =
    val line = """\s*Scenario(?: Outline)?: (.+)""".r
    Map(
      "giving"    -> "LeaveGivingFeatures",
      "using"     -> "LeaveUsingFeatures",
      "changing"  -> "LeaveChangingFeatures, OlderReleaseActingSuite and LeaveRoutesFeatures",
      "ending"    -> "LeaveEndingFeatures",
      "record"    -> "LeaveRecordFeatures",
      "declaring" -> "LeaveDeclaringFeatures",
      "routes"    -> "LeaveRoutesFeatures",
      "languages" -> "LeaveLanguagesFeatures",
      "local"     -> "the suites and test kits of a local project"
    ).flatMap { (file, suite) =>
      Files
        .readString(Path.of(s"../features/leaves/$file.feature"))
        .linesIterator
        .collect { case line(name) => name }
        .filterNot(here)
        .map(_ -> suite)
    }

  private val BaseDomain  = "leaves.example.test"
  private val Api         = s"api.$BaseDomain"
  private val Console     = s"https://console.$BaseDomain"
  private val Plane       = "ankka-controlplane"
  private val PlaneInside = s"https://$Plane.$Plane.svc.cluster.local:9000"
  private val Edge        = "ankka-edge"
  private val JwksUrl     = s"http://jwks.$Edge.svc.cluster.local/jwks.json"
  private val Tag         = ankka.core.BuildInfo.imageTag
  private val PlaneImage  = s"ankka-controlplane:$Tag"
  private val SampleImage = s"sample-shopping-cart:$Tag"

  /** The address everybody works from but the one that guesses codes. */
  private val Desk  = "desk"
  private val Hasty = "hasty"

  private lazy val identity = TestIdentity(s"https://auth.$BaseDomain/realms/ankka")
  private var people        = Map.empty[String, String]
  private def tokenOf(person: String): String =
    people.getOrElse(
      person, {
        val token =
          identity.token(
            person,
            Some(s"$person@example.test"),
            roles = Set.empty,
            expiresIn = 3.hours
          )
        people += person -> token
        token
      }
    )

  private var k3s: K3sContainer     = null
  private var k8s: KubernetesClient = null
  private var operator: Operator    = null
  private var clients: EdgeClients  = null

  // ── the installation ──────────────────────────────────────────────────────

  private def shipped(relative: String): String =
    Files.readString(PkiStack.repoRoot.resolve(s"kustomization/components/$relative"))

  override def beforeAll(): Unit =
    if !munitIgnore then
      k3s = new K3sContainer(DockerImageName.parse("rancher/k3s:v1.35.1-k3s1"))
      k3s.start()
      ClusterImages.importInto(k3s, PlaneImage)
      ClusterImages.importInto(k3s, SampleImage)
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
      GatewayStack.install(k3s, k8s, PkiStack.repoRoot, BaseDomain)
      PkiStack.kubectl(
        k3s,
        "-n",
        "cnpg-system",
        "rollout",
        "status",
        "deployment/cnpg-controller-manager",
        "--timeout=180s"
      ): Unit
      clients = EdgeClients(k3s, Vector(Desk, Hasty))
      clients.start()
      issuerKeys()
      controlPlane()
      val settings = OperatorSettings.default.copy(
        resyncInterval = 2.seconds,
        machines = Some(
          OperatorSettings.MachineIssuer(s"https://$Api", OperatorSettings.DefaultMachineJwksUrl)
        )
      )
      operator = new Operator(k8s, settings, ServiceReconciler(k8s, settings))
      operator.start()

  override def afterAll(): Unit =
    if !munitIgnore then identity.stop()
    if operator != null then operator.close()
    if k8s != null then k8s.close()
    if k3s != null then k3s.stop()

  /** The keys people's tokens are signed with, where the cluster can read them. */
  private def issuerKeys(): Unit =
    val keys = HttpClient
      .newHttpClient()
      .send(
        HttpRequest.newBuilder(URI.create(identity.jwksUrl)).build(),
        HttpResponse.BodyHandlers.ofString()
      )
      .body
    clients.apply(
      s"""apiVersion: v1
         |kind: Namespace
         |metadata: { name: $Edge }
         |---
         |apiVersion: v1
         |kind: ConfigMap
         |metadata: { name: jwks, namespace: $Edge }
         |data:
         |  jwks.json: '$keys'
         |---
         |apiVersion: v1
         |kind: Pod
         |metadata: { name: jwks, namespace: $Edge, labels: { app: jwks } }
         |spec:
         |  containers:
         |    - name: httpd
         |      image: busybox:1.36
         |      command: ["httpd", "-f", "-p", "8080", "-h", "/www"]
         |      volumeMounts: [{ name: jwks, mountPath: /www }]
         |  volumes: [{ name: jwks, configMap: { name: jwks } }]
         |---
         |apiVersion: v1
         |kind: Service
         |metadata: { name: jwks, namespace: $Edge }
         |spec: { selector: { app: jwks }, ports: [{ port: 80, targetPort: 8080 }] }
         |""".stripMargin
    )

  /** The control plane from its shipped manifests, told of this suite's issuer and a console. */
  private def controlPlane(): Unit =
    for file <- Vector("ankkaservice", "ankkaproject", "ankkamachine") do
      clients.apply(shipped(s"crd/$file.yaml"))
    clients.apply(shipped("controlplane/namespace.yaml"))
    val ddl    = PkiStack.repoRoot.resolve("modules/runtime/src/main/resources/ankka/ddl")
    val schema = Files
      .list(ddl)
      .iterator
      .asScala
      .filter(_.toString.endsWith(".sql"))
      .map(f => f.getFileName.toString -> Files.readString(f))
      .toMap + ("99-grants.sql" ->
      "GRANT ALL PRIVILEGES ON ALL TABLES IN SCHEMA public TO ankka; GRANT ALL PRIVILEGES ON ALL SEQUENCES IN SCHEMA public TO ankka;")
    k8s
      .configMaps()
      .inNamespace(Plane)
      .resource(
        new ConfigMapBuilder()
          .withMetadata(
            new ObjectMetaBuilder().withName(s"$Plane-schema").withNamespace(Plane).build()
          )
          .withData(schema.asJava)
          .build()
      )
      .serverSideApply(): Unit
    for file <- Vector(
        "postgres/cluster.yaml",
        "controlplane/controlplane-rbac.yaml",
        "controlplane/service.yaml",
        "controlplane/zero-trust.yaml",
        "controlplane/httproute.yaml",
        "controlplane/leave-answer-limit.yaml"
      )
    do clients.apply(shipped(file).replace("BASE_DOMAIN", BaseDomain))

    val deployment =
      k8s.getKubernetesSerialization.unmarshal(
        shipped("controlplane/deployment.yaml"),
        classOf[Deployment]
      )
    deployment.getSpec.setReplicas(2)
    val container = deployment.getSpec.getTemplate.getSpec.getContainers.get(0)
    container.setImage(PlaneImage)
    val told = Map(
      "ANKKA_AUTH_JWKS_URL" -> JwksUrl,
      "ANKKA_AUTH_JWKS_CA"  -> "",
      "ANKKA_BASE_DOMAIN"   -> BaseDomain,
      "ANKKA_CONSOLE_URL"   -> Console
    )
    val named = container.getEnv.asScala.map(_.getName).toSet
    assert(
      told.keySet.subsetOf(named),
      s"the shipped manifest no longer sets ${told.keySet -- named}"
    )
    container.setEnv(
      container.getEnv.asScala
        .map(v =>
          told
            .get(v.getName)
            .fold(v)(value => new EnvVarBuilder().withName(v.getName).withValue(value).build())
        )
        .asJava
    )
    k8s.apps().deployments().inNamespace(Plane).resource(deployment).serverSideApply(): Unit
    waitUntil(600.seconds, s"both instances of the control plane are ready${pods(Plane)}") {
      PkiStack.jsonPath(k3s, "deployment", "-n", Plane, Plane, "{.status.readyReplicas}") == "2"
    }

  private def pods(namespace: String): String =
    "\n" + PkiStack.kubectl(k3s, "get", "pods", "-n", namespace, "-o", "wide")

  // ── requests ──────────────────────────────────────────────────────────────

  /** A person's request to the control plane through the gateway, from a client address. */
  private def asks(
      person: String,
      method: String,
      path: String,
      body: Option[String] = None,
      from: String = Desk
  ): (Int, String) =
    val said = clients.exec(
      from,
      Vector("curl", "-sk", "-m", "30", "--resolve", s"$Api:443:${clients.gateway}") ++
        Vector("-X", method, "-H", s"Authorization: Bearer ${tokenOf(person)}") ++
        body.toVector.flatMap(b => Vector("-H", "Content-Type: application/json", "-d", b)) ++
        Vector("-w", "\\n%{http_code}", s"https://$Api$path")
    )
    val at = said.lastIndexOf('\n')
    (said.drop(at + 1).trim.toInt, said.take(at))

  private def done(answer: (Int, String)): String =
    assert(answer._1 / 100 == 2, answer.toString)
    answer._2

  private def ns(project: String): String = s"ankka-$project"

  private var holders = Set.empty[String]

  /** A pod with `service`'s certificate and nothing else, which the platform's network admits. */
  private def holder(service: String): String =
    val project = projectOf(service)
    val name    = s"as-$service"
    if !holders(name) then
      clients.apply(
        s"""apiVersion: v1
           |kind: Pod
           |metadata:
           |  name: $name
           |  namespace: ${ns(project)}
           |  labels: { app.kubernetes.io/managed-by: ankka }
           |spec:
           |  containers:
           |    - name: curl
           |      image: ${EdgeClients.Image}
           |      command: [sleep, "86400"]
           |      volumeMounts:
           |        - { name: service, mountPath: /var/run/secrets/ankka/service, readOnly: true }
           |  volumes: [{ name: service, secret: { secretName: $service-service-tls } }]
           |""".stripMargin
      )
      PkiStack.kubectl(
        k3s,
        "wait",
        "-n",
        ns(project),
        "--for=condition=Ready",
        s"pod/$name",
        "--timeout=180s"
      ): Unit
      holders += name
    name

  /**
   * A request made with a deployed service's own certificate, from a pod that holds nothing else.
   */
  private def from(
      service: String,
      method: String,
      url: String,
      body: Option[String] = None,
      bearer: Option[String] = None
  ): (Int, String) =
    InPod.curl(
      k3s,
      ns(projectOf(service)),
      holder(service),
      url,
      method = method,
      body = body,
      headers = bearer.toSeq.map(t => s"Authorization: Bearer $t"),
      maxSeconds = 30
    )

  private def at(service: String, path: String): String =
    s"https://$service.${ns(projectOf(service))}.svc.cluster.local:9000$path"

  // ── organizations, projects and services ──────────────────────────────────

  private var organizations = Set.empty[String]
  private var projects      = Map.empty[String, String]
  private var projectOf     = Map.empty[String, String]

  private def ownerOf(organization: String): String = s"owner-of-$organization"

  private def organization(id: String, project: String): Unit =
    if !organizations(id) then
      done(asks(ownerOf(id), "POST", s"/organizations/$id", Some(s"""{"name":"$id"}"""))): Unit
      done(
        asks(
          ownerOf(id),
          "POST",
          s"/projects/$project",
          Some(s"""{"name":"$project","organizationId":"$id"}""")
        )
      ): Unit
      organizations += id
      projects += project -> id

  private def member(person: String, of: String): Unit =
    val listed = asks(person, "GET", s"/organizations/$of")
    if listed._1 != 200 then
      done(
        asks(
          ownerOf(of),
          "POST",
          s"/organizations/$of/members",
          Some(s"""{"email":"$person@example.test"}""")
        )
      ): Unit
      waitUntil(60.seconds, s"$person is a member of $of") {
        asks(person, "GET", "/organizations")._2.contains(s"\"$of\"")
      }

  private val Issuer = Map(
    "ANKKA_AUTH_ISSUERS"               -> "installation",
    "ANKKA_AUTH_INSTALLATION_ISSUER"   -> s"https://auth.$BaseDomain/realms/ankka",
    "ANKKA_AUTH_INSTALLATION_JWKS_URL" -> JwksUrl,
    "ANKKA_AUTH_INSTALLATION_AUDIENCE" -> "ankka-controlplane"
  )

  private def cart(acts: Boolean, env: Map[String, String]): String =
    val variables = env.map((k, v) => s"""{"name":"$k","value":"$v"}""").mkString(",")
    s"""{"image":"$SampleImage","actsForPeople":$acts,"env":[$variables]}"""

  private lazy val Results = cart(acts = false, Issuer + ("CART_ACTING" -> "on"))
  private lazy val Smith   =
    cart(acts = true, Issuer + ("CART_ACTING" -> "on") + ("CART_ORDERS_SERVICE" -> "lab/results"))

  /** `pause`: nothing to serve and no database, and the certificate of a service all the same. */
  private val Pause =
    """{"image":"registry.k8s.io/pause:3.9","http":false,"database":"none","actsForPeople":true}"""

  private def deploy(name: String, project: String, service: String): Unit =
    if !projectOf.contains(name) then
      projectOf += name -> project
      done(
        asks(
          ownerOf(projects(project)),
          "PUT",
          s"/services/$project/$name",
          Some(s"""{"name":"$name","service":$service}""")
        )
      ): Unit
      waitUntil(240.seconds, s"$name's certificate") {
        k8s.secrets().inNamespace(ns(project)).withName(s"$name-service-tls").get() != null
      }

  private def ready(name: String): Unit =
    val project = projectOf(name)
    waitUntil(420.seconds, s"$name of $project is ready${pods(ns(project))}") {
      val (_, said) = asks(ownerOf(projects(project)), "GET", s"/services/$project/$name")
      val status    = readFromString[ServiceStatus](said)
      status.lifecycle == ServiceLifecycle.Ready && status.readyInstances >= 1 && status.confirmed
    }

  /** The end of a service's own log, for a failure whose answer says only that there was one. */
  private def logs(name: String): String =
    k8s
      .pods()
      .inNamespace(ns(projectOf(name)))
      .withLabel("app.kubernetes.io/name", name)
      .list()
      .getItems
      .asScala
      .map { pod =>
        val at = pod.getMetadata.getName
        s"── $at ──\n" + k8s
          .pods()
          .inNamespace(ns(projectOf(name)))
          .withName(at)
          .tailingLines(80)
          .getLog
      }
      .mkString("\n")

  private def instances(name: String): Map[String, Int] =
    k8s
      .pods()
      .inNamespace(ns(projectOf(name)))
      .withLabel("app.kubernetes.io/name", name)
      .list()
      .getItems
      .asScala
      .map((pod: Pod) =>
        pod.getMetadata.getUid ->
          pod.getStatus.getContainerStatuses.asScala.map(_.getRestartCount.intValue).sum
      )
      .toMap

  /** The feature's route, as the sample serves it. */
  private val routes = Map(
    "GET /results"  -> "/customer/orders",
    "POST /results" -> "/customer/orders"
  )

  /** The leaves given in one scenario, by reference. */
  private var leaves                             = Map.empty[String, String]
  private var leave                              = ""
  private var code                               = ""
  private var before                             = Map.empty[String, Int]
  private var statuses: Vector[Int]              = Vector.empty
  private def through(as: String): (Int, String) =
    from(as, "GET", at(as, s"/assistant/orders/$code"), bearer = Some(tokenOf("ada")))

  // ── declaring ─────────────────────────────────────────────────────────────

  Given("an organization {string} with the project {string}")(organization)
  Given(
    "an organization {string} with the project {string}, in which the service {string} is deployed"
  ) { (id: String, project: String, service: String) =>
    organization(id, project)
    deploy(service, project, if service == "smith" then Smith else Results)
  }
  Given("{string} is a member of {string} and of {string}") {
    (person: String, one: String, other: String) =>
      member(person, one)
      member(person, other)
  }
  Given("a deployed service {string} in {string} that declares that it acts for people") {
    (service: String, project: String) =>
      deploy(service, project, Smith)
      ready(service)
  }
  Given(
    "{string} has given {string} a read-only leave with the reference {string} that reaches all her organizations"
  ) { (person: String, service: String, reference: String) =>
    // Asked by the service's own runtime, with its certificate, and taken up by it once given.
    // The person asks the service for it, signed in with their own token.
    val theirs = Some(tokenOf(person))
    code = done(from(service, "POST", at(service, s"/assistant/$reference/leave"), bearer = theirs))
    def became =
      done(from(service, "GET", at(service, s"/assistant/leaves/$code"), bearer = theirs))
    assertEquals(became, "not answered yet")
    val view = readFromString[LeaveView](done(asks(person, "POST", s"/leaves/answer/$code/give")))
    assertEquals(view.reference, reference)
    leave = view.id
    leaves += reference -> view.id
    assertEquals(became, "given")
  }
  Given("{string} lists the installation's issuer and has an authenticated route {string}") {
    (service: String, route: String) =>
      ready(service)
      assertEquals(from("smith", "GET", at(service, routes(route)))._1, 401)
  }
  Given("{string} has been served the route {string} with a token under the leave") {
    (service: String, _: String) =>
      // No grant between the two projects was ever made: the token is the person's.
      val served = through(service)
      assertEquals(
        served,
        (200, s"the orders of ada, read by meetings/$service for meeting-42"),
        if served._1 == 200 then "" else s"$served\n${logs(service)}\n${logs("results")}"
      )
      before = instances("results")
  }
  When("an owner of {string} refuses acting for people for {string}") { (_: String, id: String) =>
    done(
      asks(ownerOf(id), "PUT", s"/organizations/$id/acting", Some("""{"admitted":false}"""))
    ): Unit
  }
  Then(
    "within {string} seconds {string} is refused the route {string} with a token under the leave"
  ) { (seconds: String, service: String, route: String) =>
    // The token presented as the service's runtime presents it: the route's own answer, which the
    // assistant would answer its caller in words of its own.
    val taken = readFromString[LeaveToken](
      done(from("smith", "POST", s"$PlaneInside/leaves/$leave/token"))
    ).token
    var last = (0, "")
    waitUntil(seconds.toInt.seconds, s"$service is refused $route, last $last") {
      last = from("smith", "GET", at("results", routes(route)), bearer = Some(taken))
      last._1 == 403
    }
    assert(last._2.contains("refuses acting for people"), last.toString)
  }
  Then("no instance of {string} is restarted") { (service: String) =>
    assertEquals(instances(service), before)
  }
  Then("a request from {string} to the route {string} with her own token is served") {
    (person: String, route: String) =>
      assertEquals(
        from("smith", "GET", at("results", routes(route)), bearer = Some(tokenOf(person))),
        (200, s"the orders of $person")
      )
  }

  // ── a leave that allows changes (feature 074) ─────────────────────────────

  /** `smith` asks with its own certificate, and the person gives it. */
  private def givenChanging(person: String, project: String, name: String, reference: String) =
    val terms =
      s"""{"allows":"change","reference":"$reference","services":[{"project":"$project","name":"$name"}]}"""
    val asked = readFromString[LeaveRequested](
      done(from("smith", "POST", s"$PlaneInside/leaves", Some(terms)))
    )
    val view = readFromString[LeaveView](
      done(asks(person, "POST", s"/leaves/answer/${asked.code}/give"))
    )
    assertEquals((view.allows, view.services), ("change", Vector(ServiceName(project, name))))
    leaves += reference -> view.id
    view.id

  /** A fresh one each time: a token under a leave that allows changes lives a minute. */
  private def tokenUnder(reference: String): String =
    readFromString[LeaveToken](
      done(from("smith", "POST", s"$PlaneInside/leaves/${leaves(reference)}/token"))
    ).token

  private def presents(route: String, service: String, reference: String): (Int, String) =
    from(
      "smith",
      route.takeWhile(_ != ' '),
      at(service, routes(route)),
      bearer = Some(tokenUnder(reference))
    )

  /** `globex` as the scenarios find it: another one may have had it refuse. */
  private def admitsAgain(id: String): Unit =
    for path <- Vector("acting", "acting/changes") do
      done(
        asks(ownerOf(id), "PUT", s"/organizations/$id/$path", Some("""{"admitted":true}"""))
      ): Unit

  Given(
    "{string} lists the installation's issuer and has an authenticated route {string} that is marked as changing for a person and an authenticated route {string}"
  )((service: String, marked: String, _: String) => markedRoute(service, marked))
  Given(
    "{string} lists the installation's issuer and has an authenticated route {string} that is marked as changing for a person"
  )((service: String, marked: String) => markedRoute(service, marked))
  private def markedRoute(service: String, route: String): Unit =
    ready(service)
    assertEquals(from("smith", "POST", at(service, routes(route)))._1, 401)
    admitsAgain(projects(projectOf(service)))

  Given(
    "{string} has given {string} a leave that allows changes at {string} of {string} with the reference {string}"
  ) { (person: String, _: String, name: String, project: String, reference: String) =>
    givenChanging(person, project, name, reference): Unit
  }
  Given("{string} admits leaves that allow changes") { (id: String) =>
    admitsAgain(id)
    waitUntil(120.seconds, s"$id is served again") {
      presents("POST /results", "results", "meeting-43")._1 == 200
    }
    before = instances("results")
  }
  Given(
    "{string} has been served the route {string} with a token under the leave with the reference {string}"
  ) { (_: String, route: String, reference: String) =>
    var last = (0, "")
    waitUntil(120.seconds, s"$route is served, last $last") {
      last = presents(route, "results", reference)
      last._1 == 200
    }
    assertEquals(last._2, "placed for ada")
    before = instances("results")
  }
  When("an owner of {string} refuses leaves that allow changes for {string}") {
    (_: String, id: String) =>
      done(
        asks(
          ownerOf(id),
          "PUT",
          s"/organizations/$id/acting/changes",
          Some("""{"admitted":false}""")
        )
      ): Unit
  }
  private var refusal                                                                = ""
  private def refusedWithin(seconds: String, route: String, reference: String): Unit =
    var last = (0, "")
    waitUntil(seconds.toInt.seconds, s"$route is refused, last $last") {
      last = presents(route, "results", reference)
      last._1 == 403
    }
    refusal = last._2
  Then(
    "within {string} seconds {string} is refused every route of {string} with a token under the leave with the reference {string}"
  ) { (seconds: String, _: String, _: String, reference: String) =>
    refusedWithin(seconds, "POST /results", reference)
    assert(refusal.contains("this organization refuses leaves that allow changes"), refusal)
    val (status, why) = presents("GET /results", "results", reference)
    assertEquals(status, 403)
    assert(why.contains("this organization refuses leaves that allow changes"), why)
  }
  Then(
    "within {string} seconds {string} is refused the route {string} with a token under the leave with the reference {string}"
  ) { (seconds: String, _: String, route: String, reference: String) =>
    refusedWithin(seconds, route, reference)
  }
  Then("the refusal says that {string} refuses acting for people") { (_: String) =>
    assert(refusal.contains("this organization refuses acting for people"), refusal)
  }
  Then(
    "{string} is served the route {string} with a token under the leave with the reference {string}"
  ) { (_: String, route: String, reference: String) =>
    val (status, said) = presents(route, "results", reference)
    assertEquals(status, 200, said)
    assert(said.startsWith("the orders of ada, read by"), said)
  }

  // ── giving: the background, and the one scenario of it that needs the gateway ──

  Given("{string} is a member of {string}")((person: String, id: String) => member(person, id))
  Given("{string} declares that it acts for people") { (service: String) =>
    val project = projectOf(service)
    val said    = done(asks(ownerOf(projects(project)), "GET", s"/services/$project/$service"))
    assert(readFromString[ServiceStatus](said).actsForPeople, said)
  }

  /** A person who has entered no code: what refuses them is not their own limit. */
  private def fresh(): String = s"guesser-$scenarioId"
  private val Guess           = "/leaves/answer/BCDF-GHJK"

  When("one client address enters more codes in a minute than the request limit allows") { () =>
    // With no token, so the control plane's own limit for each person is never what answers: it
    // refuses each as not signed in, until the gateway lets no more through. The gateway gives the
    // limit back evenly, a code every half second, so only codes entered at once are over it: a
    // request of its own afterwards can be the one that was given back.
    statuses = clients.send(Hasty, Api, Guess, times = 200)
    assertEquals(statuses.take(120).toSet, Set(401), statuses.toString)
  }
  Then("the next code from that client address is refused as over the request limit") { () =>
    assert(statuses.indexOf(429) >= 120, statuses.toString)
    assertEquals(statuses.toSet, Set(401, 429), statuses.toString)
  }
  Then("a code entered from another client address is answered") { () =>
    val (status, said) = asks(fresh(), "GET", Guess)
    assertEquals(status, 404, said)
  }

  // ── what no scenario says of a cluster ────────────────────────────────────

  test("a certificate says which service asks, and a leave ends with its service") {
    organization("initech", "desk")
    member("eve", "initech")
    deploy("scribe", "desk", Pause)
    deploy("clerk", "desk", Pause.replace("true}", "false}"))

    val terms         = Some("""{"reference":"notes-7"}""")
    val (status, why) = from("clerk", "POST", s"$PlaneInside/leaves", terms)
    assertEquals(status, 403, why)
    assert(why.contains("'clerk' does not declare that it acts for people"), why)

    val asked =
      readFromString[LeaveRequested](done(from("scribe", "POST", s"$PlaneInside/leaves", terms)))
    assertEquals(asked.address, Some(s"$Console/leaves/answer?code=${asked.code}"))
    val view =
      readFromString[LeaveView](done(asks("eve", "POST", s"/leaves/answer/${asked.code}/give")))
    val taken = readFromString[LeaveToken](
      done(from("scribe", "POST", s"$PlaneInside/leaves/${view.id}/token"))
    ).token
    // The token opens the control plane as the person, whichever instance answers.
    val began   = System.nanoTime()
    val answers = (1 to 40).map { _ =>
      val status = from("scribe", "GET", s"$PlaneInside/projects/desk", bearer = Some(taken))._1
      ((System.nanoTime() - began) / 1000000, status)
    }

    assert(answers.forall(_._2 == 200), answers.toString)
    assertEquals(from("clerk", "POST", s"$PlaneInside/leaves/${view.id}/token")._1, 404)
    // Sent by a service it does not name, or through the gateway, the same token opens nothing.
    assertEquals(from("clerk", "GET", s"$PlaneInside/projects/desk", bearer = Some(taken))._1, 401)
    val outside = clients.show(
      Desk,
      Api,
      "/projects/desk",
      Vector("-I", "-H", s"Authorization: Bearer $taken")
    )
    assert(outside.linesIterator.next().contains(" 401"), outside)

    def listed = readFromString[Vector[LeaveView]](done(asks("eve", "GET", "/leaves")))
    waitUntil(60.seconds, "the leave is listed")(listed.exists(_.id == view.id))
    done(asks(ownerOf("initech"), "DELETE", "/services/desk/scribe")): Unit
    waitUntil(120.seconds, "the leave ended with its service") {
      listed.exists(l => l.id == view.id && l.ended.exists(_.how == LeaveEnd.WithService))
    }
    waitUntil(60.seconds, "a token taken before it is refused") {
      // By the certificate it was issued for, which the pod that holds it keeps.
      from("scribe", "GET", s"$PlaneInside/projects/desk", bearer = Some(taken))._1 == 401
    }
  }

  /** `smith` and `results`, whichever scenarios ran before: a shard may hold only the tests. */
  private def smithAndResults(): Unit =
    organization("acme", "meetings")
    organization("globex", "lab")
    member("ada", "acme")
    member("ada", "globex")
    deploy("smith", "meetings", Smith)
    deploy("results", "lab", Results)
    ready("results")
    admitsAgain("globex")

  test("what a named service did under a leave is counted, answered and refused, within a minute") {
    smithAndResults()
    val id = givenChanging("ada", "lab", "results", "meeting-60")
    waitUntil(120.seconds, "the marked route is served") {
      presents("POST /results", "results", "meeting-60")._1 == 200
    }
    def counts =
      readFromString[LeaveChangeCounts](done(asks("ada", "GET", s"/leaves/$id/changes"))).services
        .map(s => (s.project, s.name, s.answered, s.refused))
    // Admitting again can refuse a request or two first, which are counted: start from there.
    waitUntil(60.seconds, s"the first change is counted: $counts")(counts.head._3 == 1)
    Thread.sleep(12000)
    val refusedBefore = counts.head._4

    val token                              = tokenUnder("meeting-60")
    def send(method: String, path: String) =
      from("smith", method, at("results", path), bearer = Some(token))._1
    assertEquals((1 to 7).map(_ => send("POST", "/customer/orders")).toSet, Set(200))
    // Not marked, and refused; a read is not a change and is not counted.
    assertEquals((1 to 3).map(_ => send("POST", "/customer/addresses")).toSet, Set(403))
    assertEquals((1 to 2).map(_ => send("GET", "/customer/orders")).toSet, Set(200))
    waitUntil(60.seconds, s"the counts equal what was sent: $counts") {
      counts == Vector(("lab", "results", 8L, refusedBefore + 3))
    }
    // And they stay there: a report sent again is not counted again.
    Thread.sleep(25000)
    assertEquals(counts, Vector(("lab", "results", 8L, refusedBefore + 3)))
  }

  test("a service of the release before opens nothing to a token under a leave that names it") {
    smithAndResults()
    // The published image of the release before leaves that allow changes, which the node pulls.
    val Released = "ghcr.io/ankka-cloud/sample-shopping-cart:0.23.0"
    deploy("ledger", "lab", Results.replace(SampleImage, Released))
    ready("ledger")
    givenChanging("ada", "lab", "ledger", "meeting-61"): Unit
    givenChanging("ada", "lab", "results", "meeting-62"): Unit
    val token = tokenUnder("meeting-61")
    for (method, path) <- Vector(
        "GET"  -> "/customer/orders",
        "POST" -> "/customer/orders",
        "POST" -> "/customer/orders/search",
        "GET"  -> "/customer/addresses"
      )
    do
      val (status, why) = from("smith", method, at("ledger", path), bearer = Some(token))
      assertEquals(status, 403, s"$method $path: $why")
    // Its routes are up, and are the person's own: what refused was the leave.
    assertEquals(
      from("smith", "GET", at("ledger", "/customer/orders"), bearer = Some(tokenOf("ada")))._1,
      200
    )
    waitUntil(120.seconds, "this release's service serves its marked route") {
      presents("POST /results", "results", "meeting-62")._1 == 200
    }
  }

  test("a HEAD through the gateway is answered as the GET, with its length and no body") {
    organization("umbrella", "hive")
    val said = clients.show(
      Desk,
      Api,
      "/projects/hive",
      Vector("-I", "-H", s"Authorization: Bearer ${tokenOf(ownerOf("umbrella"))}")
    )
    val body   = done(asks(ownerOf("umbrella"), "GET", "/projects/hive"))
    val length = """(?im)^content-length:\s*(\d+)""".r.findFirstMatchIn(said).map(_.group(1).toInt)
    assert(said.linesIterator.next().contains(" 200"), said)
    assertEquals(length, Some(body.getBytes("UTF-8").length), said)
  }
