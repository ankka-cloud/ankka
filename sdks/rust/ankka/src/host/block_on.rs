//! Running an asynchronous handler to its end where it is called.

use std::future::Future;
use std::pin::pin;
use std::task::{Context, Poll, Waker};

/// Runs `future` to its end on this thread, polling it once.
///
/// For a unit test, and for the test kits: everything the crate awaits there is a stand-in's
/// answer, ready when it is first asked. So one poll is the whole of it, and no executor is needed.
/// A process runs its handlers on its workers, which wait.
///
/// # Panics
///
/// When the future is not ready: it waited on something the platform did not answer, which nothing
/// here could ever wake.
pub fn block_on<F: Future>(future: F) -> F::Output {
    match pin!(future).poll(&mut Context::from_waker(Waker::noop())) {
        Poll::Ready(answer) => answer,
        Poll::Pending => {
            panic!(
                "a handler in a unit test kit waited on something the platform did not answer: a \
                 timer or a library's own input and output, say, which a process may wait on and \
                 its integration kit runs"
            )
        }
    }
}

#[cfg(test)]
mod tests {
    use super::block_on;

    async fn twice(n: u32) -> u32 {
        std::future::ready(n).await + std::future::ready(n).await
    }

    #[test]
    fn a_chain_of_ready_futures_runs_to_its_end() {
        assert_eq!(block_on(async { twice(twice(3).await).await }), 12);
    }

    #[test]
    #[should_panic(expected = "waited on something the platform did not answer")]
    fn a_future_nothing_will_wake_is_refused_rather_than_waited_for() {
        block_on(std::future::pending::<()>());
    }
}
