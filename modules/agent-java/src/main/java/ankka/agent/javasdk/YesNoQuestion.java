package ankka.agent.javasdk;

import java.util.Optional;

/** A yes or no, built by {@link Question#yesNo}. */
public interface YesNoQuestion extends Question<YesNoAnswer> {

  /** This question, telling the model what a yes and a no each mean. */
  YesNoQuestion describing(String yes, String no);

  /** What a yes means, when the question says. */
  Optional<String> yes();

  /** What a no means, when the question says. */
  Optional<String> no();
}
