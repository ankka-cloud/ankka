package ankka.operator.cloud

import ankka.operator.PkiStack
import ankka.testpki.TestPki
import io.fabric8.kubernetes.api.model.{
  ConfigMapBuilder,
  NamespaceBuilder,
  ObjectMetaBuilder,
  SecretBuilder
}
import io.fabric8.kubernetes.client.KubernetesClient
import org.testcontainers.images.builder.Transferable
import org.testcontainers.k3s.K3sContainer

import java.time.Instant
import scala.collection.mutable
import scala.jdk.CollectionConverters.*

/**
 * A real Postgres behind each scripted database host (feature 071, research R15), in a namespace of
 * their own in the suite's cluster, made by the suite's administrator and never under the cloud
 * provider's token, whose grant could not. It stands for what a cloud does: it serves TLS from an
 * authority of its own, keeps a standby, promotes it, and gives back what a host held.
 *
 * What it does not do, and says so: a restore is to a '''mark''', a dump kept under the time it was
 * taken, never to any moment. Any moment is a cloud's archive, proven where there is a cloud.
 */
final class PostgresInCluster(k3s: K3sContainer, admin: KubernetesClient) extends ScriptedServers:
  import PostgresInCluster.*

  private val pki = TestPki.root("scripted cloud databases")

  private final case class Server(
      var primary: String,
      var standby: Option[String],
      var synchronous: Boolean,
      var loading: Option[String],
      var joined: Boolean = false,
      var next: Int = 1
  )
  private val servers = mutable.Map.empty[String, Server]
  private val marks   = mutable.Map.empty[String, Vector[(Instant, String)]]

  private def meta(name: String) = new ObjectMetaBuilder().withName(name).build()

  def install(): Unit =
    admin
      .namespaces()
      .resource(
        new NamespaceBuilder().withMetadata(meta(Namespace)).build()
      )
      .serverSideApply(): Unit
    admin
      .configMaps()
      .inNamespace(Namespace)
      .resource(
        new ConfigMapBuilder()
          .withMetadata(meta("scripted-init"))
          // The image's own rules admit any role over the network, and no replica.
          .withData(
            Map(
              "replication.sh" ->
                "echo 'host replication all all scram-sha-256' >> \"$PGDATA/pg_hba.conf\"\n"
            ).asJava
          )
          .build()
      )
      .serverSideApply(): Unit

  // ── a server ──────────────────────────────────────────────────────────────

  def exists(id: String): Boolean = servers.contains(id)

  def make(
      id: String,
      instances: Int,
      synchronous: Boolean,
      from: Option[(String, Instant)]
  ): Unit =
    certificate(id, pki)
    val first = s"$id-0"
    kubectlApply(service(id) + "\n---\n" + pod(id, first, primaryIs = None))
    val held = from.map((source, at) =>
      marks.getOrElse(source, Vector.empty).findLast(_._1 == at).map(_._2).getOrElse("")
    )
    servers(id) = Server(first, None, synchronous, held)
    if instances > 1 then resize(id, instances, synchronous)

  def resize(id: String, instances: Int, synchronous: Boolean): Unit =
    val s = servers(id)
    s.synchronous = synchronous
    if instances > 1 && s.standby.isEmpty then
      // Made once the primary answers: a standby is a copy of it.
      s.standby = Some(s"$id-${s.next}")
      s.next += 1
      s.joined = false

  def state(id: String): ServerState =
    val s = servers(id)
    if !answers(s.primary) then ServerState.Making("the database host is starting")
    else
      s.loading.foreach { dump =>
        load(s.primary, dump)
        s.loading = None
      }
      s.standby match
        case None          => ServerState.Up(1)
        case Some(standby) =>
          if !s.joined then
            kubectlApply(pod(id, standby, primaryIs = Some(address(id)._1)))
            s.joined = true
          if streaming(s.primary) then
            if s.synchronous then
              sql(s.primary, "postgres", "ALTER SYSTEM SET synchronous_standby_names = '*'"): Unit
              sql(s.primary, "postgres", "SELECT pg_reload_conf()"): Unit
            ServerState.Up(2)
          else if s.synchronous then ServerState.Making("the database host's replica is joining")
          else ServerState.Up(1)

  def address(id: String): (String, String) = s"$id.$Namespace.svc.cluster.local" -> "5432"

  val authority: String = pki.pem

  def remove(id: String): Unit =
    servers.remove(id).foreach { s =>
      for pod <- s.primary +: s.standby.toVector do
        admin.pods().inNamespace(Namespace).withName(pod).withGracePeriod(0).delete(): Unit
      admin.services().inNamespace(Namespace).withName(id).delete(): Unit
      admin.secrets().inNamespace(Namespace).withName(s"$id-tls").delete(): Unit
    }

  /** Whether the host's address is still there: what a removal took away. */
  def serves(id: String): Boolean =
    admin.services().inNamespace(Namespace).withName(id).get() != null

  // ── what a suite does to one ──────────────────────────────────────────────

  /**
   * The primary is lost, as a cloud loses one: gone at once, its standby promoted and the host's
   * address moved to it. Answers the instance promoted.
   */
  def losePrimary(id: String): String =
    val s        = servers(id)
    val promoted = s.standby.getOrElse(throw IllegalStateException(s"$id has no replica"))
    admin.pods().inNamespace(Namespace).withName(s.primary).withGracePeriod(0).delete(): Unit
    sql(promoted, "postgres", "SELECT pg_promote()"): Unit
    PkiStack.kubectl(
      k3s,
      "-n",
      Namespace,
      "label",
      "pod",
      promoted,
      "role=primary",
      "--overwrite"
    ): Unit
    s.primary = promoted
    s.standby = None
    s.joined = false
    promoted

  def primaryOf(id: String): String = servers(id).primary

  /** Serve from now on a certificate another authority issued, as an impostor would. */
  def impersonate(id: String): Unit =
    certificate(id, TestPki.root("nobody's authority"))
    reloadWhenMounted(id)

  /** Serve the certificate the host's own authority issued again. */
  def restoreCertificate(id: String): Unit =
    certificate(id, pki)
    reloadWhenMounted(id)

  /** One statement as the cloud's own administrator, for an assertion. */
  def query(id: String, database: String, statement: String): String =
    sql(servers(id).primary, database, statement)

  /**
   * Connect as a login would, from the host's own pod, over TLS and by its address: whether it was
   * let in, and what it was told.
   */
  def connect(id: String, login: String, password: String, database: String): (Boolean, String) =
    val (host, port) = address(id)
    val result       = PkiStack.exec(
      k3s,
      scala.concurrent.duration.Duration(60, "seconds"),
      "kubectl",
      "-n",
      Namespace,
      "exec",
      servers(id).primary,
      "-c",
      "postgres",
      "--",
      "env",
      s"PGPASSWORD=$password",
      "psql",
      s"host=$host port=$port user=$login dbname=$database sslmode=verify-full " +
        "sslrootcert=/tls/ca.crt connect_timeout=10",
      "-tAc",
      "select current_user"
    )
    (result.getExitCode == 0) -> (result.getStdout + result.getStderr).trim

  // ── marks ─────────────────────────────────────────────────────────────────

  def mark(id: String, at: Instant): Unit =
    val dump = exec(
      servers(id).primary,
      "pg_dumpall",
      "-U",
      "postgres",
      "--clean",
      "--if-exists"
    )
    marks(id) = marks.getOrElse(id, Vector.empty) :+ (at -> dump)

  def markBefore(id: String, moment: Instant): Option[Instant] =
    marks.getOrElse(id, Vector.empty).map(_._1).filterNot(_.isAfter(moment)).lastOption

  // ── databases and logins ──────────────────────────────────────────────────

  def databases(id: String): Set[String] =
    lines(sql(servers(id).primary, "postgres", "select datname from pg_database")).toSet

  def ownedBy(id: String, name: String): Option[String] =
    lines(
      sql(
        servers(id).primary,
        "postgres",
        "select 'is ' || coalesce(shobj_description(oid, 'pg_authid'), '') from pg_roles " +
          s"where rolname = '$name'"
      )
    ).headOption.map(_.stripPrefix("is").trim)

  def close(id: String): Unit =
    // A session held open in the template stops every other service's database from being made.
    sql(
      servers(id).primary,
      "postgres",
      "REVOKE CONNECT, TEMPORARY ON DATABASE postgres, template1 FROM PUBLIC"
    ): Unit

  def createDatabase(id: String, name: String, owner: String): Unit =
    val pod = servers(id).primary
    // Made and marked in one statement, so a role with no mark is never one left half made.
    sql(
      pod,
      "postgres",
      s"""DO $$$$ BEGIN
         |  IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = '$name') THEN
         |    CREATE ROLE "$name" NOLOGIN;
         |    COMMENT ON ROLE "$name" IS '$owner';
         |  END IF;
         |END $$$$""".stripMargin
    ): Unit
    sql(
      pod,
      "postgres",
      s"""CREATE DATABASE "$name" OWNER "$name" TEMPLATE template0 CONNECTION LIMIT $Connections"""
    ): Unit
    sql(pod, "postgres", s"""REVOKE CONNECT ON DATABASE "$name" FROM PUBLIC"""): Unit

  def everyLogin(id: String): Vector[Login] =
    lines(
      sql(
        servers(id).primary,
        "postgres",
        "select rolname, rolcanlogin, coalesce(shobj_description(oid, 'pg_authid'), '') " +
          "from pg_roles where rolcanlogin and not rolsuper order by oid"
      )
    ).map(_.split("\\|", -1)).collect { case Array(name, live, note) =>
      Login(name, live == "t", note)
    }

  def logins(id: String, owner: String): Vector[Login] =
    lines(
      sql(
        servers(id).primary,
        "postgres",
        "select m.rolname, m.rolcanlogin, coalesce(shobj_description(m.oid, 'pg_authid'), '') " +
          "from pg_auth_members a join pg_roles m on m.oid = a.member " +
          s"join pg_roles o on o.oid = a.roleid where o.rolname = '$owner' order by m.oid"
      )
    ).map(_.split("\\|", -1)).collect { case Array(name, live, note) =>
      Login(name, live == "t", note)
    }

  def createLogin(id: String, owner: String, login: String, password: String, note: String): Unit =
    // One transaction: a login with no owner's rights, or that does not act as the owner, would
    // make the schema its own and lock the next login out of it.
    sql(
      servers(id).primary,
      "postgres",
      s"""BEGIN;
         |CREATE ROLE "$login" LOGIN PASSWORD '$password' CONNECTION LIMIT $Connections IN ROLE "$owner";
         |ALTER ROLE "$login" SET role = '$owner';
         |COMMENT ON ROLE "$login" IS '$note';
         |COMMIT;""".stripMargin
    ): Unit

  def createReader(id: String, login: String, password: String, dbs: Vector[String]): Unit =
    val pod = servers(id).primary
    sql(
      pod,
      "postgres",
      s"""DO $$$$ BEGIN
         |  IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = '$login') THEN
         |    CREATE ROLE "$login" LOGIN IN ROLE pg_read_all_data;
         |  END IF;
         |END $$$$;
         |ALTER ROLE "$login" LOGIN PASSWORD '$password';
         |ALTER ROLE "$login" SET default_transaction_read_only = on;""".stripMargin
    ): Unit
    sql(pod, "postgres", s"""GRANT CONNECT ON DATABASE postgres TO "$login""""): Unit
    // A service newer than the moment has no database in the copy: there is nothing to read there.
    val held = databases(id)
    dbs
      .filter(held)
      .foreach(db => sql(pod, "postgres", s"""GRANT CONNECT ON DATABASE "$db" TO "$login""""): Unit)

  def note(id: String, login: String, note: String): Unit =
    sql(servers(id).primary, "postgres", s"""COMMENT ON ROLE "$login" IS '$note'"""): Unit

  def end(id: String, login: String): Unit =
    val pod = servers(id).primary
    sql(pod, "postgres", s"""ALTER ROLE "$login" NOLOGIN"""): Unit
    // It stops the next session and not the ones there are.
    sql(
      pod,
      "postgres",
      s"select count(pg_terminate_backend(pid)) from pg_stat_activity where usename = '$login'"
    ): Unit

  // ── the cluster ───────────────────────────────────────────────────────────

  private def lines(out: String): Vector[String] =
    out.linesIterator.map(_.trim).filter(_.nonEmpty).toVector

  private def exec(pod: String, command: String*): String =
    val result = PkiStack.exec(
      k3s,
      scala.concurrent.duration.Duration(120, "seconds"),
      (Vector("kubectl", "-n", Namespace, "exec", pod, "-c", "postgres", "--") ++ command)*
    )
    if result.getExitCode != 0 then
      throw IllegalStateException(s"${command.take(1).mkString} in $pod: ${result.getStderr}")
    result.getStdout

  private def sql(pod: String, database: String, statement: String): String =
    exec(
      pod,
      "psql",
      "-U",
      "postgres",
      "-d",
      database,
      "-v",
      "ON_ERROR_STOP=1",
      "-qtAc",
      statement
    )

  private def answers(pod: String): Boolean =
    // Over the network, not the socket: the image answers on the socket while it is still
    // initialising, and then restarts.
    try exec(pod, "pg_isready", "-h", "127.0.0.1", "-U", "postgres").contains("accepting")
    catch case _: Exception => false

  private def streaming(pod: String): Boolean =
    try lines(sql(pod, "postgres", "select state from pg_stat_replication")).contains("streaming")
    catch case _: Exception => false

  private def load(pod: String, dump: String): Unit =
    val file = s"/tmp/scripted-$pod.sql"
    k3s.copyFileToContainer(Transferable.of(dump), file)
    // Not stopped at the first error: the dump drops and makes again the role it is loaded as.
    val result = PkiStack.exec(
      k3s,
      scala.concurrent.duration.Duration(180, "seconds"),
      "sh",
      "-c",
      s"kubectl -n $Namespace exec -i $pod -c postgres -- psql -U postgres -q -f - < $file"
    )
    require(result.getExitCode == 0, s"loading a mark into $pod: ${result.getStderr}")

  private def certificate(id: String, authority: TestPki): Unit =
    val (host, _) = address(id)
    val leaf      =
      authority.issue(dnsNames = Vector(id, host)) // the first is the common name, at most 64
    admin
      .secrets()
      .inNamespace(Namespace)
      .resource(
        new SecretBuilder()
          .withMetadata(meta(s"$id-tls"))
          .withStringData(
            Map("tls.crt" -> leaf.certPem, "tls.key" -> leaf.keyPem, "ca.crt" -> pki.pem).asJava
          )
          .build()
      )
      .forceConflicts()
      .serverSideApply(): Unit

  private def reloadWhenMounted(id: String): Unit =
    val pod  = servers(id).primary
    val want = new String(
      java.util.Base64.getDecoder.decode(
        admin.secrets().inNamespace(Namespace).withName(s"$id-tls").get().getData.get("tls.crt")
      )
    )
    val deadline = System.nanoTime() + 180_000_000_000L
    // The kubelet brings a changed Secret into a mount within about a minute.
    while exec(pod, "cat", "/tls/tls.crt").trim != want.trim && System.nanoTime() < deadline do
      Thread.sleep(2000)
    sql(pod, "postgres", "SELECT pg_reload_conf()"): Unit

  private def kubectlApply(yaml: String): Unit =
    val file = s"/tmp/scripted-${java.util.UUID.randomUUID()}.yaml"
    k3s.copyFileToContainer(Transferable.of(yaml), file)
    PkiStack.kubectl(k3s, "apply", "-f", file): Unit

  private def service(id: String): String =
    s"""apiVersion: v1
       |kind: Service
       |metadata:
       |  name: $id
       |  namespace: $Namespace
       |spec:
       |  selector:
       |    host: $id
       |    role: primary
       |  ports:
       |    - port: 5432
       |""".stripMargin

  private def pod(id: String, name: String, primaryIs: Option[String]): String =
    val standby = primaryIs.fold("") { primary =>
      s"""  initContainers:
         |    - name: copy
         |      image: $Image
         |      env:
         |        - name: PGPASSWORD
         |          value: $AdminPassword
         |      command: ["sh", "-c"]
         |      args:
         |        - >-
         |          test -s "$$PGDATA/PG_VERSION" ||
         |          (until pg_basebackup -h $primary -U postgres -D "$$PGDATA" -R -X stream; do
         |          rm -rf "$$PGDATA"/*; sleep 1; done;
         |          chown -R postgres:postgres "$$PGDATA"; chmod 0700 "$$PGDATA")
         |      volumeMounts:
         |        - name: data
         |          mountPath: /var/lib/postgresql/data
         |""".stripMargin
    }
    s"""apiVersion: v1
       |kind: Pod
       |metadata:
       |  name: $name
       |  namespace: $Namespace
       |  labels:
       |    host: $id
       |    role: ${if primaryIs.isEmpty then "primary" else "standby"}
       |spec:
       |  terminationGracePeriodSeconds: 1
       |  securityContext:
       |    fsGroup: 70
       |$standby  containers:
       |    - name: postgres
       |      image: $Image
       |      imagePullPolicy: IfNotPresent
       |      args:
       |        - -c
       |        - ssl=on
       |        - -c
       |        - ssl_cert_file=/tls/tls.crt
       |        - -c
       |        - ssl_key_file=/tls/tls.key
       |        - -c
       |        - max_connections=300
       |      env:
       |        - name: POSTGRES_PASSWORD
       |          value: $AdminPassword
       |      ports:
       |        - containerPort: 5432
       |      resources:
       |        requests:
       |          cpu: 50m
       |          memory: 128Mi
       |      volumeMounts:
       |        - name: data
       |          mountPath: /var/lib/postgresql/data
       |        - name: tls
       |          mountPath: /tls
       |        - name: init
       |          mountPath: /docker-entrypoint-initdb.d
       |  volumes:
       |    - name: data
       |      emptyDir: {}
       |    - name: tls
       |      secret:
       |        secretName: $id-tls
       |        defaultMode: 0440
       |    - name: init
       |      configMap:
       |        name: scripted-init
       |""".stripMargin

object PostgresInCluster:
  val Namespace: String = "scripted-cloud"
  val Image: String     = "postgres:17-alpine"

  /**
   * What one service may hold open of the 300 a server has. On its database and on each login: a
   * service acts as its database's owner, who may lift the one, and no login may lift its own.
   */
  val Connections: Int = 60

  /** The pretend cloud's own administrator, on a throwaway cluster. */
  private val AdminPassword: String = "scripted"
