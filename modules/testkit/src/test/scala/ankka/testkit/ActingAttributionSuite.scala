package ankka.testkit

import ankka.core.*
import ankka.core.Serializers.given
import ankka.http.*
import ankka.runtime.Observability
import ankka.sdk.*

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}

/**
 * What a service does for a person is recorded as the person's, with the service and its reference
 * beside them, and its request's trace names it (feature 073: `features/leaves/routes.feature`).
 */
class ActingAttributionSuite extends munit.FunSuite with LogCapturing:
  import ActingAttributionSuite.*

  private object Tokens extends TokenAuthenticator:
    def authorizationServers: Vector[String]         = Vector.empty
    def apply(context: RequestContext): AuthDecision = AuthDecision.Unauthenticated("realm=\"o\"")

  private final class Orders(clients: EndpointClients) extends HttpEndpoint("/orders"):
    val acl: Acl = Acl.Authenticate(Tokens)
    onlyReading {
      get("/{id}/viewed")((id: String) =>
        clients.componentClient.forEventSourcedEntity(EntityId(id)).call(Views.view).invoke()
      )
    }

  private var testKit: AnkkaTestKit = null

  override def beforeAll(): Unit =
    testKit = AnkkaTestKit.start(
      Seq(Views.descriptor),
      Seq(HttpServer.at("127.0.0.1", 0)(clients => Orders(clients)))
    )

  override def afterAll(): Unit = if testKit != null then testKit.stop()

  private def viewed(id: String, header: (String, String)): String =
    val base     = testKit.service.boundAddresses.find(_.startsWith("http")).get
    val request  = HttpRequest.newBuilder(URI.create(s"$base/orders/$id/viewed"))
    val response = HttpClient
      .newHttpClient()
      .send(request.header(header._1, header._2).build(), HttpResponse.BodyHandlers.ofString())
    assertEquals(response.statusCode, 200, response.body)
    response.body

  private def seen(id: String): Vector[String] =
    testKit.componentClient
      .forEventSourcedEntity(EntityId(id))
      .call(Views.list)
      .invoke()
      .by

  test(
    "an event recorded under a leave names the person, the service and the reference, on replay too"
  ) {
    viewed("o1", testKit.asActing("ada", "meetings", "smith", "meeting-42")): Unit
    viewed("o1", testKit.asPerson("grace")): Unit
    val expected = Vector(
      "ada by meetings/smith for meeting-42; ada by meetings/smith for meeting-42",
      "grace; grace"
    )
    assertEquals(seen("o1"), expected)
    testKit.restartService()
    assertEquals(seen("o1"), expected)
  }

  test(
    "the trace of the request names the acting service and the leave, and a person's own does not"
  ) {
    def attributesOf(header: (String, String)): Map[String, String] =
      val recorder = Observability(testKit.service.system).recorder
      val before   = recorder.snapshot().map(_.spanId).toSet
      viewed("o2", header): Unit
      val names = Observability(testKit.service.system).names
      recorder
        .snapshot()
        .filterNot(s => before(s.spanId))
        .find(s => names.nameOf(s.componentRef).contains("http"))
        .getOrElse(fail("no request span"))
        .attributes
    val acting = attributesOf(testKit.asActing("ada", "meetings", "smith", "meeting-42"))
    assertEquals(acting.get("acting"), Some("meetings/smith"))
    assertEquals(acting.get("leave"), Some("leave-meeting-42"))
    val own = attributesOf(testKit.asPerson("ada"))
    assertEquals((own.get("acting"), own.get("leave")), (None, None))
  }

object ActingAttributionSuite:
  final case class Viewed(by: String)
  final case class Seen(by: Vector[String])

  private def told(attribution: Option[String], acting: Option[ActingAttribution]): String =
    attribution.getOrElse("nobody") +
      acting.fold("")(a => s" by ${a.project}/${a.service} for ${a.reference}")

  /** Keeps what its command was told and, as it folds, what the event's record says. */
  final class Views(context: EventSourcedEntityContext) extends EventSourcedEntity[Seen, Viewed]:
    def emptyState: Seen                = Seen(Vector.empty)
    def applyEvent(event: Viewed): Seen =
      Seen(
        currentState.by :+ s"${event.by}; ${told(eventContext.attribution, eventContext.acting)}"
      )
    def view: Effect[String] =
      effects
        .persist(Viewed(told(commandContext.attribution, commandContext.acting)))
        .thenReply(_ => context.entityId.toString)
    def list: ReadOnlyEffect[Seen] = effects.reply(currentState)

  object Views
      extends EventSourcedEntity.Companion[Views, Seen, Viewed](
        componentId = ComponentId("acting-views"),
        stateSerializer = Codecs.serializer[Seen]("acting-seen"),
        eventSerializer = Codecs.serializer[Viewed]("acting-viewed")
      ):
    def create(context: EventSourcedEntityContext): Views = Views(context)
    val view                                              = command("view")(_.view)
    val list                                              = query("list")(_.list)
