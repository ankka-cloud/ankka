package ankka.sdk

/**
 * The service that acted for a person, beside the person's attribution (feature 073): which
 * service, by its project and name, the leave it acted under, and the reference it gave when it
 * asked for that leave.
 */
final case class ActingAttribution(
    project: String,
    service: String,
    leave: String,
    reference: String
)

private[ankka] object ActingAttribution:

  private val Prefix = "service:"

  /**
   * How it travels in metadata and is kept in a record: `service:<project>/<service> <leave>
   * <reference>`. The reference is last, being the one part that may hold a space.
   */
  def encode(acting: ActingAttribution): String =
    s"$Prefix${acting.project}/${acting.service} ${acting.leave} ${acting.reference}"

  /** The attribution a value stands for; `None` for one this release does not know how to read. */
  def decode(value: String): Option[ActingAttribution] =
    value.split(" ", 3) match
      case Array(service, leave, reference) if service.startsWith(Prefix) =>
        service.stripPrefix(Prefix).split("/", 2) match
          case Array(project, name) if project.nonEmpty && name.nonEmpty =>
            Some(ActingAttribution(project, name, leave, reference))
          case _ => None
      case _ => None
