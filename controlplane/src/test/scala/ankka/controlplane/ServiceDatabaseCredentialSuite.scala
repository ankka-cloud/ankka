package ankka.controlplane

import com.github.plokhotnyuk.jsoniter_scala.core.readFromString
import ankka.controlplane.api.{ManagedCredentialReissued, ServiceStatus}
import ankka.controlplane.api.Wire.given
import ankka.controlplane.application.ServiceEntity
import ankka.controlplane.domain.{ServiceEvent, ServiceKey}
import ankka.core.EntityId

/** A managed database's credential issued again (feature 071, research R8), over real HTTP. */
class ServiceDatabaseCredentialSuite extends ManagedDatabaseRoutes:

  private def reissue(token: String, service: String) =
    send("POST", s"/projects/shop/services/$service/database/credential", token)

  private def status(service: String): ServiceStatus =
    readFromString[ServiceStatus](send("GET", s"/services/shop/$service", alice)._2)

  override def beforeAll(): Unit =
    super.beforeAll()
    for service <- Vector("cart", "local", "supplied", "new") do deploy("shop", service)
    observe("shop", "cart", "Provisioned", managed = true)
    observe("shop", "local", "Provisioned", managed = false)
    observe("shop", "supplied", "Supplied", managed = false)

  test("any member asks for it, each ask is the next generation, and the resource carries it") {
    for (who, expected) <- Vector(bob -> 1, alice -> 2) do
      val (code, body) = reissue(who, "cart")
      assertEquals(code, 200, body)
      assertEquals(
        readFromString[ManagedCredentialReissued](body),
        ManagedCredentialReissued("shop", "cart", expected)
      )
    val service = testKit.componentClient
      .forEventSourcedEntity(EntityId(ServiceKey("shop", "cart").id))
      .call(ServiceEntity.desiredState)
      .invoke()
      .getOrElse(fail("no service"))
    assertEquals(service.databaseCredentialGeneration, 2)
    val (_, history) = send("GET", "/services/shop/cart/history", alice)
    assert(history.contains("database-credential-reissued"), history)
  }

  test("it is refused for a database in the cluster, which has a certificate and no credential") {
    refused(reissue(alice, "local"), 409, "known by its certificate")
  }

  test("it is refused for a supplied database, whose credential is its owner's") {
    refused(reissue(alice, "supplied"), 409, "its owner's to change")
  }

  test("it is refused before any database was reported, and for no service at all") {
    refused(reissue(alice, "new"), 409, "has no database")
    assertEquals(reissue(alice, "nothing")._1, 404)
  }

  test("a service says that its database is managed, and what it waits for") {
    assertEquals(status("cart").database, Some("provisioned (managed)"))
    assertEquals(status("local").database, Some("provisioned"))
    observe("shop", "cart", "Recovered", managed = true)
    assertEquals(status("cart").database, Some("recovered existing data (managed)"))
    observe(
      "shop",
      "cart",
      "Waiting",
      managed = true,
      Some("waiting for its database host: making the host")
    )
    assertEquals(
      status("cart").database,
      Some("waiting for its database host: making the host")
    )
  }

  test("an event from before the generation and the report existed reads as none and not managed") {
    val bytes =
      """{"type":"ServiceObserved","generation":1,"lifecycle":"Ready","readyInstances":1,"desiredInstances":1,"database":"Provisioned"}"""
    ServiceEntity.eventSerializer.fromBytes(bytes.getBytes("UTF-8")) match
      case o: ServiceEvent.ServiceObserved => assertEquals(o.databaseManaged, false)
      case other                           => fail(other.toString)
    val event = ServiceEvent.DatabaseCredentialReissued(1)
    val wire  = new String(ServiceEntity.eventSerializer.toBytes(event), "UTF-8")
    assertEquals(wire, """{"type":"DatabaseCredentialReissued","generation":1}""")
  }
