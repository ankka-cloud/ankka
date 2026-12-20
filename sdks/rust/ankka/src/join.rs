//! Waiting for several things, and doing what cannot wait by awaiting.

use std::future::Future;
use std::pin::Pin;
use std::task::{Context, Poll};

/// One of several futures being waited for together.
enum Waiting<F: Future> {
    For(Pin<Box<F>>),
    Done(Option<F::Output>),
}

impl<F: Future> Waiting<F> {
    fn new(future: F) -> Waiting<F> {
        Waiting::For(Box::pin(future))
    }

    /// Whether it is done.
    fn poll(&mut self, cx: &mut Context<'_>) -> bool {
        if let Waiting::For(future) = self {
            match future.as_mut().poll(cx) {
                Poll::Ready(answer) => *self = Waiting::Done(Some(answer)),
                Poll::Pending => return false,
            }
        }
        true
    }

    fn take(&mut self) -> F::Output {
        match self {
            Waiting::Done(answer) => answer.take().expect("taken once"),
            Waiting::For(_) => unreachable!("taken once it is done"),
        }
    }
}

macro_rules! joins {
    ($($name:ident($($f:ident: $F:ident),*);)*) => {$(
        #[doc(hidden)]
        pub async fn $name<$($F: Future),*>($($f: $F),*) -> ($($F::Output,)*) {
            $(let mut $f = Waiting::new($f);)*
            std::future::poll_fn(|cx| {
                let mut done = true;
                $(done &= $f.poll(cx);)*
                if done { Poll::Ready(()) } else { Poll::Pending }
            })
            .await;
            ($($f.take(),)*)
        }
    )*};
}

joins! {
    join2(a: A, b: B);
    join3(a: A, b: B, c: C);
    join4(a: A, b: B, c: C, d: D);
    join5(a: A, b: B, c: C, d: D, e: E);
    join6(a: A, b: B, c: C, d: D, e: E, f: F);
}

/// Waits for two to six futures together and answers what each did, as a tuple. In a process the
/// calls they make are in flight at once; a module's are answered one after another.
///
/// ```ignore
/// let (cart, stock) = ankka::join!(
///     client.invoke(ShoppingCart, id, "get-cart", ()),
///     client.invoke(Stock, id, "level", ()),
/// );
/// ```
#[macro_export]
macro_rules! join {
    ($a:expr, $b:expr $(,)?) => {
        $crate::join::join2($a, $b).await
    };
    ($a:expr, $b:expr, $c:expr $(,)?) => {
        $crate::join::join3($a, $b, $c).await
    };
    ($a:expr, $b:expr, $c:expr, $d:expr $(,)?) => {
        $crate::join::join4($a, $b, $c, $d).await
    };
    ($a:expr, $b:expr, $c:expr, $d:expr, $e:expr $(,)?) => {
        $crate::join::join5($a, $b, $c, $d, $e).await
    };
    ($a:expr, $b:expr, $c:expr, $d:expr, $e:expr, $f:expr $(,)?) => {
        $crate::join::join6($a, $b, $c, $d, $e, $f).await
    };
}

/// Waits for every future of `futures` together, as [`join!`](crate::join!) does, and answers what
/// each did, in order.
pub async fn join_all<F: Future>(futures: impl IntoIterator<Item = F>) -> Vec<F::Output> {
    let mut all: Vec<Waiting<F>> = futures.into_iter().map(Waiting::new).collect();
    std::future::poll_fn(|cx| {
        // Every one is polled, so that every one's call is made.
        let waiting = all.iter_mut().filter_map(|f| (!f.poll(cx)).then_some(()));
        if waiting.count() == 0 {
            Poll::Ready(())
        } else {
            Poll::Pending
        }
    })
    .await;
    all.iter_mut().map(Waiting::take).collect()
}

/// Runs `work` that blocks its thread, a long computation or a library that waits by itself, and
/// answers what it did. In a process it runs on a thread kept for such work, so the handlers beside
/// this one go on; in a module, which has one thread, it runs here. It is given no context: what it
/// needs is moved into it. A panic in it is the handler's.
pub async fn blocking<T: Send + 'static>(work: impl FnOnce() -> T + Send + 'static) -> T {
    #[cfg(all(feature = "process", not(target_arch = "wasm32")))]
    if let Some(process) = crate::process::current() {
        return match process.io.spawn_blocking(work).await {
            Ok(done) => done,
            Err(ended) => match ended.try_into_panic() {
                Ok(panic) => std::panic::resume_unwind(panic),
                Err(_) => panic!("the process is ending"),
            },
        };
    }
    work()
}

#[cfg(test)]
mod tests {
    use crate::abi::block_on;

    #[test]
    fn what_is_waited_for_together_answers_in_the_order_it_was_given() {
        let (a, b, c) =
            block_on(async { crate::join!(async { 1 }, async { "two" }, async { 3.0 }) });
        assert_eq!((a, b, c), (1, "two", 3.0));
        let all = block_on(super::join_all((0..5).map(|n| async move { n * n })));
        assert_eq!(all, [0, 1, 4, 9, 16]);
        assert_eq!(block_on(super::blocking(|| 7)), 7);
    }
}
