package ankka.controlplane.leaves

import ankka.controlplane.api.{LeaveTerms, ServiceName}
import com.typesafe.config.Config

import java.time.Duration
import scala.util.Try

/**
 * The installation's settings for acting for people (feature 073), from
 * `ankka.controlplane.leaves`: whether it admits it at all, the longest a leave lasts, the services
 * that are the installation's own and so may be given a leave by any person signed in to it, and
 * the console's address, where a person answers. Read once at startup, as `OrganizationPolicy` is.
 */
final case class LeaveSettings(
    admitted: Boolean = true,
    bound: Duration = LeaveSettings.DefaultBound,
    ownServices: Set[ServiceName] = Set.empty,
    consoleUrl: Option[String] = None,
    /** Whether leaves that allow changes are admitted, where leaves are at all (feature 074). */
    changing: Boolean = true,
    /** The longest a leave that allows changes lasts: never longer than `bound`. */
    changeBound: Duration = LeaveSettings.DefaultChangeBound
):

  def changesAdmitted: Boolean = admitted && changing

  /** The longest a leave asked for on these terms lasts. */
  def boundOf(terms: LeaveTerms): Duration =
    if terms.allowsChanges && changeBound.compareTo(bound) < 0 then changeBound else bound

  /** Where a person answers `code`, when the installation has a console. */
  def addressOf(code: String): Option[String] =
    consoleUrl.map(url => s"${url.stripSuffix("/")}/leaves/answer?code=$code")

object LeaveSettings:

  val Section: String        = "ankka.controlplane.leaves"
  val ActingKey: String      = s"$Section.acting"
  val BoundKey: String       = s"$Section.bound"
  val ChangingKey: String    = s"$Section.changing"
  val ChangeBoundKey: String = s"$Section.change-bound"
  val OwnKey: String         = s"$Section.own-services"
  val ConsoleKey: String     = "ankka.controlplane.console-url"
  val Refusal: String        = "this installation refuses acting for people"
  val DefaultBound: Duration = Duration.ofHours(8)

  /** Names the variable: whoever is refused may be the one who can change it. */
  val ChangesRefusal: String =
    "this installation refuses leaves that allow changes (ANKKA_CHANGING_FOR_PEOPLE)"
  val DefaultChangeBound: Duration  = Duration.ofHours(1)
  val ShortestChangeBound: Duration = Duration.ofMinutes(1)

  val ShortestBound: Duration = Duration.ofMinutes(5)
  val LongestBound: Duration  = Duration.ofHours(24)

  /** An installation that has said nothing: admitted, eight hours, no service of its own. */
  val default: LeaveSettings = LeaveSettings()

  /** A length as `8h` or `90m`, the way it is written in the settings and in a refusal. */
  def text(length: Duration): String =
    val seconds = length.toSeconds
    if seconds % 3600 == 0 then s"${seconds / 3600}h"
    else if seconds % 60 == 0 then s"${seconds / 60}m"
    else s"${seconds}s"

  /**
   * Refuses, naming the key and the variable, a value outside those documented: a control plane
   * that read a typo as "admitted" would admit what its operator meant to refuse.
   */
  def from(config: Config): LeaveSettings =
    def setting(key: String) = if config.hasPath(key) then config.getString(key).trim else ""
    def wrong(key: String, variable: String, value: String, must: String) =
      throw IllegalArgumentException(s"$key ($variable) is '$value'; it must be $must")

    def answered(key: String, variable: String) = setting(key).toLowerCase match
      case "" | "admitted" => true
      case "refused"       => false
      case other           => wrong(key, variable, other, "'admitted' or 'refused'")

    val admitted = answered(ActingKey, "ANKKA_ACTING_FOR_PEOPLE")
    val changing = answered(ChangingKey, "ANKKA_CHANGING_FOR_PEOPLE")
    val bound    = setting(BoundKey) match
      case ""     => DefaultBound
      case stated =>
        Try(config.getDuration(BoundKey)).toOption
          .filter(d => d.compareTo(ShortestBound) >= 0 && d.compareTo(LongestBound) <= 0)
          // Whole seconds: a token's times and a leave's length are in seconds.
          .filter(_.getNano == 0)
          .getOrElse(
            wrong(
              BoundKey,
              "ANKKA_LEAVE_BOUND",
              stated,
              "a duration from 5 minutes to 24 hours, such as 8h"
            )
          )
    val changeBound = setting(ChangeBoundKey) match
      case ""     => if bound.compareTo(DefaultChangeBound) < 0 then bound else DefaultChangeBound
      case stated =>
        val length = Try(config.getDuration(ChangeBoundKey)).toOption
          .filter(d => d.compareTo(ShortestChangeBound) >= 0 && d.getNano == 0)
        if !length.exists(_.compareTo(bound) <= 0) then
          wrong(
            ChangeBoundKey,
            "ANKKA_CHANGE_LEAVE_BOUND",
            stated,
            "a duration from 1 minute to the bound on a leave, which " +
              s"$BoundKey (ANKKA_LEAVE_BOUND) sets to '${text(bound)}'"
          )
        length.get
    val own = setting(OwnKey).split(',').toVector.map(_.trim).filter(_.nonEmpty).map { entry =>
      entry.split("/", -1) match
        case Array(project, name) if project.nonEmpty && name.nonEmpty => ServiceName(project, name)
        case _                                                         =>
          wrong(
            OwnKey,
            "ANKKA_ACTING_OWN_SERVICES",
            entry,
            "a list of <project>/<service>, separated by commas"
          )
    }
    val console = setting(ConsoleKey) match
      case ""  => None
      case url =>
        val absolute = Try(java.net.URI.create(url)).toOption
          .exists(u => (u.getScheme == "https" || u.getScheme == "http") && u.getHost != null)
        if absolute then Some(url)
        else wrong(ConsoleKey, "ANKKA_CONSOLE_URL", url, "an http or https address, or empty")
    LeaveSettings(admitted, bound, own.toSet, console, changing, changeBound)
