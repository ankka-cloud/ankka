# Other module languages: what is known

The record FR-030 and FR-031 ask for. Sources were read and the probes run on 2026-12-19; each
claim says which. **Measured** means built and run that day on one Apple silicon machine, single
runs, JDK 25, Chicory 1.7.5's runtime compiler, Node 24.15; **Read** means read in the source named
that day; **Inferred** and **Not verified** mean what they say. The tasks of user story 5 repeat the
measurements through the platform's own module host on JDK 21 and add the ones marked *to measure*.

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
  large part of the cost, not only Go's codec.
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
  are not documented; file descriptor I/O implies WASI preview 1 (Inferred). Statically linked
  modules start at 869 KB. No measurement of its JSON was found; its JSON is native code, so the
  codec may be far better than interpreted JavaScript (Inferred). Promises with no host I/O behind
  them can be run to their end inside one call (Inferred), which is what R5's rule needs.
- **ComponentizeJS** emits a component only, about 8 MB (Read). No JVM runtime runs components.
- **AssemblyScript** is not TypeScript: no closures, no union types, no `async`, and existing
  packages do not compile (Read: assemblyscript.org status). It would be an eighth language.

## Python

- **CPython's WASI build is a command, not a module with exports** (Inferred), and PEP 11 as of
  2026-12-15 lists `wasm32-unknown-wasip3` at tier 2 with preview 1 no longer in the table (Read).
- **componentize-py** emits a component only (Read).
- Size and start cost: no current measurement found (Not verified).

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
| Javy | a platform-owned plugin that speaks `ankka1`, and probably the same WASI list; possibly a host that splits large methods |
| CPython, ComponentizeJS, componentize-py | a component runtime on the JVM, which does not exist yet |

## Recommendations, before the remaining measurements

| Language | Recommendation | Why |
|---|---|---|
| Go | **wait** | the route with no host change is a dialect at 45 times Rust's codec cost; the standard toolchain needs a WASI list and is slower still. Whether a module holding its own state (016 measured 40 µs a command that way) makes either acceptable is *to measure* |
| TypeScript | **wait, spike a plugin** | the only route is an engine the platform would own a plugin for; nothing is measured. Worth one spike because a process already serves TypeScript well |
| Python | **decline for now** | no route without a component runtime or a custom embedding of CPython |

## To measure (user story 5)

1. The table above again, through `WasmHostSuite`'s spike harness on JDK 21, three runs each.
2. Handling a command with the module holding state, for TinyGo and standard Go: 016's 40 µs case.
3. TinyGo 0.45 with a collecting GC; a code-generated codec in place of `encoding/json`.
4. The same modules under Endive 1.3.1, if its coordinates resolve: is the JVM-side gap smaller?
5. CPython's WASI build run as a command: its start cost and one command's work.
6. A Javy module doing one command's work, and its instantiate cost, with and without pre-initialisation,
   and whether it compiles whole or falls back to the interpreter.
