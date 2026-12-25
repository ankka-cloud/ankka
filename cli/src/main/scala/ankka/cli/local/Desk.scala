package ankka.cli.local

import ankka.core.PlatformVariables
import com.github.plokhotnyuk.jsoniter_scala.core.{
  JsonReaderException,
  JsonValueCodec,
  readFromString,
  writeToString
}
import com.github.plokhotnyuk.jsoniter_scala.macros.{CodecMakerConfig, JsonCodecMaker}

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.{Files, Path}
import scala.collection.immutable.ListMap
import scala.jdk.CollectionConverters.*
import scala.util.Try

/**
 * The desk of a project on a developer's machine (feature 073, contracts/local.md): one container
 * of the sidecar's image that answers for the control plane where a service asks for a leave, and
 * is the issuer the people of `local.json` sign in with. It is planned when a service declares that
 * it acts for people or `local.json` names people, and otherwise nothing here has any effect.
 */
object Desk:

  val Name: String = "ankka-desk"

  /** The class the sidecar's image runs it by, and where it listens in its container. */
  val Main: String = "ankka.sidecar.LocalDeskMain"
  val Port: Int    = 7640

  val ControlPlaneUrl: String = "ANKKA_CONTROLPLANE_URL"
  val CallerToken: String     = "ANKKA_LOCAL_CALLER_TOKEN"
  private val Issuers: String = "ANKKA_AUTH_ISSUERS"

  /**
   * The name every service lists the desk by, unless the project gave it to an issuer of its own.
   */
  val IssuerName: String = "local"

  /** What its tokens name as their issuer, wherever its keys are fetched from. */
  val Issuer: String = s"http://$Name:$Port"

  private val KeysPath = "/.well-known/jwks.json"

  def needed(project: LocalProject): Boolean =
    project.local.people.nonEmpty ||
      project.services.exists(n => project.descriptor(n).service.actsForPeople)

  def problems(local: LocalFile): Vector[String] =
    val subjects = local.people.map(_.subject)
    Option
      .when(subjects.exists(_.trim.isEmpty))("local.json names a person with no subject")
      .toVector ++
      subjects
        .diff(subjects.distinct)
        .distinct
        .map(s => s"local.json names the person \"$s\" twice")

  private given JsonValueCodec[Vector[LocalFile.Person]] = JsonCodecMaker.make

  def service(
      project: LocalProject,
      state: LocalState,
      machine: LocalPlan.Machine,
      publish: Vector[(Int, Int)] => Vector[String]
  ): Option[Compose.Service] =
    Option.when(needed(project))(
      Compose.Service(
        image = Schemas.sidecarImage(machine.cliVersion, machine.sidecarImage),
        command = Vector(
          "-main",
          Main,
          "--port",
          Port.toString,
          "--issuer",
          Issuer,
          "--project",
          project.name,
          "--people",
          writeToString(project.local.people)
        ),
        environment = ListMap(CallerToken -> state.callerToken.getOrElse("")),
        ports = publish(state.deskPort.map(_ -> Port).toVector),
        memLimit = Some("256m")
      )
    )

  def ready(state: LocalState): Option[LocalPlan.ReadyCheck] =
    state.deskPort.map(LocalPlan.ReadyCheck.Http(_, KeysPath))

  /** What every service is given so that it asks the desk, and believes what the desk signs. */
  def variables(
      project: LocalProject,
      state: LocalState,
      onHost: Boolean,
      declared: Map[String, String]
  ): ListMap[String, String] =
    if !needed(project) then ListMap.empty
    else
      val url    = if onHost then s"http://localhost:${state.deskPort.getOrElse(Port)}" else Issuer
      val listed =
        declared.getOrElse(Issuers, "").split(',').toVector.map(_.trim).filter(_.nonEmpty)
      val signedIn =
        if listed.contains(IssuerName) then ListMap.empty
        else
          ListMap(
            Issuers                     -> (listed :+ IssuerName).mkString(","),
            "ANKKA_AUTH_LOCAL_ISSUER"   -> Issuer,
            "ANKKA_AUTH_LOCAL_JWKS_URL" -> s"$url$KeysPath",
            "ANKKA_AUTH_LOCAL_AUDIENCE" -> IssuerName
          )
      ListMap(
        ControlPlaneUrl                  -> url,
        PlatformVariables.MachineIssuer  -> Issuer,
        PlatformVariables.MachineJwksUrl -> s"$url$KeysPath",
        CallerToken                      -> state.callerToken.getOrElse("")
      ) ++ signedIn

  // ── where the console finds it ────────────────────────────────────────────

  /** A desk running on this machine: where it answers, its secret, and who may be named to it. */
  final case class Entry(
      project: String,
      url: String,
      token: String,
      people: Vector[LocalFile.Person] = Vector.empty
  )
  private given JsonValueCodec[Entry] =
    JsonCodecMaker.make(CodecMakerConfig.withSkipUnexpectedFields(true).withTransientEmpty(false))

  /** Beside the services' own entries, under a name none of their readers takes for one. */
  private val Suffix = ".desk"

  private def directory: Path = ankka.cli.console.LocalSource.defaultDirectory

  private def file(project: String): Path = directory.resolve(project + Suffix)

  /**
   * Writes the project's entry, readable by this user alone, or removes it where it has no desk.
   */
  def announce(project: LocalProject): Unit =
    val state = LocalState.read(project.root)
    (state.deskPort, state.callerToken) match
      case (Some(port), Some(token)) if needed(project) =>
        val entry =
          Entry(project.name, s"http://127.0.0.1:$port", token, project.local.people)
        Try {
          Files.createDirectories(directory)
          val at = file(project.name)
          Files.deleteIfExists(at)
          Files.createFile(
            at,
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
          )
          Files.writeString(at, writeToString(entry), UTF_8)
        }: Unit
      case _ => retire(project.name)

  def retire(project: String): Unit = Try(Files.deleteIfExists(file(project))): Unit

  /** Every desk the command announced on this machine, by project; one may have stopped since. */
  def announced(in: Path = directory): Vector[Entry] =
    Try {
      val files = Files.list(in)
      try files.iterator.asScala.filter(_.toString.endsWith(Suffix)).toVector.sorted
      finally files.close()
    }.getOrElse(Vector.empty).flatMap { f =>
      try Some(readFromString[Entry](Files.readString(f, UTF_8)))
      catch case _: JsonReaderException | _: java.io.IOException => None
    }
