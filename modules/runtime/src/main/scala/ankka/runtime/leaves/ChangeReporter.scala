package ankka.runtime.leaves

import ankka.runtime.{AnkkaExecutors, ServiceIdentity}
import ankka.sdk.ServiceClients
import org.apache.pekko.actor.typed.{ActorSystem, Extension, ExtensionId}

import java.time.{Duration, Instant}
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

/**
 * What one instance has counted under one leave that allows changes, whole and only growing
 * (feature 074, R10).
 */
private[ankka] final case class LeaveTotals(
    leave: String,
    /**
     * The run of counting these totals are of. Totals of one leave and run only grow; a leave
     * forgotten and counted again is counted in another run, so its totals starting from nothing
     * are added to the ones before rather than taken for older ones.
     */
    run: String,
    answered: Long,
    refused: Long,
    first: Instant,
    last: Instant
)

/**
 * Tells the control plane what this service's servers counted under leaves that allow changes
 * (feature 074): every `ankka.leaves.changes-report-interval`, and once more when the service has
 * stopped serving. A server hands over what it counts with `from`. Nothing waits for a report, and
 * one that fails is made again, whole, at the next interval.
 */
private[ankka] final class ChangeReporter(
    /**
     * Sends one run's totals and says whether the control plane took them; none with no address.
     */
    send: Option[(String, Vector[LeaveTotals]) => Boolean],
    warn: String => Unit
) extends Extension:

  private val sources           = CopyOnWriteArrayList[(Vector[LeaveTotals] => Boolean) => Unit]()
  private val reporting         = java.util.concurrent.locks.ReentrantLock()
  private val said              = AtomicBoolean(false)
  @volatile private var failing = false
  @volatile private[leaves] var stopTicking: () => Unit = () => ()

  /** Whether anything is counted here: only where there is a control plane to tell. */
  def counts: Boolean = send.isDefined

  /** Says, once, that a change made under a leave is counted nowhere. */
  def uncounted(): Unit =
    if said.compareAndSet(false, true) then
      warn(
        "a request came under a leave that allows changes, and this service has no control plane " +
          "address (ankka.controlplane.url): what is changed under leaves is not counted here"
      )

  /**
   * `report` hands every total not yet taken to what it is given, and keeps them if it is false.
   */
  def from(report: (Vector[LeaveTotals] => Boolean) => Unit): Unit = sources.add(report): Unit

  /** One report of everything not yet taken. Two at once would only send the same totals twice. */
  def report(): Unit =
    reporting.lock()
    try
      send.foreach { deliver =>
        sources.asScala.foreach(_ { totals =>
          val taken = totals.groupBy(_.run).toVector.map { (run, of) =>
            of.grouped(ChangeReporter.MostEntries).map(deliver(run, _)).toVector.forall(identity)
          }
          taken.forall(identity)
        })
      }
    finally reporting.unlock()

  /** The last report: made once nothing more is served, and no other after it. */
  def stop(): Unit =
    stopTicking()
    report()

  private[leaves] def answered(outcome: Either[String, Unit]): Boolean = outcome match
    case Right(_) =>
      failing = false
      true
    case Left(why) =>
      // Said once an outage, not every ten seconds of it.
      if !failing then
        warn(s"changes counted under leaves could not be reported, and will be again: $why")
      failing = true
      false

private[ankka] object ChangeReporter extends ExtensionId[ChangeReporter]:

  /** What the control plane takes in one report. */
  val MostEntries: Int = 1000

  def createExtension(system: ActorSystem[?]): ChangeReporter =
    val config = system.settings.config
    val plane  = ControlPlaneLeaves.client(
      config,
      ServiceIdentity.resolve(config),
      ServiceClients.unavailable
    )
    lazy val made: ChangeReporter = new ChangeReporter(
      plane.map(leaves => (run, totals) => made.answered(leaves.report(run, totals))),
      why => system.log.warn(why)
    )
    if made.counts then
      val every: Duration = config.getDuration("ankka.leaves.changes-report-interval")
      val ticks           = system.scheduler.scheduleWithFixedDelay(
        every,
        every,
        () => tick(made),
        AnkkaExecutors.virtual
      )
      made.stopTicking = () => ticks.cancel(): Unit
    made

  private def tick(reporter: ChangeReporter): Unit =
    try reporter.report()
    catch case NonFatal(_) => ()
