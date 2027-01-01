package ankka.agent.javasdk

import ankka.agent
import ankka.agent.ModelStandIn
import ankka.agent.javasdk.bridge.{AgentBridge, JavaModelProvider}
import org.apache.pekko.NotUsed
import org.apache.pekko.stream.scaladsl.Source

import java.util.Optional
import scala.concurrent.duration.*
import scala.concurrent.{Await, Future}

/** What a Java service's settings become in the requests its provider is given. */
class ModelSettingsSuite extends munit.FunSuite:

  /** Keeps the settings of each request, completed or streamed. */
  private final class Recording extends agent.ModelProvider:
    var asked: Vector[agent.ModelSettings]                                 = Vector.empty
    def name: String                                                       = "recording"
    def modelName: String                                                  = "m"
    def complete(request: agent.ModelRequest): Future[agent.ModelResponse] =
      asked :+= request.settings
      Future.successful(agent.ModelResponse("ok"))
    override def stream(request: agent.ModelRequest): Source[agent.ModelChunk, NotUsed] =
      asked :+= request.settings
      Source.empty

  private val request = agent.ModelRequest(
    agent.ModelSettings("m"),
    None,
    Vector(agent.ChatMessage.User.text("hi"))
  )

  private def scala(provider: ModelProvider): agent.ModelProvider = provider match
    case JavaModelProvider(under) => under
    case other                    => fail(s"$other is not a provider the SDK made")

  private def asked(settings: ModelSettings, request: agent.ModelRequest = request) =
    val under = Recording()
    val model = scala(AgentBridge.provider(under).withSettings(settings))
    model.complete(request): Unit
    model.stream(request): Unit
    assertEquals(under.asked.distinct.size, 1, "completed and streamed alike")
    under.asked.head

  test("every setting reaches the request") {
    assertEquals(
      asked(
        ModelSettings.defaults().maxTokens(400).thinking(false).effort(Effort.LOW).temperature(0.2)
      ),
      agent.ModelSettings("m", Some(0.2), Some(400), Some(agent.Effort.Low), thinking = false)
    )
  }

  test("settings nobody gave change nothing") {
    assertEquals(asked(ModelSettings.defaults()), agent.ModelSettings("m"))
  }

  test("every effort is the one of its name") {
    Effort.values.foreach { effort =>
      assertEquals(
        asked(ModelSettings.defaults().effort(effort)).effort.map(_.toString.toUpperCase),
        Some(effort.name)
      )
    }
  }

  test("the settings given last win, and the provider they were given to is unchanged") {
    val under = Recording()
    val first = AgentBridge.provider(under).withSettings(ModelSettings.defaults().maxTokens(100))
    val last  = first.withSettings(ModelSettings.defaults().maxTokens(200))
    Vector(last, first).foreach(p => scala(p).complete(request): Unit)
    assertEquals(under.asked.map(_.maxTokens), Vector(Some(200), Some(100)))
    assertEquals(last.name(), "recording")
  }

  test("a server is sent them") {
    val at = ModelStandIn.start()
    try
      at.answer(agent.ModelResponse("ok"))
      val model = ModelProviders
        .at("local", "openai", at.address, "qwen3:8b", Optional.empty())
        .withSettings(ModelSettings.defaults().maxTokens(400).temperature(0.5))
      Await.result(scala(model).complete(request), 30.seconds): Unit
      val body = at.lastRequest.body
      assertEquals(body("max_tokens").map(_.render), Some("400"), body.render)
      assertEquals(body("temperature").map(_.render), Some("0.5"), body.render)
    finally at.close()
  }

  test("a setting no model could take is refused where it is written") {
    intercept[IllegalArgumentException](ModelSettings.defaults().maxTokens(0))
    intercept[IllegalArgumentException](ModelSettings.defaults().temperature(-0.1))
    intercept[IllegalArgumentException](ModelSettings.defaults().temperature(Double.NaN))
  }
