# Data model: Hosting is a choice

The feature stores nothing new. Its "data" is the set of values the choice is made from, what a
process holds while it runs, and the two reasons the operator adds to a report.

## Language and hosting

| Language | Hostings, default first | Template id per hosting |
|---|---|---|
| Scala | embedded | `scala` |
| Java | embedded | `java` |
| Kotlin | embedded | `kotlin` |
| Python | process | `python` |
| TypeScript | process | `typescript` |
| Go | process | `go` |
| Rust | process, wasm | `rust`, `rust-wasm` |
| web | web | `web` |

- One definition, `Language.hostings` in the CLI; the hosting page's table and
  `HostingDocumentationSuite` are held to it.
- A template's id is the language's id for its default hosting and `<language>-<hosting>` for any
  other. `TemplateSwitch`, `build.sbt`'s template list and the suites key on the id.
- The living features' row for a pair is the language's name for its default hosting and
  `<Language> WASM` for a module: "Rust", "Rust WASM".
- The descriptor is unchanged: `service.hosting` is `embedded`, `process`, `wasm` or `web`.

**Rule**: `ankka init --language L --hosting H` is refused unless `H` is in `L`'s list, naming the
list, and writes nothing.

## The crate's build

| Field | Values | Rule |
|---|---|---|
| target | native, `wasm32-unknown-unknown` | |
| feature `process` | on by default | with wasm32: build refused |
| feature `module` | off by default | wasm32 requires it and requires `process` off |
| feature `testkit` | off | native only, either hosting |

A module project states `ankka = { version = "…", default-features = false, features = ["module"] }`.

## What a process holds

| Thing | Owner | Lifetime | Notes |
|---|---|---|---|
| `Service` | one per worker thread | the process | built by `build()` on that thread; never shared |
| conversation state (an entity's, a key value entity's, a workflow's) | the conversation's task on its worker | the stream | recovered from `Init` and `Event`; gone when the stream ends; `Service.held` is not used |
| a workflow's running step | a second task on the same worker | the step | at most one; a second is a `Failure` |
| the channel to the sidecar | the I/O runtime | the process | lazy; calls wait across a sidecar restart |
| subject keys | process-wide cache | 5 min own, 30 s foreign, at most 10,000 | keyed by project, subject, home; dropped on notice, on a notices stream opening or ending, after discovery |
| notices stream | the I/O runtime | reconnects 200 ms to 5 s | instance name: hostname and six random bytes |
| object store client | process-wide | the process | S3, directory or memory, chosen as Go chooses |

State transitions of a stateful conversation, as the protocol defines them and unchanged here:
`Init` (snapshot, installation, home) → `Event`* → (`Command` → `Reply` | `Failure`)*; for a
workflow also `RunStep` → `StepReply` | `Failure`, concurrently with at most one `Command`.

## Environment a Rust process reads

`ANKKA_PROCESS_PORT` (9010), `ANKKA_SIDECAR_ADDRESS` (`127.0.0.1:9011`), `ANKKA_PROCESS_WORKERS`
(new; default the available parallelism), `ANKKA_STORAGE_BACKEND`, `ANKKA_STORAGE_DIR`,
`ANKKA_HTTP_INTERFACE`, `ANKKA_HTTP_PORT`, the `ANKKA_S3_*` family and `KUBERNETES_SERVICE_HOST`,
all as the Go SDK reads them. `ANKKA_PROCESS_WORKERS` is the developer's variable, set in the
descriptor's environment like any other; it is not a platform setting and the operator needs no
knowledge of it.

## The operator's report

Two reasons join those a pod problem can carry; nothing in the `AnkkaService` schema changes.

| Reason | Seen when | Detail |
|---|---|---|
| `ModuleNotHandedOver` | the init container `<service>-module` has been running more than 60 seconds | "the image is still running and has handed over no module: it looks built as a process" |
| (existing reason, rewritten detail) | the container `<service>-app` ended or is backing off and its termination message is the one a module's image leaves ("holds an ankka module") | "the image tried to hand over a module: it looks built as a module" |

Both leave the lifecycle as it would be (`UpdateInProgress`, then `Failed` at the progress
deadline); they change only what the report says while it waits and why it failed.

## Living feature rows and what backs them

A row is backed when a test that fails without the behaviour is named for it in
`.claude/rules/sdk-rust.md` (rows "Rust") or in `wasm.md` or a suite's own test name (rows
"Rust WASM"). The table's columns are those of `sdk-go.md`: feature file, scenario, row, backed by.
