package ankka.http

import ankka.auth.oidc.{Oidc, OidcConfig, OidcVerifier, TestIssuer}
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.http.scaladsl.model.HttpRequest
import org.apache.pekko.http.scaladsl.model.headers.RawHeader

import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.{Await, ExecutionContext}
import scala.concurrent.duration.DurationInt

/**
 * A token under a leave at a route that authenticates (feature 073): the person is its principal,
 * under the name this service lists their issuer by, with the acting service beside them; where the
 * issuer is not listed it is no token of this service's.
 */
class OidcLeaveSuite extends munit.FunSuite:

  private given system: ActorSystem[Nothing] = ActorSystem(Behaviors.empty, "oidc-leave-suite")
  private given ExecutionContext             = system.executionContext

  private val people   = TestIssuer(name = "ankka", defaultAudience = "shop")
  private val platform = "https://api.example.test"
  private val signer   = MachineTokenSigner()
  private val seen     = AtomicReference[Option[Principal]](None)

  override def afterAll(): Unit =
    people.stop()
    system.terminate()
    Await.ready(system.whenTerminated, 10.seconds): Unit

  private final class Orders extends HttpEndpoint("/orders"):
    private val config = OidcConfig(Vector(people.asIssuer()))
    val acl: Acl       =
      Oidc.authenticate(new OidcVerifier(config, _ => people.keySource()), config.realm)
    get("/")(() =>
      seen.set(Some(principal))
      "all"
    )

  private val callers = CallerSource(
    None,
    Some(MachineTokens.withKeys(platform, Map(signer.kid -> signer.publicKey))),
    clientCertificates = true
  )
  private val router = Router(Vector(new Orders), 5.seconds, callers)

  private def underLeave(issuer: String): String =
    signer.sign(
      signer.leaveClaims(platform, leave = Some(MachineTokenSigner.leave(issuer = issuer)))
    )

  private def answered(token: String): (Int, Option[String]) =
    seen.set(None)
    val request =
      HttpRequest(uri = "/orders/").withHeaders(RawHeader("Authorization", s"Bearer $token"))
    val response = Await.result(router.handle(request), 10.seconds)
    (
      response.status.intValue,
      response.headers.find(_.lowercaseName == "www-authenticate").map(_.value)
    )

  test(
    "a service that lists the person's issuer reads the person, and the service acting for them"
  ) {
    assertEquals(answered(underLeave(people.issuer))._1, 200)
    assertEquals(
      seen.get,
      Some(
        Principal(
          "ada",
          name = Some("Ada Owner"),
          issuer = Some("ankka"),
          acting = Some(Acting("meetings", "smith", "leave-1", "meeting-42", "read"))
        )
      )
    )
    assertEquals(seen.get.flatMap(_.acting).map(_.readOnly), Some(true))
  }

  test("a service that does not list the person's issuer challenges it") {
    val (status, challenge) = answered(underLeave("https://auth.example.test/realms/strangers"))
    assertEquals(status, 401)
    assertEquals(
      challenge,
      Some(
        """Bearer realm="ankka", error="invalid_token", error_description="issuer not accepted""""
      )
    )
    assertEquals(seen.get, None)
  }

  test("a leave token nobody here signed is challenged as any unknown token is") {
    val forged = MachineTokenSigner()
    val token  = forged.sign(
      forged.leaveClaims(platform, leave = Some(MachineTokenSigner.leave(issuer = people.issuer)))
    )
    assertEquals(answered(token)._1, 401)
    assertEquals(seen.get, None)
  }

  test("a person's own token names no acting service") {
    assertEquals(answered(people.token("ada", roles = Set("buyer")))._1, 200)
    assertEquals(
      seen.get.map(p => (p.subject, p.roles, p.acting)),
      Some(("ada", Set("buyer"), None))
    )
  }

  test("a person a test names is admitted where a token is, and only by this process's secret") {
    def named(header: (String, String)): Int =
      seen.set(None)
      val request = HttpRequest(uri = "/orders/").withHeaders(RawHeader(header._1, header._2))
      Await.result(router.handle(request), 10.seconds).status.intValue
    val header = LocalPrincipals.header(Principal("grace", roles = Set("buyer")))
    assertEquals(named(header), 200)
    assertEquals(seen.get.map(_.subject), Some("grace"))
    val encoded = header._2.split(' ')(1)
    assertEquals(named(header._1 -> s"not-the-token $encoded"), 401)
    assertEquals(
      new CallerSource(callers.self, tls = true, None).principalOf(
        HttpRequest().withHeaders(RawHeader(header._1, header._2))
      ),
      None
    )
  }
