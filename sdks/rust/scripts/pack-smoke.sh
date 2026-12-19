#!/usr/bin/env bash
# The crate as crates.io would receive it, built alone from an empty directory both ways a project may
# ask for it, so an undeclared dependency, or a file its `include` misses, fails on the commit that
# introduced it and not on the tag that ships it (features/wasm/installing.feature).
#
#   - asking for nothing: a process, whose executable says the package's version when it is run;
#   - asking for a module: a module, with no dependency a process alone needs;
#   - asking for nothing and building for WebAssembly: refused, with the line to write.
set -euo pipefail
here="$(cd "$(dirname "$0")/.." && pwd)"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
fail() { echo "pack-smoke: $1" >&2; exit 1; }

cd "$here"
version="$(sed -n 's/^version = "\(.*\)"$/\1/p' ankka/Cargo.toml | head -1)"
cargo package -p ankka --allow-dirty --no-verify
tar -xzf "target/package/ankka-$version.crate" -C "$work"
crate="$work/ankka-$version"
[ -d "$crate/protocol/src/main/protobuf" ] || fail "the package carries no protocol"

mkdir -p "$work/process/src" "$work/module/src"
project() {
  printf '[package]\nname = "%s"\nversion = "0.1.0"\nedition = "2024"\n\n[workspace]\n\n%s\n' "$1" "$2"
}
project shop "[dependencies]
ankka = { path = \"$crate\" }" >"$work/process/Cargo.toml"
cat >"$work/process/src/main.rs" <<'RUST'
fn main() {
    ankka::process::run(|| ankka::Service::new("ankka-rust"))
}
RUST
project shop "[lib]
crate-type = [\"cdylib\"]

[dependencies]
ankka = { path = \"$crate\", default-features = false, features = [\"module\"] }" >"$work/module/Cargo.toml"
cat >"$work/module/src/lib.rs" <<'RUST'
fn build() -> ankka::Service {
    ankka::Service::new("ankka-rust")
}
ankka::service!(build);
RUST

(cd "$work/process" && cargo build)
"$work/process/target/debug/shop" 2>"$work/said" &
started=$!
for _ in $(seq 50); do grep -q "serving on" "$work/said" && break; sleep 0.1; done
kill "$started" 2>/dev/null || true
wait "$started" || true
grep -q "ankka-rust $version" "$work/said" || fail "the process did not start: $(cat "$work/said")"
echo "pack-smoke: the package builds a process, asked for nothing"

(cd "$work/module" && cargo build --release --target wasm32-unknown-unknown)
[ -f "$work/module/target/wasm32-unknown-unknown/release/shop.wasm" ] || fail "no module was built"
# What the module itself is made of, every crate of it, and what its build runs on this machine, less
# the operating system's own crates, which differ between a Linux runner and a Mac.
tree() { (cd "$work/module" && cargo tree -p ankka --edges "$1" --target wasm32-unknown-unknown --prefix none) | awk '{print $1}'; }
tree normal >"$work/normal"
tree normal,build >"$work/all"
{ cat "$work/normal"; grep -vxE 'errno|libc|linux-raw-sys' "$work/all"; } |
  LC_ALL=C sort -u | diff "$here/module-dependencies.txt" - ||
  fail "a module depends on what module-dependencies.txt does not list"
echo "pack-smoke: it builds a module when one is asked for, with nothing a process needs"

if (cd "$work/process" && cargo build --target wasm32-unknown-unknown) 2>"$work/said"; then
  fail "a project that asked for nothing built for WebAssembly"
fi
grep -q 'default-features = false, features = \["module"\]' "$work/said" ||
  fail "the refusal does not say what to write: $(cat "$work/said")"
echo "pack-smoke: building for WebAssembly without asking for a module is refused, saying how to ask"
