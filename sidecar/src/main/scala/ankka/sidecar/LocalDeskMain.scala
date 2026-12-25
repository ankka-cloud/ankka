package ankka.sidecar

import ankka.runtime.leaves.LeaveDesk
import com.github.plokhotnyuk.jsoniter_scala.core.{
  JsonReaderException,
  JsonValueCodec,
  readFromString
}
import com.github.plokhotnyuk.jsoniter_scala.macros.JsonCodecMaker
import org.slf4j.LoggerFactory

import java.util.concurrent.CountDownLatch
import scala.util.Try

/**
 * The desk on its own (feature 073, contracts/local.md): the container `ankka local up` runs beside
 * a project's services, from the sidecar's image. It answers for the control plane where a service
 * asks for a leave, for the project's people where a developer answers one, and is the issuer their
 * tokens name. What it holds is gone when it stops.
 *
 * `--port`, `--issuer`, `--project` and `--people` (a JSON array of `subject`, `name` and `email`)
 * say what it is; `ANKKA_LOCAL_CALLER_TOKEN` is the secret it shares with the services and the
 * command line.
 */
object LocalDeskMain:

  private val log = LoggerFactory.getLogger(getClass)

  private given JsonValueCodec[Vector[LeaveDesk.Person]] = JsonCodecMaker.make

  def main(args: Array[String]): Unit =
    serve(args.toVector) match
      case Left(problem) =>
        log.error("refusing to start: {}", problem)
        sys.exit(1)
      case Right(serving) =>
        log.info("the desk answers at {}", serving.url)
        val stopped = CountDownLatch(1)
        Runtime.getRuntime.addShutdownHook(Thread { () =>
          serving.stop()
          stopped.countDown()
        })
        stopped.await()

  private[sidecar] def serve(args: Vector[String]): Either[String, LeaveDesk.Serving] =
    val stated = args.grouped(2).collect { case Vector(s"--$name", value) => name -> value }.toMap
    def of(name: String) = stated.get(name).filter(_.nonEmpty).toRight(s"--$name is not given")
    for
      _ <- Option
        .when(stated.size * 2 == args.size)(())
        .toRight(s"cannot read ${args.mkString(" ")}")
      port <- of("port").flatMap(p =>
        p.toIntOption.filter(n => n >= 0 && n < 65536).toRight(s"--port '$p' is not a port")
      )
      issuer  <- of("issuer")
      project <- of("project")
      said    <- of("people")
      people  <- Try(readFromString[Vector[LeaveDesk.Person]](said)).toEither.left.map {
        case e: JsonReaderException => s"--people is not a list of people: ${e.getMessage}"
        case e                      => e.toString
      }
    yield LeaveDesk.serve(
      "0.0.0.0",
      port,
      issuer = Some(issuer),
      people = Some(people),
      project = project
    )
