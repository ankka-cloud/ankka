package ankka.http

import ankka.sdk.ServiceRef
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.http.scaladsl.model.headers.RawHeader
import org.apache.pekko.http.scaladsl.model.{ContentTypes, HttpEntity, HttpMethods, HttpRequest}
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString

import java.io.{BufferedReader, ByteArrayInputStream, InputStreamReader}
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.Await
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*

/**
 * A body still being sent when the token it came under ends (feature 074): whoever sends it decides
 * how long it takes, so it is the read that ends it.
 */
class LeaveBodySuite extends munit.FunSuite:

  private given system: ActorSystem[Nothing] = ActorSystem(
    Behaviors.empty,
    "leave-body-suite",
    com.typesafe.config.ConfigFactory
      .parseString("pekko.actor.provider = local")
      .withFallback(com.typesafe.config.ConfigFactory.load())
  )

  private given scala.concurrent.ExecutionContext = system.executionContext

  override def afterAll(): Unit =
    system.terminate()
    Await.ready(system.whenTerminated, 10.seconds): Unit

  private val ends  = Instant.parse("2026-12-27T10:01:00Z")
  private val leave = VerifiedLeave(
    "ada",
    None,
    MachineTokenSigner.PersonIssuer,
    Acting("meetings", "smith", "l1", "meeting-43"),
    None,
    ends
  )

  test("a body is read until a minute past the token's end, and not after") {
    var now  = ends.plusSeconds(59)
    val body = LeaveBody(ByteArrayInputStream("abcdef".getBytes), leave, () => now)
    assertEquals(body.read(), 'a'.toInt)
    assertEquals(body.read(new Array[Byte](2)), 2)
    now = ends.plusSeconds(60)
    assertEquals(intercept[HttpProblem](body.read()).status, 401)
    assertEquals(intercept[HttpProblem](body.readAllBytes()).status, 401)
  }

  test("the end of a body that arrived whole is told, however late it is asked for") {
    val body =
      LeaveBody(ByteArrayInputStream(Array.empty[Byte]), leave, () => ends.plusSeconds(600))
    assertEquals((body.read(), body.readAllBytes().length), (-1, 0))
  }

  private val issuer  = "https://api.example.test"
  private val signer  = MachineTokenSigner()
  private val applied = ConcurrentLinkedQueue[String]()

  /** Applies each line as it reads it. */
  private final class Lines extends HttpEndpoint("/lines"):
    val acl: Acl =
      Acl.Authenticate(c => AuthDecision.Allow(Principal("ada", acting = c.leave.map(_.acting))))
    changingForPerson {
      postStream("/") { (body: StreamedBody) =>
        val lines = BufferedReader(InputStreamReader(body.body))
        Iterator.continually(lines.readLine()).takeWhile(_ != null).foreach(applied.add(_): Unit)
        "applied"
      }
    }

  test("a line sent after the token is over is not applied, and the request is refused") {
    val router = Router(
      Vector(new Lines),
      30.seconds,
      CallerSource(
        None,
        Some(MachineTokens.withKeys(issuer, Map(signer.kid -> signer.publicKey))),
        true
      ),
      acting = ActingSource.fixed(ActingStanding(self = Some(ServiceRef("shop", "core"))))
    )
    // Over, with the minute for clocks, four to five seconds from now.
    val token = signer.sign(
      signer.leaveClaims(
        issuer,
        now = Instant.now().minusSeconds(115),
        lifetime = 60,
        leave =
          Some(MachineTokenSigner.leave(allows = "change", services = Some(Vector("shop/core"))))
      )
    )
    val sent = Source
      .single(ByteString("first\n"))
      .concat(Source.single(ByteString("second\n")).initialDelay(6.seconds))
    val answer = Await.result(
      router.handle(
        HttpRequest(
          HttpMethods.POST,
          "/lines",
          entity = HttpEntity.Chunked.fromData(ContentTypes.`application/octet-stream`, sent)
        ).withHeaders(RawHeader("Authorization", s"Bearer $token"))
      ),
      15.seconds
    )
    assertEquals(answer.status.intValue, 401)
    assertEquals(applied.asScala.toVector, Vector("first"))
    answer.discardEntityBytes(): Unit
  }
