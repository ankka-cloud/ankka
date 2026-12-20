# Contract: the Rust SDK for two hostings

What a developer writes and can rely on. Signatures show the shape; S1 (research R3) fixes the
exact bounds. Everything not listed is as the crate is today.

## Choosing the hosting

```toml
# a process (the default)
ankka = "X.Y.Z"

# a module
ankka = { version = "X.Y.Z", default-features = false, features = ["module"] }
```

| Build | Outcome |
|---|---|
| native, default | a process; `ankka::process::run(build)` in `main` |
| native, `module` | the library and the component test kit |
| `wasm32-unknown-unknown`, `module` | a module; `ankka::service!(build)` at the crate root |
| `wasm32-unknown-unknown`, anything else | one error: the `Cargo.toml` line above, and the page that lists the handlers to mark `async` |

A project built both ways declares `module` and `process` features of its own that turn on the
crate's, and keeps what only a process can do behind `#[cfg(feature = "process")]`.

## Handlers

Unchanged, synchronous: entity `command`, `query`, `apply`, `apply_at`; key value `command`,
`query`; workflow `command`, `query`; `View::on_event`, `on_deleted`.

Asynchronous, the same form in both hostings:

```rust
// a workflow step
async fn reserve(state: &Order, input: Reserve, ctx: &Context) -> StepEffect<Order> {
    let stock = ctx.services().service("stock").post("/reserve", &input).await;
    …
}
Steps::new().step("reserve", reserve)

// a consumer
impl Consumer for Notifier {
    async fn on_message(message: OrderPlaced, ctx: &Context) -> ConsumerEffect { … }
}

// a route
Routes::new().get("/{id}", async |request: &Request| -> Result<Cart, HttpProblem> {
    request.client().invoke(Cart, id, "get-cart", ()).await.map_err(HttpProblem::from)
})
```

Likewise graph consumers, keyed view source handlers, timed actions, an agent's request handlers, tools, guardrails, task rules, MCP tools and
the erasure handler. No handler needs to be `Send`.

Every method that performs a call is `async`: on `Client` (invoke, send, query, ask, schedule,
cancel, await_end, lifecycle, replication and their `_by_name` forms), `ServiceClient`, `Bucket`,
`Secrets`, `ClientKeys`, `Erasures`, `ViewRows` and the autonomous client. `config`, `Context::now`
and `Context::random` are plain.

Guarantees:

- A synchronous handler cannot call out: nothing it can reach is awaitable there. A query still
  cannot persist.
- In a module an `async` handler runs to its end inside the export that called it. A future that
  waits on anything but the platform traps, saying so.
- In a process a handler that is waiting holds no thread. Work that blocks a thread goes through
  `ankka::blocking(|| …).await`; the closure sees no context.
- `ankka::join!(a, b)` awaits calls together: in flight at once in a process, one after another in
  a module.
- A panic in a handler of a process fails that request with the panic's text and nothing else.

## Only in a process

Present only when built natively with `process`; code naming them does not build as a module.

| Capability | Surface |
|---|---|
| a route that streams | `Routes::stream(path, async |request, out: &mut TextSink|)`, `Routes::sse(path, async |request, out: &mut EventSink|)` |
| a socket route | `Routes::socket(path, async |request, socket: Socket|)`; `socket.next().await`, `socket.send(frame).await`; the route closes when the handler returns |
| an agent's reply as it is produced | `Client::invoke_stream(…) -> impl Stream<Item = Result<Token, CommandError>>` (a module's keeps returning every token at once) |
| an agent instance's notifications | `client.autonomous(Agent).instance(id).notifications() -> impl Stream` |
| a view as a stream, and a watch | `Client::query_stream`, `Client::watch`, each `-> impl Stream<Item = Result<RowChange<R>, …>>` |
| a tool that waits for a person | `Tools::tool_requiring_approval(…)`; `Client::decide(…)` |
| objects of any size | `Bucket::put_stream`, `Bucket::get_stream`; `put` and `get` have no 4,000,000 byte bound |

## Running a process

```rust
fn main() { ankka::process::run(my_service::build) }
```

- Listens on `127.0.0.1:$ANKKA_PROCESS_PORT` (9010). `ankka::process::run_on("0.0.0.0", build)` listens on
  every interface, for a sidecar in a container on a Linux machine; any address but that and loopback is
  refused, and the process exits non-zero.
- Calls the sidecar at `$ANKKA_SIDECAR_ADDRESS`.
- `build()` is called once on each of `$ANKKA_PROCESS_WORKERS` threads (default: the available
  parallelism). Problems `Service::build` reports are logged together and the process exits
  non-zero before it listens.
- Discovery states `sdk = "ankka-rust"`, the crate's version and protocol 1.24, and refuses a
  sidecar too old for what the service declares, naming the oldest version needed.
- Calls to the sidecar wait across its restart. SIGTERM lets conversations end for 25 seconds.
- Configuration is the process's environment; the platform's own settings and the secret key are
  not in it.

## Test kits

- **Component kits** (`EventSourcedTestKit`, `WorkflowTestKit`, `EndpointTestKit`, …): unchanged
  in what they show; they run `async` handlers themselves, need no async runtime and no hosting,
  and are the same under `module` and `process`.
- **Integration kit** (feature `testkit`):
  - `AnkkaTestKit::start(Process::of(build))` serves the process in the test's own process,
    starts the sidecar image and a throwaway Postgres, and is ready before it returns.
  - `AnkkaTestKit::start(Module::build()?)` as today; `Module::build` builds with the module
    profile and features.
  - `restart()` starts a new sidecar (or runtime) on the same database, for either.
  - Image: `$ANKKA_SIDECAR_IMAGE`, else `ankka-sidecar:latest` for version 0.0.0, else
    `ghcr.io/ankka-cloud/ankka-sidecar:<version>`.

## What a module author changes when taking this release

1. In `Cargo.toml`: `default-features = false, features = ["module"]`.
2. Mark `async`, and `.await` the calls in, every workflow step, consumer handler, keyed view source
   handler, timed action, agent request handler, tool, guardrail, task rule, route, MCP tool and erasure handler.
3. If the project sets `panic = "abort"` on `[profile.release]`, nothing; the template's alias
   `cargo module` now names the profile and features itself.

The module then imports what it imported and depends on what it depended on.
