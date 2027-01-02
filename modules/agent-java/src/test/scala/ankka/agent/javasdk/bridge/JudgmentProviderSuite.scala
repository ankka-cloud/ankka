package ankka.agent.javasdk.bridge

import ankka.agent.Json
import ankka.agent.javasdk
import ankka.agent.javasdk.fixtures.Judge
import ankka.agent.javasdk.{Answers, JudgmentRequest, Question}
import ankka.agent.judgment
import ankka.agent.judgment.{JudgmentFailed, JudgmentState}

import java.net.http.HttpTimeoutException
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/** A judgment provider written in Java, asked as the platform asks one. */
class JudgmentProviderSuite extends munit.FunSuite:

  private def provider(answer: JudgmentRequest => javasdk.Judgment): javasdk.JudgmentProvider =
    new javasdk.JudgmentProvider:
      def name()                          = "own"
      def modelName()                     = "own-1"
      def judge(request: JudgmentRequest) = answer(request)

  private val abusive = Judgments.scalaQuestion(Judge.ABUSIVE)
  private val text    = JudgmentState.Text("hello")

  private def ask(
      p: javasdk.JudgmentProvider,
      state: JudgmentState = text,
      questions: Vector[judgment.Question[?]] = Vector(abusive),
      timeout: FiniteDuration = 5.seconds
  ): judgment.Judgment =
    judgment.Judgments(Some(Judgments.scalaProvider(p)), timeout).ask(None, state, questions)

  private def yes(p: Double) =
    javasdk.Judgment.of("own-1", java.util.List.of(Answers.yesNo(Judge.ABUSIVE, p)), 7, 1)

  test("it is given the state, the questions and the timeout, on a virtual thread") {
    val seen    = AtomicReference[JudgmentRequest]()
    val virtual = AtomicReference[Boolean]()
    val own     = provider { r =>
      seen.set(r); virtual.set(Thread.currentThread.isVirtual); yes(0.25)
    }
    val answered = ask(own, JudgmentState.Structured(Json.obj("a" -> Json.str("b"))))
    assertEquals(
      seen.get,
      JudgmentRequest(
        """{"a":"b"}""",
        true,
        java.util.List.of(Judge.ABUSIVE),
        java.time.Duration.ofSeconds(5)
      )
    )
    assert(virtual.get)
    assertEquals(answered.usage.inputTokens, 7)
    assertEquals(JavaJudgment(answered).answer(Judge.ABUSIVE).probability, 0.25)
    ask(own): Unit
    assertEquals((seen.get.state, seen.get.structured), ("hello", false))
  }

  test("an exception fails the judgment, and a timeout fails it as one") {
    val broken = intercept[JudgmentFailed](ask(provider(_ => throw java.io.IOException("refused"))))
    assertEquals((broken.provider, broken.timedOut), ("own", false))
    assert(broken.getMessage.contains("refused"), broken.getMessage)
    for e <- Seq(HttpTimeoutException("slow"), java.util.concurrent.TimeoutException("slow")) do
      assert(intercept[JudgmentFailed](ask(provider(_ => throw e))).timedOut, e.toString)
  }

  test("the platform stops waiting at the timeout, whether the provider has or not") {
    val slow = provider { _ => Thread.sleep(5_000); yes(0.5) }
    assert(intercept[JudgmentFailed](ask(slow, timeout = 100.millis)).timedOut)
  }

  test("an answer missing, extra or none at all is refused, naming the question") {
    val none = intercept[JudgmentFailed](ask(provider(_ => null)))
    assert(none.getMessage.contains("gave no judgment"), none.getMessage)
    val missing = intercept[JudgmentFailed](
      ask(provider(_ => yes(0.5)), questions = Vector(abusive, Judgments.scalaQuestion(Judge.TONE)))
    )
    assert(missing.getMessage.contains("'tone' was asked and not answered"), missing.getMessage)
    val extra = intercept[JudgmentFailed](
      ask(provider(_ => yes(0.5)), questions = Vector(Judgments.scalaQuestion(Judge.TONE)))
    )
    assert(extra.getMessage.contains("own"), extra.getMessage)
  }

  test("an answer its question could not receive is refused where it is built") {
    def refused(answer: => Any) = intercept[IllegalArgumentException](answer).getMessage
    assert(refused(Answers.yesNo(Judge.ABUSIVE, 1.5)).contains("outside 0 to 1"))
    assert(refused(Answers.score(Judge.QUALITY, 99)).contains("off the scale"))
    assert(
      refused(Answers.choiceWith(Judge.TONE, java.util.Map.of(Judge.Tone.RUDE, 1.0)))
        .contains("no probability is given")
    )
    val twice = java.util.List.of(Answers.yesNo(Judge.ABUSIVE, 0), Answers.yesNo(Judge.ABUSIVE, 1))
    assert(refused(javasdk.Judgment.of("m", twice)).contains("answered twice"))
  }

  test("full probabilities give the value and the confidence") {
    val half   = Double.box(0.5)
    val levels = Judge.QUALITY.levels.size
    val spread = (0 until levels).map(i => if i < 2 then half else Double.box(0)).asJava
    val judged = javasdk.Judgment.of(
      "m",
      java.util.List.of(
        Answers
          .choiceWith(Judge.TONE, java.util.Map.of(Judge.Tone.RUDE, 0.75, Judge.Tone.POLITE, 0.25)),
        Answers.scoreWith(Judge.QUALITY, spread)
      )
    )
    assertEquals(
      judged.answer(Judge.TONE),
      javasdk.ChoiceAnswer(
        Judge.Tone.RUDE,
        java.util.Map.of(Judge.Tone.RUDE, Double.box(0.75), Judge.Tone.POLITE, Double.box(0.25)),
        0.5
      )
    )
    assertEquals(judged.answer(Judge.QUALITY).score, 0.5)
  }

  test("a provider can wrap one of the platform's, and a yes/no says what each answer means") {
    val scripted = judgment
      .TestJudgmentProvider()
      .always(Judgments.scalaAnswer(Answers.yesNo(Judge.ABUSIVE, 0.3)))
    val inner = JavaJudgmentProvider(scripted)
    val outer = provider(r => inner.judge(r))
    assertEquals(ask(outer).model, "test-judge")
    val described = Question.yesNo("urgent", "Is it urgent?").describing("today", "later")
    assertEquals((described.yes.get, described.no.get), ("today", "later"))
    assert(Question.yesNo("plain", "Is it plain?").yes.isEmpty)
  }
