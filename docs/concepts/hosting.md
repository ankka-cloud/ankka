---
title: How a service is hosted
description: The three ways ankka runs a service's code — in the runtime's own JVM, as a process beside it, or as a WebAssembly module inside it — which languages have which, what each cannot do, and how to choose between a process and a module.
kind: concept
languages: [java, kotlin, python, typescript, rust, go]
related: [concepts/polyglot.md, reference/service-descriptor.md, reference/limitations.md, reference/rust-sdk.md, reference/wasm-abi.md, reference/sidecar-protocol.md, deploy/images.md]
---

# How a service is hosted

Your code decides what each command does; the ankka runtime keeps the journal, the cluster, the timers,
HTTP and the agent loop. **Hosting** is where your code runs while it does that. A service has one
hosting, and its descriptor's `hosting` says which. A caller cannot tell them apart: the routes, the wire
names and the stored data are the same.

| Hosting | Where your code runs | Containers in an instance |
|---|---|---|
| `embedded` | in the runtime's own JVM | one: your image, with the runtime in it |
| `process` | in a program of its own, beside the runtime, which speaks to it over loopback | two: your image, and the platform's sidecar |
| `wasm` | in the runtime's process, as a WebAssembly module it loads | one: the platform's runtime, with your module loaded |

A user interface has a hosting of its own, `web`: a program that serves HTTP and holds no components. See
[Deploy a user interface](../deploy/web-hosting.md).

## Which languages have which

The first hosting listed is what `ankka init` starts when none is asked for.

<!-- hostings:start -->
| Language | Hostings |
|---|---|
| Scala | `embedded` |
| Java | `embedded` |
| Kotlin | `embedded` |
| Python | `process` |
| TypeScript | `process` |
| Go | `process` |
| Rust | `process`, `wasm` |
<!-- hostings:end -->

Rust is the one language with a module. A module needs a language that compiles to WebAssembly's core
format, and a library that speaks the [module's interface](../reference/wasm-abi.md) in it; the Rust crate
is the only one.

A Rust service is a process unless you ask for a module:

```bash
ankka init shop --language rust                    # a process
ankka init shop --language rust --hosting wasm     # a module
```

The choice is made per service, and the same code builds either way except where it uses what only a
process can do. [Choosing the hosting](../reference/rust-sdk.md#choosing-the-hosting) shows a project
that builds both.

## What a process is, and what it cannot do

A process is an ordinary program in an ordinary container. It may open connections, read files, start
threads, use any library, and be debugged where it runs. The sidecar beside it starts, stops and is
upgraded with the platform, and the two speak a versioned
[protocol](../reference/sidecar-protocol.md) on loopback.

| A process cannot | So |
|---|---|
| answer without a round trip | every command crosses loopback to the program and back; a module's does not |
| run in one container | an instance has the sidecar beside your program, with memory of its own |
| declare a gRPC endpoint | serve HTTP; a Scala, Java or Kotlin service serves gRPC |
| be interrupted by the platform | a handler that overruns is abandoned, and what it was doing runs on |

If the program stops, its container is started again beside a sidecar that kept running, and an entity is
recovered from its journal on the next command.

## What a module is, and what it cannot do

A module is one file of WebAssembly that the runtime loads into its own process and calls as functions.
It is given its input and answers; anything else it wants it asks the runtime for. A command to it never
leaves the process, and an instance is one container.

| A module cannot | Instead |
|---|---|
| hold a socket | a service hosted as a process declares the socket route |
| stream a route, or answer one before it has finished | answer whole; a route's answer is kept in memory until it ends |
| stream an agent's reply, or read one as it is written | a caller is given the whole reply |
| forward an autonomous agent's notifications | read the task's record, or wait for it |
| read a view as a stream, or watch one | ask a declared query for the rows as they are |
| have a tool wait for a person's approval, or use an MCP server in an agent | host the agent in a process |
| make two calls at once | each call is answered before the next is made |
| keep or read an object over 4,000,000 bytes | give the caller a signed URL |
| open a connection, read a file, or start a thread | call another service, or keep an object, through the runtime |
| be interrupted | a call past its timeout is abandoned and its instance replaced |
| be debugged where it is deployed | its tests run natively, where a debugger reaches them |

Code that declares one of these does not build as a module: the Rust compiler refuses it, naming what is
missing.

## Choosing

Choose a process unless you have a reason not to. It can do everything ankka offers, every Rust library
works in it, and it is how services in every other language outside the JVM run.

Choose a module when a service is many small decisions and nothing else: entities, workflows, views and
request routes that call only other ankka services. It saves the second container. Do not choose it for speed
alone: it also saves the round trip on loopback, but in ankka's own measurement of a small request, read
and written through a route, the two could not be told apart. Measure your own. What it takes away is in the table, and moving back to a process later is a
change of build and descriptor, not of components: the journal, the rows and the wire names are the same.

Changing a deployed service's hosting is a new image and a new `hosting` in its descriptor, applied
together. An image and a descriptor that disagree do not start, and `ankka services get` says which way
the image looks to have been built.
