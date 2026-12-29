package ankka.http

import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.stream.scaladsl.Source

import java.io.InputStream
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.util.concurrent.{CompletableFuture, TimeUnit}
import scala.concurrent.Await
import scala.concurrent.duration.*

/** A stream answered under a leave ends with the token that opened it (feature 073, FR-048). */
class StreamRevocationSuite extends munit.FunSuite:

  private given system: ActorSystem[Nothing] = ActorSystem(
    Behaviors.empty,
    "stream-revocation-suite",
    com.typesafe.config.ConfigFactory
      .parseString("pekko.actor.provider = local")
      .withFallback(com.typesafe.config.ConfigFactory.load())
  )

  private val issuer = "https://api.example.test"
  private val signer = MachineTokenSigner()

  private val people =
    Acl.Authenticate(c => AuthDecision.Allow(Principal("ada", acting = c.leave.map(_.acting))))

  private final class Endless extends InputStream:
    def read(): Int =
      Thread.sleep(50)
      'a'.toInt
    override def read(into: Array[Byte], from: Int, length: Int): Int =
      into(from) = read().toByte
      1

  private final class Orders extends HttpEndpoint("/orders"):
    val acl: Acl = people
    sse("/feed")(() => Source.tick(0.millis, 100.millis, "order").mapMaterializedValue(_ => ()))
    get("/export")(() => Streamed("text/plain", None, new Endless))

  private val server = HttpServer
    .at("127.0.0.1", 0)()
    .withMachines(MachineTokens.withKeys(issuer, Map(signer.kid -> signer.publicKey)))
    .withActing(new ActingSource:
      def standing: ActingStanding =
        ActingStanding(self = Some(ankka.sdk.ServiceRef("shop", "orders"))))
  server.serve(Vector(new Orders), "127.0.0.1", 0, 5.seconds)

  override def afterAll(): Unit =
    server.stop()
    system.terminate()
    Await.ready(system.whenTerminated, 10.seconds): Unit

  private def open(path: String, bearer: Option[String]): CompletableFuture[Int] =
    val request = HttpRequest.newBuilder(URI(s"http://127.0.0.1:${server.boundPort.get}$path"))
    bearer.foreach(t => request.header("Authorization", s"Bearer $t"))
    val response =
      HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofInputStream())
    assertEquals(response.statusCode, 200)
    CompletableFuture.supplyAsync { () =>
      var read = 0
      try while response.body.read() >= 0 do read += 1
      catch case _: java.io.IOException => ()
      read
    }

  for path <- Vector("/orders/feed", "/orders/export") do
    test(s"$path ends when the token that opened it does, and the person's own goes on") {
      val token = signer.sign(signer.leaveClaims(issuer, lifetime = 2))
      val began = System.nanoTime()
      val under = open(path, Some(token))
      val own   = open(path, None)
      assert(under.get(10, TimeUnit.SECONDS) > 0, "something was read before it ended")
      val lasted = (System.nanoTime() - began).nanos
      assert(lasted > 500.millis && lasted < 5.seconds, lasted.toString)
      assert(!own.isDone, "the stream the person's own token opened goes on")
    }

  test("a stream opened under a leave that allows changes ends at its token's own expiry") {
    val token = signer.sign(
      signer.leaveClaims(
        issuer,
        lifetime = 2,
        leave =
          Some(MachineTokenSigner.leave(allows = "change", services = Some(Vector("shop/orders"))))
      )
    )
    val began = System.nanoTime()
    assert(open("/orders/feed", Some(token)).get(10, TimeUnit.SECONDS) > 0)
    val lasted = (System.nanoTime() - began).nanos
    assert(lasted > 500.millis && lasted < 5.seconds, lasted.toString)
  }
