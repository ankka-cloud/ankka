package ankka.operator

import com.sun.net.httpserver.HttpServer
import io.fabric8.kubernetes.client.{ConfigBuilder, KubernetesClientBuilder}

import java.net.InetSocketAddress
import scala.jdk.CollectionConverters.*

/**
 * What the gateway holds for a service, asked of a cluster that has never heard of the gateway.
 * Every service is asked about once by each operator process, so a cluster without Envoy Gateway's
 * types must answer "nothing": a failure here fails every pass of every service.
 */
final class EdgeObservationSuite extends munit.FunSuite:

  test("a cluster without the gateway's types holds nothing for a service") {
    val asked  = java.util.concurrent.ConcurrentLinkedQueue[String]()
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(
      "/",
      exchange =>
        asked.add(exchange.getRequestURI.getPath)
        exchange.sendResponseHeaders(404, -1)
        exchange.close()
    ): Unit
    server.start()
    val config = new ConfigBuilder(io.fabric8.kubernetes.client.Config.empty())
      .withMasterUrl(s"http://127.0.0.1:${server.getAddress.getPort}")
      .build()
    val client = new KubernetesClientBuilder().withConfig(config).build()
    try
      assertEquals(Fabric8Executor(client).observeEdge("ankka-shop", "cart"), EdgeView.none)
      val policies = asked.asScala.filter(_.contains("/namespaces/ankka-shop/")).toSet
      assertEquals(
        policies.filter(_.contains("envoyproxy")),
        Set("securitypolicies", "backendtrafficpolicies").map(kind =>
          s"/apis/gateway.envoyproxy.io/v1alpha1/namespaces/ankka-shop/$kind"
        )
      )
    finally
      client.close()
      server.stop(0)
  }
