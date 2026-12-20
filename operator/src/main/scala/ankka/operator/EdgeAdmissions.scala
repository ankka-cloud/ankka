package ankka.operator

import ankka.core.{AddressRanges, PlatformVariables}

import scala.jdk.CollectionConverters.*

/**
 * The address ranges an installation states once and the gateway's policies repeat: who reaches the
 * closed paths of the platform's own hostnames, the installation's own clusters among them, and who
 * is refused everywhere. Each is in the form the gateway takes.
 */
final case class EdgeAddresses(
    trusted: Vector[String],
    own: Vector[String],
    denied: Vector[String]
)

object EdgeAddresses:

  val none: EdgeAddresses = EdgeAddresses(Vector.empty, Vector.empty, Vector.empty)

  /**
   * From the operator's settings. A value that is not a list of ranges stops the operator's start:
   * a range quietly dropped would leave a path closed to the people who run the installation, or an
   * address admitted that was to be refused.
   */
  def read(raw: (String, String) => Option[String]): EdgeAddresses =
    def ranges(property: String, variable: String): Vector[String] =
      raw(property, variable).fold(Vector.empty)(text =>
        AddressRanges.list(text) match
          case Right(found) => found
          case Left(bad)    =>
            throw new IllegalArgumentException(
              s"$variable has ${bad.map(b => s"'$b'").mkString(", ")}; it must be a " +
                "comma-separated list of IPv4 or IPv6 addresses or ranges, such as " +
                "203.0.113.0/24,2001:db8::/32"
            )
      )
    EdgeAddresses(
      trusted = ranges("ankka.operator.edge.trusted-ranges", PlatformVariables.TrustedRanges),
      own = ranges("ankka.operator.edge.own-addresses", PlatformVariables.OwnAddresses),
      denied = ranges("ankka.operator.edge.denied-ranges", PlatformVariables.DeniedRanges)
    )

/**
 * One rule of a gateway `SecurityPolicy`'s authorization: what to do with a request from these
 * ranges, under this path or any. The first rule that matches a request decides it.
 */
final case class AdmissionRule(
    name: String,
    allow: Boolean,
    ranges: Vector[String],
    path: Option[String] = None
):
  def rendered: java.util.Map[String, AnyRef] =
    (Map[String, AnyRef](
      "name"      -> name,
      "action"    -> (if allow then "Allow" else "Deny"),
      "principal" -> Map[String, AnyRef]("clientCIDRs" -> ranges.asJava).asJava
    ) ++ path.map(p =>
      "operation" -> Map[String, AnyRef](
        "path" -> Map[String, AnyRef]("type" -> "PathPrefix", "value" -> p).asJava
      ).asJava
    )).asJava

/**
 * The rules of the policies the platform's components ship for the operator to fill. A component
 * states what its policy does by default and never its rules, so until the operator has written
 * them a closed path is closed to everyone, and whatever applies the component again leaves them.
 */
object EdgeAdmissions:

  /** On a policy whose rules are the operator's to write; its value says which. */
  val Key: String = "ankka.cloud/edge-admits"

  /** The policy admits everyone but the installation's denied ranges. */
  val All: String = "all"

  /** The policy admits the installation's trusted ranges and its own addresses alone. */
  val Trusted: String = "trusted"

  def rules(admits: String, addresses: EdgeAddresses): Either[String, Vector[AdmissionRule]] =
    admits match
      case All     => Right(denied(addresses))
      case Trusted =>
        val admitted = (addresses.trusted ++ addresses.own).distinct
        Right(
          denied(addresses) ++
            Option.when(admitted.nonEmpty)(AdmissionRule("admitted", allow = true, admitted))
        )
      case other => Left(s"'$other' is not one of $All, $Trusted")

  /** Refused whatever else a policy says, so first in every policy: one rule for each range. */
  def denied(addresses: EdgeAddresses): Vector[AdmissionRule] =
    addresses.denied.zipWithIndex.map((range, i) =>
      AdmissionRule(s"denied-$i", allow = false, Vector(range))
    )
