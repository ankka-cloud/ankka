package ankka.javasdk.testkit.docs;

import ankka.agent.javasdk.Answers;
import ankka.agent.javasdk.Judgment;
import ankka.agent.javasdk.JudgmentAnswer;
import ankka.agent.javasdk.JudgmentProvider;
import ankka.agent.javasdk.JudgmentRequest;
import ankka.agent.javasdk.YesNoQuestion;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.ArrayList;

// docs:start own-provider
/** Yes/no questions answered by a classifier of the team's own, which replies with a probability. */
public final class ClassifierJudge implements JudgmentProvider {
  private final HttpClient http = HttpClient.newHttpClient();
  private final URI address;

  public ClassifierJudge(URI address) {
    this.address = address;
  }

  @Override
  public String name() {
    return "classifier";
  }

  @Override
  public String modelName() {
    return "tickets-3";
  }

  @Override
  public Judgment judge(JudgmentRequest request) throws IOException, InterruptedException {
    var answers = new ArrayList<JudgmentAnswer>();
    for (var question : request.questions()) {
      if (!(question instanceof YesNoQuestion yesNo))
        throw new IllegalArgumentException("only a yes/no can be asked, not " + question.id());
      var asked =
          HttpRequest.newBuilder(address.resolve("/" + question.id()))
              .timeout(request.timeout())
              .POST(HttpRequest.BodyPublishers.ofString(request.state()))
              .build();
      var reply = http.send(asked, BodyHandlers.ofString()); // blocks a virtual thread
      if (reply.statusCode() != 200) throw new IOException("answered " + reply.statusCode());
      answers.add(Answers.yesNo(yesNo, Double.parseDouble(reply.body())));
    }
    return Judgment.of(modelName(), answers);
  }
}
// docs:end own-provider
