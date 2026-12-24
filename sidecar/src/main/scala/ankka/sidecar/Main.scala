package ankka.sidecar

import ankka.agent.AgentRuntime
import ankka.auth.oidc.{Oidc, OidcConfig}
import ankka.core.ComponentDescriptor
import ankka.core.BuildInfo
import ankka.http.HttpServer
import ankka.mcp.McpRuntime
import ankka.runtime.{
  StartRefusal,
  Ankka,
  AnkkaService,
  ClusterConfig,
  ProjectionRuntime,
  ServedRoute,
  TimerRuntime
}
import ankka.runtime.leaves.LeaveDesk
import ankka.runtime.remote.Conversation
import io.grpc.ManagedChannelBuilder
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.slf4j.LoggerFactory

/**
 * The sidecar image: ankka's runtime booted from a discovery handshake instead of a Scala builder.
 *
 * It dials the developer's process, then: discover → validate → build remote descriptors, agents
 * and endpoints over a `Conversation` → `Ankka.service` with the same extensions an in-process
 * service registers → start. Everything after discovery is the existing runtime: cluster formation,
 * persistence, projections, timers, observability.
 */
object Main:

  private val log = LoggerFactory.getLogger(getClass)

  def main(args: Array[String]): Unit =
    sys.exit(run())

  /** Returns the exit code, so a test can drive it without `sys.exit` killing the JVM. */
  def run(): Int = run(sys.env)

  /**
   * The same, over an environment a test supplies. The issuers are read first, before anything is
   * started or dialled: a malformed set is every problem logged and exit 1, with nothing else done.
   */
  private[sidecar] def run(env: Map[String, String]): Int =
    readAuth(env) match
      case Left(problems) =>
        log.error(
          problems.mkString("refusing to start: the issuers are misconfigured:\n  - ", "\n  - ", "")
        )
        1
      case Right(auth) =>
        LocalDesk.from(env) match
          case Left(problem) =>
            log.error("refusing to start: {}", problem)
            1
          case Right(desk) => runWith(auth, desk)

  private def runWith(auth: OidcConfig, desk: Option[LeaveDesk.Serving]): Int =
    val config   = LocalDesk.configured(ClusterConfig.load(), desk)
    val settings = Settings.load(config).copy(auth = auth)
    // One ActorSystem for the whole process: the conversation needs a scheduler before the
    // service exists, so the system is created here and handed to the builder.
    val system = ActorSystem(Behaviors.empty[Nothing], "ankka", ClusterConfig.layered(config))
    try runProcess(settings, system, desk.map(_.desk))
    finally desk.foreach(_.stop())

  /** The `ANKKA_AUTH_` named set, read once for the whole process (feature 022). */
  private[sidecar] def readAuth(env: Map[String, String]): Either[Vector[String], OidcConfig] =
    OidcConfig.fromEnv(env)

  /** Dial the developer's process, discover over gRPC, host what it declared. */
  private def runProcess(
      settings: Settings,
      system: ActorSystem[?],
      desk: Option[LeaveDesk]
  ): Int =
    val channel = ManagedChannelBuilder
      .forAddress(settings.processHost, settings.processPort)
      .usePlaintext()
      .build()

    Discovery.discover(channel, settings, BuildInfo.version) match
      case Left(problems) =>
        log.error("refusing to start: {} problem(s)", problems.size)
        // Where the operator reads it, so `ankka services get` shows the first problem as the
        // service's detail; each problem was already logged by discovery.
        StartRefusal.report(problems.mkString("discovery refused:\n  - ", "\n  - ", ""))
        channel.shutdownNow()
        system.terminate()
        1
      case Right(discovered) =>
        try
          val conversation = GrpcConversation(channel, settings)(using system.executionContext)
          val service      = build(discovered, settings, conversation, system, desk = desk)
          // The process is the node: it lives until the service terminates. Returning here would
          // exit the JVM, and coordinated shutdown would have the node leave the cluster it just
          // joined, while still answering HTTP for a moment — which is exactly what happened.
          scala.concurrent.Await
            .ready(service.whenTerminated, scala.concurrent.duration.Duration.Inf)
          0
        catch
          case e: Throwable =>
            log.error("the sidecar failed to start", e)
            channel.shutdownNow()
            system.terminate()
            1

  /**
   * The server a process's routes are served by. It gives no OpenAPI document (feature 067): those
   * routes carry no shapes, and the platform says such a service has none.
   */
  private[sidecar] def httpServer(
      mounted: Vector[ankka.http.HttpEndpoint],
      port: Option[Int]
  ): HttpServer =
    port match
      case Some(port) => HttpServer.at("0.0.0.0", port)(mounted.map(e => _ => e)*).undocumented
      case None       => HttpServer.of(mounted.map(e => _ => e)*).undocumented

  /**
   * What `run` and the tests share: the wiring from a discovered spec, and the conversation that
   * reaches whatever declared it, to a started service.
   */
  def build(
      discovered: Discovery.Discovered,
      settings: Settings,
      conversation: Conversation,
      system: ActorSystem[?],
      models: Models = Models.fromEnv(),
      desk: Option[LeaveDesk] = None
  ): AnkkaService =
    val timers = TimerRuntime()
    // The agent loop is the sidecar's; the process plans, and runs tools. Session memory is an
    // entity of this service, registered only when there is an agent to remember for.
    val agents: Vector[ComponentDescriptor] = discovered.agents.map { c =>
      RemoteAgent
        .spec(c)
        .fold(
          problem => throw IllegalArgumentException(problem),
          spec => RemoteAgent.descriptor(spec, conversation, models, settings.commandTimeout)
        )
    }
    // An autonomous agent's definition is all in discovery: the sidecar runs its loop and keeps its
    // tasks, and asks the process only to run a tool, check a guardrail or check a task rule.
    val autonomousAgents: Vector[ComponentDescriptor] = discovered.autonomousAgents.map(c =>
      RemoteAutonomousAgent.descriptor(c, conversation, models, settings.commandTimeout)
    )
    val agentRuntime = models.default.fold(AgentRuntime())(AgentRuntime.withDefaultModel(_))
    val memory       =
      if agents.isEmpty && autonomousAgents.isEmpty then Vector.empty
      else AgentRuntime.descriptors.toVector
    // A process has no builder to hand a broker to, so the one broker the sidecar knows how to
    // speak is chosen by environment: a producing consumer or a topic-sourced view is refused at
    // startup without it, naming the variable.
    val projections = ProjectionRuntime.fromEnv()
    // One verifier for every authenticated route: built once, so the issuers' keys are fetched and
    // held once, and never at start.
    val authenticated =
      if settings.auth.isEmpty then RemoteEndpoint.NoVerifier
      else Oidc.authenticate(settings.auth)
    val endpoints =
      discovered.endpoints.map(e => RemoteEndpoint.from(e, conversation, settings, authenticated))
    // MCP endpoints (feature 054): served here as a Scala one is, each tool run by the process.
    val mcpEndpoints = discovered.mcpEndpoints.map(e =>
      RemoteMcpEndpoint.from(e, conversation, settings, authenticated)
    )
    // The client keys and the sign-in broker are the MCP runtime's, registered only when an
    // endpoint admits a key or is brokered, so a service that needs neither has no such entities.
    val mcpRuntime =
      Option.when(RemoteMcpEndpoint.needsRuntime(discovered.mcpEndpoints))(McpRuntime())
    val mcpDescriptors =
      mcpRuntime.fold(Vector.empty[ComponentDescriptor])(_ => McpRuntime.descriptors.toVector)
    val served: Vector[ServedRoute] = endpoints.flatMap(_.served) ++ mcpEndpoints.flatMap(_.served)
    if endpoints.exists(_.socketRoutes.nonEmpty) then
      RemoteEndpoint.socketProblems(system.settings.config) match
        case Vector() => ()
        case found    => throw IllegalArgumentException(found.mkString("; "))

    val mounted = endpoints ++ mcpEndpoints
    val open    = httpServer(mounted, sys.env.get("ANKKA_HTTP_PORT").map(_.toInt))
    val http    = desk.fold(open)(open.withDesk)

    // The process's way back in starts first and stops last: extensions start in order, and a
    // projection or a route that reaches the process before the callback server is bound hands it a
    // call it cannot make. A consumer redelivered at a restart was refused on the callback port and
    // left the process's channel backing off for a second, failing every call behind it.
    // A process keeps its own objects (feature 055): its SDK speaks S3 itself, or keeps a directory
    // store whose addresses it serves at /_ankka/storage. So the sidecar builds no store: one built
    // here would never be asked, could refuse to start over a directory it cannot write, and would
    // hide the process's /_ankka/storage.
    val stored = Ankka.service
      .registerAll(discovered.descriptors ++ agents ++ autonomousAgents ++ memory ++ mcpDescriptors)
      .withStorage(ankka.sdk.ObjectStorage.unavailable)
    // Feature 042: the process's handler, run as the runtime runs any other, on one instance.
    val handled =
      if discovered.spec.erasureHandler then
        stored.withErasureHandler(RemoteErasureHandler(conversation, settings.commandTimeout))
      else stored
    val builder = handled
      .withConversation(conversation)
      .withExtension(
        SidecarExtension(
          settings,
          conversation,
          timers,
          served,
          Some(discovered.spec.protocolVersion)
        )
      )
      .withExtension(projections)
      .withExtension(timers)
      .withExtension(agentRuntime)
    mcpRuntime.fold(builder)(builder.withExtension(_)).withExtension(http).startWith(system)
