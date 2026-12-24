package ankka.http

import ankka.runtime.Observability
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.stream.scaladsl.Source

import java.io.{BufferedReader, ByteArrayInputStream, InputStreamReader}
import java.net.{Socket as TcpSocket, URI}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import scala.concurrent.Await
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * HEAD, answered by a GET route (`features/endpoint-acls/head.feature`): the status and headers the
 * GET has, and no body; decided by the route's ACL; and never by a stream or a socket.
 */
class HeadSuite extends munit.FunSuite:

  private given system: ActorSystem[Nothing] = ActorSystem(
    Behaviors.empty,
    "head-suite",
    com.typesafe.config.ConfigFactory
      .parseString("pekko.actor.provider = local")
      .withFallback(com.typesafe.config.ConfigFactory.load())
  )

  private val runs   = AtomicInteger()
  private val method = AtomicReference("")
  private val closed = AtomicBoolean(false)

  private final class Orders extends HttpEndpoint("/orders"):
    val acl: Acl = Acl.AllowAll
    get("/{id}") { (id: String) =>
      runs.incrementAndGet(): Unit
      method.set(request.method)
      if id == "none" then throw HttpProblem.notFound("no order")
      s"order $id"
    }
    get("/{id}/scan")((_: String) =>
      Streamed(
        "image/png",
        Some(4L),
        new ByteArrayInputStream("scan".getBytes):
          override def close(): Unit = closed.set(true)
      )
    )
    post("/")(() => "placed")
    sse("/live/feed")(() => Source.single("one"))
    socket("/live/events")((_: Socket) => ())
    withAcl(Acl.allowCallers(Callers.service("shop", "web"))) {
      get("/{id}/private")((id: String) =>
        runs.incrementAndGet(): Unit
        id
      )
    }

  private val server = HttpServer.at("127.0.0.1", 0)()
  server.serve(Vector(new Orders), "127.0.0.1", 0, 5.seconds)
  private val port   = server.boundPort.get
  private val client = HttpClient.newHttpClient()

  override def afterAll(): Unit =
    server.stop()
    system.terminate()
    Await.ready(system.whenTerminated, 10.seconds): Unit

  private def send(
      method: String,
      path: String,
      headers: (String, String)*
  ): HttpResponse[String] =
    val request = HttpRequest
      .newBuilder(URI(s"http://127.0.0.1:$port$path"))
      .timeout(java.time.Duration.ofSeconds(5))
      .method(method, HttpRequest.BodyPublishers.noBody())
    headers.foreach((k, v) => request.header(k, v))
    client.send(request.build(), HttpResponse.BodyHandlers.ofString())

  private def told(response: HttpResponse[String]): Map[String, List[String]] =
    response.headers.map.asScala.toMap.view.mapValues(_.asScala.toList).toMap - "date"

  test("a HEAD request to a GET route is answered as the GET is, with no body") {
    val asked = send("GET", "/orders/7")
    runs.set(0)
    val head = send("HEAD", "/orders/7")
    assertEquals((head.statusCode, head.body), (200, ""))
    assertEquals(told(head), told(asked))
    assertEquals(told(head).get("content-length"), Some(List(asked.body.length.toString)))
    assertEquals((runs.get, method.get), (1, "HEAD"), "the handler runs once, and may ask")
  }

  test("nothing of the body is on the wire, and the connection goes on") {
    val wire = TcpSocket("127.0.0.1", port)
    try
      wire.setSoTimeout(5000)
      wire.getOutputStream.write(
        ("HEAD /orders/7 HTTP/1.1\r\nHost: x\r\n\r\n" +
          "HEAD /orders/8 HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n").getBytes
      )
      val lines  = BufferedReader(InputStreamReader(wire.getInputStream))
      val answer = Iterator.continually(lines.readLine()).takeWhile(_ != null).toVector
      assertEquals(answer.count(_.startsWith("HTTP/1.1 200")), 2, answer.toString)
      assert(!answer.exists(_.contains("order ")), answer.toString)
    finally wire.close()
  }

  test("a handler's failure is answered with the GET's status and no body") {
    assertEquals(
      (send("HEAD", "/orders/none").statusCode, send("GET", "/orders/none").statusCode),
      (404, 404)
    )
    assertEquals(send("HEAD", "/orders/none").body, "")
  }

  test("a streamed answer's stream is closed unread") {
    val head = send("HEAD", "/orders/7/scan")
    assertEquals((head.statusCode, head.body), (200, ""))
    assertEquals(told(head).get("content-length"), Some(List("4")))
    assertEquals(told(head).get("content-type"), Some(List("image/png")))
    val deadline = 5.seconds.fromNow
    while !closed.get && deadline.hasTimeLeft() do Thread.sleep(20)
    assert(closed.get, "the stream the handler opened was closed")
  }

  test("a HEAD request is decided by the ACL of the GET route") {
    runs.set(0)
    def from(service: String) =
      send("HEAD", "/orders/7/private", LocalCallers.header(Caller.Service("shop", service)))
    assertEquals(from("billing").statusCode, 403)
    assertEquals(runs.get, 0)
    assertEquals(from("web").statusCode, 200)
  }

  test("a path with no GET route, a stream and a socket have no HEAD") {
    for path <- Vector("/orders/", "/orders/live/feed", "/orders/live/events") do
      assertEquals(send("HEAD", path).statusCode, 405, path)
    assertEquals(send("HEAD", "/orders/7/nothing/here").statusCode, 404)
  }

  test("the span names the GET route") {
    send("HEAD", "/orders/7"): Unit
    val names = Observability(system).names
    val last  = Observability(system).recorder.snapshot().maxBy(_.startedNanos)
    assert(names.nameOf(last.handlerRef).exists(_.startsWith("GET /")), last.toString)
  }
