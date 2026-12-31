package ankka.javasdk.testkit.docs

import ankka.core.graph.GraphJson
import ankka.core.shape.Shape
import ankka.javasdk.bridge.JavaServiceBuilder
import ankka.testkit.LogCapturing

import scala.concurrent.duration.DurationInt

/** The Java samples of the OpenAPI page: what they serve, and that a kit held to it passes. */
class DocsOpenApiSuite extends munit.FunSuite with LogCapturing:

  override val munitTimeout = 3.minutes

  test("the served document holds the greeting route, its summary and its refusal") {
    val document = OpenApiDocs.document()
    assert(document.contains("\"/greetings/{name}\""), document)
    assert(document.contains("A greeting for one name"), document)
    assert(document.contains("nobody has that name"), document)
  }

  test("a kit held to the document closes quietly when every answer is one it names") {
    OpenApiDocs.held()
  }

  test("a route's headers, its events' shape and its need of a token are in the document") {
    val document = JavaServiceBuilder
      .read(Vector.empty, Map.empty, Vector(classOf[OpenApiDocs.Parcels]))
      .httpServer(None)
      .openApi(Map.empty)
      .fold(p => fail(p.mkString("\n")), _.render)
    val json              = GraphJson.parse(document.getBytes("UTF-8")).fold(fail(_), identity)
    def at(keys: String*) =
      keys.foldLeft(json)((j, k) => j.field(k).getOrElse(fail(s"no $k in $document")))
    val events = at("paths", "/parcels/{parcelId}/events", "get")
    assert(events.field("security").isDefined, document)
    val answer = at("paths", "/parcels/{parcelId}/events", "get", "responses", "200", "content")
    assert(Shape.write(answer).contains("#/components/schemas/ParcelMoved"), document)
    val bound = Shape.write(at("paths", "/parcels/{parcelId}/return", "post", "parameters"))
    assert(bound.contains(""""name":"Idempotency-Key","in":"header","required":true"""), bound)
    val read = Shape.write(at("paths", "/parcels/{parcelId}", "get", "parameters"))
    assert(read.contains(""""name":"X-Units","in":"header","required":false"""), read)
  }
