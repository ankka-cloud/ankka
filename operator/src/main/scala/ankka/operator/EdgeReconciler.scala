package ankka.operator

import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext
import io.fabric8.kubernetes.api.model.GenericKubernetesResource
import io.fabric8.kubernetes.client.KubernetesClient
import io.fabric8.kubernetes.client.informers.{ResourceEventHandler, SharedIndexInformer}
import org.slf4j.{Logger, LoggerFactory}

import java.util.concurrent.{Executors, ScheduledExecutorService, TimeUnit}
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

/**
 * Keeps the installation's address ranges in the gateway policies that ask for them
 * (`EdgeAdmissions`): the first reconciler whose objects are shipped by the platform's components
 * rather than made for an `AnkkaService`. It writes a policy's rules and nothing else of it, and
 * never makes or removes one.
 *
 * It also watches the policies the operator made for services, whose acceptance by the gateway is
 * what a service being exposed with a closed path waits for.
 *
 * A fresh installation may start the operator before Envoy Gateway's types exist, so the watch is
 * tried again until it starts; a cluster that never has them is one with nothing to close.
 */
final class EdgeReconciler(
    client: KubernetesClient,
    settings: Settings,
    executor: Executor,
    wake: ServiceRef => Unit
) extends AutoCloseable:

  private val log: Logger = LoggerFactory.getLogger("ankka.operator.edge")

  @volatile private var informers: Vector[SharedIndexInformer[GenericKubernetesResource]] =
    Vector.empty
  @volatile private var said = false

  private val scheduler: ScheduledExecutorService =
    Executors.newSingleThreadScheduledExecutor { r =>
      val thread = new Thread(r, "ankka-operator-edge")
      thread.setDaemon(true)
      thread
    }

  def start(): Unit =
    scheduler.scheduleWithFixedDelay(
      () => if informers.isEmpty then watch(),
      0L,
      EdgeReconciler.WatchRetrySeconds,
      TimeUnit.SECONDS
    ): Unit

  private def watch(): Unit =
    val resync   = settings.resyncInterval.toMillis
    val policies = client
      .genericKubernetesResources(EdgeReconciler.ApiVersion, EdgeReconciler.SecurityPolicy)
      .inAnyNamespace()
    var started = Vector.empty[SharedIndexInformer[GenericKubernetesResource]]
    try
      started :+= policies.withLabel(EdgeAdmissions.Key).inform(onChange(admit), resync)
      started :+= policies
        .withLabel(Labels.EdgeKey)
        // One that is gone as well: a closed path is open until its service's next pass writes it.
        .inform(onChange(wakeOwner, wakeOwner), resync)
      informers = started
      log.info("watching the gateway's policies")
    catch
      case NonFatal(e) =>
        // Both or neither: the next try starts them again.
        started.foreach(_.close())
        if !said then
          said = true
          log.info("no Envoy Gateway policies in this cluster yet: {}", e.getMessage)

  private def wakeOwner(policy: GenericKubernetesResource): Unit = owner(policy).foreach(wake)

  private def onChange(
      f: GenericKubernetesResource => Unit,
      gone: GenericKubernetesResource => Unit = _ => ()
  ): ResourceEventHandler[GenericKubernetesResource] =
    new ResourceEventHandler[GenericKubernetesResource]:
      def onAdd(p: GenericKubernetesResource): Unit                                    = safely(p)
      def onUpdate(old: GenericKubernetesResource, p: GenericKubernetesResource): Unit = safely(p)
      def onDelete(p: GenericKubernetesResource, unknown: Boolean): Unit               = gone(p)
      private def safely(p: GenericKubernetesResource): Unit                           =
        try f(p)
        catch
          case NonFatal(e) =>
            log.warn(
              "could not write the rules of securitypolicy {}/{}; tried again at the next resync: {}",
              p.getMetadata.getNamespace,
              p.getMetadata.getName,
              e.getMessage
            )

  private def admit(policy: GenericKubernetesResource): Unit =
    val meta   = policy.getMetadata
    val admits =
      Option(meta.getLabels).flatMap(l => Option(l.get(EdgeAdmissions.Key))).getOrElse("")
    EdgeAdmissions.rules(admits, settings.edge) match
      case Right(rules) =>
        executor.execute(Action.EnsureAdmissions(meta.getNamespace, meta.getName, rules))
      case Left(problem) =>
        log.error(
          "securitypolicy {}/{} is labelled {} with a value the operator does not know, and is " +
            "left as it is: {}",
          meta.getNamespace,
          meta.getName,
          EdgeAdmissions.Key,
          problem
        )

  private def owner(policy: GenericKubernetesResource): Option[ServiceRef] =
    Option(policy.getMetadata).flatMap(m =>
      Option(m.getLabels)
        .map(_.asScala.toMap)
        .filter(Labels.ownedByAnkka)
        .flatMap(_.get(Labels.ServiceKey))
        .map(ServiceRef(m.getNamespace, _))
    )

  /** For the health check: a watch that started and has stopped. */
  def problems: Vector[String] =
    informers.collect {
      case i if !i.isRunning => "the SecurityPolicy informer has stopped"
    }.distinct

  def close(): Unit =
    scheduler.shutdownNow(): Unit
    informers.foreach(_.close())
    informers = Vector.empty

object EdgeReconciler:
  val ApiVersion: String           = "gateway.envoyproxy.io/v1alpha1"
  val SecurityPolicy: String       = "SecurityPolicy"
  val BackendTrafficPolicy: String = "BackendTrafficPolicy"

  /**
   * One of the two kinds, by its address. Asked for by its kind alone, the client looks the kind up
   * in the cluster first and throws, with no status code, where the cluster has none; by address
   * the answer is an ordinary 404, which a reader takes for "nothing there".
   */
  def context(kind: String): ResourceDefinitionContext =
    new ResourceDefinitionContext.Builder()
      .withGroup("gateway.envoyproxy.io")
      .withVersion("v1alpha1")
      .withKind(kind)
      .withPlural(if kind == SecurityPolicy then "securitypolicies" else "backendtrafficpolicies")
      .withNamespaced(true)
      .build()

  private val WatchRetrySeconds = 10L
