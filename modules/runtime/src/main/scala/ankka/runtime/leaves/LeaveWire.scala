package ankka.runtime.leaves

import com.github.plokhotnyuk.jsoniter_scala.core.JsonValueCodec
import com.github.plokhotnyuk.jsoniter_scala.macros.{CodecMakerConfig, JsonCodecMaker}

import java.time.Instant

/**
 * The control plane's leave routes as a service speaks them (feature 073). Written here as well as
 * in the control plane's own API, which the runtime does not depend on; `LeaveContractSuite` runs
 * one set of cases over both sides.
 */
private[ankka] object LeaveWire:

  final case class Terms(
      allows: String = "read",
      organizations: Option[Vector[String]] = None,
      reference: String = "",
      lasts: Option[Long] = None,
      /** Absent under `read`, as a service of before them asks. */
      services: Option[Vector[Service]] = None
  ):
    /** The services it names, one named twice kept once. */
    def named: Vector[Service] = services.toVector.flatten.distinct
  final case class Requested(code: String, openUntil: Instant, address: Option[String] = None)
  final case class Person(subject: String, display: Option[String] = None)
  final case class Outcome(
      state: String,
      leave: Option[String] = None,
      person: Option[Person] = None,
      bound: Option[Instant] = None,
      allows: Option[String] = None,
      services: Vector[Service] = Vector.empty
  )
  final case class Token(token: String, expiresAt: Instant)
  final case class Reading(reading: String, answered: Long, refused: Long)
  final case class Reads(leave: String, readings: Vector[Reading] = Vector.empty)

  /** What an instance counted under one leave, in its `Report` (feature 074). */
  final case class Counted(
      leave: String,
      answered: Long,
      refused: Long,
      first: Instant,
      last: Instant
  )
  final case class Report(instance: String, counts: Vector[Counted] = Vector.empty)
  final case class Service(project: String, name: String)
  final case class Changed(
      project: String,
      name: String,
      // No defaults: the codec leaves a field at its default out, and a count of none is said.
      answered: Long,
      refused: Long,
      first: Option[Instant] = None,
      last: Option[Instant] = None
  )
  final case class Changes(leave: String, services: Vector[Changed] = Vector.empty)
  final case class Ended(how: String, at: Instant)
  final case class View(
      id: String,
      service: Service,
      allows: String,
      reference: String,
      person: Person,
      givenAt: Instant,
      bound: Instant,
      organizations: Option[Vector[String]] = None,
      ended: Option[Ended] = None,
      services: Vector[Service] = Vector.empty
  )

  /** An open request, as the desk lists it to whoever answers for a person. */
  final case class Asked(
      code: String,
      service: Service,
      allows: String,
      reference: String,
      openUntil: Instant,
      organizations: Option[Vector[String]] = None,
      lasts: Option[Long] = None,
      services: Vector[Service] = Vector.empty
  )
  final case class Subject(subject: String)
  final case class Problem(status: Int = 0, error: String = "")

  // An unknown field is skipped: a newer control plane may say more. `readings` is written empty.
  private inline def lenient =
    CodecMakerConfig.withSkipUnexpectedFields(true).withTransientEmpty(false)

  given JsonValueCodec[Terms]                   = JsonCodecMaker.make(lenient)
  given JsonValueCodec[Requested]               = JsonCodecMaker.make(lenient)
  given JsonValueCodec[Outcome]                 = JsonCodecMaker.make(lenient)
  given JsonValueCodec[Token]                   = JsonCodecMaker.make(lenient)
  given JsonValueCodec[Reads]                   = JsonCodecMaker.make(lenient)
  given JsonValueCodec[View]                    = JsonCodecMaker.make(lenient)
  given views: JsonValueCodec[Vector[View]]     = JsonCodecMaker.make(lenient)
  given openAsks: JsonValueCodec[Vector[Asked]] = JsonCodecMaker.make(lenient)
  given JsonValueCodec[Changes]                 = JsonCodecMaker.make(lenient)
  given JsonValueCodec[Report]                  = JsonCodecMaker.make(lenient)
  given JsonValueCodec[Subject]                 = JsonCodecMaker.make(lenient)
  given JsonValueCodec[Problem]                 = JsonCodecMaker.make(lenient)
