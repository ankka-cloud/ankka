//! The worker threads that run handlers. Each builds the service for itself and runs its handlers
//! as tasks of its own, so nothing of a service ever crosses a thread: what crosses is a job, which
//! is handed the worker's service, and its answer.

use std::any::Any;
use std::future::Future;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::pin::Pin;
use std::rc::Rc;
use std::sync::Arc;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::task::{Context, Poll};

use tokio::sync::{mpsc, oneshot};

use super::Process;
use crate::components::Running;
use crate::service::Service;

type Job = Box<dyn FnOnce(Rc<Service>) -> Running<'static, ()> + Send>;

/// Why a job has no answer.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) enum Fault {
    /// The handler panicked, with these words.
    Panicked(String),
    /// The worker is gone: the process is ending.
    Ending,
}

impl std::fmt::Display for Fault {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Fault::Panicked(words) => write!(f, "the handler panicked: {words}"),
            Fault::Ending => f.write_str("the process is ending"),
        }
    }
}

/// What a panic said.
pub(crate) fn words(panic: Box<dyn Any + Send>) -> String {
    match panic.downcast::<String>() {
        Ok(text) => *text,
        Err(panic) => match panic.downcast::<&'static str>() {
            Ok(text) => text.to_string(),
            Err(_) => "with no message".to_string(),
        },
    }
}

/// Runs a handler that answers at once, its panic caught.
pub(crate) fn guarded<T>(f: impl FnOnce() -> T) -> Result<T, Fault> {
    // What the handler was given is either thrown away with the failure or put back as it was
    // (`Lent`), so nothing half changed is seen after it.
    catch_unwind(AssertUnwindSafe(f)).map_err(|p| Fault::Panicked(words(p)))
}

/// A future whose panic, at any of its polls, is its answer.
pub(crate) struct Guarded<F>(F);

impl<F: Future + Unpin> Future for Guarded<F> {
    type Output = Result<F::Output, Fault>;

    fn poll(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Self::Output> {
        match guarded(|| Pin::new(&mut self.0).poll(cx)) {
            Ok(Poll::Ready(answer)) => Poll::Ready(Ok(answer)),
            Ok(Poll::Pending) => Poll::Pending,
            Err(fault) => Poll::Ready(Err(fault)),
        }
    }
}

/// Runs a handler that may wait, its panic caught.
pub(crate) fn guard<'a, T: 'a>(
    work: impl Future<Output = T> + 'a,
) -> Guarded<Pin<Box<dyn Future<Output = T> + 'a>>> {
    Guarded(Box::pin(work))
}

/// The worker threads.
pub(crate) struct Workers {
    queues: Vec<mpsc::UnboundedSender<Job>>,
    next: AtomicUsize,
}

impl Workers {
    /// Starts `count` workers, each with the service `build` makes, or answers what is wrong with
    /// it.
    pub(crate) fn start(
        count: usize,
        build: impl Fn() -> Service + Send + Sync + 'static,
        process: &Arc<Process>,
    ) -> Result<Workers, Vec<String>> {
        let build = Arc::new(build);
        let mut queues = Vec::with_capacity(count);
        for n in 0..count {
            let (queue, jobs) = mpsc::unbounded_channel();
            let (built, outcome) = std::sync::mpsc::channel();
            let (build, process) = (build.clone(), process.clone());
            std::thread::Builder::new()
                .name(format!("ankka-worker-{n}"))
                .spawn(move || work(&*build, process, jobs, &built))
                .map_err(|e| vec![format!("the process cannot start a worker: {e}")])?;
            outcome.recv().unwrap_or_else(|_| {
                Err(vec![
                    "the service could not be built: its build panicked".into(),
                ])
            })?;
            queues.push(queue);
        }
        Ok(Workers {
            queues,
            next: AtomicUsize::new(0),
        })
    }

    fn queue(&self) -> &mpsc::UnboundedSender<Job> {
        &self.queues[self.next.fetch_add(1, Ordering::Relaxed) % self.queues.len()]
    }

    /// Runs `job` on a worker from its start to its end, answering nothing: a conversation, which
    /// answers for itself.
    pub(crate) fn converse(
        &self,
        job: impl FnOnce(Rc<Service>) -> Running<'static, ()> + Send + 'static,
    ) {
        let _ = self.queue().send(Box::new(job));
    }

    /// Runs `job` on a worker and waits for its answer. Dropped before it comes, because whoever
    /// asked has gone, the job is dropped where it waits.
    pub(crate) async fn run<T: Send + 'static>(
        &self,
        job: impl FnOnce(Rc<Service>) -> Running<'static, T> + Send + 'static,
    ) -> Result<T, Fault> {
        let (mut answer, answered) = oneshot::channel();
        self.converse(move |service| {
            Box::pin(async move {
                let done = tokio::select! {
                    done = guard(async move { job(service).await }) => done,
                    () = answer.closed() => return,
                };
                let _ = answer.send(done);
            })
        });
        answered.await.unwrap_or(Err(Fault::Ending))
    }
}

/// A worker's life: it builds the service, says whether it could, and runs jobs until there can be
/// no more.
fn work(
    build: &(impl Fn() -> Service + ?Sized),
    process: Arc<Process>,
    mut jobs: mpsc::UnboundedReceiver<Job>,
    built: &std::sync::mpsc::Sender<Result<(), Vec<String>>>,
) {
    super::enter(process);
    let service = match build().build() {
        Ok(service) => Rc::new(service.for_process()),
        Err(problems) => {
            let _ = built.send(Err(problems.into_iter().map(|p| p.message).collect()));
            return;
        }
    };
    let runtime = match tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
    {
        Ok(runtime) => runtime,
        Err(e) => {
            let _ = built.send(Err(vec![format!("a worker cannot start: {e}")]));
            return;
        }
    };
    let _ = built.send(Ok(()));
    tokio::task::LocalSet::new().block_on(&runtime, async move {
        while let Some(job) = jobs.recv().await {
            let service = service.clone();
            tokio::task::spawn_local(async move { job(service).await });
        }
    });
}
