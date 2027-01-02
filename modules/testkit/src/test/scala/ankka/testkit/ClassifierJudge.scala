package ankka.testkit

import ankka.agent.TokenUsage
import ankka.agent.judgment.*

import java.net.URI
import java.net.http.HttpResponse.BodyHandlers
import java.net.http.{HttpClient, HttpRequest}
import scala.concurrent.{ExecutionContext, Future}
import scala.jdk.DurationConverters.*

// docs:start own-provider
/**
 * Yes/no questions answered by a classifier of the team's own, which replies with a probability.
 */
final class ClassifierJudge(address: URI)(using ExecutionContext) extends JudgmentProvider:
  private val http = HttpClient.newHttpClient()

  def name      = "classifier"
  def modelName = "tickets-3"

  def judge(request: JudgmentRequest): Future[Judgment] = Future {
    val text = request.state match
      case JudgmentState.Text(text)        => text
      case JudgmentState.Structured(value) => value.render
    val answers = request.questions.map {
      case question: YesNoQuestion =>
        val asked = HttpRequest
          .newBuilder(address.resolve(s"/${question.id}"))
          .timeout(request.timeout.toJava)
          .POST(HttpRequest.BodyPublishers.ofString(text))
          .build()
        val reply = http.send(asked, BodyHandlers.ofString())
        if reply.statusCode != 200 then throw JudgmentFailed(name, s"answered ${reply.statusCode}")
        question.id -> Judgment.Stored.YesNo(reply.body.toDouble)
      case other => throw JudgmentFailed(name, s"only a yes/no can be asked, not ${other.id}")
    }
    Judgment(modelName, answers.toMap, TokenUsage.zero)
  }
// docs:end own-provider
