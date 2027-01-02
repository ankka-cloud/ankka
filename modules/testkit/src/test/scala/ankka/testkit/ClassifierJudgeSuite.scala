package ankka.testkit

import ankka.agent.judgment.*
import com.sun.net.httpserver.HttpServer

import java.net.{InetSocketAddress, URI}
import scala.concurrent.Await
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.duration.DurationInt

/** The judgments page's provider of a service's own, against a classifier on loopback. */
class ClassifierJudgeSuite extends munit.FunSuite with LogCapturing:

  test("each yes/no is asked of the classifier, and any other question is refused") {
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(
      "/refund",
      exchange =>
        val body = if exchange.getRequestBody.readAllBytes.nonEmpty then "0.9" else "0.1"
        exchange.sendResponseHeaders(200, body.length)
        exchange.getResponseBody.write(body.getBytes)
        exchange.close()
    )
    server.start()
    try
      val judge = ClassifierJudge(URI.create(s"http://127.0.0.1:${server.getAddress.getPort}"))
      def ask(question: Question[?]) = Await.result(
        judge.judge(JudgmentRequest(JudgmentState.Text("Refund me"), Vector(question), 5.seconds)),
        10.seconds
      )
      assertEquals(ask(TriageAgent.refund)(TriageAgent.refund).probability, 0.9)
      assertEquals(intercept[JudgmentFailed](ask(TriageAgent.route)).provider, "classifier")
      // No page of the classifier's answers this one: 404.
      assert(intercept[JudgmentFailed](ask(TriageAgent.urgent)).getMessage.contains("404"))
    finally server.stop(0)
  }
