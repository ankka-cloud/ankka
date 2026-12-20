package ankka.controlplane

import ankka.controlplane.api.InstallationDatabase
import ankka.controlplane.deploy.CloudConfig
import ankka.core.PlatformVariables
import com.typesafe.config.Config

/**
 * Where the installation's project databases are made, as the control plane reads it (feature 071):
 * the operator's settings, `ankka.controlplane.database` in `reference.conf`, read once at start,
 * for what a project may ask and what is refused.
 */
final case class DatabaseConfig(
    managed: Boolean = false,
    ownHosts: Boolean = true,
    sharedClass: String = "",
    /** The installation has a cloud provider, without which nothing is managed. */
    cloud: Boolean = false
):
  def view: InstallationDatabase =
    InstallationDatabase(if managed then "managed" else "cluster", ownHosts, sharedClass)

object DatabaseConfig:

  val default: DatabaseConfig = DatabaseConfig()

  /** Refuses at start what the operator refuses, naming the variable. */
  def from(config: Config, cloud: Option[CloudConfig]): DatabaseConfig =
    val section           = config.getConfig("ankka.controlplane.database")
    def text(key: String) = section.getString(key).trim
    def refuse(key: String, variable: String, may: String) =
      throw IllegalArgumentException(
        s"ankka.controlplane.database.$key ($variable) is '${text(key)}'; it must be $may"
      )
    val managed = text("backend") match
      case "" | "cluster" => false
      case "managed"      =>
        if cloud.isEmpty then
          throw IllegalArgumentException(
            s"${PlatformVariables.DatabaseBackend} is managed, so ${PlatformVariables.CloudProvider} " +
              "must name a cloud provider: nothing else makes a managed database"
          )
        true
      case _ => refuse("backend", PlatformVariables.DatabaseBackend, "cluster or managed")
    val ownHosts = text("own-hosts") match
      case "" | "allowed" => true
      case "refused"      => false
      case _ => refuse("own-hosts", PlatformVariables.DatabaseOwnHosts, "allowed or refused")
    DatabaseConfig(managed, ownHosts, text("class"), cloud.isDefined)
