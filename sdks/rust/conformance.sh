#!/usr/bin/env bash
# Runs the platform's conformance suite against the conformance reference (the example with its
# `conformance` feature), one source three ways: as a module in both guest shapes, stateless then
# stateful, and as a process. Arguments name the runs wanted: `stateless`, `stateful`, `process`.
# ANKKA_CONFORMANCE_ONLY narrows each run to matching cases, a glob over the full case name
# ('*es.*'). ANKKA_CONFORMANCE_SECRETS=secret-manager runs the secret cases on the Secret Manager
# backend, against the platform's fake. ANKKA_BENCHMARKS=on takes the suite's measurements as well.
# Exits with the first failing run's status. Needs cargo, sbt and Docker.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../.." && pwd)"

runs=("$@")
# The reference as it is, or with one behaviour broken (conformance-broken.sh).
features="${ANKKA_CONFORMANCE_FEATURES:-conformance}"
[[ ${#runs[@]} -gt 0 ]] || runs=(stateless stateful process)

if [[ " ${runs[*]} " == *" stateless "* || " ${runs[*]} " == *" stateful "* ]]; then
  (cd "$here" && cargo module -p shopping-cart --features "$features")
fi
module="$here/target/wasm32-unknown-unknown/release/shopping_cart.wasm"

settings=()
if [[ -n "${ANKKA_CONFORMANCE_SECRETS:-}" ]]; then
  settings=(-Dankka.conformance.secrets="$ANKKA_CONFORMANCE_SECRETS")
fi
# The launcher of a process reads ANKKA_BENCHMARKS itself.
if [[ -n "${ANKKA_BENCHMARKS:-}" ]]; then
  settings+=(-Dankka.benchmarks=on)
fi

only=()
if [[ -n "${ANKKA_CONFORMANCE_ONLY:-}" ]]; then
  only=(-- "$ANKKA_CONFORMANCE_ONLY")
fi

for shape in "${runs[@]}"; do
  if [[ "$shape" == process ]]; then
    echo "conformance: the reference process"
    (cd "$here" && ANKKA_KAFKA_BOOTSTRAP_SERVERS="in-memory:9092" \
      cargo run --release -p shopping-cart --features "$features" --bin conformance)
    continue
  fi
  echo "conformance: the reference module, $shape"
  (cd "$root" && sbt -Dankka.cluster.tests=off -Dankka.template.tests=off \
    -Dankka.conformance.target="wasm:$module" -Dankka.conformance.shape="$shape" \
    ${settings[@]+"${settings[@]}"} "sidecar/testOnly *ConformanceSuite ${only[*]:-}")
done
