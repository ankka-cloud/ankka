package ankka.controlplane.leaves

import ankka.auth.oidc.Oidc
import ankka.controlplane.api.{ChangeReport, LeaveTotals}
import ankka.controlplane.api.Wire.given
import ankka.core.*
import ankka.core.Serializers.given
import ankka.http.*
import ankka.sdk.*
import com.github.plokhotnyuk.jsoniter_scala.core.writeToString
import ankka.testkit.AnkkaTestKit

import org.apache.pekko.NotUsed
import org.apache.pekko.stream.scaladsl.Source

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.util.concurrent.{CompletableFuture, ConcurrentLinkedQueue, TimeUnit}
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*

/** What a handler of a named service was told, by the route that ran it. */
final case class Told(service: String, route: String, principal: Option[Principal])

/**
 * The services a feature names in a leave that allows changes (feature 074): `core`, `orders`,
 * `kiln` and `results`, each a server of its own beside the control plane, verifying the control
 * plane's tokens by its published keys as every service does. Which project each is of is the
 * scenario's to say.
 */
final class NamedServices(world: LeavesHarness):

  private val told = ConcurrentLinkedQueue[Told]()

  /** What each service knows of itself and its organization, read on every request. */
  @volatile private var standings = Map.empty[String, ActingStanding]

  /** Whether `core`'s marked route records an event, through the clients its server was given. */
  @volatile var recording: Boolean                       = false
  @volatile private var clients: Option[EndpointClients] = None

  /** What each service counts of the changes it is asked for, as its server counts them. */
  private lazy val counts: Map[String, ChangeCounts] =
    endpoints.map((name, _) => name -> ChangeCounts(world.clock))

  private lazy val people: Acl = Oidc.authenticate(world.cp.identity.verifier(), "ankka")

  private abstract class Serving(service: String, prefix: String) extends HttpEndpoint(prefix):
    lazy val acl: Acl                         = people
    protected def tell(route: String): String =
      told.add(Told(service, route, request.principal)): Unit
      route

  private final class Changes extends Serving("core", "/changes"):
    changingForPerson(post("/") { () =>
      if recording then
        clients
          .getOrElse(sys.error("not started"))
          .componentClient
          .forEventSourcedEntity(EntityId("changes"))
          .call(Recorded.change)
          .invoke(): Unit
      tell("POST /changes")
    })
    get("/")(() => tell("GET /changes"))
    onlyReading(post("/search")(() => tell("POST /changes/search")))
    refusingActingServices(post("/mine")(() => tell("POST /changes/mine")))
    sse("/feed") { () =>
      tell("GET /changes/feed"): Unit
      Source.tick(0.seconds, 100.millis, "still").mapMaterializedValue(_ => NotUsed)
    }

  private final class Settings extends Serving("core", "/settings"):
    post("/")(() => tell("POST /settings"))

  private final class Orders extends Serving("orders", "/orders"):
    changingForPerson(post("/")(() => tell("POST /orders")))
    get("/")(() => tell("GET /orders"))

  private final class Firings extends Serving("kiln", "/firings"):
    changingForPerson(post("/")(() => tell("POST /firings")))

  private final class Results extends Serving("results", "/results"):
    changingForPerson(post("/")(() => tell("POST /results")))
    get("/")(() => tell("GET /results"))

  private val endpoints: Map[String, Vector[() => HttpEndpoint]] = Map(
    "core"    -> Vector(() => Changes(), () => Settings()),
    "orders"  -> Vector(() => Orders()),
    "kiln"    -> Vector(() => Firings()),
    "results" -> Vector(() => Results())
  )

  private var kit: AnkkaTestKit = null
  private lazy val servers      = endpoints.map { (name, made) =>
    name -> HttpServer
      .at("127.0.0.1", 0)(
        made.map(make =>
          (given_ : EndpointClients) =>
            clients = Some(given_)
            make()
        )*
      )
      .withChangeCounts(counts(name))
      .withMachines(
        // Holding the keys: one that fetches them challenges the first token under a new key, which
        // `LeaveEndingFeatures` has a service do.
        MachineTokens(
          PlatformTokens.signedHere(
            world.cp.machineSettings.issuer,
            () => world.cp.machineKeys.keys.map(k => k.kid -> k.publicKey).toMap,
            world.cp.identity.clock
          )
        )
      )
      .withActing(new ActingSource:
        def standing: ActingStanding = standings.getOrElse(name, ActingStanding()))
  }
  private val http = HttpClient.newHttpClient()

  def start(): Unit = kit = AnkkaTestKit.start(Seq(Recorded.descriptor), servers.values.toSeq)
  def stop(): Unit  = if kit != null then kit.stop()

  /** A scenario begins: no service is anyone's, and no handler has run. */
  def begin(): Unit =
    // What the last scenario did not report is no part of this one.
    counts.values.foreach(_.report(_ => true))
    standings = Map.empty
    recording = false
    told.clear()

  /**
   * Every service tells the control plane what it counted, as itself, as one does while it runs.
   */
  def report(): Unit =
    for (name, held) <- counts; self <- standings.get(name).flatMap(_.self) do
      held.report { totals =>
        totals.groupBy(_.run).forall { (run, of) =>
          val told = of.map(t => LeaveTotals(t.leave, t.answered, t.refused, t.first, t.last))
          val sent = world.cp.sendAsService(
            "POST",
            "/leaves/changes",
            Some(writeToString(ChangeReport(run, told))),
            self.project,
            self.name
          )
          if sent._1 != 204 then sys.error(s"$name's report: $sent")
          true
        }
      }

  /** Whom each event `core` recorded is attributed to, by the events' own records. */
  def recorded: Vector[String] =
    kit.componentClient
      .forEventSourcedEntity(EntityId("changes"))
      .call(Recorded.list)
      .invoke()
      .by

  /** `name` is a service of `project`, of an organization that stands so. */
  def is(name: String, project: String, standing: ActingStanding = ActingStanding()): Unit =
    if !endpoints.contains(name) then sys.error(s"no service '$name' is served here")
    standings += name -> standing.copy(self = Some(ServiceRef(project, name)))

  /** The route a feature writes as `POST /changes`, as the service declares it. */
  def declared(name: String, route: String): RouteFacts =
    val found = endpoints(name).map(_()).flatMap { endpoint =>
      endpoint.routes.map(r =>
        RouteFacts(
          s"${r.method} ${(endpoint.prefix + r.template.render).stripSuffix("/")}",
          reads = r.onlyReads.contains(true) || r.method == "GET",
          refusesActing = r.refusesActing.contains(true),
          changesForPerson = r.changesForPerson.contains(true)
        )
      )
    }
    val streams = endpoints(name)
      .map(_())
      .flatMap(e =>
        e.streamRoutes.map(r =>
          RouteFacts(
            s"${r.method} ${e.prefix + r.template.render}",
            reads = r.method == "GET",
            refusesActing = false
          )
        )
      )
    (found ++ streams)
      .find(_.name == route)
      .getOrElse(sys.error(s"$name has no $route, only $found"))

  /** A request to a route, with a token, from the service that sends it. */
  def send(name: String, route: String, token: String, from: Caller): (Int, String) =
    begun(name, route, token, from).get(20, TimeUnit.SECONDS)

  /** The same, answered when the whole of it has arrived: for a stream, when the stream ends. */
  def begun(
      name: String,
      route: String,
      token: String,
      from: Caller
  ): CompletableFuture[(Int, String)] =
    val Array(method, path) = route.split(' '): @unchecked
    val (header, value)     = kit.asCaller(from)
    val port                = servers(name).boundPort.getOrElse(sys.error(s"$name is not bound"))
    val request             = HttpRequest
      .newBuilder(URI(s"http://127.0.0.1:$port$path"))
      .header("Authorization", s"Bearer $token")
      .header(header, value)
      .method(method, HttpRequest.BodyPublishers.noBody())
      .build()
    http
      .sendAsync(request, HttpResponse.BodyHandlers.ofString())
      .thenApply(sent => (sent.statusCode, sent.body))

  def ran: Vector[Told] = told.asScala.toVector

/** What a change of `core` records: an event, which carries no more than that there was one. */
final class Recorded extends EventSourcedEntity[Recorded.Events, Recorded.Changed]:
  def emptyState: Recorded.Events                          = Recorded.Events(Vector.empty)
  def applyEvent(event: Recorded.Changed): Recorded.Events =
    val by = eventContext.attribution.getOrElse("nobody")
    Recorded.Events(
      currentState.by :+ eventContext.acting
        .fold(by)(a => s"$by by ${a.project}/${a.service} for ${a.reference}")
    )
  def change: Effect[Done] = effects.persist(Recorded.Changed(1)).thenReply(_ => Done)
  def list: ReadOnlyEffect[Recorded.Events] = effects.reply(currentState)

object Recorded
    extends EventSourcedEntity.Companion[Recorded, Recorded.Events, Recorded.Changed](
      componentId = ComponentId("named-changes"),
      stateSerializer = Codecs.serializer[Recorded.Events]("named-changes-state"),
      eventSerializer = Codecs.serializer[Recorded.Changed]("named-changed")
    ):
  final case class Changed(times: Int)
  final case class Events(by: Vector[String])
  def create(context: EventSourcedEntityContext): Recorded = Recorded()
  val change                                               = command("change")(_.change)
  val list                                                 = query("list")(_.list)
