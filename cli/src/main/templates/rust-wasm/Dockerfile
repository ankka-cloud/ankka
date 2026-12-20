# The module and one command that copies it where the platform's runtime loads it from. The platform
# runs this once per pod, as an init container with /ankka/module mounted; the runtime image is the
# platform's own. Build the module first: `cargo module`.
FROM busybox:1.37
COPY target/wasm32-unknown-unknown/release/{{module_snake}}.wasm /service.wasm
# Run with nowhere to put it, as a process would be, it says so where the platform reads it: the
# descriptor's hosting is then not `wasm`, and should be.
CMD ["sh", "-c", "if [ -d /ankka/module ]; then exec cp /service.wasm /ankka/module/service.wasm; fi; echo 'this image holds an ankka module and was given nowhere to put it' | tee /dev/termination-log >&2; exit 1"]
