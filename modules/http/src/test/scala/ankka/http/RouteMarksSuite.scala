package ankka.http

import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import com.typesafe.config.ConfigFactory

import scala.concurrent.duration.DurationInt

/**
 * The mark that a route may be used to change something for a person (feature 074), and the two it
 * contradicts: `features/openapi-documents/marks.feature`'s refusals at start are the cases here
 * named after their scenarios.
 */
class RouteMarksSuite extends munit.FunSuite:

  private given system: ActorSystem[Nothing] = ActorSystem(
    Behaviors.empty,
    "route-marks",
    ConfigFactory.parseString("pekko.actor.provider = local").withFallback(ConfigFactory.load())
  )

  override def afterAll(): Unit =
    system.terminate()

  private def refusal(endpoints: HttpEndpoint*): String =
    intercept[IllegalArgumentException](
      HttpServer.at("127.0.0.1", 0)().serve(endpoints.toVector, "127.0.0.1", 0, 5.seconds)
    ).getMessage

  private def marksOf(e: HttpEndpoint): Map[String, Boolean] =
    val all = e.routes.map(Matched.Plain(_, Vector.empty)) ++
      e.streamRoutes.map(Matched.Streaming(_, Vector.empty)) ++
      e.socketRoutes.map(Matched.Socket(_, Vector.empty))
    all.map(_.facts(e)).map(f => f.name -> f.changesForPerson).toMap

  private final class Orders extends HttpEndpoint("/orders"):
    val acl: Acl = Acl.AllowAll
    post("/")(() => "placed")
    changingForPerson {
      post("/confirm")(() => "confirmed")
      postBody("/note")((_: String) => "noted")
      postStream("/file")((_: StreamedBody) => "kept")
      sse("/feed")(() => org.apache.pekko.stream.scaladsl.Source.empty[String])
      socket("/live")((_: Socket) => ())
    }
    delete("/")(() => "gone")

  test("the mark scopes the routes declared in it and ends with its scope, and no socket has it") {
    assertEquals(
      marksOf(Orders()),
      Map(
        "POST /orders/"        -> false,
        "POST /orders/confirm" -> true,
        "POST /orders/note"    -> true,
        "POST /orders/file"    -> true,
        "GET /orders/feed"     -> true,
        "SOCKET /orders/live"  -> false,
        "DELETE /orders/"      -> false
      )
    )
  }

  test("a mark stated for an endpoint applies to every route in it but a socket") {
    final class Changes extends HttpEndpoint("/changes"):
      val acl: Acl                           = Acl.AllowAll
      override def changesForPerson: Boolean = true
      post("/")(() => "changed")
      put("/")(() => "changed")
      socket("/live")((_: Socket) => ())
    assertEquals(
      marksOf(Changes()),
      Map("POST /changes/" -> true, "PUT /changes/" -> true, "SOCKET /changes/live" -> false)
    )
  }

  private def assertNames(message: String, route: String, marks: String*): Unit =
    val line = message.linesIterator.find(_.contains(route)).getOrElse(fail(message))
    marks.foreach(mark => assert(line.contains(mark), line))

  test(
    "a route marked as changing for a person and as only reading is refused when the service starts"
  ) {
    final class Players extends HttpEndpoint("/players"):
      val acl: Acl = Acl.AllowAll
      onlyReading(changingForPerson(post("/search")(() => "found")))
      post("/")(() => "made")
    val message = refusal(Players())
    assertNames(message, "POST /players/search", "only reading", "changing for a person")
    assertEquals(message.linesIterator.size, 2, message)
  }

  test(
    "a route marked as changing for a person and as refusing acting services is refused when the " +
      "service starts"
  ) {
    final class Players extends HttpEndpoint("/players"):
      val acl: Acl = Acl.AllowAll
      refusingActingServices(changingForPerson(post("/me")(() => "me")))
    assertNames(refusal(Players()), "POST /players/me", "refuses acting", "changing for a person")
  }

  test("a mark an endpoint states contradicts one a route of it states, whichever says which") {
    final class Reads extends HttpEndpoint("/reads"):
      val acl: Acl                    = Acl.AllowAll
      override def onlyReads: Boolean = true
      changingForPerson(post("/one")(() => "one"))
    final class Changes extends HttpEndpoint("/changes"):
      val acl: Acl                           = Acl.AllowAll
      override def changesForPerson: Boolean = true
      refusingActingServices {
        sse("/two")(() => org.apache.pekko.stream.scaladsl.Source.empty[String])
      }
    val message = refusal(Reads(), Changes())
    assertNames(message, "POST /reads/one", "only reading")
    assertNames(message, "GET /changes/two", "refuses acting services")
  }
