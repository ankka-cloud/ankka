package ankka.runtime.leaves

import ankka.core.ErrorCode
import ankka.runtime.{ControlPlaneHttp, LocalCallerToken, ServiceIdentity}
import ankka.sdk.*
import com.github.plokhotnyuk.jsoniter_scala.core.{readFromArray, writeToArray, JsonValueCodec}
import com.github.plokhotnyuk.jsoniter_scala.macros.{named, CodecMakerConfig, JsonCodecMaker}
import com.typesafe.config.Config

import java.net.URI
import java.net.http.{HttpRequest, HttpResponse}
import java.time.{Clock, Duration}
import java.util.concurrent.ConcurrentHashMap
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

/**
 * `Leaves` over the control plane's routes (feature 073), as this service: its certificate says who
 * asks, or, outside a cluster, the header the desk reads. One token is kept per leave, in memory,
 * and handed out until ten seconds before its life ends.
 */
private[ankka] final class ControlPlaneLeaves(
    plane: ControlPlaneHttp,
    services: => ServiceClients,
    /** Who asks, where no certificate says: a header, and nothing under TLS. */
    local: Option[(String, String)],
    clock: Clock = Clock.systemUTC()
) extends Leaves:
  import ControlPlaneLeaves.*
  import LeaveWire.given

  private val tokens = ConcurrentHashMap[String, LeaveToken]()

  def ask(terms: LeaveTerms): LeaveRequest =
    val body = LeaveWire.Terms(
      terms.allows,
      terms.organizations,
      terms.reference,
      terms.lasts.map(_.toSeconds),
      Option.when(terms.services.nonEmpty)(
        terms.services.map(s => LeaveWire.Service(s.project, s.name))
      )
    )
    val asked = read[LeaveWire.Requested](send("POST", "/leaves", Some(writeToArray(body))))
    LeaveRequest(asked.code, asked.address, asked.openUntil)

  def outcome(code: String): LeaveOutcome =
    val said =
      read[LeaveWire.Outcome](send("GET", s"/leaves/requests/${segment(code)}"))
    (said.state, said.leave, said.person, said.bound) match
      case ("open", _, _, _)                                 => LeaveOutcome.Open
      case ("given", Some(leave), Some(person), Some(until)) =>
        LeaveOutcome.Given(
          leave,
          LeavePerson(person.subject, person.display),
          until,
          // A control plane of before leaves that allow changes says nothing: it knows no other.
          said.allows.getOrElse("read"),
          said.services.map(s => ServiceRef(s.project, s.name))
        )
      case ("declined", _, _, _) => LeaveOutcome.Declined
      case ("lapsed", _, _, _)   => LeaveOutcome.Lapsed
      case (other, _, _, _)      =>
        throw LeavesUnavailable(s"the control plane answered a leave request with '$other'")

  def token(leave: String): LeaveToken =
    Option(tokens.get(leave)).filter(fresh).getOrElse {
      // Not held while the control plane is asked: two callers may take one each, which is harmless.
      try
        val taken = read[LeaveWire.Token](send("POST", s"/leaves/${segment(leave)}/token"))
        val token = LeaveToken(taken.token, taken.expiresAt)
        tokens.values.asScala.filterNot(fresh).foreach(t => tokens.values.remove(t))
        tokens.put(leave, token)
        token
      catch
        case refused: LeaveRefused =>
          tokens.remove(leave)
          throw refused
    }

  def end(leave: String): Unit =
    // Dropped first: nothing is sent under a leave its service has asked to end.
    tokens.remove(leave)
    answered(send("POST", s"/leaves/${segment(leave)}/end")): Unit

  def reads(leave: String): LeaveReadCounts =
    val counts = read[LeaveWire.Reads](send("GET", s"/leaves/${segment(leave)}/reads"))
    LeaveReadCounts(counts.readings.map(r => LeaveReading(r.reading, r.answered, r.refused)))

  def changes(leave: String): LeaveChangeCounts =
    val counts = read[LeaveWire.Changes](send("GET", s"/leaves/${segment(leave)}/changes"))
    LeaveChangeCounts(
      counts.services.map(s => ServiceChanges(ServiceRef(s.project, s.name), s.answered, s.refused))
    )

  /**
   * What this service's own servers were asked to change under leaves (feature 074): taken, or why
   * not. `run` stands for the instance: totals of one run only grow.
   */
  private[leaves] def report(run: String, totals: Vector[LeaveTotals]): Either[String, Unit] =
    val counts =
      totals.map(t => LeaveWire.Counted(t.leave, t.answered, t.refused, t.first, t.last))
    try
      Right(
        answered(
          send("POST", "/leaves/changes", Some(writeToArray(LeaveWire.Report(run, counts))))
        ): Unit
      )
    catch case failure: (LeavesUnavailable | LeaveRefused) => Left(failure.getMessage)

  def acting(leave: String): ActingClients = new ActingClients:
    def service(name: String): ServiceClient                  = as(services(name))
    def service(project: String, name: String): ServiceClient = as(services(project, name))
    val controlPlane: ActingControlPlane                      = (path: String) =>
      val under = token(leave).value
      if allowsChanges(under) then
        throw LeaveRefused(LeaveWords.NothingOfTheControlPlane, ErrorCode.Forbidden)
      val answer = send("GET", path, bearer = Some(under))
      ServiceResponse(
        answer.statusCode,
        answer.headers.firstValue("content-type").orElse(""),
        answer.body,
        answer.headers.map.asScala.toVector.flatMap((n, vs) => vs.asScala.map(n -> _))
      )

    private def as(client: ServiceClient): ServiceClient = new ServiceClient:
      def target: String = client.target
      def request(
          method: String,
          path: String,
          body: Option[Array[Byte]],
          contentType: Option[String],
          headers: Seq[(String, String)]
      ): ServiceResponse =
        // The leave says who the request is for, so an Authorization given beside it is not sent.
        val rest = headers.filterNot((name, _) => name.equalsIgnoreCase("Authorization"))
        client.request(
          method,
          path,
          body,
          contentType,
          rest :+ ("Authorization" -> s"Bearer ${token(leave).value}")
        )

  private def fresh(token: LeaveToken): Boolean =
    token.expiresAt.minus(Spare).isAfter(clock.instant())

  private def send(
      method: String,
      path: String,
      body: Option[Array[Byte]] = None,
      bearer: Option[String] = None
  ): HttpResponse[Array[Byte]] =
    if !path.startsWith("/") then
      throw IllegalArgumentException(s"a path on the control plane begins with '/', not '$path'")
    val request = HttpRequest
      .newBuilder(URI(s"${plane.url.stripSuffix("/")}$path"))
      .timeout(Duration.ofMillis(plane.timeout.toMillis))
      .method(
        method,
        body.fold(HttpRequest.BodyPublishers.noBody())(HttpRequest.BodyPublishers.ofByteArray(_))
      )
    if body.isDefined then request.header("Content-Type", "application/json"): Unit
    bearer.foreach(token => request.header("Authorization", s"Bearer $token"))
    local.foreach((name, value) => request.header(name, value))
    try plane.client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray())
    catch
      case e: InterruptedException => throw e
      case NonFatal(e)             =>
        throw LeavesUnavailable(s"the control plane did not answer: $e", e)

  private def read[A: JsonValueCodec](response: HttpResponse[Array[Byte]]): A =
    readFromArray[A](answered(response))

  private def answered(response: HttpResponse[Array[Byte]]): Array[Byte] =
    val status = response.statusCode
    if status / 100 == 2 then response.body
    else
      val said =
        try Some(readFromArray[LeaveWire.Problem](response.body).error).filter(_.nonEmpty)
        catch case NonFatal(_) => None
      if status >= 500 then
        throw LeavesUnavailable(
          s"the control plane answered $status${said.fold("")(s => s": $s")}"
        )
      else if status == 404 && !said.exists(LeaveWords.known) then
        throw LeavesUnavailable(
          "the control plane has no leaves: it is older than this service's runtime"
        )
      else throw LeaveRefused(said.getOrElse(s"the control plane answered $status"), codeOf(status))

private[ankka] object ControlPlaneLeaves:

  /**
   * A token is not handed out in the last ten seconds of its life. Short because a token under a
   * leave that allows changes lives one minute in all (feature 074), and enough because the service
   * it is sent to checks it as the request arrives and allows a minute between clocks.
   */
  val Spare: Duration = Duration.ofSeconds(10)

  private final case class Claims(@named("ankka_leave") leave: Option[Allows] = None)
  private final case class Allows(allows: String = "read")
  private given JsonValueCodec[Claims] =
    JsonCodecMaker.make(CodecMakerConfig.withSkipUnexpectedFields(true))

  /** What the control plane put in a token it gave this service, which nothing here decides by. */
  private def allowsChanges(token: String): Boolean =
    try
      val payload = java.util.Base64.getUrlDecoder.decode(token.split('.')(1))
      readFromArray[Claims](payload).leave.exists(_.allows == "change")
    catch case NonFatal(_) => false

  private def segment(text: String): String =
    java.net.URLEncoder.encode(text, java.nio.charset.StandardCharsets.UTF_8).replace("+", "%20")

  private def codeOf(status: Int): ErrorCode = status match
    case 400 => ErrorCode.BadRequest
    case 404 => ErrorCode.NotFound
    case 409 => ErrorCode.Conflict
    case 429 => ErrorCode.Unavailable
    case _   => ErrorCode.Forbidden

  /** The control plane's at `ankka.controlplane.url`; every call refused when none is named. */
  def from(
      config: Config,
      identity: Either[String, ServiceIdentity],
      services: => ServiceClients
  ): Leaves = client(config, identity, services).getOrElse(Leaves.unavailable)

  /** The same, or none where no control plane is named. */
  private[leaves] def client(
      config: Config,
      identity: Either[String, ServiceIdentity],
      services: => ServiceClients
  ): Option[ControlPlaneLeaves] =
    ControlPlaneHttp.at(config, "ankka.controlplane.url").map { plane =>
      val local = Option.unless(plane.secured) {
        val named   = identity.toOption
        val project = named.flatMap(_.project).getOrElse(ServiceIdentity.LocalProject)
        // A service run locally that states no name is still one service to the desk.
        val name = named.flatMap(_.service).getOrElse("service")
        LocalCallerToken.CallerHeader -> s"${LocalCallerToken.value} service:$project/$name"
      }
      ControlPlaneLeaves(plane, services, local)
    }
