// Generates the protocol's messages, and for a process its services, from the crate's own copy of it (`protocol/`, refreshed by
// `scripts/proto.sh`), so the published crate builds without the repository around it.
use std::path::PathBuf;

fn main() {
    let root = PathBuf::from("protocol/src/main/protobuf");
    let v1 = root.join("ankka/protocol/v1");
    let mut files: Vec<PathBuf> = std::fs::read_dir(&v1)
        .expect("the protocol copy is present: run scripts/proto.sh")
        .map(|entry| entry.expect("a directory entry").path())
        .filter(|path| path.extension().is_some_and(|e| e == "proto"))
        .collect();
    files.sort();
    let descriptors = protox::compile(&files, [&root]).expect("the protocol compiles");
    // A process serves the protocol's services and calls one; a module exchanges its messages alone.
    // The services are a module of their own over the same messages: side by side, the service `Mcp`
    // and the message `McpServer` would both want a module named `mcp_server`.
    #[cfg(feature = "process")]
    if std::env::var("CARGO_CFG_TARGET_ARCH").as_deref() != Ok("wasm32") {
        let out = PathBuf::from(std::env::var_os("OUT_DIR").expect("cargo sets OUT_DIR"));
        let services = out.join("services");
        std::fs::create_dir_all(&services).expect("a directory for the services");
        tonic_prost_build::configure()
            .extern_path(".ankka.protocol.v1", "crate::proto")
            .out_dir(services)
            .compile_fds(descriptors.clone())
            .expect("tonic generates the protocol's services");
    }
    prost_build::Config::new()
        .compile_fds(descriptors)
        .expect("prost generates the protocol");
    println!("cargo:rerun-if-changed=protocol");
}
