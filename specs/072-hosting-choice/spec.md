# Feature Specification: Hosting is a choice

**Feature Branch**: `072-hosting-choice`

**Created**: 2026-12-19

**Status**: Draft

**Input**: User description: "We support Rust through WebAssembly only. Support Rust running natively
in a container beside the sidecar; and, more broadly, a supported language can be built and run as a
native container, and if that language can be compiled to WebAssembly it can be built and deployed as
a module as well, so it becomes a choice the user makes, constrained by what a module cannot do."

## Context

ankka hosts a service written outside the JVM in one of two ways. A **process** is the developer's
program in a container of its own, beside the platform's own program, and the two speak the protocol
over the pod's loopback. A **module** is a WebAssembly build of the service that the platform's own
program loads into itself and speaks the same messages to across the module's memory. Features 009,
013 and 059 built the first and shipped Python, TypeScript and Go on it; features 016 and 030 built
the second and shipped Rust on it.

Until now the language decided the hosting. Nothing in the platform requires that: the descriptor
names a hosting, the conformance suite takes a process or a module as its target, and the platform's
own program never learns what language is on the other end. The coupling is in the SDKs, the
templates, the documentation and the living features, where "Rust" has come to mean "a module" and
"a process" to mean "Python, TypeScript or Go". A Rust developer who needs a socket, a streamed
reply, a network connection of their own or a debugger on the running service has no way to have
one, and the reason given is the language when the cause is the hosting.

This feature states the rule and builds its first new case:

- **Every language outside the JVM can be hosted as a process.** A language that can be built to a
  module can be hosted as a module as well. The developer chooses, per service, and the choice is
  bounded by what each hosting cannot do.
- **Rust becomes the first language with both.** The same SDK, the same component traits, the same
  codec and the same component test kit build a service either way. A Rust service is a process
  unless the developer asks for a module, in the template and in the SDK itself. Handlers that may
  call or wait become asynchronous, for both hostings at once, so one source still builds either.
  This is a breaking release of the SDK for those who build modules with it today: they state that
  they build a module, and mark those handlers asynchronous.
- **Go and TypeScript modules are researched, not built.** What is known is recorded honestly
  (Assumptions), the plan re-examines it with current toolchains, and each becomes a feature of its
  own if the evidence supports it. The design must leave them room: a second module language is to
  be an SDK's work, not a change to how modules are loaded.

The audience for the Rust process is the Rust developer who chose the language for its ecosystem
and its control: they expect any crate to work, their own threads and connections, a panic that
says what it said, and one small static executable in a near-empty image. The audience for the
module stays who it was: a developer who wants the service's whole outward face to be the
platform's, one container, and code that can reach nothing but the platform.

## Clarifications

### Session 2026-12-19

- Q: How far does this feature go on modules for Go and TypeScript? → A: Research and leave room;
  neither is built here.
- Q: What does `ankka init --language rust` start when no hosting is named? → A: A process.
- Q: How is a Rust process named beside a Rust module in the living features? → A: The module's row
  becomes "Rust WASM"; the process's row is "Rust".
- Q: What are a Rust process's handlers? → A: Asynchronous.
- Q: How do asynchronous handlers relate to a module's? → A: One API for both hostings. A handler
  that may call or wait (a workflow step, a consumer, a timed action, an agent's request handler, a
  tool, a guardrail, a task rule, a route) is asynchronous in a process and in a module alike, and a module runs it to its
  end where it is called. A handler that only returns an effect stays as it is.
- Q: Are the things only a process can do all built for Rust in this feature? → A: All of them.
- Q: What does the Rust SDK build when a project asks for nothing? → A: A process. A project that
  builds a module says so; an existing module project changes when it takes the new SDK.
- Q: What happens when an image built for one hosting is described as the other? → A: The service's
  report says so. The operator recognises both cases.
- Q: How does the operator learn that a module's image was described as a process, without an
  upgrade of the operator replacing every process-hosted service? (asked during the build) → A: The
  module's image says it: its copy step writes the reason where the platform reads why a container
  ended. An image that does not say it (built before this release, or by hand) is reported by the
  symptom: the process exited at once and left no message. (The words were "never declared its
  components" until the review: a process that declares them and then crashes ends the same way.)
- Q: An agent's request handler may call a component while it plans. Is it asynchronous? (asked
  during the build) → A: Yes, as every handler that may call is.
- Q: How does a Rust process run from its source on Linux, where a sidecar in a container cannot reach
  the machine's loopback? (asked at the review) → A: `process::run_on` takes the address: loopback or
  `0.0.0.0`, nothing else, as the Go, Python and TypeScript SDKs do. `run` listens on loopback.

## User Scenarios & Testing *(mandatory)*

### User Story 1 - A Rust service runs as a process and behaves as every other service does (Priority: P1)

A Rust developer writes entities, views, consumers, workflows, timed actions, agents and endpoints
with the SDK, builds one executable, and runs it beside the platform's own program.
Commands are handled in their code and recorded by the platform; state is recovered through their
code after a restart of either program; a handler that fails loses nothing and the service goes on
serving; secrets, objects, personal data, timers, calls to components and calls to other services
behave as they do for a process in any other language. The conformance suite passes against the
Rust reference service run as a process, from the same source that is built to the reference
module.

**Why this priority**: this is the capability that does not exist. Everything else in the feature
either extends it or describes it.

**Independent Test**: build the Rust reference service as a process and run the conformance suite
against it; start a service with the test kit, restart the platform's own program under it, and
read back what was recorded.

**Acceptance Scenarios**:

In each scenario below the row "Rust" comes to mean a Rust service hosted as a process and is
backed by one; the row that was "Rust" is renamed "Rust WASM" and is backed as before.

- changed `features/agents/model-providers.feature`: an agent naming the model provider openai is answered by it in every language
- changed `features/endpoint-acls/route-acls.feature`: a route that states no ACL answers to its endpoint's, in every language
- changed `features/endpoint-acls/route-acls.feature`: a route's own ACL applies to that route alone, in every language
- changed `features/erasure/languages.feature`: an SDK writes the same personal envelope and reads it back into its own personal type
- changed `features/graph-deltas/store.feature`: the same consumer written in another language fills the store the same way
- changed `features/mcp-endpoints/languages.feature`: a Python, TypeScript or Rust service declares an MCP endpoint and the platform answers the protocol for it
- changed `features/mcp-endpoints/languages.feature`: a service's own code is asked to run a tool with typed arguments and the principal, and never sees the credential
- changed `features/mcp-endpoints/languages.feature`: a service's own code issues, lists and revokes client keys through its client
- changed `features/observability/telemetry-settings.feature`: a service exports whatever language it is written in, with no change to its code
- changed `features/polyglot/agents.feature`: a tool runs in the developer's code with the model's arguments
- changed `features/polyglot/agents.feature`: a guardrail is consulted in the developer's code
- changed `features/polyglot/agents.feature`: a session survives a restart of the developer's code
- changed `features/polyglot/agents.feature`: a tool that fails is told to the model and the loop goes on
- changed `features/polyglot/components.feature`: a key value entity's state is kept and recovered after a restart
- changed `features/polyglot/components.feature`: a view's rows follow its source's events and are removed with its source
- changed `features/polyglot/components.feature`: a consumer is given each event at least once and in the order its entity recorded them
- changed `features/polyglot/components.feature`: a consumer publishes the messages its handler produces
- changed `features/polyglot/components.feature`: a timer set by a handler runs its timed action, and again after a failure
- changed `features/polyglot/components.feature`: a workflow's steps run in the developer's code and each step is recorded
- changed `features/polyglot/components.feature`: a step that fails is retried and then failed over as the workflow declared
- changed `features/polyglot/components.feature`: a command to a workflow during a step is answered from the state before the step
- changed `features/polyglot/components.feature`: a call through the SDK's client reaches its component wherever it runs
- changed `features/polyglot/components.feature`: a call made by a handler is nested under that handler in the trace
- changed `features/polyglot/entities.feature`: a command runs its handler in the developer's code and records the events it names
- changed `features/polyglot/entities.feature`: a refused command records nothing and its caller is told the refusal
- changed `features/polyglot/entities.feature`: a handler that fails records nothing and the service goes on serving
- changed `features/polyglot/entities.feature`: a restarted entity is recovered through the developer's code before its next command
- changed `features/polyglot/entities.feature`: a snapshot is the developer's code's own, and recovery reads only the events after it
- changed `features/polyglot/entities.feature`: a service written in one language recovers what a service written in another recorded
- changed `features/polyglot/standing.feature`: a handler reads a running workflow's standing in every language
- changed `features/polyglot/standing.feature`: a handler reads a failed workflow's standing with the reason and the retries in every language
- changed `features/polyglot/standing.feature`: a handler reads the standing the platform records for a workflow in every language
- changed `features/polyglot/standing.feature`: the test kit reads a workflow's standing from the running service
- changed `features/polyglot/starting.feature`: a service whose code declares what the platform cannot host does not start
- changed `features/polyglot/starting.feature`: a service whose code declares several problems is told every one at once
- changed `features/polyglot/starting.feature`: a service whose code speaks a protocol version the platform does not is refused, naming both
- changed `features/polyglot/testing.feature`: the test kit is ready before the test begins
- changed `features/polyglot/testing.feature`: the test kit restarts the platform's own program on the same database
- changed `features/replication/languages.feature`: an entity in every language is told where a change was written and whether it is at the home
- changed `features/replication/status.feature`: a handler reads the home, the replication set and the position of a copy in every language
- changed `features/replication/status.feature`: a handler reading how a copy of an entity that is not replicated stands is refused in every language
- changed `features/replication/status.feature`: the test kit reads how a copy stands from the running service
- changed `features/secrets/languages.feature`: a service secret is kept and read in every language
- changed `features/secrets/languages.feature`: the database holds a service secret only encrypted in every language
- changed `features/secrets/languages.feature`: a service secret that was never kept is read as none in every language
- changed `features/secrets/languages.feature`: keeping a service secret again replaces its value in every language
- changed `features/secrets/read-record.feature`: a read through a process is recorded without a component
- changed `features/secrets/secret-manager.feature`: a service in every language passes every behaviour of the secret store on the Secret Manager backend
- changed `features/service-identity/languages.feature`: an authenticated route admits a verified token in every language
- changed `features/service-identity/languages.feature`: an authenticated route challenges a token that does not verify in every language
- changed `features/service-identity/languages.feature`: a claim reaches the handler by name in every language
- changed `features/service-identity/languages.feature`: a service with an authenticated route and no issuer listed does not start
- changed `features/storage-client/languages.feature`: an object is kept and read through the storage client in every language
- changed `features/storage-client/languages.feature`: the storage client lists, tells what an object is and deletes in every language
- changed `features/storage-client/languages.feature`: every SDK refuses the same object names for the same reasons
- changed `features/storage-client/languages.feature`: the storage client in every language keeps its objects in a directory on a developer's machine
- changed `features/timers/languages.feature`: a recurring timer fires once for each period in every language
- changed `features/timers/languages.feature`: a recurring timer set again keeps its next due time in every language
- changed `features/timers/languages.feature`: a cancelled recurring timer does not fire again in every language
- changed `features/timers/languages.feature`: a handler is told the due time of the timer that ran it in every language
- changed `features/topics/start-position.feature`: a consumer reading a topic must declare its start position
- changed `features/topics/start-position.feature`: a start position is honoured in every language a service is written in
- changed `features/topology/languages.feature`: a service declares the same connections in every language
- changed `features/topology/languages.feature`: a call is attributed to its caller in every language
- changed `features/views/languages.feature`: a recursive query answers with the same rows in every language
- changed `features/views/languages.feature`: a service whose view declares a statement that reads another table does not start in every language
- changed `features/views/languages.feature`: a view of several sources reads every one of them in every language
- changed `features/views/languages.feature`: a view finds the rows an event is about by asking a query of its own in every language
- changed `features/views/languages.feature`: the topology shows a view connected to each of its sources in every language
- changed `features/workflow-sources/languages.feature`: a view reads a workflow in every language
- changed `features/workflow-sources/languages.feature`: a consumer is handed a failed workflow's standing in every language
- changed `features/workflow-sources/languages.feature`: the topology shows a view connected to the workflow it reads in every language
- changed `features/endpoint-acls/stating-an-acl.feature`: an endpoint that states no ACL is refused at registration
- changed `features/endpoint-acls/stating-an-acl.feature`: an endpoint that states it allows all serves everyone
- changed `features/polyglot/components.feature`: a timer due while the process is not running runs once it is
- changed `features/polyglot/starting.feature`: a service is not ready until its process has declared its components
- changed `features/service-calls/calling.feature`: a service in every language is admitted by name by a route that admits only it
- changed `features/service-calls/calling.feature`: a refusal by the service called reaches the calling handler as that refusal
- changed `features/service-calls/calling.feature`: a call to a service that cannot be found fails, naming the service, and is not sent
- changed `features/service-calls/calling.feature`: a call is not sent to a workload that is not the service asked for
- changed `features/service-calls/calling.feature`: on a developer's machine a service in every language calls another service running there
- changed `features/service-calls/sdks.feature`: the conformance suite's call to another service passes for every SDK
- changed `features/service-calls/sdks.feature`: an SDK's type checks accept a call to another service
- changed `features/zero-trust/callers.feature`: a service in any language is told the same calling workload
*Superseded:* one service's code built as a process and as a module answers a caller the same, by the platform hosting no module: a service outside the JVM is a process
- added `features/polyglot/hosting.feature`: a Rust process whose handler fails says what the failure said
*Superseded:* a handler that waits is written once and runs in a process and in a module, by the platform hosting no module: a service outside the JVM is a process

---

### User Story 2 - A Rust process does what a module cannot (Priority: P2)

The developer declares a socket route and holds a conversation over it; streams a route's reply and
an agent's reply as the model produces it; watches an agent instance's notifications; reads a view
as a stream and watches it for rows that come to match; declares a tool that waits for a person's
decision; waits for a workflow from any handler; keeps and reads an object of any size without it
passing through the platform's own program; and opens whatever connections their own code needs.
Built as a module, the same service cannot declare these, and is told so before it is deployed.

**Why this priority**: these are the reasons a Rust developer asks for a process. Without them the
process is a second way to do what the module already does.

**Independent Test**: the conformance cases a module is excused from run and pass against the Rust
reference as a process; a service that declares a socket route does not build as a module.

**Acceptance Scenarios**:

- changed `features/polyglot/agents.feature`: an agent's reply reaches its caller as a stream while the model produces it
- changed `features/agents/languages.feature`: a tool that requires approval waits for a decision in every language
- changed `features/agents/languages.feature`: an approved tool call runs once after a restart in every language
- changed `features/agents/languages.feature`: an autonomous agent's wait for a decision uses none of the task's budget in every language
- changed `features/agents/languages.feature`: a tool's call to another service is admitted in every language
- changed `features/agents/languages.feature`: an MCP server's tools are offered to the model in every language
- changed `features/agents/languages.feature`: a result guardrail keeps an MCP server's result from the model in every language
- changed `features/autonomous-agents/languages.feature`: an endpoint of a process watches an agent instance's notifications
- changed `features/awaiting-workflows/languages.feature`: a handler sends a command and is answered with the state in every language
- changed `features/awaiting-workflows/languages.feature`: a handler that waits for a workflow that fails is answered with the failure in every language
- changed `features/sockets/languages.feature`: frames cross a socket both ways in every language
- changed `features/sockets/languages.feature`: the handler of an authenticated socket route is told the principal in every language
- changed `features/sockets/languages.feature`: a request to open a socket with no token is challenged in every language
- changed `features/sockets/languages.feature`: a socket is closed when its handler finishes in every language
- changed `features/sockets/languages.feature`: a service does not declare a socket route to a platform older than socket routes
- changed `features/storage-client/languages.feature`: no object passes through the platform's own program
- changed `features/view-streams/languages.feature`: every row is given as a stream in every language that can read one
- changed `features/view-streams/languages.feature`: a watcher is given the rows now and then a row that comes to match in every language that can read one
*Superseded:* code that declares what only a process can do does not build as a module, by the platform hosting no module: a service outside the JVM is a process

---

### User Story 3 - The developer chooses the hosting when they start, build and deploy (Priority: P3)

A developer starts a Rust service from the template and gets a process: a project that builds one
executable, an image that holds it and nothing else, a descriptor that says the service is hosted
as a process, and tests that run it beside the platform's own program. Asking for a module instead
gives today's project. A language with one hosting refuses the other and says which it has. The
deployed process is scaled, restarted, paused, exposed and traced as any other. A developer who
already ships a Rust module says that the project builds a module and marks the handlers that call
or wait asynchronous; the module then asks the platform for exactly what it asked before. An image
built for one hosting and described as the other is named in the report of its service.

**Why this priority**: the choice has to be reachable without reading the SDK's source, what it
costs existing module authors must be small and stated, and a wrong choice must say what it is.

**Independent Test**: `ankka init` a Rust service with no hosting named and with a module asked
for, and run each project's own tests; build the image of the first and run it in a cluster; build
an existing module against the new SDK, once it says it builds a module, and compare what it asks
of the platform; deploy each kind of image described as the other and read the service's report.

**Acceptance Scenarios**:

- changed `features/polyglot/conformance.feature`: the conformance suite passes against the reference service in every language
- changed `features/polyglot/conformance.feature`: an SDK's MCP endpoint answers as the Scala reference does
- changed `features/polyglot/conformance.feature`: a behaviour broken in an SDK is named and no other
- changed `features/polyglot/deploying.feature`: a deployed service says which SDK its code was built with
- changed `features/polyglot/deploying.feature`: a deployed service runs the platform's own program at the installation's version
- changed `features/polyglot/deploying.feature`: a service written in another language scales into one cluster without replacing an instance
- changed `features/polyglot/deploying.feature`: a service written in another language is restarted one instance at a time and refuses no request
- changed `features/polyglot/deploying.feature`: a service written in another language is exposed, paused and resumed like any other service
- changed `features/polyglot/deploying.feature`: the trace of a deployed service attributes each handler's time to the component that did the work
- changed `features/polyglot/documentation.feature`: the first service in a language needs no JVM
- changed `features/polyglot/template.feature`: a service started from the template passes its tests with none left out
- changed `features/polyglot/template.feature`: a service started from the template runs beside the platform's own program of the template's version
- changed `features/topics/groups.feature`: a project made from a template states its service's name
- changed `features/polyglot/deploying.feature`: a service hosted as a process runs beside the platform's own program and is ready only when both are
- changed `features/polyglot/deploying.feature`: a process that stops is started again while its instance stays in the cluster
- changed `features/polyglot/documentation.feature`: the documentation of a language states every kind of component with a tested sample
- changed `features/secrets/secret-key.feature`: the process of a deployed service is not given the secret key
- added `features/polyglot/template.feature`: a service started in Rust with no hosting named is hosted as a process
*Superseded:* a service started in Rust as a module is hosted as a module, by the platform hosting no module: a service outside the JVM is a process
- added `features/polyglot/template.feature`: starting a service with a hosting its language does not have is refused, naming the hostings it has
- removed `features/wasm/installing.feature`: the Rust SDK added from the package registry builds a module
- added `features/polyglot/hosting.feature`: the Rust SDK added from the package registry builds a process
*Superseded:* the Rust SDK builds a module when a module is asked for, by the platform hosting no module: a service outside the JVM is a process
*Superseded:* a module built with the SDK asks the platform for nothing a process needs, by the platform hosting no module: a service outside the JVM is a process
- added `features/polyglot/hosting.feature`: a Rust process's image holds its one executable and no language runtime
*Superseded:* an image built for one hosting and described as the other is named in the report of its service, by the platform hosting no module: a service outside the JVM is a process

---

### User Story 4 - What each hosting cannot do is said once, by hosting (Priority: P4)

A developer choosing between a process and a module finds one place in the documentation that says
what each is, what each cannot do, and which languages have which. The page for each SDK says how a
service in that language is hosted, and the Rust page shows both. The list of what is not
implemented names a hosting where the hosting is the cause and a language only where the language
is. A coding agent holding the platform's skills is told the same, and asked for a Rust service
writes a process unless a module is asked for. The living features say "module" where they meant
one.

**Why this priority**: the feature's rule is only true if the documentation states it; today every
page that says "Rust" to mean "module" would become wrong.

**Independent Test**: build the documentation and the skills; read the hosting page, the Rust SDK
page and the limitations; the documentation's own checks fail when a limit that belongs to modules
is stated of Rust.

**Acceptance Scenarios**:

*Superseded:* a module that asks for a variable of its bucket is told its value, by the platform hosting no module: a service outside the JVM is a process
*Superseded:* a runtime from before the read refuses a module that reads a workflow's standing, by the platform hosting no module: a service outside the JVM is a process
*Superseded:* a runtime from before the read refuses a module that reads how a copy stands, by the platform hosting no module: a service outside the JVM is a process
*Superseded:* a module that asks for a platform setting is told that it is not set, by the platform hosting no module: a service outside the JVM is a process
*Superseded:* a module is not shown the secret key, by the platform hosting no module: a service outside the JVM is a process
*Superseded:* a module is not shown its issuer settings, by the platform hosting no module: a service outside the JVM is a process
*Superseded:* a module that declares a socket route does not start, by the platform hosting no module: a service outside the JVM is a process
- added `features/documentation/hosting.feature`: the documentation says what a process cannot do, in one place
- added `features/documentation/hosting.feature`: the documentation says which hostings each language has
- added `features/documentation/hosting.feature`: the documentation of the Rust SDK shows a service hosted as a process
- added `features/documentation/hosting.feature`: the documentation's limitations name a hosting where the hosting is the cause
- added `features/documentation/hosting.feature`: a coding agent asked for a Rust service writes a process

---

### User Story 5 - A second module language is an SDK's work, and what is known about each is written down (Priority: P5)

Someone deciding whether to build a module for Go, TypeScript or Python finds, in this feature's
research, what was measured and when, what each language's route to a module needs of the platform's
own program, and what would have to change in how modules are loaded, if anything. The published
documentation says plainly that Rust is the one language with a module today.

**Why this priority**: it shapes the next features and constrains none of this one's behaviour.

**Independent Test**: the research names, for each of Go, TypeScript and Python, the toolchain
tried, what a module built with it asks of its host, a measurement comparable with feature 016's,
and a recommendation; the documentation's hosting page lists the languages with a module.

**Acceptance Scenarios**:

*Superseded:* the documentation says which languages can be hosted as a module today, by the platform hosting no module: a service outside the JVM is a process

---

### Edge Cases

- **The platform's own program restarts under a running process.** The process's calls wait for it
  to come back rather than fail at once, as feature 042 found necessary for Python and Go.
- **A handler panics.** That request is answered as a failure carrying the panic's words, nothing
  is recorded, and the process goes on serving every other request. A panic that cannot be caught
  (an abort) ends the process, which the platform starts again while the instance stays in the
  cluster.
- **A command and a step of one workflow at once.** A query during a step is answered from the
  state before the step, on the same conversation, without disturbing the step.
- **An image built for one hosting, described as the other.** A process's image described as a
  module never hands a module over, and a module's image described as a process has nothing to
  serve. The operator recognises each and the report of the service says which hosting the image
  looks built for; the service is not ready until a descriptor and an image that agree are applied.
- **A handler in a module that waits.** It is asynchronous as written and runs to its end where it
  is called, since everything a module waits for is answered by the platform at once; it holds its
  instance for as long, as today. A handler in a process that waits holds no thread.
- **A handler that blocks a thread in a process** (a long computation, a blocking library). It
  delays only itself: the SDK says how such work is run so that it does not hold up other handlers.
- **A service built as a module that names a capability only a process has.** It does not build.
  One that reaches the platform anyway (built by other means) is refused at start, as today.
- **A module author who upgrades the SDK.** The project says it builds a module and its handlers
  that call or wait are marked asynchronous; a project that does neither is told what to change by
  the build, not by a deployment. The module then asks the platform for what it asked before and
  pulls in no package only a process needs.
- **A personal value under a key the home installation holds.** A Rust process keeps its own cache
  of keys, by home as well as project, and drops it when the platform says to, as the other process
  SDKs do.
- **A developer's machine.** A Rust process keeps its objects in a directory and is reached at the
  address the platform's own program serves for it, as the other process SDKs are.
- **A language with one hosting asked for the other.** Starting a Python, TypeScript or Go service
  as a module, or a Rust service embedded, is refused naming the hostings the language has.

## Requirements *(mandatory)*

### Functional Requirements

**The rule**

- **FR-001**: The platform's documentation, templates, skills and living features MUST treat the
  hosting of a service as chosen by the developer, per service, from the hostings its language has.
- **FR-002**: Every language outside the JVM MUST have the hosting "process". Rust MUST have both
  "process" and "module". No other language gains a hosting in this feature.
- **FR-003**: This feature MUST NOT change the protocol or the way a module is loaded and called.
  Where the plan finds a change necessary it MUST name it, say why, and gate it as earlier
  protocol changes were gated. The one change to the platform this feature makes is the operator's
  report of an image built for the other hosting (FR-033).

**Rust as a process**

- **FR-004**: The Rust SDK MUST build a service as one executable that serves the protocol to the
  platform's own program beside it, from the same component declarations, effects, codec and
  registration a module is built from. A component written for one hosting MUST need no change to
  be built for the other unless it uses what only a process can do.
- **FR-004a**: A handler that may call or wait (a workflow step, a consumer, a timed action, a
  tool, a guardrail, a task rule, a route, a socket's handler, and a keyed view's handler, which
  reads rows) MUST be asynchronous, as MUST an agent's request handler, in the one
  form, for both hostings; a handler that only returns an effect (a command, a query, a plain
  view's update, an event's application) MUST stay synchronous and can call nothing. In a process a waiting handler MUST hold
  no thread; in a module it MUST run to its end where it is called. The SDK MUST say how work that
  blocks a thread is run in a process.
- **FR-005**: A Rust process MUST support every kind of component and every client capability the
  other process SDKs support: event sourced and key value entities, views and keyed views,
  consumers and graph consumers, workflows, timed actions and timers (recurring included), agents
  and autonomous agents, HTTP and MCP endpoints, client keys, calls to components and to other
  services, waiting for a workflow, reading a workflow's standing and how a copy stands, secrets,
  replication, and erasure with personal data.
- **FR-006**: A Rust process MUST hold the state of each loaded entity and workflow between
  commands, recover it through the developer's code when the platform says to, and answer a command
  to a workflow while one of its steps runs.
- **FR-007**: A handler's panic MUST be answered as that request's failure, carrying the panic's
  words, and MUST NOT stop the process or disturb any other request.
- **FR-008**: A Rust process's calls to the platform's own program MUST wait for it across a
  restart of that program rather than fail while it is away.
- **FR-009**: A Rust process MUST speak to its object store itself, so that no object passes
  through the platform's own program and no bound on an object's size applies; on a developer's
  machine it MUST keep objects in a directory as the other process SDKs do, and it MUST refuse the
  same object names for the same reasons as every other SDK.
- **FR-010**: A Rust process MUST write and read personal values in the same envelope as every
  other SDK, holding the keys it is given only as long as the platform allows, by home as well as
  project, and MUST forget them when the platform says to.
- **FR-011**: A Rust process MUST read its configuration from its environment, and MUST NOT be
  given the platform's own settings or the secret key.
- **FR-012**: A Rust process MUST offer what a process can do and a module cannot: socket routes,
  streamed route replies, an agent's reply as a stream, an agent instance's notifications, a
  view's rows as a stream and a watch on them, a tool that waits for a person's decision, a wait
  for a workflow that holds nothing while it waits, from any handler that may call, and calls made
  at the same time.
- **FR-013**: The Rust SDK MUST refuse, when a service is built as a module, code that declares
  what only a process can do; the developer MUST learn it from the build and not from a deployment.
- **FR-014**: The conformance suite MUST pass against the Rust reference service as a process, as a
  module with state held by the platform, and as a module that holds its own, all three built from
  one source; a behaviour broken in the reference MUST fail the cases that read it and no other,
  for the process as for the module.
- **FR-015**: Every scenario row named "Rust" in the living features MUST be backed by a Rust
  process, and every row named "Rust WASM" by a Rust module, with a table in the SDK's rule file
  that says what backs each, as feature 059 kept for Go.

**Existing modules**

- **FR-016**: The Rust SDK MUST build a process when a project asks for nothing, and a module when
  the project says so. A project that says it builds a module MUST ask the platform for no import
  the same code asked for before this feature, and its dependencies MUST include nothing only a
  process needs.
- **FR-016a**: A project that built a module before this feature and takes the new SDK unchanged
  MUST fail to build, with a message that says to state the hosting and which handlers to mark
  asynchronous; it MUST NOT build something that fails only when deployed. The release MUST be
  marked as breaking and its notes MUST give the change a module project makes.
- **FR-017**: A Rust module MUST go on behaving exactly as it does once built: this feature removes
  no capability from a module and no scenario row that a module backs.

**The choice**

- **FR-018**: `ankka init` for Rust MUST start a service hosted as a process when no hosting is
  named, and a service hosted as a module when a module is asked for. Each project MUST pass its
  own tests with none left out and run on the developer's machine beside the platform's own
  program at the template's version.
- **FR-019**: `ankka init` MUST refuse a hosting the language does not have, naming the hostings it
  has, and write nothing.
- **FR-020**: The image of a Rust process started from the template MUST hold the service's one
  executable and no language runtime, shell or package manager, and MUST run on each architecture
  the platform's own images are built for.
- **FR-021**: The Rust test kit MUST start a service as a process beside the platform's own program
  and a throwaway database, be ready before the test begins, and restart the platform's own program
  on the same database; the component test kit MUST stay one kit that needs neither hosting.
- **FR-022**: A deployed Rust process MUST be scaled, restarted one instance at a time, paused,
  resumed, exposed and traced exactly as a process in any other language, say which SDK and
  version it was built with, and be started again when it stops while its instance stays in the
  cluster.
- **FR-023**: Continuous integration MUST build and test the Rust SDK for both hostings whenever
  either could be affected, and the nightly cluster run MUST include a Rust process beside the Rust
  module.

**Saying it**

- **FR-024**: The documentation MUST have one place that says what a process and a module each are,
  what each cannot do, and which hostings each language has; pages for a language MUST refer to it
  rather than restate it.
- **FR-025**: The Rust SDK's documentation MUST show a service hosted each way, with every sample
  taken from tested code, and MUST say at each capability only a process has that a module does not
  have it.
- **FR-026**: The list of what is not implemented MUST state a limit of modules as a module's and a
  limit of processes as a process's, and name a language only where the language is the cause. No
  entry may say "Rust" where it means "a module".
- **FR-027**: The skills MUST carry the same rule: the Rust skill covers both hostings and says
  which to write when none is asked for (a process); the shared skills' accounts of how Rust
  differs MUST separate what is the language's from what is a module's.
- **FR-028**: The glossary's terms for hosting MUST stand without naming a language as the reason
  for a hosting, and the living features MUST name a Rust module "Rust WASM" and a Rust process
  "Rust" wherever a row names a language.
- **FR-029**: The repository's own guidance for contributors (the rule files that say Rust is the
  module language and Go, Python and TypeScript the process languages) MUST be brought in step.

**Room for other module languages**

- **FR-030**: This feature MUST record, in a research document it keeps beside its plan, for each
  of Go, TypeScript and Python: the routes
  to a module with toolchains current at the time, what a module built by each asks of its host,
  a measurement of handling a command comparable with feature 016's, whether holding state in the
  module changes the answer, and a recommendation to build, to wait or to decline, with reasons.
- **FR-031**: The research MUST say what, if anything, in how modules are loaded would have to
  change for a second module language, so that the change can be weighed on its own.
- **FR-033**: When a service's image was built for a hosting other than the one its descriptor
  names, the report of the service MUST say so, naming the hosting the image looks built for: a
  process's image described as a module, and a module's image described as a process. The service
  MUST become ready once a descriptor and an image that agree are applied.
- **FR-032**: Nothing built in this feature may assume that Rust is the only language with a
  module or that a language has exactly one hosting: where a language and a hosting are named
  together (templates, the conformance suite's targets, the documentation's facets, the features'
  rows) the form MUST admit another pair without being reshaped.

### Key Entities

- **Hosting**: how the platform runs a service's image: embedded, as a process, as a module, or as
  a web program. Named by the descriptor; chosen by the developer from what the language has.
- **Process**: the developer's program in a container of its own beside the platform's own program.
  Holds its own state between commands, has its own environment, network and threads.
- **Module**: a WebAssembly build of a service the platform's own program loads. Reaches nothing
  but the platform; answers every call whole.
- **SDK**: the library for one language. From this feature an SDK may build for more than one
  hosting; the Rust SDK is the first.
- **Reference service**: the service each SDK keeps for the conformance suite. The Rust one is one
  source run three ways.
- **Language and hosting pair**: what a template, a conformance run, a documentation sample and a
  living feature row are for. "Rust" (a process) and "Rust WASM" (a module) are the first two of one
  language.

## Success Criteria *(mandatory)*

### Measurable Outcomes

- **SC-001**: The whole conformance suite passes against the Rust reference service hosted as a
  process, with no case excused that is not excused for the Go reference.
- **SC-002**: The Rust reference service's source is one: no component is written twice for the two
  hostings, and what differs between the builds is only what a module cannot do.
- **SC-003**: A module built from an existing project against the new SDK, once the project says
  it builds a module and marks its waiting handlers, asks the platform for exactly the imports it
  asked for before, and the project's set of dependencies is unchanged. The change to an existing
  module project is those two things and nothing else.
- **SC-004**: A developer with the Rust toolchain and Docker goes from nothing to a command answered
  by an entity of their own Rust process on their machine by following one page, in under fifteen
  minutes, without installing a JVM.
- **SC-005**: Every living feature row that names Rust says which hosting it means, and every one
  of them is backed by a test that fails when the behaviour is broken; none is left unbacked.
- **SC-006**: No page of the published documentation and no skill states a limit of modules as a
  limit of Rust; the documentation's own check fails on one that does.
- **SC-007**: A handler that panics in a Rust process fails one request; the next request to the
  same instance is answered.
- **SC-008**: A deployed Rust process is restarted one instance at a time while requests that only
  read are refused none.
- **SC-010**: A Rust process holding a thousand handlers that are each waiting for another service
  uses no more threads than one holding none.
- **SC-011**: A developer who deploys an image built for the other hosting learns which hosting it
  was built for from the service's report, without reading a container's log.
- **SC-009**: For each of Go, TypeScript and Python the research gives a measured cost of handling
  a command in a module and a recommendation a reader can act on without repeating the work.

## Assumptions

- **The SDK's package stays one**, published once per release under one name. What a process needs
  comes with it unless the project says it builds a module (FR-016).
- **The component test kit runs asynchronous handlers itself**, so a test of one component still
  needs nothing but the SDK.
- **Calls made at the same time are a process's**: a module's calls are answered one after another
  whatever the handler's form.
- **Row names where the SDK itself is the subject stay "Rust"**: the encoding's fixtures, the
  component test kit, a query that cannot record an event, releasing the package, and the skill.
  They hold for the language whatever the hosting and are backed once.
- **A process cannot do what only a module can**: its image is not only the service's code, it is a
  second container, and its code can reach more than the platform. These are said in the
  documentation as the process's side of the comparison, not as defects.
- **What is known about other module languages, recorded so the research starts from it**: feature
  016's spike measured a Go module at 450 µs per KB of state against Rust's 22 µs, 475 µs against
  31 µs for a 1 KB cart with the platform holding state, and 40 µs with the module holding it;
  feature 059 declined a Go module because Go reached the format only through a second compiler
  with a partial standard library; TypeScript does not compile to WebAssembly, so a TypeScript
  module carries a JavaScript engine inside it, and Python likewise an interpreter; the routes
  known for each import a system interface that feature 016 chose not to provide (its R7). None of
  this has been re-measured since.
- **No performance claim is made for a Rust process against a Rust module.** The plan measures
  both on the same reference and the documentation states what was measured.
- **The platform's own program, the control plane and the descriptor need no change** to host a
  Rust process; the plan confirms it and names any exception. The operator changes only to report
  an image built for the other hosting, and recognises it from what the image does when run, not
  from anything new a developer must declare.
- Depends on: the process protocol and conformance suite (009, 013, 059), the module route (016,
  030), the object storage client (055), erasure and the keyring (042), replication (051, 065).
