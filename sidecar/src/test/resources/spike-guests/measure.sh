#!/usr/bin/env bash
# What a module in another language costs: specs/072-hosting-choice/module-languages.md's tables.
#
#   measure.sh [work directory]
#
# Builds each guest whose tool is on the PATH into the work directory, and measures it three times
# on JDK 21 under Chicory, at the version the platform pins, and under Endive. What cannot be built
# is said. On a machine doing other work read the lowest of a row's runs. JAVY and PYTHON_WASI name a javy binary and an unpacked CPython WASI build, which no
# package manager here installs. Nothing it builds is committed, and no suite runs it.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/../../../../.." && pwd)
work=${1:-$(mktemp -d)}
mkdir -p "$work"
chicory=$(sed -n 's/.*val chicory *= *"\(.*\)".*/\1/p' "$root/project/Dependencies.scala" | head -1)
endive=${ENDIVE:-1.3.1}

missing() { echo "not measured: $1 not found ($2)"; }
built() { echo "built $1 in $(($(date +%s) - $2)) s"; }

if command -v cargo >/dev/null; then
  t=$(date +%s)
  CARGO_TARGET_DIR="$work/cargo" cargo build -q --release --target wasm32-unknown-unknown --manifest-path "$here/rust/Cargo.toml"
  cp "$work/cargo/wasm32-unknown-unknown/release/spike_guest.wasm" "$work/rust.wasm"
  built rust "$t"
else missing cargo Rust; fi
if command -v tinygo >/dev/null; then
  tinygo version
  for gc in leaking conservative; do
    t=$(date +%s)
    (cd "$here/go" && tinygo build -o "$work/tinygo-$gc.wasm" -target wasm-unknown -no-debug -gc=$gc .)
    built "tinygo $gc" "$t"
  done
  t=$(date +%s)
  (cd "$here/go" && tinygo build -o "$work/tinygo-wasi.wasm" -target wasip1 -buildmode=c-shared -no-debug .)
  built "tinygo wasip1" "$t"
else missing tinygo "TinyGo"; fi
if command -v go >/dev/null; then
  go version
  t=$(date +%s)
  (cd "$here/go" && GOOS=wasip1 GOARCH=wasm go build -buildmode=c-shared -ldflags='-s -w' -o "$work/go.wasm" .)
  built go "$t"
else missing go "Go"; fi
if [ -n "${JAVY:-}" ]; then
  "$JAVY" --version
  "$JAVY" build -o "$work/javy.wasm" "$here/javascript/command.js"
  "$JAVY" build -J simd-json-builtins=n -o "$work/javy-plain-json.wasm" "$here/javascript/command.js"
else missing javy "JAVY"; fi
[ -n "${PYTHON_WASI:-}" ] || missing "a CPython WASI build" "PYTHON_WASI"

measure() { # engine, version, group, package
  local classpath source="$work/$1"
  if ! classpath=$(cs fetch --classpath "$3:compiler:$2" "$3:wasi:$2" 2>/dev/null); then
    echo "not measured: coordinates of $1 $2 not found"
    return
  fi
  mkdir -p "$source"
  sed "s/com\.dylibso\.chicory/$4/g" "$here/Measure.java" >"$source/Measure.java"
  run() { "${JAVA_HOME:?a JDK 21}/bin/java" -Xss8m -cp "$classpath" "$source/Measure.java" "$@" 2>"$source/err" || echo "not measured: $* ($(grep -m1 -E 'Exception|Error|error:' "$source/err"))"; }
  echo
  echo "### $1 $2, $("$JAVA_HOME/bin/java" -version 2>&1 | head -1)"
  echo
  echo "| Guest | Codec | Size | Compiled | µs per KB | µs a command, state held | Ready | Another instance | Memory |"
  echo "|---|---|---|---|---|---|---|---|---|"
  for guest in rust tinygo-leaking tinygo-conservative tinygo-wasi go; do
    if [ -f "$work/$guest.wasm" ]; then for _ in 1 2 3; do run exports "$work/$guest.wasm" "$guest"; done; fi
  done
  echo
  echo "| Program | Size | Compiled | Compile | A start and one command | µs a command after |"
  echo "|---|---|---|---|---|---|"
  for program in javy javy-plain-json; do
    if [ -f "$work/$program.wasm" ]; then for _ in 1 2 3; do run command "$work/$program.wasm" "$program"; done; fi
  done
  if [ -n "${PYTHON_WASI:-}" ]; then
    mkdir -p "$PYTHON_WASI/guest"
    cp "$here/python/command.py" "$PYTHON_WASI/guest/"
    for _ in 1 2 3; do run command "$PYTHON_WASI/python.wasm" "cpython" "$PYTHON_WASI"; done
  fi
}
measure Chicory "$chicory" com.dylibso.chicory com.dylibso.chicory
measure Endive "$endive" run.endive run.endive
