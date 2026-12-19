# Quickstart: proving the feature

Commands run from the repository root unless a `cd` says otherwise. Docker is needed where a
sidecar or a cluster is. Each proof names what it holds and what going red looks like.

## 1. The breaking change is complete before any process exists (foundation)

```bash
cd sdks/rust
cargo build -p shopping-cart --release --no-default-features --features module \
  --target wasm32-unknown-unknown
wasm-objdump -j Import -x target/wasm32-unknown-unknown/release/shopping_cart.wasm   # same imports as main
scripts/pack-smoke.sh         # the packed crate, each hosting; a module's dependencies against module-dependencies.txt
cargo build -p ankka --target wasm32-unknown-unknown    # must FAIL, with the Cargo.toml line to write
cd ../.. && sbt 'sidecar/testOnly *WasmHostSuite'
```

Holds FR-016, FR-016a, FR-017, SC-003. Red: an import the module did not have; a dependency only a
process needs; a wasm32 build with default features that compiles.

**2026-12-19.** The module imports from `ankka1` alone, the 10 imports it had; `pack-smoke.sh` passes; the build
with default features is refused with the lines to write; WasmHostSuite 39 of 39.

## 2. A Rust process passes the conformance suite (US1, US2)

```bash
cd sdks/rust && ./conformance.sh            # stateless, stateful, process
./conformance-broken.sh                     # exactly the cases reading the broken refusal fail, both hostings
ANKKA_CONFORMANCE_ONLY='*socket.*' ./conformance.sh    # a case a module is excused from, run for the process
```

Holds FR-004 to FR-014, SC-001, SC-002. Red: any case failing for the process that passes for Go;
a broken reference that leaves the suite green.

**2026-12-19, one laptop, JDK 21.** Of 194 cases: the module stateless 160 passed and 34 skipped, the
module stateful the same, both as before this feature; the process 188 passed and 6 skipped, the six
skipped for every target. Nothing failed. `conformance-broken.sh`: exactly three cases fail, for the
stateless module and for the process.

## 3. The kits (US1)

```bash
cd sdks/rust
cargo test -p ankka                                          # component kits, async handlers, no runtime
cargo test -p ankka --no-default-features --features module  # the same kits for a module project
cargo test -p shopping-cart --features slow                  # Process::of(build) and Module::build(), restart included
```

Holds FR-021, SC-007 (a handler that panics fails one request; the next is answered).

**2026-12-19.** All pass. `cargo test -p shopping-cart --features slow,conformance` runs the cart, its
journal shared with Scala, and the reads of a standing and a copy once for each hosting, and what only a
process does (`process_only.rs`).

## 4. A thousand waiting handlers hold no thread (SC-010)

`cargo test -p ankka --test process_client`: a process whose route awaits a fake sidecar that does
not answer; a thousand requests are opened; the test reads the process's thread count before and
during and expects no growth, then lets the sidecar answer and expects a thousand replies.

**2026-12-19.** The test is `a_thousand_handlers_that_wait_hold_no_thread` in `process_client.rs`. Passes.

## 5. The choice (US3)

```bash
sbt -Dankka.template.tests=rust,rust-wasm 'cli/testOnly *RustTemplateSuite *RustWasmTemplateSuite'
sbt 'cli/testOnly *InitSuite *SourceCommandsSuite'     # --hosting; refusals; what local run runs
```

By hand, once:

```bash
ankka init shop --language rust && cd shop && cargo test && ankka local run     # a process answers
ankka init shop2 --language rust --hosting wasm                                 # a module project
ankka init shop3 --language python --hosting wasm                               # refused, names "process"
```

Holds FR-018 to FR-020, SC-004.

**2026-12-19.** RustTemplateSuite 9 of 9, its images for both architectures included; RustWasmTemplateSuite
8 of 8; SourceCommandsSuite 10 of 10. The whole of `cli/test` did not pass on the laptop: 12 cases of the Java,
Kotlin and project template suites failed, in code this feature does not change, and the pull request's checks
decide them. The walk by hand needs a published crate that has the `process` feature, so
SC-004's fifteen minutes is for the first release that carries it: what the suite does is the page's steps,
on a project whose crate is this commit's.

## 6. An image built for the other hosting is named (US3)

```bash
sbt 'operator/testOnly *PodProblemSuite *ProcessHostingRenderingSuite *WasmHostingRenderingSuite'
gh workflow run cluster --ref 072-hosting-choice -f suite=SidecarClusterSuite
```

Holds FR-022, FR-033, SC-008, SC-011. Red: a report that stays without a detail for a process's
image described `wasm`; a detail that does not name the hosting.

**2026-12-19.** The operator's suites pass: 10, 12 and 16 cases. SidecarClusterSuite on `b635bd9`
([run 50524504396](https://github.com/ankka-cloud/ankka/actions/runs/50524504396)): 46 of 46 on amd64 and on
arm64, both mismatch cases included.

## 7. Said once (US4)

```bash
just docs
sbt 'cli/testOnly *HostingDocumentationSuite'
just features
```

Holds FR-024 to FR-029, SC-005, SC-006. Red: a limitation naming Rust with a module; a hosting
table that disagrees with the CLI; a feature row unbacked in `.claude/rules/sdk-rust.md`.

**2026-12-19.** `just docs`: 119 pages, no problems. `just features`: 0 findings. HostingDocumentationSuite 6
of 6, each rule given the old wording and refusing it.

## 8. Other module languages (US5)

```bash
export JAVA_HOME=<a JDK 21>
JAVY=<the javy binary> PYTHON_WASI=<an unpacked CPython WASI build> \
  sidecar/src/test/resources/spike-guests/measure.sh
```

with TinyGo, Go, cargo and `cs` on `PATH`; a guest whose tool is missing is reported as not measured, not
passed. The numbers are written into `specs/072-hosting-choice/module-languages.md` by hand from
the run. Holds FR-030, FR-031, SC-009.

**2026-12-19.** Two passes on JDK 21, under Chicory 1.7.5 and Endive 1.3.1. Not measured: Javy under Chicory,
which does not run its SIMD; TinyGo 0.45, the machine having 0.43.

## 9. Process against module, measured (R16)

```bash
cd sdks/rust && ANKKA_BENCHMARKS=on ./conformance.sh
```

The `bench` case's numbers for the three runs go in `research.md` under "Measured" and, a sentence
each, on `docs/concepts/hosting.md`.

**2026-12-19.** Three rounds, in research.md under `## Measured`: the two cannot be told apart.
