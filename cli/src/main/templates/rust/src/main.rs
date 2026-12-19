//! The process: it listens on port 9010, where the ankka sidecar finds it. `docker compose up -d`
//! starts the sidecar on this machine; on a platform it runs beside this process in the same pod.

fn main() {
    ankka::process::run({{module_snake}}::build)
}
