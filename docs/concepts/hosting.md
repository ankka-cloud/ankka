---
title: How a service is hosted
description: The two ways ankka runs a service's code — in the runtime's own JVM, or as a process beside it — which languages have which, and what a process is and cannot do.
kind: concept
languages: [java, kotlin, python, typescript, rust, go]
related: [concepts/polyglot.md, reference/service-descriptor.md, reference/limitations.md, reference/rust-sdk.md, reference/sidecar-protocol.md, deploy/images.md]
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

A user interface has a hosting of its own, `web`: a program that serves HTTP and holds no components. See
[Deploy a user interface](../deploy/web-hosting.md).

## Which languages have which

The language a service is written in decides its hosting, and `ankka init` writes it into the descriptor.

<!-- hostings:start -->
| Language | Hostings |
|---|---|
| Scala | `embedded` |
| Java | `embedded` |
| Kotlin | `embedded` |
| Python | `process` |
| TypeScript | `process` |
| Go | `process` |
| Rust | `process` |
<!-- hostings:end -->

A service written in Scala, Java or Kotlin is the runtime's own program with your components in it. A
service written in Python, TypeScript, Go or Rust is a process:

```bash
ankka init shop --language rust     # a process
```

## What a process is, and what it cannot do

A process is an ordinary program in an ordinary container. It may open connections, read files, start
threads, use any library, and be debugged where it runs. The sidecar beside it starts, stops and is
upgraded with the platform, and the two speak a versioned
[protocol](../reference/sidecar-protocol.md) on loopback.

| A process cannot | So |
|---|---|
| answer without a round trip | every command crosses loopback to the program and back; an embedded service's does not |
| run in one container | an instance has the sidecar beside your program, with memory of its own |
| declare a gRPC endpoint | serve HTTP; a Scala, Java or Kotlin service serves gRPC |
| be interrupted by the platform | a handler that overruns is abandoned, and what it was doing runs on |

If the program stops, its container is started again beside a sidecar that kept running, and an entity is
recovered from its journal on the next command.
