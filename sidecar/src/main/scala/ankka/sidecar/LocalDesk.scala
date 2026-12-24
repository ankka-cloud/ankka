package ankka.sidecar

import ankka.runtime.ClusterConfig
import ankka.runtime.leaves.LeaveDesk
import com.typesafe.config.{Config, ConfigFactory}

import scala.jdk.CollectionConverters.*

/**
 * The desk a sidecar hosts for a test kit (feature 073): `ANKKA_LEAVES_DESK=local`, set by the kits
 * of the languages that run as a process. The service's leaves are asked of it, over loopback, and
 * the kit answers for a person at `/_ankka/desk/` on the sidecar's own address, with the local
 * caller token it started the sidecar with. Refused in a cluster, where leaves are the control
 * plane's and nobody else's.
 */
private[sidecar] object LocalDesk:

  val Variable: String = "ANKKA_LEAVES_DESK"

  def from(env: Map[String, String]): Either[String, Option[LeaveDesk.Serving]] =
    env.get(Variable).map(_.trim).filter(_.nonEmpty) match
      case None => Right(None)
      case Some("local")
          if env.getOrElse(ClusterConfig.ModeVariable, ClusterConfig.DefaultMode) != "local" =>
        Left(s"$Variable is for a test, and this sidecar runs in a cluster")
      case Some("local") => Right(Some(LeaveDesk.serve("127.0.0.1", 0)))
      case Some(other)   => Left(s"$Variable '$other' is not a desk: the one value is 'local'")

  /** `config` with the desk where a control plane would be, and as the platform's token issuer. */
  def configured(config: Config, desk: Option[LeaveDesk.Serving]): Config =
    desk.fold(config)(d => ConfigFactory.parseMap(d.settings.asJava).withFallback(config))
