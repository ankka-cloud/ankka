package ankka.controlplane.tenancy

import ankka.controlplane.api.{InstallationRequestLimits, RequestLimit}
import com.typesafe.config.Config

/**
 * The installation's request limits at its gateway (feature 070), each a number of requests a
 * minute for one client address: what a service that states none is held to, and the most a
 * descriptor may state. Read once at startup, as `TopicPolicy` is.
 *
 * The gateway applies the default itself, from the same platform value: this is how the control
 * plane reports it, and how it refuses a descriptor that asks for more than the ceiling.
 */
final case class EdgeSettings(defaultPerMinute: Int, ceilingPerMinute: Int):

  def default: RequestLimit = RequestLimit(defaultPerMinute, "minute")

  def limits: InstallationRequestLimits =
    InstallationRequestLimits(default, RequestLimit(ceilingPerMinute, "minute"))

object EdgeSettings:

  /** The shipped values. */
  val default: EdgeSettings = EdgeSettings(1200, 12000)

  val Section = "ankka.controlplane.edge"

  /** Each setting's key under the section, and the variable that overrides it. */
  object Keys:
    val DefaultLimit = "default-limit" -> "ANKKA_REQUEST_LIMIT_DEFAULT"
    val LimitCeiling = "limit-ceiling" -> "ANKKA_REQUEST_LIMIT_CEILING"

  /**
   * Refuses, naming the key and the variable, what is not a limit, and a ceiling under the default.
   */
  def from(config: Config): EdgeSettings =
    val section                              = config.getConfig(Section)
    def named(key: (String, String))         = s"$Section.${key._1} (${key._2})"
    def requests(key: (String, String)): Int =
      val text = section.getString(key._1)
      text.trim.toIntOption
        .filter(_ >= 1)
        .getOrElse(
          throw IllegalArgumentException(
            s"${named(key)} is '$text'; it must be a whole number of requests a minute, at least 1"
          )
        )
    val settings = EdgeSettings(requests(Keys.DefaultLimit), requests(Keys.LimitCeiling))
    if settings.ceilingPerMinute < settings.defaultPerMinute then
      throw IllegalArgumentException(
        s"${named(Keys.LimitCeiling)} is under ${named(Keys.DefaultLimit)}: " +
          s"${settings.ceilingPerMinute} is less than ${settings.defaultPerMinute}"
      )
    settings
