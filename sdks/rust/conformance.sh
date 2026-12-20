#!/usr/bin/env bash
# Runs the platform's conformance suite against the conformance reference: the example with its
# `conformance` feature, served by `bin/conformance.rs`, which starts the suite against itself.
# ANKKA_CONFORMANCE_ONLY narrows the run to matching cases, a glob over the full case name
# ('*es.*'). ANKKA_CONFORMANCE_SECRETS=secret-manager runs the secret cases on the Secret Manager
# backend, against the platform's fake. ANKKA_BENCHMARKS=on takes the suite's measurements as well.
# Exits with the suite's status. Needs cargo, sbt and Docker.
#
# Usage: ./conformance.sh [process]   (`process` is the one run there is, and may be left out)
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"

for run in "$@"; do
  if [[ "$run" != process ]]; then
    echo "conformance: no run named '$run'; the reference is run as a process" >&2
    exit 2
  fi
done
# The reference as it is, or with one behaviour broken (conformance-broken.sh).
features="${ANKKA_CONFORMANCE_FEATURES:-conformance}"

echo "conformance: the reference process"
cd "$here"
ANKKA_KAFKA_BOOTSTRAP_SERVERS="in-memory:9092" \
  cargo run --release -p shopping-cart --features "$features" --bin conformance
