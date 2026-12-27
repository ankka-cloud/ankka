package ankka.http

import com.github.plokhotnyuk.jsoniter_scala.core.{JsonValueCodec, readFromArray}
import ankka.core.Codecs
import org.slf4j.LoggerFactory

import java.nio.file.{Files, Path}
import scala.concurrent.duration.FiniteDuration
import scala.util.control.NonFatal

/**
 * Which organization this service's project is in, and whether it refuses acting for people
 * (feature 073) or leaves that allow changes (feature 074), read from the file the operator renders
 * beside the project's grants.
 *
 * Checked on access as `GrantsFile` is: at most once per `interval`, by the real file's
 * modification time. A file that cannot be read or parsed keeps what was last read, and is tried
 * again at the next interval; a missing file refuses nothing and names no organization.
 */
private[ankka] final class ActingFile(path: Path, interval: FiniteDuration) extends ActingSource:

  private val log = LoggerFactory.getLogger(getClass)

  @volatile private var held: ActingStanding = ActingStanding()
  @volatile private var modified: Long       = Long.MinValue
  @volatile private var checkedAt: Long      = Long.MinValue

  refresh(force = true)

  def standing: ActingStanding =
    refresh(force = false)
    held

  private def refresh(force: Boolean): Unit =
    val now = System.nanoTime()
    if force || now - checkedAt >= interval.toNanos then
      synchronized {
        if force || now - checkedAt >= interval.toNanos then
          checkedAt = now
          try
            if !Files.exists(path) then
              modified = Long.MinValue
              held = ActingStanding()
            else
              val time = Files.getLastModifiedTime(path.toRealPath()).toMillis
              if time != modified then
                held = ActingFile.parse(Files.readAllBytes(path))
                modified = time
          catch
            case NonFatal(failure) =>
              log.warn(
                "acting file {} could not be read; keeping what was last read: {}",
                path,
                failure.getMessage
              )
      }

private[ankka] object ActingFile:

  /** The file's name in the project's ConfigMap, beside `grants.json`. */
  val FileName: String = "acting.json"

  private final case class File(
      organization: String = "",
      refused: Boolean = false,
      changesRefused: Boolean = false
  )

  private given JsonValueCodec[File] = Codecs.make[File]

  def parse(bytes: Array[Byte]): ActingStanding =
    val file = readFromArray[File](bytes)
    ActingStanding(
      Option(file.organization).filter(_.nonEmpty),
      file.refused,
      changesRefused = file.changesRefused
    )

  /** Beside the project's declarations, where the operator renders it; none outside a cluster. */
  def fromConfig(config: com.typesafe.config.Config): Option[ActingFile] =
    Option
      .when(config.hasPath("ankka.grants.declarations"))(
        config.getString("ankka.grants.declarations")
      )
      .filter(_.nonEmpty)
      .map { declarations =>
        val interval = FiniteDuration(
          config.getDuration("ankka.grants.reload-interval").toMillis,
          java.util.concurrent.TimeUnit.MILLISECONDS
        )
        ActingFile(Path.of(declarations).resolveSibling(FileName), interval)
      }
