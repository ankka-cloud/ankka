//! Serves the conformance reference as a process and runs the platform's conformance suite against
//! it, exiting with sbt's status. Needs Docker, which the suite starts Postgres in, and sbt.
//!
//! `ANKKA_CONFORMANCE_ONLY` narrows the run to matching cases (`'*es.*'`); `ANKKA_BENCHMARKS` turns
//! the suite's benchmarks on; `ANKKA_CONFORMANCE_SECRETS=secret-manager` runs the secret cases on
//! the Secret Manager backend.

use std::path::PathBuf;
use std::process::{Command, exit};
use std::time::Duration;

use ankka::process::{Settings, start};

fn main() {
    exit(run().unwrap_or_else(|problem| {
        eprintln!("conformance: {problem}");
        1
    }))
}

fn run() -> Result<i32, String> {
    let mut settings = Settings::from_env()?;
    // The reference's buckets are in memory, as the suite's other targets' are; a caller's own
    // choice wins.
    let memory = || "memory".to_string();
    // What the reference's descriptor says: its buckets are in memory too, and are these.
    settings.directory = PathBuf::from(env!("CARGO_MANIFEST_DIR"));
    let backend = settings.environment.entry("ANKKA_STORAGE_BACKEND".into());
    backend.or_insert_with(memory);
    let build = shopping_cart::conformance::build;
    let serving = start(build, settings).map_err(|problems| problems.join("; "))?;
    let address = serving.address();
    eprintln!("conformance: the reference process listens on {address}");

    let asked = |name: &str| std::env::var(name).ok().filter(|v| !v.is_empty());
    let mut arguments = vec![
        format!("-Dankka.conformance.target={address}"),
        "-Dankka.cluster.tests=off".to_string(),
        "-Dankka.template.tests=off".to_string(),
    ];
    if asked("ANKKA_BENCHMARKS").is_some() {
        arguments.push("-Dankka.benchmarks=on".to_string());
    }
    if let Some(secrets) = asked("ANKKA_CONFORMANCE_SECRETS") {
        arguments.push(format!("-Dankka.conformance.secrets={secrets}"));
    }
    // The suite runs for minutes: each case is reported as it ends.
    arguments.push("set sidecar / Test / logBuffered := false".to_string());
    let only = asked("ANKKA_CONFORMANCE_ONLY").map_or(String::new(), |only| format!(" -- {only}"));
    arguments.push(format!("sidecar/testOnly *ConformanceSuite{only}"));
    let repository = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../../..");
    let status = Command::new("sbt")
        .args(arguments)
        // Named for the reference alone, which publishes only where a broker is.
        .env_remove("ANKKA_KAFKA_BOOTSTRAP_SERVERS")
        .current_dir(repository)
        .status()
        .map_err(|e| format!("sbt could not be run: {e}"))?;
    serving.stop(Duration::from_secs(5));
    Ok(status.code().unwrap_or(1))
}
