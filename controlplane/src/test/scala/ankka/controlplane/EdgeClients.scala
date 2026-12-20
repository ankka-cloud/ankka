package ankka.controlplane

import ankka.operator.PkiStack
import org.testcontainers.images.builder.Transferable
import org.testcontainers.k3s.K3sContainer

import java.nio.charset.StandardCharsets
import scala.concurrent.duration.*

/**
 * Client addresses for a suite that asks what the gateway does with one. The gateway counts and
 * admits by the address a connection comes from, and on a k3s node a pod's own address is what
 * arrives, so a client address is a pod: two addresses are two pods. Every request goes to the
 * proxy's Service by its cluster address, with `--resolve` standing in for DNS.
 */
final class EdgeClients(k3s: K3sContainer, names: Vector[String]):

  import EdgeClients.*

  /** Starts the pods, in a namespace of their own, and waits for them. */
  def start(): Unit =
    apply(
      s"""apiVersion: v1
         |kind: Namespace
         |metadata: { name: $Namespace }
         |""".stripMargin +
        names.map { name =>
          s"""---
             |apiVersion: v1
             |kind: Pod
             |metadata: { name: $name, namespace: $Namespace }
             |spec:
             |  containers: [{ name: curl, image: "$Image", command: [sleep, "86400"] }]
             |""".stripMargin
        }.mkString
    )
    waitUntil(180.seconds, "the client pods run") {
      names.forall(n => address(n).nonEmpty && running(n))
    }

  /** The address the gateway sees for a client. */
  def address(name: String): String =
    PkiStack.jsonPath(k3s, "-n", Namespace, "pod", name, "{.status.podIP}")

  private def running(name: String): Boolean =
    PkiStack.jsonPath(
      k3s,
      "-n",
      Namespace,
      "pod",
      name,
      """{.status.conditions[?(@.type=="Ready")].status}"""
    ) == "True"

  /** The proxy's own address inside the cluster. */
  lazy val gateway: String =
    PkiStack.jsonPath(
      k3s,
      "-n",
      "envoy-gateway-system",
      "service",
      "-l",
      "gateway.envoyproxy.io/owning-gateway-name=ankka",
      "{.items[0].spec.clusterIP}"
    )

  /**
   * `times` requests one after another on one connection, as fast as they go: what the features
   * call "at once". One answer per request, in order. A path is sent as written, never normalised.
   */
  def send(
      client: String,
      host: String,
      path: String,
      times: Int = 1,
      method: String = "GET",
      more: Vector[String] = Vector.empty
  ): Vector[Int] = replies(client, host, path, times, method, more).map(_.status)

  /** As `send`, each with whether a service of the installation answered it, or the gateway did. */
  def replies(
      client: String,
      host: String,
      path: String,
      times: Int = 1,
      method: String = "GET",
      more: Vector[String] = Vector.empty
  ): Vector[Reply] =
    val out = exec(
      client,
      Vector("curl", "-sk", "--path-as-is", "--globoff", "-m", "30") ++ resolve(host) ++
        Vector("-X", method) ++ more ++ Vector("-w", "%{http_code} %header{x-instance}\\n") ++
        Vector.fill(times)(Vector("-o", "/dev/null", s"https://$host$path")).flatten
    )
    out.linesIterator
      .map(_.trim.split(' ').toVector)
      .flatMap(p => p.headOption.flatMap(_.toIntOption).map(Reply(_, p.lift(1).exists(_.nonEmpty))))
      .toVector

  /**
   * One request after another from a client until `stopHammering`, in the background, so a moment
   * in which a path is open is a moment in which a request is made.
   */
  def hammer(client: String, host: String, path: String): Unit =
    val request = (Vector("curl", "-sk", "--path-as-is", "-m", "5") ++ resolve(host) ++
      Vector(
        "-o",
        "/dev/null",
        "-w",
        "'%{http_code} %header{x-instance}\\n'",
        s"https://$host$path"
      ))
      .mkString(" ")
    exec(
      client,
      Vector(
        "sh",
        "-c",
        s"rm -f /tmp/stop /tmp/out; (while [ ! -f /tmp/stop ]; do $request; done) >/tmp/out 2>/dev/null </dev/null &"
      )
    ): Unit

  def hammered(client: String): Vector[Reply] =
    exec(client, Vector("cat", "/tmp/out")).linesIterator
      .map(_.trim.split(' ').toVector)
      .flatMap(p => p.headOption.flatMap(_.toIntOption).map(Reply(_, p.lift(1).exists(_.nonEmpty))))
      .toVector

  def stopHammering(client: String): Unit = exec(client, Vector("touch", "/tmp/stop")): Unit

  /** One request, its status line, headers and body. */
  def show(
      client: String,
      host: String,
      path: String,
      more: Vector[String] = Vector.empty
  ): String =
    exec(
      client,
      Vector("curl", "-sik", "--path-as-is", "--globoff", "-m", "30") ++ resolve(host) ++ more ++
        Vector(s"https://$host$path")
    )

  def exec(client: String, command: Vector[String]): String =
    k3s
      .execInContainer(
        (Vector("kubectl", "-n", Namespace, "exec", client, "--") ++ command)*
      )
      .getStdout

  private def resolve(host: String): Vector[String] =
    Vector("--resolve", s"$host:443:$gateway")

  /** Applies manifests through the node's own kubectl, as an installer would. */
  def apply(yaml: String): Unit = EdgeClients.manifest(k3s, yaml)

object EdgeClients:

  /**
   * One answer. `served` when the suite's own process gave it: nothing of the gateway's says so.
   */
  final case class Reply(status: Int, served: Boolean)

  val Namespace: String = "edge-clients"
  val Image: String     = "curlimages/curl:8.10.1"

  def manifest(k3s: K3sContainer, yaml: String): Unit =
    k3s.copyFileToContainer(
      Transferable.of(yaml.getBytes(StandardCharsets.UTF_8)),
      "/tmp/edge.yaml"
    )
    var last = ""
    waitUntil(60.seconds, s"applying, last answer: $last") {
      val r = k3s.execInContainer(
        "kubectl",
        "apply",
        "--server-side",
        "--force-conflicts",
        "-f",
        "/tmp/edge.yaml"
      )
      last = r.getStderr
      if r.getExitCode != 0 then println(s"apply: $last")
      r.getExitCode == 0
    }

  def waitUntil(timeout: FiniteDuration, what: => String)(check: => Boolean): Unit =
    val deadline = System.nanoTime() + timeout.toNanos
    var passed   = false
    while !passed && System.nanoTime() < deadline do
      passed =
        try check
        catch case _: Exception => false
      if !passed then Thread.sleep(1000)
    if !passed then throw new AssertionError(s"$what did not happen within $timeout")

/**
 * The scenarios of one file under `features/edge-protection/`, by name, for a suite that runs some
 * of them and says who runs the rest.
 */
object EdgeScenarios:

  def of(feature: String): Vector[String] =
    val line = """\s*Scenario(?: Outline)?: (.+)""".r
    val file = java.nio.file.Path.of(s"../features/edge-protection/$feature.feature")
    java.nio.file.Files.readString(file).linesIterator.collect { case line(name) => name }.toVector

  /** Every scenario of the file but these, each with the suite that runs it. */
  def allBut(feature: String, run: Set[String], elsewhere: String): Map[String, String] =
    of(feature).filterNot(run).map(_ -> elsewhere).toMap
