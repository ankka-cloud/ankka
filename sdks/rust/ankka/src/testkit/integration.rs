//! The integration testkit: the service, the real runtime, a real Postgres.
//!
//! [`AnkkaTestKit::start`] starts Postgres with the platform's schema — copied out of the runtime
//! image, so a test can never pass against a schema the platform does not have — and the runtime
//! image. [`Process::of`] serves the service in the test's own process, where a debugger reaches
//! its handlers, and the runtime calls it there. [`http`](AnkkaTestKit::http) talks to the
//! runtime's HTTP port, where the service's routes are served; [`restart`](AnkkaTestKit::restart)
//! replaces the runtime against the same database, which is how a test proves durability rather
//! than caching.
//!
//! Needs Docker. The runtime image is `$ANKKA_SIDECAR_IMAGE` when that is set; otherwise a released
//! crate uses the image published with it, `ghcr.io/ankka-cloud/ankka-sidecar:<the crate's
//! version>`, and an unreleased one (version `0.0.0`, a checkout of the ankka repository) uses
//! `ankka-sidecar:latest`, the image `sbt sidecar/Docker/publishLocal` builds.
//!
//! ```ignore
//! let mut rt = AnkkaTestKit::start(Process::of(my_service::build))?;
//! let r = rt.http().post("/carts/cart-1/items").json(&item).send()?;
//! rt.restart()?;
//! ```

use std::collections::HashSet;
use std::fmt;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::Mutex;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use serde::Serialize;
use testcontainers::core::Host;
use testcontainers::core::{AccessMode, IntoContainerPort, Mount, WaitFor};
use testcontainers::runners::SyncRunner;
use testcontainers::{Container, GenericImage, ImageExt};

use super::TestResponse;
use crate::components::{Acting, Principal};
use crate::services::ServiceRef;

/// The Postgres the kit starts, as the platform's own compose file names it.
pub const POSTGRES_IMAGE: &str = "postgres:17-alpine";

/// The port the runtime serves HTTP on inside its container.
pub const HTTP_PORT: u16 = 9000;

/// The port the runtime answers a process's calls on inside its container.
const CALLBACK_PORT: u16 = 9011;

/// The variable that has the runtime answer for the people a service asks a leave of.
const LEAVES_DESK: &str = "ANKKA_LEAVES_DESK";

/// The variables by which the runtime knows which service it hosts, which a leave that allows changes
/// is held against, and what the kit says unless the caller's `env` does.
const SERVICE_PROJECT: &str = "ANKKA_SERVICE_PROJECT";
const SERVICE_NAME: &str = "ANKKA_SERVICE_NAME";
const KIT_SERVICE: (&str, &str) = ("local", "ankka-test");

/// The variable that tells the runtime which token to believe a test by.
const CALLER_TOKEN: &str = "ANKKA_LOCAL_CALLER_TOKEN";

/// The issuer listed unless the caller's `env` lists its own, since the runtime refuses an
/// authenticated route with none. No token is verified against it, and its address answers nothing.
const KIT_ISSUER: [(&str, &str); 4] = [
    ("ANKKA_AUTH_ISSUERS", "ankka"),
    ("ANKKA_AUTH_ANKKA_ISSUER", "https://issuer.invalid"),
    ("ANKKA_AUTH_ANKKA_JWKS_URL", "https://issuer.invalid/keys"),
    ("ANKKA_AUTH_ANKKA_AUDIENCE", "kit"),
];

const PUBLISHED_RUNTIME: &str = "ghcr.io/ankka-cloud/ankka-sidecar";
const READY_TIMEOUT: Duration = Duration::from_secs(60);

/// Why the kit could not do what it was asked, with whatever explains it attached.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TestkitError(pub String);

impl fmt::Display for TestkitError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.0)
    }
}

impl std::error::Error for TestkitError {}

fn error(what: impl fmt::Display) -> TestkitError {
    TestkitError(what.to_string())
}

/// The runtime image the kit starts: see this module's documentation. A release publishes the crate
/// and the runtime image under one version, so the crate's own version names the image it was
/// tested with.
pub fn runtime_image() -> String {
    match std::env::var("ANKKA_SIDECAR_IMAGE") {
        Ok(image) if !image.is_empty() => image,
        _ => match env!("CARGO_PKG_VERSION") {
            "0.0.0" => "ankka-sidecar:latest".to_string(),
            version => format!("{PUBLISHED_RUNTIME}:{version}"),
        },
    }
}

/// `name:tag` split where Docker splits it: at the last `:` after the last `/`.
fn split_image(image: &str) -> (String, String) {
    let slash = image.rfind('/').map_or(0, |i| i + 1);
    match image[slash..].rfind(':') {
        Some(colon) => (
            image[..slash + colon].to_string(),
            image[slash + colon + 1..].to_string(),
        ),
        None => (image.to_string(), "latest".to_string()),
    }
}

/// A name no other kit has: of another test of this process either, started in the same instant.
fn unique(prefix: &str) -> String {
    static NEXT: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);
    let next = NEXT.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or_default();
    format!("{prefix}-{}-{nanos}-{next}", std::process::id())
}

// ── The process ──────────────────────────────────────────────────────────────

/// A service to serve in the test's own process.
pub struct Process {
    build: Box<dyn Fn() -> crate::Service + Send + Sync>,
}

impl Process {
    /// The service `build` makes, served in the test's own process: the function a service's `main`
    /// hands `ankka::process::run`.
    pub fn of(build: impl Fn() -> crate::Service + Send + Sync + 'static) -> Process {
        Process {
            build: Box::new(build),
        }
    }
}

fn serve(process: Process, storage: &Path) -> Result<crate::process::Serving, TestkitError> {
    let environment = [
        ("ANKKA_STORAGE_BACKEND", "directory".to_string()),
        ("ANKKA_STORAGE_DIR", storage.display().to_string()),
    ];
    // On every interface: the runtime is in a container, and dials in through the host's gateway.
    let settings = crate::process::Settings {
        listen: ([0, 0, 0, 0], 0).into(),
        // Until the runtime runs, nothing answers; a call made before then waits.
        sidecar: "127.0.0.1:1".to_string(),
        workers: 2,
        environment: std::env::vars()
            .chain(environment.map(|(k, v)| (k.to_string(), v)))
            .collect(),
        directory: std::env::current_dir().map_err(error)?,
    };
    crate::process::start(process.build, settings).map_err(|problems| {
        error(format!(
            "the service is not served: {}",
            problems.join("; ")
        ))
    })
}

// ── The runtime and its database ─────────────────────────────────────────────

/// The platform's schema as files, copied out of `image` at `/opt/docker/ddl`.
fn copy_ddl(image: &str, into: &Path) -> Result<(), TestkitError> {
    let created = Command::new("docker")
        .args(["create", image])
        .output()
        .map_err(|e| error(format!("docker could not be run: {e}")))?;
    if !created.status.success() {
        return Err(error(format!(
            "the runtime image {image} is not available: {}",
            String::from_utf8_lossy(&created.stderr).trim()
        )));
    }
    let id = String::from_utf8_lossy(&created.stdout).trim().to_string();
    let copied = Command::new("docker")
        .args([
            "cp",
            &format!("{id}:/opt/docker/ddl/."),
            &into.display().to_string(),
        ])
        .status();
    let _ = Command::new("docker")
        .args(["rm", "-f", &id])
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .status();
    match copied {
        Ok(status) if status.success() => Ok(()),
        _ => Err(error(format!(
            "the schema could not be copied out of {image}"
        ))),
    }
}

fn logs(container: &Container<GenericImage>) -> String {
    let mut out = container.stdout_to_vec().unwrap_or_default();
    out.extend(container.stderr_to_vec().unwrap_or_default());
    String::from_utf8_lossy(&out).into_owned()
}

/// A container on the kit's network and database, serving HTTP: the runtime, or another image
/// started beside it.
pub struct Beside {
    container: Container<GenericImage>,
    http: Http,
}

impl Beside {
    /// Its HTTP port.
    pub fn http(&self) -> &Http {
        &self.http
    }

    /// Its log so far.
    pub fn logs(&self) -> String {
        logs(&self.container)
    }
}

/// Postgres with the platform's schema and, when running, the runtime hosting one service.
pub struct AnkkaTestKit {
    image: String,
    service: crate::process::Serving,
    network: String,
    database: String,
    env: Vec<(String, String)>,
    ddl: PathBuf,
    storage: PathBuf,
    postgres: Option<Container<GenericImage>>,
    runtime: Option<Beside>,
    /// What the runtime believes this kit by, when it says who a request is from.
    caller_token: String,
    /// The codes [`TestLeaves::next`] has answered with.
    seen: Mutex<HashSet<String>>,
}

impl AnkkaTestKit {
    /// Starts Postgres and the runtime image beside `service`, ready to serve.
    pub fn start(service: Process) -> Result<AnkkaTestKit, TestkitError> {
        AnkkaTestKit::start_with(service, Vec::new())
    }

    /// As [`start`](Self::start), with `env` on the runtime's container. The service reads its
    /// configuration from the test's own environment.
    pub fn start_with(
        service: Process,
        env: Vec<(String, String)>,
    ) -> Result<AnkkaTestKit, TestkitError> {
        let image = runtime_image();
        let ddl = std::env::temp_dir().join(unique("ankka-ddl"));
        std::fs::create_dir_all(&ddl).map_err(error)?;
        // Postgres reads the directory as its own user, so it must be readable by others: on Linux
        // a bind mount keeps the host's permissions.
        set_readable(&ddl)?;
        let storage = std::env::temp_dir().join(unique("ankka-storage"));
        std::fs::create_dir_all(&storage).map_err(error)?;
        let service = serve(service, &storage)?;
        let given = env.iter().rev().find(|(k, _)| k == CALLER_TOKEN);
        let caller_token = match given {
            Some((_, token)) if !token.is_empty() => token.clone(),
            _ => generated_token(),
        };
        let mut kit = AnkkaTestKit {
            image,
            service,
            network: unique("ankka-testkit"),
            database: unique("ankka-postgres"),
            env,
            ddl,
            storage,
            postgres: None,
            runtime: None,
            caller_token,
            seen: Mutex::default(),
        };
        copy_ddl(&kit.image, &kit.ddl)?;
        kit.start_postgres()?;
        kit.start_runtime()?;
        Ok(kit)
    }

    fn start_postgres(&mut self) -> Result<(), TestkitError> {
        let (name, tag) = split_image(POSTGRES_IMAGE);
        let ready = "database system is ready to accept connections";
        let postgres = GenericImage::new(name, tag)
            .with_wait_for(WaitFor::message_on_either_std(ready))
            .with_network(self.network.clone())
            .with_container_name(self.database.clone())
            .with_env_var("POSTGRES_USER", "ankka")
            .with_env_var("POSTGRES_PASSWORD", "ankka")
            .with_env_var("POSTGRES_DB", "ankka")
            .with_mount(
                Mount::bind_mount(
                    self.ddl.display().to_string(),
                    "/docker-entrypoint-initdb.d",
                )
                .with_access_mode(AccessMode::ReadOnly),
            )
            .start()
            .map_err(|e| error(format!("postgres did not start: {e}")))?;
        // The image starts once to run the schema, then again to serve: the second "ready" is the
        // one that means it.
        let deadline = Instant::now() + READY_TIMEOUT;
        while logs(&postgres).matches(ready).count() < 2 {
            if Instant::now() > deadline {
                return Err(error(format!(
                    "postgres was not ready:\n{}",
                    logs(&postgres)
                )));
            }
            std::thread::sleep(Duration::from_millis(200));
        }
        self.postgres = Some(postgres);
        Ok(())
    }

    fn database_env(&self) -> Vec<(String, String)> {
        [
            ("ANKKA_DB_HOST", self.database.as_str()),
            ("ANKKA_DB_PORT", "5432"),
            ("ANKKA_DB_NAME", "ankka"),
            ("ANKKA_DB_USER", "ankka"),
            ("ANKKA_DB_PASSWORD", "ankka"),
        ]
        .into_iter()
        .map(|(k, v)| (k.to_string(), v.to_string()))
        // A fresh secret key per kit, so the secret store works with no setup. The caller's `env`
        // comes after it and replaces it; an empty value starts a runtime with none.
        .chain(std::iter::once((
            "ANKKA_SECRET_KEY".to_string(),
            generated_secret_key(),
        )))
        .collect()
    }

    /// Starts `image` on this kit's network and database, serving HTTP on `port`, and waits for
    /// it to be healthy. Another service on the same journal — the Scala cart, say — to prove the
    /// journal is shared. Never run two against one database at once: each is a cluster of its own.
    pub fn start_beside(
        &self,
        image: &str,
        port: u16,
        env: Vec<(String, String)>,
    ) -> Result<Beside, TestkitError> {
        self.start_container(image, port, env, None)
    }

    fn start_container(
        &self,
        image: &str,
        port: u16,
        env: Vec<(String, String)>,
        service: Option<&crate::process::Serving>,
    ) -> Result<Beside, TestkitError> {
        let (name, tag) = split_image(image);
        let described = GenericImage::new(name, tag).with_exposed_port(port.tcp());
        let described = match service {
            Some(_) => described.with_exposed_port(CALLBACK_PORT.tcp()),
            None => described,
        };
        let mut request = described
            .with_network(self.network.clone())
            .with_env_var("ANKKA_HTTP_PORT", port.to_string());
        // Only the runtime's: another service's image has no person to ask. The caller's `env` wins.
        let own = |vars: &[(&str, &str)]| -> Vec<(String, String)> {
            let named = vars.iter().filter(|_| service.is_some());
            named.map(|(k, v)| (k.to_string(), v.to_string())).collect()
        };
        let mut before = own(&[(LEAVES_DESK, "local")]);
        if !env.iter().any(|(k, _)| k == "ANKKA_AUTH_ISSUERS") {
            before.extend(own(&KIT_ISSUER));
        }
        let itself = self.service_ref();
        let believed = own(&[
            (CALLER_TOKEN, &self.caller_token),
            (SERVICE_PROJECT, &itself.project),
            (SERVICE_NAME, &itself.name),
        ]);
        let said = self.database_env().into_iter().chain(before).chain(env);
        for (k, v) in said.chain(believed) {
            request = request.with_env_var(k, v);
        }
        if let Some(serving) = service {
            let process = format!("host.docker.internal:{}", serving.address().port());
            request = request
                .with_env_var("ANKKA_PROCESS_ADDRESS", process)
                .with_env_var("ANKKA_SIDECAR_BIND", "0.0.0.0")
                // Docker Desktop provides the name; a Linux engine needs it said.
                .with_host("host.docker.internal", Host::HostGateway);
        }
        let container = request
            .start()
            .map_err(|e| error(format!("{image} did not start: {e}")))?;
        let host_port = container
            .get_host_port_ipv4(port.tcp())
            .map_err(|e| error(format!("{image} published no port {port}: {e}")))?;
        let beside = Beside {
            container,
            http: Http::new(format!("http://127.0.0.1:{host_port}")),
        };
        let deadline = Instant::now() + READY_TIMEOUT;
        let mut last = "no answer yet".to_string();
        while Instant::now() < deadline {
            match beside.http.get("/_ankka/health").send() {
                Ok(r) if r.status == 200 => return Ok(beside),
                Ok(r) => last = format!("HTTP {}", r.status),
                Err(e) => last = e.0,
            }
            if !beside.container.is_running().unwrap_or(false) {
                break;
            }
            std::thread::sleep(Duration::from_millis(500));
        }
        Err(error(format!(
            "{image} was not ready within {}s ({last}); its log:\n{}",
            READY_TIMEOUT.as_secs(),
            beside.logs()
        )))
    }

    /// Starts the runtime hosting the service, if it is not running.
    pub fn start_runtime(&mut self) -> Result<(), TestkitError> {
        if self.runtime.is_none() {
            let runtime = self.start_container(
                &self.image,
                HTTP_PORT,
                self.env.clone(),
                Some(&self.service),
            )?;
            let port = runtime
                .container
                .get_host_port_ipv4(CALLBACK_PORT.tcp())
                .map_err(|e| error(format!("the runtime published no callback port: {e}")))?;
            self.service.redirect(&format!("127.0.0.1:{port}"));
            self.service.reached_at(runtime.http.base());
            self.runtime = Some(runtime);
        }
        Ok(())
    }

    /// Stops the runtime, leaving the database: every instance is gone from memory.
    pub fn stop_runtime(&mut self) {
        self.runtime = None;
    }

    /// A new runtime against the same database: the next read has to rebuild from the journal.
    pub fn restart(&mut self) -> Result<(), TestkitError> {
        self.stop_runtime();
        self.start_runtime()
    }

    /// The runtime's HTTP port, where the service's routes are served.
    ///
    /// Panics if the runtime is stopped.
    pub fn http(&self) -> &Http {
        self.runtime
            .as_ref()
            .expect("the runtime is stopped: start_runtime() first")
            .http()
    }

    /// The runtime's log so far; empty if it is stopped.
    pub fn runtime_logs(&self) -> String {
        self.runtime.as_ref().map(Beside::logs).unwrap_or_default()
    }

    /// Which service the one under test is, as a leave that allows changes names it:
    /// `local/ankka-test`, unless the kit's `env` sets `ANKKA_SERVICE_PROJECT` or
    /// `ANKKA_SERVICE_NAME`.
    pub fn service_ref(&self) -> ServiceRef {
        let said = |name: &str, unless: &str| {
            let given = self.env.iter().rev().find(|(k, _)| k == name);
            let given = given.map(|(_, v)| v.as_str()).filter(|v| !v.is_empty());
            given.unwrap_or(unless).to_string()
        };
        ServiceRef {
            project: said(SERVICE_PROJECT, KIT_SERVICE.0),
            name: said(SERVICE_NAME, KIT_SERVICE.1),
        }
    }

    /// The header that makes a request arrive signed in as the person `subject`, where a route's ACL
    /// is `Acl::Authenticated`: the test needs no token and no issuer. The principal's issuer is
    /// `ankka`.
    pub fn person_header(&self, subject: &str) -> (String, String) {
        self.principal_header(&person(subject))
    }

    /// The header that makes a request arrive from `service` of `project`, acting for the person
    /// `subject` under a read-only leave for `reference`. The route answers it as it would in a
    /// cluster: such a leave opens a `GET`, and a route marked as only reading.
    /// [`changes_at`](ActingHeader::changes_at) makes the leave one that allows changes.
    pub fn acting_header(
        &self,
        subject: &str,
        project: &str,
        service: &str,
        reference: &str,
    ) -> ActingHeader {
        let acting = Acting::reading(project, service, reference);
        ActingHeader {
            header: local_principal(&self.caller_token, subject, &acting),
            token: self.caller_token.clone(),
            subject: subject.to_string(),
            acting,
        }
    }

    /// The header that makes a request arrive from `principal`, whoever the test says it is.
    pub fn principal_header(&self, principal: &Principal) -> (String, String) {
        principal_header(&self.caller_token, principal)
    }

    /// The people the service asks for a leave, answered by the test. A
    /// [`restart`](Self::restart) forgets every leave.
    ///
    /// Panics if the runtime is stopped.
    pub fn leaves(&self) -> TestLeaves<'_> {
        TestLeaves {
            http: self.http(),
            kit: self,
        }
    }

    /// The service's buckets, as a directory store keeps them on the host: what a
    /// handler kept is read here, and what a test seeds here a handler reads. They outlive a
    /// [`restart`](Self::restart).
    pub fn storage(&self) -> DirectoryStore {
        DirectoryStore {
            root: self.storage.clone(),
        }
    }
}

impl Drop for AnkkaTestKit {
    fn drop(&mut self) {
        self.runtime = None;
        self.postgres = None;
        let _ = std::fs::remove_dir_all(&self.ddl);
        let _ = std::fs::remove_dir_all(&self.storage);
    }
}

/// The header [`AnkkaTestKit::acting_header`] answers, name and value: a pair, by reference.
#[derive(Clone, PartialEq, Eq)]
pub struct ActingHeader {
    header: (String, String),
    token: String,
    subject: String,
    acting: Acting,
}

impl ActingHeader {
    /// This service acting for the same person under a leave that allows changes at `services`. The
    /// service under test admits it only where they name it: say
    /// [`kit.service_ref()`](AnkkaTestKit::service_ref). It then opens what reads, and the routes
    /// marked as changing for a person.
    pub fn changes_at(
        self,
        services: impl IntoIterator<Item = impl Into<ServiceRef>>,
    ) -> ActingHeader {
        let Acting {
            project,
            service,
            reference,
            ..
        } = self.acting;
        let acting = Acting::changing(project, service, reference, services);
        ActingHeader {
            header: local_principal(&self.token, &self.subject, &acting),
            acting,
            ..self
        }
    }
}

impl std::ops::Deref for ActingHeader {
    type Target = (String, String);

    fn deref(&self) -> &(String, String) {
        &self.header
    }
}

impl From<ActingHeader> for (String, String) {
    fn from(acting: ActingHeader) -> (String, String) {
        acting.header
    }
}

impl fmt::Debug for ActingHeader {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(
            f,
            "ActingHeader({} for {})",
            self.acting.service, self.subject
        )
    }
}

fn local_principal(token: &str, subject: &str, acting: &Acting) -> (String, String) {
    principal_header(token, &person(subject).with_acting(acting.clone()))
}

fn principal_header(token: &str, principal: &Principal) -> (String, String) {
    let encoded = crate::codec::base64::encode(principal_json(principal).as_bytes())
        .trim_end_matches('=')
        .replace('+', "-")
        .replace('/', "_");
    let value = format!("{token} {encoded}");
    ("X-Ankka-Local-Principal".to_string(), value)
}

fn person(subject: &str) -> Principal {
    Principal {
        issuer: Some("ankka".to_string()),
        ..Principal::new(subject)
    }
}

/// `principal` as the runtime reads it: what is absent is left out.
fn principal_json(principal: &Principal) -> String {
    use serde_json::{Map, Value, json};
    let mut fields = Map::new();
    fields.insert("subject".into(), json!(principal.subject));
    let mut said = |name: &str, value: &Option<String>| {
        if let Some(value) = value {
            fields.insert(name.into(), json!(value));
        }
    };
    said("name", &principal.name);
    said("email", &principal.email);
    said("issuer", &principal.issuer);
    fields.insert("emailVerified".into(), json!(principal.email_verified));
    fields.insert("roles".into(), json!(principal.roles));
    fields.insert("claims".into(), json!(principal.claims));
    if let Some(a) = &principal.acting {
        let mut acting = json!({
            "project": a.project,
            "service": a.service,
            "leave": a.leave,
            "reference": a.reference,
            "allows": a.allows,
        });
        if !a.services.is_empty() {
            acting["services"] = json!(a.services);
        }
        fields.insert("acting".into(), acting);
    }
    Value::Object(fields).to_string()
}

// ── Leaves ───────────────────────────────────────────────────────────────────

/// A leave the service asked for, and the code that answers it.
#[derive(Debug, Clone, PartialEq, Eq, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AskedLeave {
    /// The code.
    pub code: String,
    /// The service's word for what it is for.
    pub reference: String,
    /// The organizations it reaches; `None` for every one of the person's.
    #[serde(default)]
    pub organizations: Option<Vec<String>>,
    /// When the request lapses.
    pub open_until: crate::codec::time::Instant,
    /// What it asks to be allowed: `"read"`, or `"change"` at `services`.
    pub allows: String,
    /// Where it asks to change something; none for a read-only leave.
    #[serde(default)]
    pub services: Vec<ServiceRef>,
}

/// The people the service under test asks for a leave: the service asks as it would of the control
/// plane, and the test answers for the person. There is no control plane behind it, so a read of one
/// under a leave is refused.
pub struct TestLeaves<'k> {
    kit: &'k AnkkaTestKit,
    http: &'k Http,
}

impl TestLeaves<'_> {
    /// The oldest leave asked for that `next` has not answered with yet, waiting up to 30 seconds
    /// for one.
    pub fn next(&self) -> Result<AskedLeave, TestkitError> {
        let deadline = Instant::now() + Duration::from_secs(30);
        loop {
            let open = self.desk("GET", "requests", None)?;
            let open: Vec<AskedLeave> = open.json().map_err(error)?;
            let mut seen = self.kit.seen.lock().expect("a set is only added to");
            if let Some(asked) = open.into_iter().find(|a| !seen.contains(&a.code)) {
                seen.insert(asked.code.clone());
                return Ok(asked);
            }
            drop(seen);
            if Instant::now() > deadline {
                return Err(error("the service asked for no leave within 30s"));
            }
            std::thread::sleep(Duration::from_millis(100));
        }
    }

    /// Gives the leave asked for under `code`, as `person`; answers the leave's id.
    pub fn give(&self, code: &str, person: &str) -> Result<String, TestkitError> {
        #[derive(serde::Deserialize)]
        struct Given {
            id: String,
        }
        let subject = serde_json::json!({ "subject": person });
        let given = self.desk("POST", &format!("requests/{code}/give"), Some(subject))?;
        Ok(given.json::<Given>().map_err(error)?.id)
    }

    /// Declines the leave asked for under `code`.
    pub fn decline(&self, code: &str) -> Result<(), TestkitError> {
        self.desk("POST", &format!("requests/{code}/decline"), None)
            .map(|_| ())
    }

    /// Ends `leave`, as the person who gave it. The runtime takes no new token under it, and may
    /// answer with one it already holds until a minute before that one expires, as it does deployed.
    pub fn end(&self, leave: &str) -> Result<(), TestkitError> {
        self.desk("POST", &format!("leaves/{leave}/end"), None)
            .map(|_| ())
    }

    fn desk(
        &self,
        method: &str,
        path: &str,
        body: Option<serde_json::Value>,
    ) -> Result<TestResponse, TestkitError> {
        let bearer = format!("Bearer {}", self.kit.caller_token);
        let request = self
            .http
            .request(method, &format!("/_ankka/desk/{path}"))
            .header("Authorization", &bearer);
        let answered = match &body {
            Some(body) => request.json(body).send()?,
            None => request.send()?,
        };
        if answered.status / 100 == 2 {
            Ok(answered)
        } else {
            Err(error(format!(
                "{method} {path} was answered {}: {}",
                answered.status,
                answered.text()
            )))
        }
    }
}

// ── The directory store ──────────────────────────────────────────────────────

/// A directory store, read and written in its own layout: a directory per bucket
/// (`_default` for the unnamed one), each object a file under `objects/` named by its encoded
/// name, and beside it under `meta/` its name, content type, length and when it was kept.
#[derive(Debug, Clone)]
pub struct DirectoryStore {
    root: PathBuf,
}

/// An object's record under `meta/`, as the runtime writes it.
#[derive(Serialize, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
struct Meta {
    name: String,
    content_type: String,
    length: u64,
    last_kept: String,
}

impl DirectoryStore {
    /// The store's directory on the host.
    pub fn root(&self) -> &Path {
        &self.root
    }

    fn bucket(&self, bucket: Option<&str>) -> PathBuf {
        self.root.join(bucket.unwrap_or("_default"))
    }

    /// The file an object's name is kept under: its encoded name, or its hash when that is too
    /// long for a file name.
    fn file(name: &str) -> String {
        use sha2::Digest;
        let encoded = crate::storage::percent_encode(name, true);
        if encoded.len() <= 200 {
            encoded
        } else {
            let hash = sha2::Sha256::digest(name.as_bytes());
            let hex: String = hash.iter().map(|b| format!("{b:02x}")).collect();
            format!("h-{hex}")
        }
    }

    /// The object under `name` in `bucket` (`None`: the unnamed one), with its content type, or
    /// `None` when there is none.
    pub fn get(&self, bucket: Option<&str>, name: &str) -> Option<(String, Vec<u8>)> {
        let dir = self.bucket(bucket);
        let file = DirectoryStore::file(name);
        let meta = std::fs::read(dir.join("meta").join(format!("{file}.json"))).ok()?;
        let meta: Meta = serde_json::from_slice(&meta).ok()?;
        let body = std::fs::read(dir.join("objects").join(file)).ok()?;
        Some((meta.content_type, body))
    }

    /// Keeps `body` under `name` in `bucket` with `content_type`, as the runtime would have.
    pub fn put(
        &self,
        bucket: Option<&str>,
        name: &str,
        body: &[u8],
        content_type: &str,
    ) -> Result<(), TestkitError> {
        let dir = self.bucket(bucket);
        let (objects, metas) = (dir.join("objects"), dir.join("meta"));
        for d in [&dir, &objects, &metas] {
            std::fs::create_dir_all(d).map_err(error)?;
            set_writable(d)?;
        }
        let file = DirectoryStore::file(name);
        let meta = Meta {
            name: name.to_string(),
            content_type: content_type.to_string(),
            length: body.len() as u64,
            last_kept: crate::codec::time::Instant::from(SystemTime::now()).to_string(),
        };
        std::fs::write(objects.join(&file), body).map_err(error)?;
        let meta = serde_json::to_vec(&meta).map_err(error)?;
        std::fs::write(metas.join(format!("{file}.json")), meta).map_err(error)
    }

    /// Every name kept in `bucket`, in order.
    pub fn names(&self, bucket: Option<&str>) -> Vec<String> {
        let Ok(entries) = std::fs::read_dir(self.bucket(bucket).join("meta")) else {
            return Vec::new();
        };
        let mut names: Vec<String> = entries
            .filter_map(Result::ok)
            .filter_map(|e| std::fs::read(e.path()).ok())
            .filter_map(|bytes| serde_json::from_slice::<Meta>(&bytes).ok())
            .map(|m| m.name)
            .collect();
        names.sort();
        names
    }
}

#[cfg(unix)]
fn set_readable(dir: &Path) -> Result<(), TestkitError> {
    use std::os::unix::fs::PermissionsExt;
    std::fs::set_permissions(dir, std::fs::Permissions::from_mode(0o755)).map_err(error)
}

#[cfg(not(unix))]
fn set_readable(_: &Path) -> Result<(), TestkitError> {
    Ok(())
}

#[cfg(unix)]
fn set_writable(dir: &Path) -> Result<(), TestkitError> {
    use std::os::unix::fs::PermissionsExt;
    std::fs::set_permissions(dir, std::fs::Permissions::from_mode(0o777)).map_err(error)
}

#[cfg(not(unix))]
fn set_writable(_: &Path) -> Result<(), TestkitError> {
    Ok(())
}

// ── HTTP ─────────────────────────────────────────────────────────────────────

/// A small blocking HTTP client for one base address. Every status is an answer, not an error.
#[derive(Clone)]
pub struct Http {
    base: String,
    agent: ureq::Agent,
}

impl Http {
    fn new(base: String) -> Http {
        let agent = ureq::Agent::config_builder()
            .http_status_as_error(false)
            .timeout_global(Some(Duration::from_secs(30)))
            .build()
            .into();
        Http { base, agent }
    }

    /// The base address.
    pub fn base(&self) -> &str {
        &self.base
    }

    /// A request to send.
    pub fn request(&self, method: &str, path: &str) -> HttpRequest<'_> {
        HttpRequest {
            http: self,
            method: method.to_ascii_uppercase(),
            path: path.to_string(),
            headers: Vec::new(),
            body: Vec::new(),
        }
    }

    /// `GET path`.
    pub fn get(&self, path: &str) -> HttpRequest<'_> {
        self.request("GET", path)
    }

    /// `POST path`.
    pub fn post(&self, path: &str) -> HttpRequest<'_> {
        self.request("POST", path)
    }

    /// `PUT path`.
    pub fn put(&self, path: &str) -> HttpRequest<'_> {
        self.request("PUT", path)
    }

    /// `DELETE path`.
    pub fn delete(&self, path: &str) -> HttpRequest<'_> {
        self.request("DELETE", path)
    }
}

/// A request being built for [`Http`].
pub struct HttpRequest<'h> {
    http: &'h Http,
    method: String,
    path: String,
    headers: Vec<(String, String)>,
    body: Vec<u8>,
}

impl HttpRequest<'_> {
    /// A body of `value` as JSON.
    pub fn json<B: Serialize>(mut self, value: &B) -> Self {
        self.body = serde_json::to_vec(value).expect("the body serializes");
        self.header("content-type", "application/json")
    }

    /// A text body.
    pub fn text(mut self, text: &str) -> Self {
        self.body = text.as_bytes().to_vec();
        self.header("content-type", "text/plain")
    }

    /// A body of `bytes` under `content_type`.
    pub fn bytes(mut self, bytes: &[u8], content_type: &str) -> Self {
        self.body = bytes.to_vec();
        self.header("content-type", content_type)
    }

    /// A header.
    pub fn header(mut self, name: &str, value: &str) -> Self {
        self.headers.push((name.to_string(), value.to_string()));
        self
    }

    /// Sends it, answering whatever status came back.
    pub fn send(self) -> Result<TestResponse, TestkitError> {
        let url = format!("{}{}", self.http.base, self.path);
        let mut builder = ureq::http::Request::builder()
            .method(self.method.as_str())
            .uri(&url);
        for (name, value) in &self.headers {
            builder = builder.header(name, value);
        }
        let request = builder.body(self.body).map_err(error)?;
        let response = self
            .http
            .agent
            .run(request)
            .map_err(|e| error(format!("{} {url}: {e}", self.method)))?;
        let status = response.status().as_u16();
        let content_type = response
            .headers()
            .get("content-type")
            .and_then(|v| v.to_str().ok())
            .unwrap_or_default()
            .to_string();
        let body = response.into_body().read_to_vec().map_err(error)?;
        Ok(TestResponse {
            status,
            content_type,
            body,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_principal_is_written_as_the_runtime_reads_it() {
        let read = |p: &Principal| -> serde_json::Value {
            serde_json::from_str(&principal_json(p)).unwrap()
        };
        assert_eq!(
            read(&person("ada")),
            serde_json::json!({
                "subject": "ada", "issuer": "ankka", "emailVerified": false, "roles": [], "claims": {}
            }),
            "what is absent is left out"
        );
        let acting = Acting::reading("meetings", "smith", "meeting-42");
        assert_eq!(
            read(&Principal::new("ada").with_acting(acting))["acting"],
            serde_json::json!({
                "project": "meetings", "service": "smith", "leave": "leave-meeting-42",
                "reference": "meeting-42", "allows": "read"
            })
        );
        let changing = Acting::changing("meetings", "smith", "meeting-42", [("shop", "orders")]);
        assert_eq!(
            read(&Principal::new("ada").with_acting(changing))["acting"],
            serde_json::json!({
                "project": "meetings", "service": "smith", "leave": "leave-meeting-42",
                "reference": "meeting-42", "allows": "change",
                "services": [{ "project": "shop", "name": "orders" }]
            })
        );
    }

    #[test]
    fn an_image_is_split_where_docker_splits_it() {
        assert_eq!(
            split_image("postgres:17-alpine"),
            ("postgres".into(), "17-alpine".into())
        );
        assert_eq!(
            split_image("ankka-sidecar"),
            ("ankka-sidecar".into(), "latest".into())
        );
        assert_eq!(
            split_image("localhost:5000/team/cart:1.2"),
            ("localhost:5000/team/cart".into(), "1.2".into())
        );
    }
}

/// 24 random bytes in hex: a token no other kit has.
fn generated_token() -> String {
    let mut bytes = [0u8; 24];
    getrandom::fill(&mut bytes).expect("the system's source of random bytes answers");
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

/// 32 random bytes as standard base64, the form `ANKKA_SECRET_KEY` takes. Read from the operating
/// system, since the crate depends on no random number generator.
fn generated_secret_key() -> String {
    use std::io::Read;
    let mut bytes = [0u8; 32];
    std::fs::File::open("/dev/urandom")
        .and_then(|mut f| f.read_exact(&mut bytes))
        .expect("32 random bytes for a secret key");
    const ALPHABET: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity(44);
    for chunk in bytes.chunks(3) {
        let n = chunk.iter().fold(0u32, |n, b| (n << 8) | u32::from(*b)) << (8 * (3 - chunk.len()));
        for i in 0..4 {
            if i <= chunk.len() {
                out.push(char::from(ALPHABET[((n >> (18 - 6 * i)) & 63) as usize]));
            } else {
                out.push('=');
            }
        }
    }
    out
}

#[cfg(test)]
mod secret_key_tests {
    #[test]
    fn a_generated_secret_key_is_the_base64_of_32_bytes() {
        let key = super::generated_secret_key();
        assert_eq!(key.len(), 44);
        assert!(key.ends_with('=') && !key.ends_with("=="));
        assert_ne!(key, super::generated_secret_key());
    }
}
