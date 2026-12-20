// Generates the protocol's messages and services from the crate's own copy of it (`protocol/`,
// refreshed by `scripts/proto.sh`), so the published crate builds without the repository around
// it, and the crate's own messages from `proto/`.
use std::path::PathBuf;

fn protos(dir: &PathBuf) -> Vec<PathBuf> {
    let mut files: Vec<PathBuf> = std::fs::read_dir(dir)
        .unwrap_or_else(|e| panic!("{} is present: {e}", dir.display()))
        .map(|entry| entry.expect("a directory entry").path())
        .filter(|path| path.extension().is_some_and(|e| e == "proto"))
        .collect();
    files.sort();
    files
}

fn main() {
    let protocol = PathBuf::from("protocol/src/main/protobuf");
    let own = PathBuf::from("proto");
    let protocol_files = protos(&protocol.join("ankka/protocol/v1"));
    // The services are a module of their own over the same messages: side by side, the service `Mcp`
    // and the message `McpServer` would both want a module named `mcp_server`.
    let out = PathBuf::from(std::env::var_os("OUT_DIR").expect("cargo sets OUT_DIR"));
    let services = out.join("services");
    std::fs::create_dir_all(&services).expect("a directory for the services");
    tonic_prost_build::configure()
        .extern_path(".ankka.protocol.v1", "crate::proto")
        .out_dir(services)
        .compile_fds(protox::compile(&protocol_files, [&protocol]).expect("the protocol compiles"))
        .expect("tonic generates the protocol's services");
    let mut files = protocol_files;
    files.extend(protos(&own.join("ankka/rust/v1")));
    prost_build::Config::new()
        .compile_fds(protox::compile(&files, [&protocol, &own]).expect("the messages compile"))
        .expect("prost generates the messages");
    println!("cargo:rerun-if-changed=protocol");
    println!("cargo:rerun-if-changed=proto");
}
