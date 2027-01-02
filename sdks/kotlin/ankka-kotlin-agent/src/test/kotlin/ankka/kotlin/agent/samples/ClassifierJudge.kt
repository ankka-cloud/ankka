package ankka.kotlin.agent.samples

import ankka.agent.javasdk.Answers
import ankka.agent.javasdk.Judgment
import ankka.agent.javasdk.JudgmentProvider
import ankka.agent.javasdk.JudgmentRequest
import ankka.agent.javasdk.YesNoQuestion
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse.BodyHandlers

// docs:start own-provider
/** Yes/no questions answered by a classifier of the team's own, which replies with a probability. */
class ClassifierJudge(private val address: URI) : JudgmentProvider {
    private val http = HttpClient.newHttpClient()

    override fun name() = "classifier"

    override fun modelName() = "tickets-3"

    override fun judge(request: JudgmentRequest): Judgment {
        val answers =
            request.questions().map { question ->
                require(question is YesNoQuestion) { "only a yes/no can be asked, not ${question.id()}" }
                val asked =
                    HttpRequest.newBuilder(address.resolve("/${question.id()}"))
                        .timeout(request.timeout())
                        .POST(HttpRequest.BodyPublishers.ofString(request.state()))
                        .build()
                val reply = http.send(asked, BodyHandlers.ofString()) // blocks a virtual thread
                if (reply.statusCode() != 200) throw IOException("answered ${reply.statusCode()}")
                Answers.yesNo(question, reply.body().toDouble())
            }
        return Judgment.of(modelName(), answers)
    }
}
// docs:end own-provider
