package ankka.javasdk.client;

import java.util.Objects;
import java.util.concurrent.Flow;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/**
 * What a route does with a stream it was given before it passes it on: an agent's tokens, a
 * query's rows or an instance's notifications as server-sent events.
 */
public final class Publishers {

  private Publishers() {}

  /**
   * {@code source} with each element changed by {@code change}, one for one and at the subscriber's
   * pace. When {@code change} throws, or answers null, the source is cancelled and the subscriber is
   * told why.
   */
  public static <A, B> Flow.Publisher<B> map(
      Flow.Publisher<? extends A> source, Function<? super A, ? extends B> change) {
    Objects.requireNonNull(source, "source");
    Objects.requireNonNull(change, "change");
    return subscriber ->
        source.subscribe(new Mapped<A, B>(Objects.requireNonNull(subscriber, "subscriber"), change));
  }

  /** Signals come one at a time, as the specification of a publisher has it. */
  private static final class Mapped<A, B> implements Flow.Subscriber<A> {

    private final Flow.Subscriber<? super B> subscriber;
    private final Function<? super A, ? extends B> change;
    private Flow.@Nullable Subscription source;
    private boolean ended;

    Mapped(Flow.Subscriber<? super B> subscriber, Function<? super A, ? extends B> change) {
      this.subscriber = subscriber;
      this.change = change;
    }

    @Override
    public void onSubscribe(Flow.Subscription subscription) {
      source = subscription;
      subscriber.onSubscribe(subscription);
    }

    @Override
    public void onNext(A element) {
      if (ended) return;
      B changed;
      try {
        changed = Objects.requireNonNull(change.apply(element), "a mapped element");
      } catch (RuntimeException | Error failure) {
        if (source != null) source.cancel();
        onError(failure);
        return;
      }
      subscriber.onNext(changed);
    }

    @Override
    public void onError(Throwable failure) {
      if (ended) return;
      ended = true;
      subscriber.onError(failure);
    }

    @Override
    public void onComplete() {
      if (ended) return;
      ended = true;
      subscriber.onComplete();
    }
  }
}
