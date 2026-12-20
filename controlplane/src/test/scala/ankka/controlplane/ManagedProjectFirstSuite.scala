package ankka.controlplane

import ankka.controlplane.api.{
  CreateProject,
  DatabaseSetting,
  ServiceDescriptor,
  ServiceSpec,
  SetProjectLocation
}
import ankka.controlplane.application.{OrganizationEntity, ProjectEntity, ServiceEntity}
import ankka.controlplane.deploy.{DeployConfig, ServiceProjector}
import ankka.controlplane.domain.{ApplyService, ServiceKey, SetDatabase}
import ankka.core.EntityId
import ankka.crd.{AnkkaProjectSpec, AnkkaServiceSpec}
import ankka.runtime.ProjectionRuntime
import ankka.testkit.{AnkkaTestKit, LogCapturing}

import scala.collection.concurrent.TrieMap
import scala.concurrent.duration.{DurationInt, FiniteDuration}

/**
 * On a managed installation a service reaches the cluster after what its project asks (feature
 * 071): the operator places a project's database by the project's resource, once and for good.
 *
 * The project's own trigger is left out and the sweep never comes, which is the trigger being
 * behind for as long as it likes.
 */
class ManagedProjectFirstSuite extends munit.FunSuite with LogCapturing:

  override val munitTimeout: FiniteDuration = 2.minutes

  /** What the cluster held of the project when each service arrived. */
  private val onArrival = TrieMap.empty[String, Option[AnkkaProjectSpec]]

  private def recording(namespaceOf: String => String) = new FakeAnkkaServiceClient:
    override def put(namespace: String, name: String, spec: AnkkaServiceSpec): Unit =
      onArrival.putIfAbsent(spec.projectId, project(namespaceOf(spec.projectId), spec.projectId))
      super.put(namespace, name, spec)

  private def arrived(databases: DatabaseConfig): Option[AnkkaProjectSpec] =
    onArrival.clear()
    val config    = DeployConfig.default.copy(sweepInterval = 1.hour)
    val projector = ServiceProjector.withClient(
      config,
      recording(config.namespaceFor),
      databases = databases
    )
    val kit = AnkkaTestKit.start(
      ControlPlane
        .componentsWith(projector)
        .filterNot(_.componentId.toString == "project-topics-trigger"),
      Seq(ProjectionRuntime(), projector)
    )
    try
      val client = kit.componentClient
      client
        .forEventSourcedEntity(EntityId("acme"))
        .call(OrganizationEntity.createOrganization)
        .invoke("Acme"): Unit
      val project = client.forEventSourcedEntity(EntityId("bank"))
      project.call(ProjectEntity.createProject).invoke(CreateProject("Bank", "acme")): Unit
      project.call(ProjectEntity.setLocation).invoke(SetProjectLocation("frankfurt")): Unit
      project
        .call(ProjectEntity.setDatabase)
        .invoke(SetDatabase(DatabaseSetting(host = Some("own"), hostClass = Some("large")))): Unit
      client
        .forEventSourcedEntity(EntityId(ServiceKey("bank", "ledger").id))
        .call(ServiceEntity.applyDescriptor)
        .invoke(
          ApplyService("bank", ServiceDescriptor("ledger", ServiceSpec("ledger:1")))
        ): Unit
      val deadline = System.nanoTime() + 60.seconds.toNanos
      while !onArrival.contains("bank") && System.nanoTime() < deadline do Thread.sleep(50)
      onArrival.getOrElse("bank", fail("the service never reached the cluster"))
    finally kit.stop()

  test("a project's location and host are in the cluster before its first service is") {
    val project = arrived(DatabaseConfig(managed = true, cloud = true))
    assertEquals(project.flatMap(_.bucketLocation), Some("frankfurt"))
    assertEquals(project.flatMap(_.database).flatMap(_.host), Some("own"))
    assertEquals(project.flatMap(_.database).flatMap(_.hostClass), Some("large"))
  }

  test("an installation whose databases are in the cluster writes a service as it did") {
    assertEquals(arrived(DatabaseConfig.default), None)
  }
