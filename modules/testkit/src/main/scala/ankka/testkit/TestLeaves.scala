package ankka.testkit

import ankka.runtime.leaves.LeaveDesk
import ankka.sdk.ServiceRef
import com.typesafe.config.{Config, ConfigFactory}

import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import scala.concurrent.duration.{DurationInt, FiniteDuration}
import scala.jdk.CollectionConverters.*

/**
 * The people a service under test asks for a leave (feature 073): `testKit.leaves`. The service
 * asks as it would of the control plane, the test answers for the person, and the tokens the
 * service then takes are real and signed, so a route in the same test admits them by the same check
 * as in a cluster.
 *
 * {{{
 * val asked = testKit.leaves.next()
 * val leave = testKit.leaves.give(asked.code, person = "ada")
 * testKit.leaves.end(leave)
 * }}}
 *
 * There is no control plane behind it: `leaves.reads` is empty and `acting(leave).controlPlane` is
 * refused. `leaves.changes` says what the services a leave names told of it, the one under test
 * included.
 */
final class TestLeaves private (serving: LeaveDesk.Serving):

  private val seen = ConcurrentHashMap.newKeySet[String]()

  /**
   * The URL of the issuer a person signs in with here: what a service that admits one of
   * `personToken`'s, or a token under a leave given with no issuer named, lists.
   */
  def issuer: String = serving.desk.issuer

  /** The oldest leave asked for that `next` has not answered with yet, waiting for one. */
  def next(within: FiniteDuration = 30.seconds): TestLeaves.Asked =
    val asked = AnkkaTestKit.eventually("the service asks for a leave", within) {
      serving.desk.requests.find(r => !seen.contains(r.code))
    }
    seen.add(asked.code)
    TestLeaves.Asked(
      asked.code,
      asked.service.project,
      asked.service.name,
      asked.reference,
      asked.organizations,
      asked.openUntil,
      asked.allows,
      asked.services.map(s => ServiceRef(s.project, s.name))
    )

  /**
   * Gives the leave asked for under `code`, as `person`; answers the leave's id. `issuer` is the
   * URL of the issuer the person signed in with, which a service that answers a token under the
   * leave must list.
   */
  def give(code: String, person: String, issuer: String = this.issuer): String =
    serving.desk.give(code, person, Some(issuer)).id

  def decline(code: String): Unit = serving.desk.decline(code)

  /** Ends the leave, as the person who gave it. */
  def end(leave: String): Unit = serving.desk.end(leave)

  /** The leaves given that still stand. */
  def standing: Vector[String] = serving.desk.leaves.filter(_.ended.isEmpty).map(_.id)

  /** A person's own token from `issuer`, whose audience is `local`. */
  def personToken(person: String): String = serving.desk.personToken(person).token

  /** Stops answering, as a control plane that is out does. The kit stops it too. */
  def stop(): Unit = serving.stop()

  private[testkit] def settings: Config =
    ConfigFactory.parseMap(serving.settings.asJava)

object TestLeaves:

  /** A leave a service asked for, and the code that answers it. */
  final case class Asked(
      code: String,
      project: String,
      service: String,
      reference: String,
      organizations: Option[Vector[String]],
      openUntil: Instant,
      /** `"read"`, or `"change"` at `services`. */
      allows: String = "read",
      services: Vector[ServiceRef] = Vector.empty
  )

  private[testkit] def start(): TestLeaves = TestLeaves(LeaveDesk.serve("127.0.0.1", 0))
