//! The service as a process: the program the platform runs in a container of its own, beside
//! its own program, and talks to over loopback.
//!
//! ```ignore
//! fn main() {
//!     ankka::process::run(my_service::build)
//! }
//! ```
//!
//! [`run`] serves the platform's protocol until it is told to stop. A few worker threads each call
//! `build` once and own the service it answers, and
//! every handler runs on one of them from its start to its end. That is why a handler need not be
//! `Send`. A handler that waits holds no thread: its worker runs others until the answer comes. One
//! that blocks, for a long computation or a library that waits by itself, holds its worker, so such
//! work goes through [`blocking`](crate::blocking()).
//!
//! Only the platform's own program on the same machine or in the same pod may reach it, so [`run`]
//! listens on loopback. [`run_on`] listens on every interface for a sidecar in a container on Linux.
//!
//! A handler that panics fails its own request, with the panic's words, and nothing else.
//!
//! | Variable | What it says | Unset |
//! |---|---|---|
//! | `ANKKA_PROCESS_PORT` | the port the process listens on | `9010` |
//! | `ANKKA_SIDECAR_ADDRESS` | where the platform's own program answers | `127.0.0.1:9011` |
//! | `ANKKA_PROCESS_WORKERS` | how many worker threads run handlers | the machine's parallelism |

pub(crate) mod client;
pub(crate) mod keyring;
pub(crate) mod server;
pub(crate) mod storage;
pub(crate) mod workers;

use std::cell::RefCell;
use std::collections::BTreeMap;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::path::PathBuf;
use std::sync::Arc;
use std::time::Duration;

use crate::service::{PROTOCOL_VERSION, Service};

/// How long conversations may run on after the process is told to stop: inside the platform's 30.
const GRACE: Duration = Duration::from_secs(25);

/// Where a process listens, whom it calls and how many workers it has.
#[derive(Clone)]
#[doc(hidden)]
pub struct Settings {
    /// The address it listens on.
    pub listen: SocketAddr,
    /// Where the platform's own program answers.
    pub sidecar: String,
    /// How many worker threads run handlers.
    pub workers: usize,
    /// The variables its object store is chosen from.
    pub environment: BTreeMap<String, String>,
    /// Where it runs: its `service.json` and, on a developer's machine, its objects are here.
    pub directory: PathBuf,
}

/// The environment by the names in it alone: it holds credentials.
impl std::fmt::Debug for Settings {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Settings")
            .field("listen", &self.listen)
            .field("sidecar", &self.sidecar)
            .field("workers", &self.workers)
            .field("environment", &self.environment.keys())
            .field("directory", &self.directory)
            .finish()
    }
}

impl Settings {
    /// The settings its environment states.
    pub fn from_env() -> Result<Settings, String> {
        let read = |name: &str| std::env::var(name).ok().filter(|v| !v.is_empty());
        let port = match read("ANKKA_PROCESS_PORT") {
            None => 9010,
            Some(v) => v
                .parse()
                .map_err(|_| format!("ANKKA_PROCESS_PORT is '{v}', which is not a port"))?,
        };
        let workers = match read("ANKKA_PROCESS_WORKERS") {
            None => std::thread::available_parallelism().map_or(1, usize::from),
            Some(v) => v.parse().ok().filter(|n| *n > 0).ok_or_else(|| {
                format!("ANKKA_PROCESS_WORKERS is '{v}'; it is a whole number of 1 or more")
            })?,
        };
        Ok(Settings {
            listen: SocketAddr::new(IpAddr::V4(Ipv4Addr::LOCALHOST), port),
            sidecar: read("ANKKA_SIDECAR_ADDRESS").unwrap_or_else(|| "127.0.0.1:9011".to_string()),
            workers,
            environment: std::env::vars().collect(),
            directory: std::env::current_dir()
                .map_err(|e| format!("the process has no directory to run in: {e}"))?,
        })
    }

    /// These, listening on `host`.
    fn on(mut self, host: &str) -> Result<Settings, String> {
        let ip = match host {
            "localhost" => Some(IpAddr::V4(Ipv4Addr::LOCALHOST)),
            _ => host.parse().ok(),
        };
        let allowed = |ip: &IpAddr| ip.is_loopback() || *ip == IpAddr::V4(Ipv4Addr::UNSPECIFIED);
        let ip = ip.filter(allowed).ok_or_else(|| {
            format!(
                "the process listens on loopback or 0.0.0.0, never '{host}': the platform's own \
                 program is the only thing that may reach it"
            )
        })?;
        self.listen.set_ip(ip);
        Ok(self)
    }
}

/// What every part of one process shares: the runtime its input and output run on, the client to
/// the platform's own program, the keys that program has given it and the service's buckets.
pub(crate) struct Process {
    pub(crate) io: tokio::runtime::Handle,
    pub(crate) client: Arc<client::SidecarClient>,
    pub(crate) keyring: Arc<keyring::Keyring>,
    pub(crate) store: storage::Store,
    /// What the platform has said it refused.
    pub(crate) refused: std::sync::Mutex<Vec<String>>,
    /// The protocol the runtime that discovered this process last speaks; empty until one has.
    pub(crate) spoken: std::sync::Mutex<String>,
}

impl Process {
    /// The protocol the runtime beside this process speaks.
    pub(crate) fn spoken(&self) -> String {
        self.spoken.lock().expect("it is only replaced").clone()
    }
}

thread_local! {
    /// The process this worker thread runs handlers for.
    static CURRENT: RefCell<Option<Arc<Process>>> = const { RefCell::new(None) };
}

/// The process whose worker this thread is, if it is one.
pub(crate) fn current() -> Option<Arc<Process>> {
    CURRENT.with(|c| c.borrow().clone())
}

/// Makes this thread a worker of `process`.
pub(crate) fn enter(process: Arc<Process>) {
    CURRENT.with(|c| *c.borrow_mut() = Some(process));
}

/// What the platform has said it refused of this service, in order, each as it was logged: a
/// descriptor it does not agree with, say. Empty outside a process.
pub fn refusals() -> Vec<String> {
    let refused = |p: Arc<Process>| p.refused.lock().expect("a list is only added to").clone();
    current().map(refused).unwrap_or_default()
}

/// A line in the process's log, which is its standard error.
pub(crate) fn log(level: crate::host::Level, text: &str) {
    eprintln!("[ankka {level:?}] {text}");
}

/// Serves the service `build` makes until the process is told to stop, by SIGTERM or SIGINT: then
/// it stops accepting, lets what is running end for up to 25 seconds, and returns. A second signal
/// ends it at once.
///
/// A service with problems is never served: each is logged, and the process exits with a status
/// of 1 before it listens.
pub fn run(build: impl Fn() -> Service + Send + Sync + 'static) {
    run_on("127.0.0.1", build)
}

/// As [`run`], listening on `host`: loopback, or `"0.0.0.0"` for a developer's machine where the
/// platform's own program is in a container that cannot reach the machine's loopback, as on Linux.
/// On the platform a process listens on loopback.
///
/// Any other address is logged and the process exits with a status of 1: whoever reaches the
/// process may call every handler of it, and only the platform's own program should.
pub fn run_on(host: &str, build: impl Fn() -> Service + Send + Sync + 'static) {
    use crate::host::Level;
    let refused = |problems: Vec<String>| -> ! {
        for problem in &problems {
            log(Level::Error, problem);
        }
        std::process::exit(1)
    };
    let settings = Settings::from_env().and_then(|settings| settings.on(host));
    let settings = settings.unwrap_or_else(|problem| refused(vec![problem]));
    let serving = start(build, settings).unwrap_or_else(|problems| refused(problems));
    log(
        Level::Info,
        &format!(
            "serving on {}, protocol {PROTOCOL_VERSION}, ankka-rust {}",
            serving.address(),
            env!("CARGO_PKG_VERSION")
        ),
    );
    serving.until_told_to_stop();
}

/// A process that is being served.
#[doc(hidden)]
pub struct Serving {
    address: SocketAddr,
    process: Arc<Process>,
    runtime: Option<tokio::runtime::Runtime>,
    stop: Option<tokio::sync::oneshot::Sender<()>>,
    server: Option<tokio::task::JoinHandle<()>>,
}

/// Starts serving the service `build` makes, answering once it listens, or every reason it cannot.
#[doc(hidden)]
pub fn start(
    build: impl Fn() -> Service + Send + Sync + 'static,
    settings: Settings,
) -> Result<Serving, Vec<String>> {
    let one = |what: &str, e: &dyn std::fmt::Display| vec![format!("{what}: {e}")];
    let store = storage::Store::choose(&settings.environment, &settings.directory)
        .map_err(|e| vec![format!("the service cannot reach its buckets: {e}")])?;
    let runtime = tokio::runtime::Builder::new_multi_thread()
        .thread_name("ankka-io")
        .enable_all()
        .build()
        .map_err(|e| one("the process cannot start", &e))?;
    let client = {
        let _entered = runtime.enter();
        Arc::new(client::SidecarClient::new(&settings.sidecar)?)
    };
    let process = Arc::new(Process {
        io: runtime.handle().clone(),
        keyring: keyring::Keyring::new(runtime.handle().clone(), client.clone()),
        client,
        store,
        refused: Default::default(),
        spoken: Default::default(),
    });
    let workers = workers::Workers::start(settings.workers, build, &process)?;
    // Bound here rather than by the server, so a port that is taken is said now.
    let listener = std::net::TcpListener::bind(settings.listen)
        .and_then(|l| l.set_nonblocking(true).map(|()| l))
        .map_err(|e| {
            one(
                &format!("the process cannot listen on {}", settings.listen),
                &e,
            )
        })?;
    let address = listener
        .local_addr()
        .map_err(|e| one("the process cannot listen", &e))?;
    let (stop, stopped) = tokio::sync::oneshot::channel();
    let served = server::Served::new(workers, process.clone());
    let server = runtime.spawn(server::serve(served, listener, async move {
        let _ = stopped.await;
    }));
    Ok(Serving {
        address,
        process,
        runtime: Some(runtime),
        stop: Some(stop),
        server: Some(server),
    })
}

impl Serving {
    /// Where it listens.
    pub fn address(&self) -> SocketAddr {
        self.address
    }

    /// Points its client at another address: a test's platform program, replaced, answers on a new
    /// port.
    pub fn redirect(&self, sidecar: &str) {
        let _entered = self.process.io.enter();
        if let Err(problems) = self.process.client.redirect(sidecar) {
            panic!("{}", problems.join("; "));
        }
    }

    /// Says where the service's routes are reached, which is where a directory store's URLs point: a
    /// test's platform program answers on a port known only once it runs.
    pub fn reached_at(&self, address: &str) {
        if let Some(directory) = self.process.store.directory() {
            directory.reached_at(address);
        }
    }

    /// Stops accepting, waits for what is running for at most `grace`, and ends.
    pub fn stop(mut self, grace: Duration) {
        self.finish(grace);
    }

    fn finish(&mut self, grace: Duration) {
        let Some(runtime) = self.runtime.take() else {
            return;
        };
        if let Some(stop) = self.stop.take() {
            let _ = stop.send(());
        }
        if let Some(server) = self.server.take() {
            let abort = server.abort_handle();
            // On a thread of its own: an async test that lets go of this one is on a runtime, where
            // nothing may wait for another.
            let wait = || runtime.block_on(async { tokio::time::timeout(grace, server).await });
            let ended = std::thread::scope(|s| s.spawn(wait).join());
            let ended = ended.expect("waiting does not panic");
            if ended.is_err() {
                abort.abort();
                log(
                    crate::host::Level::Warn,
                    &format!("stopping with handlers still running after {grace:?}"),
                );
            }
        }
        runtime.shutdown_background();
    }

    fn until_told_to_stop(mut self) {
        let runtime = self.runtime.as_ref().expect("it is serving");
        runtime.block_on(signalled());
        // Told twice, it ends at once.
        runtime.spawn(async {
            signalled().await;
            std::process::exit(1);
        });
        self.finish(GRACE);
    }
}

impl Drop for Serving {
    fn drop(&mut self) {
        self.finish(Duration::ZERO);
    }
}

/// Waits for SIGTERM or SIGINT.
async fn signalled() {
    #[cfg(unix)]
    {
        use tokio::signal::unix::{SignalKind, signal};
        let mut term = signal(SignalKind::terminate()).expect("SIGTERM can be listened for");
        tokio::select! {
            _ = term.recv() => {}
            _ = tokio::signal::ctrl_c() => {}
        }
    }
    #[cfg(not(unix))]
    {
        let _ = tokio::signal::ctrl_c().await;
    }
}

#[cfg(test)]
mod tests {
    use super::Settings;

    #[test]
    fn a_process_listens_on_loopback_or_every_interface_and_nowhere_else() {
        let on = |host: &str| Settings::from_env().unwrap().on(host);
        for (host, listens) in [
            ("127.0.0.1", "127.0.0.1"),
            ("localhost", "127.0.0.1"),
            ("::1", "::1"),
            ("0.0.0.0", "0.0.0.0"),
        ] {
            assert_eq!(on(host).unwrap().listen.ip().to_string(), listens);
        }
        for host in ["192.168.1.4", "::", "example.com", ""] {
            assert!(on(host).unwrap_err().contains(host), "{host}");
        }
    }
}
