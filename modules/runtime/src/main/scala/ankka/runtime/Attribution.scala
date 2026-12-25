package ankka.runtime

import ankka.core.Metadata
import ankka.sdk.ActingAttribution

/**
 * Who acted (spec 057): the subject of the principal an endpoint authenticated, carried as
 * `ankka-attribution` in the metadata of every component call made on that person's behalf.
 *
 * Only the subject travels. A bearer never does, and neither does anything else about the
 * principal: what a component at the end of the chain learns is who it was, not what they may do. A
 * call chain keeps the first attribution, and a transport carries metadata unchanged, so a write
 * forwarded to its home arrives with the person who made it beside the installation that forwarded
 * it.
 */
object Attribution:

  val MetadataKey: String = "ankka-attribution"

  /**
   * The service that acted for them, under a leave (feature 073), as `ActingAttribution` encodes
   * it. It travels only beside the person it acted for.
   */
  val ActingKey: String = "ankka-attribution-acting"

  /** Runs `body` as `subject`'s work: every component call it makes carries them. */
  def within[A](subject: String)(body: => A): A = within(subject, None)(body)

  /** Runs `body` as the work of `acting` for `subject`, when a service acts for them. */
  def within[A](subject: String, acting: Option[String])(body: => A): A =
    Trace.attributed(subject, acting)(body)

  /** Runs `body` as the work of whoever the call that carried `metadata` was made for. */
  def continuing[A](metadata: Metadata)(body: => A): A =
    from(metadata).fold(body)(within(_, metadata.get(ActingKey))(body))

  /** Who the current thread is acting for, if an endpoint said. */
  def current: Option[String] = Trace.currentAttribution

  /** Who a call was made for, from its metadata. */
  def from(metadata: Metadata): Option[String] = metadata.get(MetadataKey)

  /** The service that acted for them, from a call's metadata, as it is kept in a record. */
  def actingFrom(metadata: Metadata): Option[String] =
    metadata.get(ActingKey).filter(_ => metadata.contains(MetadataKey))

  def decoded(acting: Option[String]): Option[ActingAttribution] =
    acting.flatMap(ActingAttribution.decode)
