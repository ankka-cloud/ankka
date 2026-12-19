#!/usr/bin/env bash
# A behaviour broken in the Rust reference is named by the conformance suite, and no other is.
# (features/polyglot/conformance.feature, "a behaviour broken in an SDK is named and no other".)
#
# Builds the reference with its `conformance_broken` feature, under which the conformance entity's
# `refuse` command persists and replies instead of refusing, runs the whole suite against it as a
# module and as a process, and requires that exactly the cases reading that refusal fail: anything
# else failing, or one of them passing, is this script failing. Arguments name the runs wanted, as
# `conformance.sh`'s do. Needs what it needs: cargo, sbt and Docker.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
log="$(mktemp)"
trap 'rm -f "$log"' EXIT

runs=("$@")
[[ ${#runs[@]} -gt 0 ]] || runs=(stateless process)
expected=$'client.error-code-crosses\nes.refusal-persists-nothing\ntopology.call-attributed'

for run in "${runs[@]}"; do
  set +e
  ANKKA_CONFORMANCE_FEATURES=conformance_broken "$here/conformance.sh" "$run" >"$log" 2>&1
  status=$?
  set -e
  # munit's failure lines, colour removed: "==> X <suite>.<case id>[: its scenario] <time> <reason>".
  plain="$(sed -E 's/\x1b\[[0-9;]*m//g' "$log")"
  failed="$(grep -E '^==> X ' <<<"$plain" |
    sed -E 's/^==> X [^ ]*ConformanceSuite\.([^ :]+).*/\1/' | sort -u || true)"
  if [[ "$status" -eq 0 ]]; then
    echo "conformance-broken: the suite passed against a broken reference ($run)" >&2
    tail -40 "$log" >&2
    exit 1
  fi
  if [[ "$failed" != "$expected" ]]; then
    echo "conformance-broken: expected exactly these cases to fail ($run):" >&2
    echo "$expected" >&2
    echo "and these failed:" >&2
    echo "${failed:-(none: the suite did not run)}" >&2
    tail -40 "$log" >&2
    exit 1
  fi
  echo "conformance-broken: the broken refusal is named, and no other behaviour ($run)"
  grep -E 'ConformanceSuite finished:' <<<"$plain" || true
done
