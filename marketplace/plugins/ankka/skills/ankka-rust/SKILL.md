---
name: ankka-rust
description: Write, run, test or deploy an ankka service in Rust, hosted as a process beside the ankka sidecar (the default) or built to a WebAssembly module the runtime loads when one is asked for — components as unit structs implementing kind traits (associated types and constants, handler tables with wire names), serde-derived types in the shared encoding, ReadOnlyEffect for queries, which handlers are async, what only a process can do (streaming routes, sockets, approvals, watches), the crate's testkits, and the descriptor of each hosting. Use when the task involves Rust, cargo, crates.io, WebAssembly, wasm32, or the ankka crate.
---

# ankka in Rust

**Write a process unless a module is asked for.** A Rust service is hosted as a process, a program the ankka
runtime runs beside, and that is what `ankka init --language rust` starts. It can be built to a WebAssembly
module the runtime loads instead (`--hosting wasm`), which does less: no sockets, no streaming routes or
replies, no notifications, view streams or watches, no approvals or MCP servers in an agent, one call at a
time, no object over 4,000,000 bytes, and no network, files or threads of its own
(`references/concepts/hosting.md`). Either way the runtime owns everything durable and distributed (sharding,
the journal, projections, timers, the workflow engine, the agent loop and the model's key, HTTP binding and
ACLs, cluster membership) and your code owns the decisions, in the same components. Every component guide in
the other ankka skills applies; this skill holds what differs.

## Rules

1. **Every component is a unit struct implementing its kind's trait.** `pub struct ShoppingCart;` then
   `impl EventSourcedEntity for ShoppingCart { type State = Cart; type Event = CartEvent; const
   COMPONENT_ID: &'static str = "shopping-cart"; fn empty_state(id: &str) -> Cart; fn apply(state, &event)
   -> Cart; fn handlers() -> Handlers<Self> }`. The traits are `EventSourcedEntity`, `KeyValueEntity`,
   `Workflow` (with `steps()`), `View`, `Consumer`, `TimedAction` (with `actions()`), `Agent` (with
   `tools()` and `guardrails()`) and `Endpoint` (with `acl()` and `routes()`). **A handler that may call
   something is an `async fn`**: workflow steps, consumers, graph consumers, keyed view sources, timed
   actions, an agent's request handlers, tools, guardrails, task rules, routes, MCP tools and the erasure
   handler. Entity and workflow commands and queries, `apply` and a view's `on_event` are plain functions.
2. **Handler tables name the wire name first.** `Handlers::new().command("add-item", Self::add_item)
   .query("get-cart", Self::get_cart)`. `query` accepts only a handler returning `ReadOnlyEffect`, so a
   persisting query does not compile. The function's name is yours; the wire name is the platform's.
3. **Register by value, once.** `Service::new("cart").register(ShoppingCart).endpoint(CartApi)` in a
   `build` function. A process's `main` is `ankka::process::run(build)`; a module has
   `ankka::service!(build);` exactly once in the crate. Components are named to the client by value too:
   `ctx.client().invoke(ShoppingCart, id, "add-item", item).await?`. A call that is not awaited is not made.
4. **Types are serde, in the stored spelling.** `#[derive(Serialize, Deserialize)]` with
   `#[serde(rename = "productId")]` for camelCase fields; a sum type is an enum with
   `#[serde(tag = "type")]` (the codec refuses one without it). `STATE_MANIFEST`/`EVENT_MANIFEST`/
   `ROW_MANIFEST` name what the journal stores values under. A top-level `String`, integer or `bool` is
   `text/plain`; `Done` and `()` answer 204 from a route. Use `ankka::Instant` and `ankka::Duration`, not
   `std::time`.
5. **Ask the context, in either hosting.** Call components with `ctx.client()`, read the time with
   `ctx.now()`, random bytes with `ctx.random()` and configuration with `ankka::config("NAME")`. A module has
   nothing else: no `std::net`, `std::fs`, `std::env` or `SystemTime::now`. A process has them all, and a
   library that blocks its thread goes through `ankka::blocking(|| ..).await`. Several calls wait together
   with `ankka::join!(a, b)`. A handler that never replies is called with `ctx.client().send(...)`, not
   `invoke`, which waits.
6. **Effects are values.** `effects::persist(e).then_reply_value(Done)`, `.then_reply(|s| r)`,
   `.delete_entity()`, `.expire_after(d)`, `effects::reply(r)`, `effects::error(ErrorCode::Conflict, msg)`
   (`.into()` in a command); key value `effects::update_state(s)`, `delete_state()`; workflow
   `workflow::update_state(s).transition_to("step")`, `step_effects::update_state(s).then_transition_to(..)`,
   `.then_pause_for(d, "step")`, `.then_end()` — and a caller waits for a workflow's end with
   `ctx.client().await_end(Workflow, id, timeout)` or `invoke_then_await_end(...)`, from a step, a route
   or a tool; views `view::update_row`, `delete_row`, `ignore`; consumers
   `consumer::produce`, `done`, `ignore`; agents `agent::system_message(..).user_message(..).tools([..])
   .then_reply()`.
7. **Endpoints declare `acl()` and typed routes.** `Routes::new().get("/{cartId}", Self::get_cart)
   .post("/{cartId}/items", Self::add_item)`; a `post`/`put`/`patch` handler's second argument is the
   decoded body (`()` for none); `.with_acl(Acl::Authenticated)` after a route replaces the endpoint's.
   `HttpProblem::new(404, msg)` for a status; a `CommandError` becomes its code's status with `?`. In a
   process, `.stream(path, async |request, out: &mut TextSink| ..)`, `.sse(..)` with an `EventSink` and
   `.socket(path, async |request, socket: Socket| ..)`.
8. **What only a process has does not compile in a module.** `client.invoke_stream(..)` read token by token
   with `AgentHandlers::new().streaming(..)`, `query_stream`, `watch` over a `query(..).watched()`,
   `.instance(id).notifications()`, `Tools::new().tool_requiring_approval(..)` with `client.decide(..)`,
   `mcp_servers()`, `Bucket::put_stream` and `get_stream`. A project that builds both keeps them behind
   `#[cfg(feature = "process")]`. A module has shapes instead: a stateful-kind component is stateless by default (handed its state every call);
   `const SHAPE: Shape = Shape::Stateful` or `register_as(C, Shape::Stateful)` hands it once per loaded
   instance. The runtime holds the state either way, so a panic loses nothing.
9. **A panic is a fault.** In a process it fails its request with the panic's words and nothing else, so
   never set `panic = "abort"`. In a module it traps, and `service!` logs the message first. A workflow step that panics is retried and failed over as its recovery says; a consumer that
   panics has its message redelivered. A refusal is an effect, not a panic.
10. **Test the components, then the whole service.** `EventSourcedTestKit::<C>::new(id).command(name, input)`
    answers a `CommandOutcome` (`events`, `reply::<R>()`, `error()`); `KeyValueEntityTestKit`,
    `WorkflowTestKit`, `ViewTestKit`, `ConsumerTestKit`, `TimedActionTestKit`, `AgentTestKit` with a
    `ScriptedModel`, `EndpointTestKit::with_service(build())`. The kits run async
    handlers themselves; a test that awaits a call of its own uses `ankka::testkit::block_on`.
    `AnkkaTestKit::start(Process::of(build))` (feature `testkit`, Docker) serves the service in the test
    beside the real sidecar, and `AnkkaTestKit::start(Module::build()?)` has the runtime load the module; keep
    those tests behind a feature so plain `cargo test` needs no Docker.
11. **Several messages are one effect, and a graph is published by a graph consumer.** A consumer returns
    `consumer::produce_all([consumer::message(x).key("k"), …])` to publish several messages for one change,
    each under its own record key if it names one; `ConsumerEffect` has a `ProduceAll` variant a `match`
    must cover. To publish entities as a graph, implement `GraphConsumer` (`Message`, `COMPONENT_ID`,
    `TOPIC`, `source()`) and return
    `graph::publish([graph::node(id).label("Cart").property("cartId", id), graph::edge(id, "TYPE", from, to), …])`.
    Each element is its whole state; the crate writes the delta's JSON, its `node:<id>`/`edge:<id>` key and
    its version (`ctx.sequence()`, or `.at(version)` when stated). The builders cannot fail; an element is
    checked when the result is dispatched, and a fault is a panic naming it. Tombstones come from
    `on_deleted`. Test with `GraphConsumerTestKit::<G>::new()`.
12. **The descriptor says the hosting the image was built for.** A process: `"hosting": "process"` and
    `"protocol"`, and an image with one static executable, built as the template's `Dockerfile` does. A
    module: `"hosting": "wasm"` and `"protocol"`; the
    image holds only the module and a command copying it to `/ankka/module/service.wasm`; the platform
    runs it as an init container and its own runtime as the one container. `"http": false` is refused.
13. **A replicated entity** sets `const REPLICATED: bool = true`; its effects are
    `effects::hand_over_to(name)`, `replicate_to(name)` and `stop_replicating_to(name)`, or the same on a
    `Persist` after `persist`. A handler reads `ctx.installation()` and `ctx.is_home()`. `apply` is
    unchanged: an entity that wants to know where an event was written overrides the provided
    `apply_at(state, &event, &EventContext)` (`installation()`, `is_local()`, `sequence()`), which calls
    `apply` by default, so no existing module changes. A consumer reads `ctx.written_at()` and
    `ctx.local_origin()`, and `fn mirrored_changes() -> bool { true }` on a `Consumer` or `GraphConsumer`
    makes one that publishes do so at every installation. Test with
    `EventSourcedTestKit::<C>::new(id).in_mode(ReplicationMode::Follower { home, installation })`,
    `kit.replay(events, Some(written_at))` and `outcome.replication`. It needs a runtime speaking 1.19.

## Development loop

A process: `cargo test`, then `docker compose up -d && cargo run`. A module: in `Cargo.toml`
`ankka = { version = "..", default-features = false, features = ["module"] }` and
`crate-type = ["cdylib", "rlib"]`, `rustup target add wasm32-unknown-unknown`, then `cargo module && docker
compose up -d runtime` in a template project. In the crate's
own checkout, `sdks/rust`: `cargo test --workspace`, `cargo test -p shopping-cart --features slow`,
`./conformance.sh`. See `references/get-started/first-service-rust.md` for the first service and
`references/reference/rust-sdk.md` for every trait, builder and kit.

## Mistakes to check for

- `[build] target = "wasm32-unknown-unknown"` in a project's `.cargo/config.toml`: `cargo test` then
  builds for wasm32 and cannot run. Use an alias for the module build.
- An enum stored without `#[serde(tag = "type")]`, or a field in snake_case the journal spells camelCase.
- `invoke` on a handler that never replies: it waits for the timeout. Use `send`.
- `ankka::service!` twice, or a component used but not registered.
- A module chosen for a service that needs a socket, a stream, an approval or a library that opens
  connections: host it as a process.
- A module's `Cargo.toml` that leaves the crate's default features on: it does not build for wasm32.
- `let _ = client.invoke(..)` with no `.await`: nothing is called.
- A blocking library called straight from an async handler: it holds every handler on that thread.
- Reading `std::env::var` for configuration: a module has no environment; use `ankka::config`.
- A graph delta built by hand: JSON, a `node:`/`edge:` key or a version written in the handler. Return
  elements from a graph consumer's builder; it writes all three.
- A record key set on a delta, or a delta published through an ordinary consumer's `produce`.
- A graph consumer that publishes an element another entity owns (a cart publishing the `product` node).
  Publish the edge; the owning entity publishes the node.
- An element built from a thin event, carrying only what changed. An element is its whole state: build it
  from an event that carries it, or read the entity through the client.
- A graph consumer over a topic with no version stated on its elements: a topic has no sequence number.
- Expecting ankka to create the delta topic or make it compacted. Declare it in the ankka-flow pipeline
  that reads it, and deploy that pipeline first.

## Reference files

Open the one a task needs; each is one topic and stands alone.

### Get started

- `references/get-started/first-service-rust.md` — Write a Rust service with an event sourced entity and an HTTP endpoint, run it as a process beside the ankka sidecar, test it with and without the sidecar, and watch it in the local console.

### Concepts

- `references/concepts/hosting.md` — The three ways ankka runs a service's code — in the runtime's own JVM, as a process beside it, or as a WebAssembly module inside it — which languages have which, what each cannot do, and how to choose between a process and a module.
- `references/concepts/polyglot.md` — How a service in Java, Kotlin, Python, TypeScript, Go or Rust works with the ankka runtime — in its JVM, as a process beside a sidecar, or as a WebAssembly module — with the runtime owning everything durable.

### Build

- `references/build/object-storage.md` — Keep photos, documents and exports in a service's buckets — put, get, list, stat and delete by name, sign a URL a browser uploads or downloads with, give a public address, and run the same code with no object store.
- `references/build/graph.md` — Publish a service's entities as nodes and edges with a graph consumer, which writes versioned graph deltas to a topic for a graph database to follow, with no key, version or JSON written by hand.
- `references/build/serialization.md` — How ankka encodes state, events, arguments and messages as JSON under a named manifest, what the JSON looks like in every language, and how to change a stored type without breaking a journal.
- `references/build/testing.md` — Test ankka components at two levels in every language, with unit test kits that run one component and nothing else, integration test kits that run the whole service against a real database, and scripted models.

### Run and deploy

- `references/deploy/images.md` — Package a Scala, Java, Kotlin, Python, TypeScript, Go or Rust ankka service as a container image, tag it, and get it onto a cluster by pushing to a registry or loading it into a local kind node.
- `references/deploy/deploy-a-service.md` — Write a service descriptor, apply it with the ankka CLI, and follow the service from UpdateInProgress to Ready, including environment variables, secrets, version declarations and Python services.

### Reference

- `references/reference/rust-sdk.md` — A map of the Rust crate — installing it, every component kind with its trait, effects and testkit, choosing a process or a module, which handlers are async, and the crate's own commands.
- `references/reference/wasm-abi.md` — How the ankka runtime hosts a service built to a WebAssembly module — the exports a module provides, the imports it may call, the memory convention, the two guest shapes, faults, discovery, the runtime's settings, and versioning.
