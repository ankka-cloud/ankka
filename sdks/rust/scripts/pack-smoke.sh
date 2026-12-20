#!/usr/bin/env bash
# The crate as crates.io would receive it, built alone from an empty directory as a project that
# depends on it builds it, so an undeclared dependency, or a file its `include` misses, fails on the
# commit that introduced it and not on the tag that ships it. The executable it builds says the
# package's version when it is run.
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
[ -d "$crate/proto" ] || fail "the package carries none of the crate's own messages"

mkdir -p "$work/service/src"
cat >"$work/service/Cargo.toml" <<TOML
[package]
name = "shop"
version = "0.1.0"
edition = "2024"

[workspace]

[dependencies]
ankka = { path = "$crate" }
TOML
cat >"$work/service/src/main.rs" <<'RUST'
fn main() {
    ankka::process::run(|| ankka::Service::new("ankka-rust"))
}
RUST

(cd "$work/service" && cargo build)
"$work/service/target/debug/shop" 2>"$work/said" &
started=$!
for _ in $(seq 50); do grep -q "serving on" "$work/said" && break; sleep 0.1; done
kill "$started" 2>/dev/null || true
wait "$started" || true
grep -q "ankka-rust $version" "$work/said" || fail "the service did not start: $(cat "$work/said")"
echo "pack-smoke: the package builds a service, which starts"
