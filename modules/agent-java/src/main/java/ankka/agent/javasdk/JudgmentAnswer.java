package ankka.agent.javasdk;

/** One question's answer, built by {@link Answers} and checked against its question there. */
public interface JudgmentAnswer {

  /** The wire id of the question answered. */
  String questionId();
}
