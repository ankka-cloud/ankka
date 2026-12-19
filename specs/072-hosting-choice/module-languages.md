# Other module languages: what is known

The record FR-030 and FR-031 ask for. Sources were read and the probes run on 2026-12-19; each
claim says which. **Measured** means built and run that day on one Apple silicon machine, single
runs, JDK 25, Chicory 1.7.5's runtime compiler, Node 24.15, unless a section says otherwise;
**Read** means read in the source named that day; **Inferred** and **Not verified** mean what they say. User story 5 repeated the
measurements with the platform's own module host on JDK 21: "Measured again", below, and the
recommendations rest on those.

## The question

A module today is built for `wasm32-unknown-unknown`, exports `ankka1_` functions and imports only
from `ankka1` (`ModuleLoader.check` refuses any other import module). Rust is the one guest. Could
Go, TypeScript or Python be one, and what would the platform's own program have to provide?

## Measured: decoding and encoding a cart

One export decodes and re-encodes a 1,142 byte cart 5,000 times after warm-up.

| Guest | Imports | Size | µs per KB, Chicory | µs per KB, V8 | Compile and build, Chicory |
|---|---|---|---|---|---|
| Rust, serde_json, `wasm32-unknown-unknown` | none | 143 KB | 15 | 2.9 | 140 ms |
| TinyGo 0.43, `wasm-unknown`, default `gc=leaking` | none | 2.3 MB | 156 | 11 | 371 ms |
| TinyGo 0.43, `wasm-unknown`, `-gc=conservative` | none | 2.7 MB | 687 | 27 | 502 ms |
| TinyGo 0.43, `wasip1`, c-shared | WASI preview 1 | 3.8 MB | 986 | 43 | 1,519 ms |
| Go 1.27.3, `wasip1`, c-shared, stripped | WASI preview 1 | 4.4 MB | 1,161 | 30 | 1,273 ms |

- The leaking collector is not usable as shipped: nothing is freed, and memory grew to 48 MiB.
- The conservative row, 45 times Rust, is the same order as feature 016's 450 µs per KB.
- Go's gap to Rust is 4 to 10 times under V8 and 10 to 76 times under Chicory: the JVM host is a
  large part of the cost, not only Go's codec. Measured again below, the gap is 26 times, and 2
  with a codec written out.
- TinyGo here is 0.43; 0.45 (2026-12-01) is current and was not measured.

## Go

- **The standard toolchain builds a module that exports functions, but only with WASI** (Read:
  go.dev/blog/wasmexport, 2025-02-13; Measured with Go 1.27.3). `GOOS=wasip1 GOARCH=wasm go build
  -buildmode=c-shared` gives `_initialize` and `//go:wasmexport` functions. Its least set of imports
  is ten `wasi_snapshot_preview1` functions (`sched_yield`, `proc_exit`, `args_get`,
  `args_sizes_get`, `clock_time_get`, `environ_get`, `environ_sizes_get`, `fd_write`, `random_get`,
  `poll_oneoff`); `encoding/json` adds six file descriptor functions. No target without WASI was
  found (Inferred). A goroutine started in an export stops when the export returns (Read).
- **Components**: golang/go#65333 (wasip2) is open in Backlog with no proposal (Read).
- **TinyGo `wasm-unknown` fits the ABI as it stands** (Measured): no imports, `//go:wasmexport`,
  `encoding/json` compiled and round-tripped one struct shape. Its standard library is partial:
  TinyGo's own table lists `encoding/json`, `reflect` and `fmt` as importable but failing their
  test suites (Read: tinygo.org stdlib table, 2026-12-01).
- **What feature 059 said still holds in part**: the standard toolchain now reaches the format
  without a second compiler, but not without WASI; the route that needs nothing of the host is
  still a second compiler with a partial library.

## TypeScript

- **TypeScript does not compile to WebAssembly.** The routes are a JavaScript engine inside the
  module, or a different language.
- **Javy 9.1** (Read: bytecodealliance/javy, 2026-07-30): QuickJS in a module. Its exported
  functions take no arguments and return nothing, with input and output on file descriptors, so it
  does not speak `ankka1` as shipped; a Javy plugin, a Rust library the platform would own, could
  export the `ankka1_` functions and call into the script (Inferred). The default plugin's imports
  are not documented; a module it built imports nine WASI preview 1 functions (Measured). Statically linked
  modules start at 869 KB. Its cost is measured below. Promises with no host I/O behind
  them can be run to their end inside one call (Inferred), which is what R5's rule needs.
- **ComponentizeJS** emits a component only, about 8 MB (Read). No JVM runtime runs components.
- **AssemblyScript** is not TypeScript: no closures, no union types, no `async`, and existing
  packages do not compile (Read: assemblyscript.org status). It would be an eighth language.

## Python

- **CPython's WASI build is a command, not a module with exports** (Inferred), and PEP 11 as of
  2026-12-15 lists `wasm32-unknown-wasip3` at tier 2 with preview 1 no longer in the table (Read).
- **componentize-py** emits a component only (Read).
- Size and start cost: measured below.

## The host

- **Chicory 1.7.5** (2026-03-24) is what the platform pins and is Chicory's last release (Read).
  **Endive**, a Bytecode Alliance fork announced 2026-05-26, is at 1.3.1 (2026-12-10): SIMD in both
  compilers, hardened WASI, experimental splitting of methods too large for the JVM, and an
  experimental native compiler. Neither runs components; preview 2 is "ongoing" (Read).
- **A function too large for one JVM method falls back to the interpreter** (Read). An
  interpreter's dispatch loop is the likely victim, which matters for a JavaScript engine or
  CPython in a module (Inferred). The Go modules measured compiled whole.
- **WASI preview 1 is a separate artifact** whose functions are ordinary host functions, so the
  platform could offer a stubbed subset: no file system, its own clock and random bytes (Inferred;
  the Go module ran with empty options, Measured).

## What a second module language would need of how modules are loaded (FR-031)

| Route | Change to the host |
|---|---|
| TinyGo `wasm-unknown` | none: a guest library and its conformance runs |
| standard Go `wasip1` | `ModuleLoader` admits a fixed list of about sixteen `wasi_snapshot_preview1` imports, each answered by a stub or by the platform's clock and random bytes; the ABI document gains a section; the ABI version need not change, since a module that imports none is unaffected |
| Javy | a platform-owned plugin that speaks `ankka1`, nine functions of WASI preview 1, one of them (`fd_seek`) not in Go's list; a host that runs SIMD, which Chicory 1.7.5 does not |
| CPython, ComponentizeJS, componentize-py | a component runtime on the JVM, which does not exist yet |

## Measured again, through the platform's module host

2026-12-19, Apple M5, JDK 21.0.12, Chicory 1.7.5 (the version the platform pins) and Endive 1.3.1.
`sidecar/src/test/resources/spike-guests/measure.sh` builds the guests and prints these tables. It
compiles a module as `ModuleLoader` does and, unlike it, offers WASI preview 1 with empty options.

**How far to trust them.** The machine was busy with other work (load average 11 to 18). Six runs a
row, in two passes; the lowest is given, and the highest was up to seven times it. Read a difference of less than two times as none.

- *µs per KB*: a cart of about 1,100 bytes decoded and encoded, as in the first table.
- *µs a command*: 016's case. The module holds the cart; a command of 57 bytes is decoded, applied, and its
  event encoded. The call into the module and the copies in and out are included.
- *Encoding library* is `serde_json` or `encoding/json`. *Written out* is a codec for these types by hand,
  standing for what a generator would write.

| Guest | Codec | Size | Chicory, µs per KB | Chicory, µs a command | Endive, µs per KB | Endive, µs a command | First ready, Chicory | Another instance, Chicory |
|---|---|---|---|---|---|---|---|---|
| Rust | library | 85 KB | 44 | 5.0 | 26 | 1.9 | 297 ms | 1.5 ms |
| TinyGo 0.43 `wasm-unknown`, leaking | library | 417 KB | 134 | 21 | 118 | 14 | 440 ms | 0.7 ms |
| | written out | | 27 | 3.6 | 20 | 1.8 | | |
| TinyGo 0.43 `wasm-unknown`, conservative | library | 532 KB | 371 | 30 | 323 | 28 | 1,395 ms | 0.6 ms |
| | written out | | 70 | 6.3 | 54 | 3.5 | | |
| TinyGo 0.43 `wasip1` | library | 1,013 KB | 950 | 949 | 831 | 892 | 1,097 ms | 2.1 ms |
| | written out | | 95 | 907 | 87 | 807 | | |
| Go 1.27.3 `wasip1` | library | 4,311 KB | 1,136 | 88 | 997 | 87 | 1,430 ms | 7.0 ms |
| | written out | | 100 | 6.8 | 88 | 5.9 | | |

- **Every guest above compiled whole** under both, with the interpreter refused.
- **Holding state changes the answer for Go.** A command costs the standard toolchain 88 µs with
  `encoding/json` and 7 with a codec written out, against Rust's 5. A request through the platform took
  1,400 to 2,000 µs at the median (research.md, `## Measured`), so neither would be noticed.
- **Reading state for each command does not suit Go's library**: about 1.1 ms per KB of state. A codec
  written out takes a tenth of that.
- **Endive closes little of Go's gap** to Rust: it makes both faster.
- **TinyGo's leaking collector grew to 96 MiB** in one run of this and frees nothing: still not usable.
- **TinyGo `wasip1` takes about 900 µs a command whichever codec it has.** Why was not looked into.

Engines and interpreters run as programs, reading a cart and a line and writing the cart with the line in
it. *A start* is a new instance, its start and one command; *µs a command after* is the same work repeated
inside it, state decoded and encoded each time. Lowest of six runs (Javy without its SIMD JSON: three;
CPython: four under each host).

| Program | Size | Chicory: compile, a start, µs a command after | Endive: compile, a start, µs a command after |
|---|---|---|---|
| Javy 9.1.0 | 1,327 KB | does not run: `Unhandled opcode: V128_LOAD` | 1,318 ms, 23 ms, 450 |
| Javy 9.1.0, `-J simd-json-builtins=n` | 1,326 KB | does not run, the same | 1,360 ms, 21 ms, 471 |
| CPython 3.14.11, WASI SDK 24 | 30,088 KB | 3,861 ms, 1,528 ms, 1,168 | 4,033 ms, 1,552 ms, 1,083 |

- **Javy's module uses SIMD**, which the version of Chicory the platform pins does not run, with its SIMD
  JSON off as well. Under Endive one function, the ninth, is too large for a JVM method and is interpreted.
- **Javy always pre-initialises** (the engine is started and the script compiled at build time), and its
  command has no option to leave it out, so the figure without was not measured.
- **CPython also has functions left to the interpreter**, under both. Its start reads its standard library
  from a directory, so it needs a file system as well as the rest.

**Not measured.** TinyGo 0.45: 0.43 is what the machine had. A guest that holds many instances' state
at once, a Go module of the SDK's size, and goroutines in a handler: each belongs to a feature that
builds one.

## Recommendations

| Language | Recommendation | Why |
|---|---|---|
| Go | **build**, as a feature of its own, with the standard toolchain | a command costs 88 µs with the module holding its state, small beside a request. It needs the WASI list below. Offer it with held state first: with state read for each command, `encoding/json` costs over 1 ms per KB, and only a generated codec would bring that to 100 µs. TinyGo needs nothing of the host and is no faster once the codec is generated, for a second compiler and a partial library: decline that route |
| TypeScript | **wait** | about 450 µs a command and 23 ms a start would be usable, but the engine does not run on the host the platform pins, and the platform would own a plugin that speaks `ankka1`. Look again if the platform moves to Endive or another host with SIMD; a process serves TypeScript now |
| Python | **decline** | 30 MB, four seconds to compile, 1.5 s for each instance's start, and a file system, against a process that has none of these costs |

**For FR-031: the WASI list is recommended, with the Go feature and not before it.** It would hold the
sixteen `wasi_snapshot_preview1` functions Go's module imports: `args_get`, `args_sizes_get`,
`clock_time_get`, `environ_get`, `environ_sizes_get`, `fd_close`, `fd_fdstat_get`, `fd_fdstat_set_flags`,
`fd_prestat_dir_name`, `fd_prestat_get`, `fd_read`, `fd_write`, `poll_oneoff`, `proc_exit`, `random_get`
and `sched_yield`. The platform answers the clock and random bytes, sends standard error to the log,
and answers the rest as an empty environment with no files. A module importing anything else is refused as
now. Rust's modules import none of them, so nothing about them changes.
