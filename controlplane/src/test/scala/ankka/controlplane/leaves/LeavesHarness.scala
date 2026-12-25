package ankka.controlplane.leaves

import ankka.controlplane.GrantsHarness
import ankka.controlplane.api.*
import ankka.controlplane.api.Wire.given
import com.github.plokhotnyuk.jsoniter_scala.core.{JsonValueCodec, readFromString, writeToString}

import java.time.Duration

/**
 * The control plane of `GrantsHarness`, with what a service and a person do about a leave (feature
 * 073): a service asks as its certificate would name it, a person answers with their own token, and
 * the clock everything is decided by is moved by hand.
 */
final class LeavesHarness(topology: Option[ankka.controlplane.deploy.TopologyReader] = None):

  /** The installation's settings, which a scenario may change: read on every request. */
  @volatile var settings: LeaveSettings = LeavesHarness.withConsole

  val cp = GrantsHarness(
    topology,
    machineSettings = ankka.controlplane.auth.MachineSettings("https://api.example.test"),
    leaves = () => settings
  )

  def clock = cp.identity.clock

  type Answer = (Int, String)

  def read[A: JsonValueCodec](answer: Answer, expected: Int = 200): A =
    if answer._1 != expected then sys.error(s"${answer._1} ${answer._2}, not $expected")
    readFromString[A](answer._2)

  // ── a service ─────────────────────────────────────────────────────────────

  /** `service` of `project` applied, declaring that it acts for people or not. */
  def deploy(project: String, service: String, owner: String, acts: Boolean = true): Unit =
    val declared = if acts then ""","actsForPeople":true""" else ""
    val answer   = cp.send(
      "PUT",
      s"/services/$project/$service",
      Some(s"""{"name":"$service","service":{"image":"smith:1.0"$declared}}"""),
      as = owner
    )
    if answer._1 != 200 then sys.error(s"apply $service: $answer")

  def ask(project: String, service: String, terms: LeaveTerms): Answer =
    cp.sendAsService("POST", "/leaves", Some(writeToString(terms)), project, service)

  def outcome(project: String, service: String, code: String): Answer =
    cp.sendAsService("GET", s"/leaves/requests/$code", None, project, service)

  def token(project: String, service: String, leave: String, body: Option[String] = None): Answer =
    cp.sendAsService("POST", s"/leaves/$leave/token", body, project, service)

  def endAsService(project: String, service: String, leave: String): Answer =
    cp.sendAsService("POST", s"/leaves/$leave/end", None, project, service)

  // ── a person ──────────────────────────────────────────────────────────────

  def shown(person: String, code: String): Answer =
    cp.send("GET", s"/leaves/answer/$code", as = person)

  def give(person: String, code: String): Answer =
    cp.send("POST", s"/leaves/answer/$code/give", as = person)

  def decline(person: String, code: String): Answer =
    cp.send("POST", s"/leaves/answer/$code/decline", as = person)

  def end(person: String, leave: String): Answer =
    cp.send("POST", s"/leaves/$leave/end", as = person)

  def listed(person: String): Vector[LeaveView] =
    read[Vector[LeaveView]](cp.send("GET", "/leaves", as = person))

  /** A leave asked for and given, with its code: what most scenarios begin from. */
  def granted(
      project: String,
      service: String,
      person: String,
      reference: String,
      organizations: Option[Vector[String]] = None
  ): LeaveView =
    val asked = read[LeaveRequested](
      ask(project, service, LeaveTerms(reference = reference, organizations = organizations)),
      201
    )
    read[LeaveView](give(person, asked.code))

  /** A token under a leave that stands. */
  def tokenUnder(leave: LeaveView): String =
    read[LeaveToken](token(leave.service.project, leave.service.name, leave.id)).token

  /** A request with a token under a leave, sent by the service that acts, with its certificate. */
  def under(token: String, method: String, path: String, body: Option[String] = None): Answer =
    cp.request(method, path, body, Some(token), Some(cp.callerHeader(acting(token))))

  /** Who a token under a leave says acts: the workload that sends it, by its own certificate. */
  private def acting(token: String): ankka.http.Caller =
    val claims =
      com.fasterxml.jackson.databind
        .ObjectMapper()
        .readTree(java.util.Base64.getUrlDecoder.decode(token.split('.')(1)))
    claims.get("act").get("sub").asText.stripPrefix("service:").split('/') match
      case Array(project, name) => ankka.http.Caller.Service(project, name)
      case other                => sys.error(s"no acting service: ${other.toVector}")

  def advance(by: Duration): Unit = clock.advance(by)

object LeavesHarness:
  val Console: String = "https://console.example.test"

  val withConsole: LeaveSettings = LeaveSettings(consoleUrl = Some(Console))
