package ankka.javasdk.bridge

import ankka.core.CommandError
import ankka.javasdk.client.{ServiceClient, ServiceResponse}
import ankka.javasdk.component.ActingAttribution
import ankka.javasdk.leaves.*
import ankka.sdk

import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*

/** Acting for a person as a Java service sees it (feature 073), over the Scala SDK's `Leaves`. */
private[ankka] final class JavaLeaves(
    scala: sdk.Leaves,
    serializers: Declarations.Serializers
) extends Leaves:
  import JavaLeaves.javaFailures

  def ask(terms: LeaveTerms): LeaveRequest =
    val asked = javaFailures(
      scala.ask(
        sdk.LeaveTerms(
          terms.reference,
          terms.organizations.toScala.map(_.asScala.toVector),
          terms.lasts.toScala.map(Effects.finite),
          terms.allows,
          terms.services.asScala.toVector.map(s => sdk.ServiceRef(s.project, s.name))
        )
      )
    )
    LeaveRequest(asked.code, asked.address.toJava, asked.openUntil)

  def outcome(code: String): LeaveOutcome = javaFailures(scala.outcome(code)) match
    case sdk.LeaveOutcome.Open                                          => LeaveOutcome.Open()
    case sdk.LeaveOutcome.Declined                                      => LeaveOutcome.Declined()
    case sdk.LeaveOutcome.Lapsed                                        => LeaveOutcome.Lapsed()
    case sdk.LeaveOutcome.Given(leave, person, bound, allows, services) =>
      LeaveOutcome.Given(
        leave,
        LeavePerson(person.subject, person.display.toJava),
        bound,
        allows,
        services.map(JavaLeaves.serviceRef).asJava
      )

  def token(leave: String): LeaveToken =
    val taken = javaFailures(scala.token(leave))
    LeaveToken(taken.value, taken.expiresAt)

  def end(leave: String): Unit = javaFailures(scala.end(leave))

  def reads(leave: String): LeaveReadCounts =
    LeaveReadCounts(
      javaFailures(scala.reads(leave)).readings
        .map(r => LeaveReading(r.reading, r.answered, r.refused))
        .asJava
    )

  def changes(leave: String): LeaveChangeCounts =
    LeaveChangeCounts(
      javaFailures(scala.changes(leave)).services
        .map(s => ServiceChanges(JavaLeaves.serviceRef(s.service), s.answered, s.refused))
        .asJava
    )

  def acting(leave: String): ActingClients =
    val clients = javaFailures(scala.acting(leave))
    new ActingClients:
      def service(name: String): ServiceClient =
        JavaServiceClient(clients.service(name), serializers)
      def service(project: String, name: String): ServiceClient =
        JavaServiceClient(clients.service(project, name), serializers)
      def controlPlane(): ActingControlPlane = new ActingControlPlane:
        def get(path: String): ServiceResponse =
          Services.javaResponse(javaFailures(clients.controlPlane.get(path)))

private[ankka] object JavaLeaves:

  private val none: Leaves = JavaLeaves(sdk.Leaves.unavailable, Map.empty)

  /** For a context with no control plane to ask: every call says so. */
  def unavailable(): Leaves = none

  /**
   * What the Scala leaves threw, as a Java caller catches it. A `CommandError`, which a workflow's
   * command handler gets for asking outside a step, is left as it is, as `Services` leaves it: the
   * workflow's host answers that one to the caller, and a Java exception would leave it waiting.
   */
  private[bridge] def javaFailures[A](call: => A): A =
    try call
    catch
      case e: sdk.LeaveRefused =>
        val refused = LeaveRefused(Effects.toProblem(CommandError(e.reason, e.code)))
        refused.initCause(e)
        throw refused
      case e: sdk.LeavesUnavailable => throw LeavesUnavailable(e.reason, e)

  def serviceRef(scala: sdk.ServiceRef): ServiceRef = ServiceRef(scala.project, scala.name)

  def attribution(scala: sdk.ActingAttribution): ActingAttribution =
    ActingAttribution(scala.project, scala.service, scala.leave, scala.reference)
