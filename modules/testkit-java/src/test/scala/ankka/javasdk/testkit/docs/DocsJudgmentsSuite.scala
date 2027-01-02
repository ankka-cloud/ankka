package ankka.javasdk.testkit.docs

import ankka.agent.javasdk.{AgentClients, Answers, Question}
import ankka.javasdk.client.CommandException
import ankka.javasdk.testkit.AnkkaTestKit
import ankka.testkit.LogCapturing
import com.sun.net.httpserver.HttpServer

import java.net.{InetSocketAddress, URI}
import java.util.Optional
import scala.concurrent.duration.DurationInt

/** The Java samples of the judgments page, against a scripted model and a scripted judge. */
class DocsJudgmentsSuite extends munit.FunSuite with LogCapturing:

  override val munitTimeout = 3.minutes

  private val model = JudgeScripts.model
  private val judge = JudgeScripts.judge

  private var kit: AnkkaTestKit = null
  private def client            = kit.componentClient

  override def beforeAll(): Unit =
    kit = JudgeScripts.start()
  override def afterAll(): Unit                      = if kit != null then kit.close()
  override def beforeEach(context: BeforeEach): Unit =
    model.reset()
    judge.reset()

  test("a handler judges a ticket, and the caller reads each answer through its question") {
    judge.expect(
      Answers.choice(TriageAgent.ROUTE, TriageAgent.Team.BILLING, 0.9),
      Answers.score(TriageAgent.FRUSTRATION, 1.0),
      Answers.yesNo(TriageAgent.REFUND, 0.8)
    )
    val where = TriageCalls.dispatch(client, TriageAgent.Ticket("t-1", "I was charged twice"))
    assertEquals(where, "billing, refund asked")
    judge.expect(
      Answers.choice(TriageAgent.ROUTE, TriageAgent.Team.SALES, 0.4),
      Answers.score(TriageAgent.FRUSTRATION, 0.0),
      Answers.yesNo(TriageAgent.REFUND, 0.1)
    )
    assertEquals(TriageCalls.dispatch(client, TriageAgent.Ticket("t-2", "Hello?")), "a person")
  }

  test("a handler replies with its own decision computed from the judgment") {
    judge.expect(
      Answers.choice(TriageAgent.ROUTE, TriageAgent.Team.TECHNICAL, 0.8),
      Answers.yesNo(TriageAgent.URGENT, 0.9)
    )
    val routing = AgentClients
      .forAgent(client, "t-3")
      .call(DocsRefs.routing)
      .invoke(TriageAgent.Ticket("t-3", "The site is down"))
    assertEquals(routing, TriageAgent.Routing(Optional.of(TriageAgent.Team.TECHNICAL), true))
  }

  test("a judged guardrail checks the text going in and coming out, on every request") {
    JudgeScripts.guarded(client)
  }

  private def route(session: String) = AgentClients
    .forAgent(client, session)
    .call(DocsRefs.routing)
    .invoke(TriageAgent.Ticket("t", "The site is down"))

  test("a question the script does not answer fails the call, naming the question") {
    judge.expect(Answers.yesNo(TriageAgent.URGENT, 0.9))
    val refused = intercept[CommandException](route("t-4"))
    assert(refused.getMessage.contains("no answer for 'route'"), refused.getMessage)
  }

  test("a scripted failure and a scripted timeout are told apart, as a provider's are") {
    judge.failNext("overloaded").timeOutNext("too slow")
    assertEquals(intercept[CommandException](route("t-5")).problem.status, 503)
    assertEquals(intercept[CommandException](route("t-6")).problem.status, 504)
  }

  test("a test reads what was asked: the state as JSON, and the questions") {
    judge.expect(
      Answers.choice(TriageAgent.ROUTE, TriageAgent.Team.SALES),
      Answers.yesNo(TriageAgent.URGENT, 0.1)
    )
    route("t-7"): Unit
    val asked = judge.lastRequest
    assert(asked.structured)
    assertEquals(asked.state, """{"id":"t","text":"The site is down"}""")
    assertEquals(
      asked.questions,
      java.util.List.of[Question[?]](TriageAgent.ROUTE, TriageAgent.URGENT)
    )
    assertEquals(judge.requests.size, 1)
  }

  test("a service's own provider answers, and what it throws fails the judgment") {
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    var asked  = Vector.empty[String]
    server.createContext(
      "/",
      exchange =>
        val path = exchange.getRequestURI.getPath
        asked :+= s"$path ${String(exchange.getRequestBody.readAllBytes)}"
        val body = (if path.contains("medical") then "0.9" else "0.1").getBytes
        exchange.sendResponseHeaders(200, body.length)
        exchange.getResponseBody.write(body)
        exchange.close()
    )
    server.start()
    val own     = ClassifierJudge(URI.create(s"http://127.0.0.1:${server.getAddress.getPort}"))
    val service = AnkkaTestKit.start(TriageCalls.service(model, own))
    try
      val agent = AgentClients.forAgent(service.componentClient, "own")
      // Only the input is a yes/no alone: the classifier cannot answer the output's questions.
      model.expectText("It ships tomorrow.")
      val refused = intercept[CommandException](agent.call(DocsRefs.guarded).invoke("Where?"))
      assertEquals(
        asked,
        Vector("/overrides-instructions Where?", "/gives-medical-advice It ships tomorrow.")
      )
      assertEquals(refused.problem.status, 503)
      assert(refused.getMessage.contains("only a yes/no can be asked"), refused.getMessage)
    finally
      service.close()
      server.stop(0)
  }
