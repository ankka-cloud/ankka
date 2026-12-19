package ankka.operator

import ankka.crd.{
  AnkkaSerialization,
  CloudKinds,
  CloudResource,
  CloudResourceSpec,
  CloudResourceStatus
}
import ankka.operator.cloud.{
  CloudProviderStack,
  PostgresInCluster,
  ScriptedDatabaseAccount,
  ScriptedFulfilment,
  SecretWrites,
  ServerState
}
import io.fabric8.kubernetes.client.{Config, KubernetesClient, KubernetesClientBuilder}
import org.testcontainers.k3s.K3sContainer
import org.testcontainers.utility.DockerImageName

import java.time.Instant
import scala.collection.mutable
import scala.concurrent.duration.{DurationInt, FiniteDuration}

/**
 * The scripted cloud provider's database hosts with a real Postgres behind them (feature 071,
 * research R15), on k3s: what the cluster features rest on, proved before they do. Each case is a
 * fact about Postgres or the API server that research assumed.
 */
class ScriptedDatabasesClusterSuite extends munit.FunSuite:

  override val munitTimeout: FiniteDuration = 10.minutes
  override def munitIgnore: Boolean         = sys.props.get("ankka.cluster.tests").contains("off")

  private var k3s: K3sContainer          = null
  private var k8s: KubernetesClient      = null
  private var servers: PostgresInCluster = null
  private var f: ScriptedFulfilment      = null

  private val held    = mutable.Map.empty[String, Map[String, String]]
  private val secrets = new SecretWrites:
    def create(ns: String, name: String, e: Map[String, String]) =
      if held.contains(name) then SecretWrites.Outcome.Exists
      else
        held(name) = e
        SecretWrites.Outcome.Created
    def patch(ns: String, name: String, e: Map[String, String]): Unit = held(name) = e

  override def beforeAll(): Unit =
    if !munitIgnore then
      k3s = new K3sContainer(DockerImageName.parse("rancher/k3s:v1.35.1-k3s1"))
      k3s.start()
      k8s = new KubernetesClientBuilder()
        .withConfig(Config.fromKubeconfig(k3s.getKubeConfigYaml))
        .withKubernetesSerialization(AnkkaSerialization())
        .build()
      CloudProviderStack.install(k3s, k8s)
      servers = PostgresInCluster(k3s, k8s)
      servers.install()
      f = ScriptedFulfilment(
        "gcp",
        "acct",
        "here",
        3.seconds,
        databaseAccount = ScriptedDatabaseAccount(servers)
      )

  override def afterAll(): Unit =
    if k8s != null then k8s.close()
    if k3s != null then k3s.stop()

  private def ask(
      name: String,
      kind: String,
      generation: Long,
      previous: Option[CloudResourceStatus],
      parameters: (String, String)*
  ): CloudResourceStatus =
    val spec = CloudResourceSpec(
      "gcp",
      kind,
      credentialGeneration = generation,
      parameters = parameters.toMap
    )
    f.fulfil("ankka-shop", name, spec, generation, previous, secrets)

  private def host(name: String, purpose: String, replicas: Int, more: (String, String)*) =
    var status = Option.empty[CloudResourceStatus]
    val until  = System.nanoTime() + 240.seconds.toNanos
    while status.forall(_.phase == CloudKinds.Waiting) && System.nanoTime() < until do
      status = Some(
        ask(
          name,
          CloudKinds.DatabaseHost,
          1L,
          status,
          (Vector(
            "purpose"     -> purpose,
            "location"    -> "here",
            "class"       -> "",
            "replicas"    -> replicas.toString,
            "synchronous" -> (replicas > 0).toString
          ) ++ more)*
        )
      )
      Thread.sleep(1000)
    assertEquals(status.map(_.phase), Some(CloudKinds.Ready), status.toString)
    status.get

  private def database(hostId: String, name: String) =
    ask(s"$name@$hostId", CloudKinds.Database, 1L, None, "host" -> hostId, "name" -> name)

  private def login(
      hostId: String,
      name: String,
      generation: Long = 1L,
      previous: Option[CloudResourceStatus] = None
  ) =
    val secret = s"$name-at-$hostId"
    val status = ask(
      secret,
      CloudKinds.DatabaseCredential,
      generation,
      previous,
      "host"       -> hostId,
      "database"   -> name,
      "access"     -> "own",
      "secretName" -> secret
    )
    (status, held(secret)("ANKKA_DB_USER"), held(secret)("ANKKA_DB_PASSWORD"))

  test("a login acts as its database's owner, so the schema it makes is the next login's too") {
    host("bank.database-host", "project", 0): Unit
    database("bank-database-host", "bank_ledger"): Unit
    val (first, one, oneSecret) = login("bank-database-host", "bank_ledger")
    assertEquals(
      servers.connect("bank-database-host", one, oneSecret, "bank_ledger"),
      true -> "bank_ledger",
      "current_user is the owner, over TLS checked by name"
    )
    // What the schema step does, as it does it: as the login, through psql.
    PkiStack.kubectl(
      k3s,
      "-n",
      PostgresInCluster.Namespace,
      "exec",
      servers.primaryOf("bank-database-host"),
      "-c",
      "postgres",
      "--",
      "env",
      s"PGPASSWORD=$oneSecret",
      "psql",
      "-h",
      "127.0.0.1",
      "-U",
      one,
      "-d",
      "bank_ledger",
      "-v",
      "ON_ERROR_STOP=1",
      "-c",
      "create table event_journal (n int); insert into event_journal values (7)"
    ): Unit
    assertEquals(
      servers
        .query(
          "bank-database-host",
          "bank_ledger",
          "select tableowner from pg_tables where tablename = 'event_journal'"
        )
        .trim,
      "bank_ledger"
    )
    val (second, two, twoSecret) = login("bank-database-host", "bank_ledger", 2L, Some(first))
    assertNotEquals(one, two)
    assert(servers.connect("bank-database-host", one, oneSecret, "bank_ledger")._1, "in the grace")
    assert(servers.connect("bank-database-host", two, twoSecret, "bank_ledger")._1)
    Thread.sleep(3500)
    f.tend(
      CloudResourceSpec(
        "gcp",
        CloudKinds.DatabaseCredential,
        credentialGeneration = 2L,
        parameters = Map(
          "host"       -> "bank-database-host",
          "database"   -> "bank_ledger",
          "access"     -> "own",
          "secretName" -> "bank_ledger-at-bank-database-host"
        )
      ),
      second
    )
    val (admitted, told) = servers.connect("bank-database-host", one, oneSecret, "bank_ledger")
    assert(!admitted && told.contains("not permitted to log in"), told)
    assert(servers.connect("bank-database-host", two, twoSecret, "bank_ledger")._1)
  }

  test("a login is refused by every other database on its host") {
    database("bank-database-host", "shop_cart"): Unit
    val (_, cart, secret) = login("bank-database-host", "shop_cart")
    assert(servers.connect("bank-database-host", cart, secret, "shop_cart")._1)
    val (admitted, told) = servers.connect("bank-database-host", cart, secret, "bank_ledger")
    assert(!admitted && told.contains("permission denied for database"), told)
  }

  test(
    "no service can hold open what every other's database is made from, or take every connection"
  ) {
    val cart   = held("shop_cart-at-bank-database-host")("ANKKA_DB_USER")
    val secret = held("shop_cart-at-bank-database-host")("ANKKA_DB_PASSWORD")
    for shut <- Vector("template1", "postgres") do
      val (admitted, told) = servers.connect("bank-database-host", cart, secret, shut)
      assert(!admitted && told.contains("permission denied for database"), s"$shut: $told")
    assertEquals(
      servers
        .query(
          "bank-database-host",
          "postgres",
          "select datconnlimit from pg_database where datname = 'shop_cart'"
        )
        .trim,
      PostgresInCluster.Connections.toString
    )
    // Its owner may lift that one, and a service acts as the owner; its login's it may not.
    def as(statement: String) = PkiStack
      .exec(
        k3s,
        60.seconds,
        "kubectl",
        "-n",
        PostgresInCluster.Namespace,
        "exec",
        servers.primaryOf("bank-database-host"),
        "-c",
        "postgres",
        "--",
        "env",
        s"PGPASSWORD=$secret",
        "psql",
        "-h",
        "127.0.0.1",
        "-U",
        cart,
        "-d",
        "shop_cart",
        "-v",
        "ON_ERROR_STOP=1",
        "-c",
        "reset role",
        "-c",
        statement
      )
      .getExitCode
    assertNotEquals(as(s"""alter role "$cart" connection limit -1"""), 0)
    assertEquals(
      servers
        .query(
          "bank-database-host",
          "postgres",
          s"select rolconnlimit from pg_roles where rolname = '$cart'"
        )
        .trim,
      PostgresInCluster.Connections.toString
    )
  }

  test("ending a login ends the sessions it has") {
    database("bank-database-host", "bank_open"): Unit
    val (_, open, secret) = login("bank-database-host", "bank_open")
    val held              = java.util.concurrent.CompletableFuture.supplyAsync(() =>
      PkiStack.exec(
        k3s,
        60.seconds,
        "kubectl",
        "-n",
        PostgresInCluster.Namespace,
        "exec",
        servers.primaryOf("bank-database-host"),
        "-c",
        "postgres",
        "--",
        "env",
        s"PGPASSWORD=$secret",
        "psql",
        "-h",
        "127.0.0.1",
        "-U",
        open,
        "-d",
        "bank_open",
        "-c",
        "select pg_sleep(50)"
      )
    )
    def sessions = servers
      .query(
        "bank-database-host",
        "postgres",
        s"select count(*) from pg_stat_activity where usename = '$open'"
      )
      .trim
    val until = System.nanoTime() + 20.seconds.toNanos
    while sessions == "0" && System.nanoTime() < until do Thread.sleep(200)
    assertEquals(sessions, "1")
    servers.end("bank-database-host", open)
    assert(held.get(20, java.util.concurrent.TimeUnit.SECONDS).getExitCode != 0)
    assertEquals(sessions, "0")
  }

  test("a restore holds what was marked, and the logins it carried are refused there") {
    val (_, cart, secret) =
      (
        0,
        held("shop_cart-at-bank-database-host")("ANKKA_DB_USER"),
        held("shop_cart-at-bank-database-host")("ANKKA_DB_PASSWORD")
      )
    servers.mark("bank-database-host", Instant.now())
    val moment = Instant.now().toString
    servers.query("bank-database-host", "bank_ledger", "insert into event_journal values (8)"): Unit
    host(
      "bank.database-host-r1",
      "restore",
      0,
      "fromHost" -> "bank-database-host",
      "moment"   -> moment
    ): Unit
    assertEquals(
      servers.query("bank-database-host-r1", "bank_ledger", "select n from event_journal").trim,
      "7"
    )
    // Before a database is asked for there, which a failed check and a rehearsal never do.
    val carried = servers.connect("bank-database-host-r1", cart, secret, "shop_cart")
    assert(!carried._1 && carried._2.contains("not permitted to log in"), carried._2)
    assertEquals(database("bank-database-host-r1", "shop_cart").phase, CloudKinds.Recovered)
    val (admitted, told) = servers.connect("bank-database-host-r1", cart, secret, "shop_cart")
    assert(!admitted && told.contains("not permitted to log in"), told)
    val (_, fresh, freshSecret) = login("bank-database-host-r1", "shop_cart")
    assert(servers.connect("bank-database-host-r1", fresh, freshSecret, "shop_cart")._1)
  }

  test("a lost primary's standby is promoted and holds every write that was acknowledged") {
    host("games.database-host", "project", 1): Unit
    assertEquals(servers.state("games-database-host"), ServerState.Up(2))
    database("games-database-host", "games_lobby"): Unit
    servers.query("games-database-host", "games_lobby", "create table t as select 41 as n"): Unit
    val before = servers.primaryOf("games-database-host")
    servers.losePrimary("games-database-host"): Unit
    assertNotEquals(servers.primaryOf("games-database-host"), before)
    val (_, lobby, secret) = login("games-database-host", "games_lobby")
    var admitted           = false
    val until              = System.nanoTime() + 60.seconds.toNanos
    while !admitted && System.nanoTime() < until do
      admitted = servers.connect("games-database-host", lobby, secret, "games_lobby")._1
      if !admitted then Thread.sleep(1000)
    assert(admitted, "the host's address is the promoted instance's")
    assertEquals(servers.query("games-database-host", "games_lobby", "select n from t").trim, "41")
  }

  test("an authority of six kilobytes is carried by a request's status") {
    val pem     = "-----BEGIN CERTIFICATE-----\n" + ("QUJD" * 16 + "\n") * 92 + "-----END-----\n"
    val request = CloudResource(
      "default",
      "platform.database-host",
      CloudResourceSpec("gcp", CloudKinds.DatabaseHost, ankka.crd.CloudSubject("platform"))
    )
    assert(pem.length > 6000, pem.length.toString)
    k8s.resource(request).create(): Unit
    val named = k8s
      .resources(classOf[CloudResource])
      .inNamespace("default")
      .withName("platform.database-host")
    named.editStatus { r =>
      r.setStatus(CloudResourceStatus(Some(1L), "Ready", outputs = Map("authority" -> pem)))
      r
    }: Unit
    assertEquals(named.get().getStatus.outputs("authority"), pem)
  }

  test("a host that is removed is gone, and no other is") {
    servers.remove("bank-database-host-r1")
    assert(!servers.serves("bank-database-host-r1"))
    assert(servers.serves("bank-database-host"))
  }
