package ankka.sdk

/**
 * A service, by the project it is in and its name there: what a leave that allows changes names
 * (feature 074). Naming one says nothing of whether it exists.
 */
final case class ServiceRef(project: String, name: String):
  override def toString: String = s"$project/$name"

object ServiceRef:
  /** `<project>/<service>`, as a token's claim names one; `None` for any other shape. */
  def parse(text: String): Option[ServiceRef] = text.split("/", -1) match
    case Array(project, name) if project.nonEmpty && name.nonEmpty =>
      Some(ServiceRef(project, name))
    case _ => None
