package ankka.controlplane.leaves

import ankka.controlplane.ControlPlane
import ankka.http.{Acl, EndpointClients}
import ankka.testkit.LogCapturing

import scala.concurrent.duration.DurationInt

/**
 * A service reads what the person reads (feature 073, SC-001): every GET of the control plane,
 * asked with the person's own token and with one under their leave, is answered alike. The routes
 * are the control plane's own list, so one added tomorrow is held to it unlisted.
 */
class LeaveReadsAsPersonSuite extends munit.FunSuite with LogCapturing:

  override val munitTimeout = 3.minutes

  private val world = LeavesHarness()
  import world.cp

  override def beforeAll(): Unit = cp.start()
  override def afterAll(): Unit  = cp.stop()

  /** Routes that are not a person's to read, each with why. */
  private val notAPersons = Map(
    "GET /leaves"                   -> "a leave lists no leaves (FR-015)",
    "GET /leaves/answer/{code}"     -> "a leave answers no request (FR-015)",
    "GET /leaves/{leaveId}/reads"   -> "a leave reads no counts (FR-015)",
    "GET /leaves/{leaveId}/changes" -> "nor of changes",
    "GET /leaves/requests/{code}"   -> "a service's, by its certificate",
    "GET /internal/erasure-log"     -> "the keyring's, by its certificate",
    "GET /auth/whoami"              -> "says the email of the token itself: held to below",
    "GET /.well-known/jwks.json"    -> "public"
  )

  private def readings: Seq[String] =
    ControlPlane
      .endpoints(Acl.DenyAll, auth = Some(cp.identity.config()))
      .map(_(EndpointClients.unavailable))
      .flatMap(e => e.routes.filter(_.method == "GET").map(r => e.prefix + r.template.render))
      .map(_.stripSuffix("/"))
      .distinct

  test("every reading is answered to a service as it is to the person who gave it leave") {
    cp.organization("acme", "olga")
    cp.project("shop", "acme", "olga")
    cp.project("meetings", "acme", "olga")
    world.deploy("meetings", "smith", "olga")
    cp.member("ada", "acme", "olga")
    val token = world.tokenUnder(world.granted("meetings", "smith", "ada", "meeting-42"))

    val names = Map(
      "organizationId" -> "acme",
      "projectId"      -> "meetings",
      "name"           -> "smith",
      "service"        -> "smith"
    )
    val asked = readings.filterNot(r => notAPersons.contains(s"GET $r"))
    // Everything of one that exists, then of one the person may not see: a refusal is alike too.
    val differing = for
      route <- asked
      ids   <- Vector(names, names + ("organizationId" -> "globex") + ("projectId" -> "ledger"))
      path = "\\{([^}]*)\\}".r
        .replaceAllIn(route, m => ids.getOrElse(m.group(1).stripSuffix("..."), "absent"))
      (hers, its) = alike(path, token)
      if hers != its
    yield s"GET $route as $path\n  the person: $hers\n  the service: $its"
    assert(asked.size > 25, asked.toString)
    assertEquals(differing.mkString("\n"), "")
  }

  test("whoami says the person and their organizations, and no email") {
    cp.organization("initech", "ivy")
    cp.project("tools", "initech", "ivy")
    world.deploy("tools", "helper", "ivy")
    cp.member("eve", "initech", "ivy")
    val token = world.tokenUnder(world.granted("tools", "helper", "eve", "meeting-43"))
    val hers  = cp.eventually("eve is listed in initech") {
      val (_, body) = cp.send("GET", "/auth/whoami", as = "eve")
      Option.when(body.contains("initech"))(body)
    }
    val (status, its) = world.under(token, "GET", "/auth/whoami")
    assertEquals(status, 200, its)
    assert(!its.contains("@"), its)
    val json = com.fasterxml.jackson.databind.ObjectMapper()
    Vector("subject", "organizations").foreach { field =>
      assert(json.readTree(hers).has(field), hers)
      assertEquals(json.readTree(its).get(field), json.readTree(hers).get(field), field)
    }
  }

  /** Both answers, asked again when a listing moved between the two. */
  private def alike(path: String, token: String) =
    def both = (cp.send("GET", path, as = "ada"), world.under(token, "GET", path))
    Iterator
      .continually {
        val answers = both
        if answers._1 != answers._2 then Thread.sleep(300)
        answers
      }
      .take(5)
      .dropWhile((a, b) => a != b)
      .nextOption()
      .getOrElse(both)
