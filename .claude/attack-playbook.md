# Attack playbook

What the `attack-review` skill (`marketplace/plugins/pr-review/skills/attack-review/`) reads before
it reviews a change to this repository: who attacks ankka and starting as what, where in this tree
each of its questions is answered, the questions only ankka needs, and what has been tried.

This repository is public. Nothing here describes a hole that is open: a vulnerability is reported
as `SECURITY.md` says, and gains a row under "What has been tried" when its advisory is published.

## Who attacks, starting as what

`SECURITY.md` asks a reporter what an attacker needs to begin with. A review asks the same, of each
of these in turn:

| Starts as | Holds | The boundary a change must keep |
|---|---|---|
| Nobody | Network access to an exposed hostname | The endpoint's ACL. The gateway in front of it knows no caller: it limits and refuses by client address alone (`docs/reference/limitations.md`) |
| A user of someone's service | A token from that service's own issuer, or a client key | That service's ACL and its handlers; never another service, the control plane, or the platform's own entities |
| A service in the same project | A workload certificate naming `ankka://<project>/<service>` | What the callee's ACL admits by caller; its own database, topics, secrets and bucket only |
| A service in another project or organization | The same, plus whatever grants name it | The grant, both of its halves (`docs/platform/cross-project-access.md`) |
| A member of an organization | A session, or a deploy token | Their role, in their organization; a deploy token made for one project reaches that project |
| A registered machine | A machine token | The routes its grants name |
| A descriptor's author | The right to deploy a `service.json` | What the descriptor may declare: nothing of the platform's, nothing of another service's |
| A process behind the sidecar | Whatever the protocol lets it say | The sidecar believes a declaration, never a claim (`.claude/rules/sidecar.md`) |
| A third party whose text a model reads | A document, a web page, a record's field, an MCP server's tool description or result, another agent's reply | The tools' own checks and the service's declared controls; the text is data, whatever it says |
| A model provider, a judgment provider, or a gateway in front of one | Every prompt and state sent to it, and the answer the platform will act on | What the platform verifies of an answer before believing it; nothing of the provider's reaches a caller or a record unexamined |

Of particular interest, from `SECURITY.md`: one project or organization reaching another's services,
data or secrets; a caller identified as someone it is not; a deploy token, client key or service
secret disclosed or used beyond what it grants; a service escaping what its descriptor declares.

Out of scope, from the same file: the samples under `samples/`, and what the limitations page
already says the platform does not do. A change may not lean on a control that page says is absent.

## Where to look

Read the rule file for the area first (`CLAUDE.md` lists them). Then, by group:

**CALLER.**
- An endpoint's `acl`: `modules/http/src/main/scala/ankka/http/HttpEndpoint.scala` and `Admission.scala`.
  It is abstract in Scala and required in every other SDK; a route with none must fail at start, not
  default. A change that gives any SDK a default ACL is a finding. `Acl.AllowAll` on an exposed
  service is the internet.
- Who the caller is: in Kubernetes, the client certificate's URI (`.claude/rules/cluster-and-tls.md`).
  Locally a call between services carries no identity (`.claude/rules/mcp.md`), so a check that
  passes locally has not been shown to refuse anyone.
- Exposure changes who can reach an endpoint, never who is allowed (`docs/deploy/expose.md`).
- A web-hosted service's mounts and callers, and the headers the proxy sets and strips:
  `.claude/rules/web-hosting.md`, `proxy-core/`. A header a client can set is not identity.
- Control plane: Keycloak authenticates, the `Organization` entity authorizes, and cross-entity
  checks live in endpoints, never handlers (`.claude/rules/control-plane.md`). A new route there is
  checked for the role, the organization and the project of the thing it names.
- A handler name a call carries is believed only when it is declared, and the `ankka:` prefix is
  reserved (`.claude/rules/agents.md`).
- A socket's ACL is decided once, when it opens.

**INPUT.**
- Path and query parameters are parsed before the handler; a value that does not parse is a 400.
  Domain validation belongs in the entity, where a check and the change it guards are atomic.
- A descriptor is validated by `controlplane-api`, with the same rules at the CLI and the control
  plane. A new descriptor field is asked INPUT-1 there, and ANKKA-3 below.
- Anything that builds a URL from a request: the brokered sign-in builds its URLs from the request's
  scheme and `Host` (`.claude/rules/mcp.md`); a change near it is asked INPUT-5.
- An attachment by reference is not fetched by the platform; a tool fetches it. That tool is INPUT-5.

**ENFORCE.** The gateway in front refuses three things and no more: an address over a request limit, an
address outside a closed path's ranges, and one the installation denies (`docs/deploy/protect.md`). It
authenticates nobody and has no header policy. A change may not lean on any of the three as an access
check. A limit is per address, per proxy, and per hostname, method and path rule, so an attacker with
many addresses has as many allowances; and a closed path is asked only at the service's own hostnames,
never of a request through another service's mount, a call inside the cluster or a local run.
NetworkPolicy and mutual TLS are overlay properties (`.claude/rules/cluster-and-tls.md`,
`kustomization/`); a control that exists only in one overlay is said to be so.

**IDENTITY.** The platform's realm: `kustomization/components/keycloak/realm-import.json`, and what
`kustomization/deploy-local.sh` and the overlays patch into it (redirect URIs among them). Deploy
tokens, machines and registry credentials: `.claude/rules/control-plane.md`. A service's users' tokens
are verified by one module, `modules/auth-oidc`; nothing else verifies a token. MCP client keys and
brokered sign-in: `.claude/rules/mcp.md`.

**SECRET.** `.claude/rules/secrets.md`: service secrets, the secret key, project secrets; every read
is recorded and none is cached. Two traps there are attack questions as written: a project secret's
name can be a platform Secret's, and a descriptor's `secretKeyRef` could name a Secret the platform
issues. Journals are permanent: a secret or personal data in an event stays (ANKKA-4).

**SUPPLY.** Principle 1 of the family: a dependency that brings a BSL licence onto the path is a
design change. `.github/**`, `action/**`, `homebrew/**` and the DDL are protected paths of the merge
policy (`.specify/merge-policy.json`); a change to one is read by a person. Every publishing
channel: `.claude/rules/build-and-release.md`. Only a tag publishes.

**VOLUME.** The gateway holds each client address to the installation's default request limit at every
exposed service, 1,200 a minute as shipped and all of it at once, unless the descriptor states another.
That bounds one address, not a service's work: say where the change's own limit lives, or that it has
none. Entities are permanent and ids are global to a service, so an anonymous route that creates an
entity is VOLUME-3 as written. A busy agent session queues 32 requests and then refuses.

**NOTICE.** `.claude/rules/observability.md`. Secret reads and changes to tenancy are attributed; a
new sensitive action is asked where its record is.

## What a finding here needs

- **Starts as** is a row of the table at the top. A finding whose attacker starts as something not
  in it says so, and why that position is one anyone could hold.
- **A boundary** is one of the four `SECURITY.md` names, or, where a model is involved, a control
  the platform or a service declares: a guardrail got round, a tool's approval skipped or spent
  twice, an autonomous agent's rule or budget exceeded, a tool acting for someone other than the
  verified caller, one session's memory read from another, or model calls made on a credential the
  caller has no right to spend. A gain that crosses one, from a position anyone can have, blocks
  the merge.
- **Proof.** A blocks-merge finding is taken to "tested" before it is fixed: the test that fails
  with the hole and passes without it is written first, and stays. `CLAUDE.md` asks the same of
  every check: could it pass while the thing it checks is false? A finding that cannot be made to
  fail in a test stays a question, and is a person's to decide; it is never settled by the build.
- **Locally is not proof of refusal.** A call between services carries no identity on one machine,
  so an access finding is tested where callers are named: the kit with a caller given, or a k3s
  suite.

## ankka's own questions

- **ANKKA-1. Does anything in the change read or write by a tenancy id it was handed?** The
  organization, project and service come from the verified caller. Show the line that compares.
- **ANKKA-2. Does the change add a wire name, a reserved prefix, or a platform-owned name a user
  could also choose?** A component, handler, topic, secret, bucket, variable (`PlatformVariables`)
  or Kubernetes object. Show what refuses the user's use of the platform's name, at validation and
  not at reconcile.
- **ANKKA-3. Does a descriptor field reach a rendered Kubernetes resource?** The operator renders
  what the control plane projected. Show that no value an author supplies becomes a name, a
  namespace, a reference to another object, a mount, an image the registry rules do not cover, or a
  variable the platform owns.
- **ANKKA-4. Does the change put anything in an event, a snapshot, a workflow transition or session
  memory that should not be there for ever?** A credential never. Personal data only as a marked
  field under a data subject (`docs/build/personal-data.md`), or it cannot be erased.
- **ANKKA-5. Does the change add a message between two parties that act with delay between them?**
  A grant, a handover, a reconcile pass, a rolling update, a message between installations. Then
  `.claude/rules/models.md` applies, and the question for the model is what a party can do in the
  window before the other has heard.
- **ANKKA-6. Does the change behave differently for a process behind the sidecar or a
  web-hosted service than for a JVM service?** A check made by the JVM SDK and not by the sidecar is
  a check the languages outside the JVM do not have.
- **ANKKA-7. Does the change alter what the platform says it does not do?** Then
  `docs/reference/limitations.md` changes with it. A security property the docs claim and the code
  does not keep is a vulnerability by `SECURITY.md`'s own scope.
- **ANKKA-8. Is anything kept apart by a name made from what members choose?** A database, a role, a
  bucket, a consumer group, a topic, an object in a namespace several projects share. Then joining,
  replacing or cutting the parts never gives two owners one name. A digest that separates them has at
  least 128 bits, because both parts are the attacker's to vary and one name can be searched for
  offline; seven hexadecimal characters take under a minute. Ask who else puts names there (the cloud,
  the provider, Postgres), and show that something already there under the name is refused unless it
  is marked as this owner's, never adopted.
- **ANKKA-9. Does the change put several projects on one thing that each used to have of its own?** A
  database host, a broker, a bucket, a node pool. Then say what one tenant can use up (connections,
  disk, processor), what it sees of the others (names, activity, counts), what it can leave for the
  next (a template, a default, a public schema), and whether holding something open stops the
  platform's work for the rest. What has no limit is on the limitations page.
- **ANKKA-10. Does the change end a credential, or copy something that holds credentials?** Ending one
  ends the sessions it opened, and a later reissue does not put that off. What it granted or left
  behind is undone, or is on the limitations page. A restore, a rehearsal or a
  replica carries the credentials of its moment, the ended ones too: show where each stops working
  before the copy can be reached, on the path where the copy's check fails as well.
- **ANKKA-11. Does one place decide on a value that another place reads again?** The gateway, a proxy
  and ankka's own server each decode and normalise a path, a host or a header by rules of their own,
  so a check in front holds only for the values all of them read alike. List the spellings (percent
  encoding of each class of character, case, `;parameters`, doubled and encoded slashes, dots), send
  each to both, and refuse at validation what they read differently.
- **ANKKA-12. Is a bound on waiting tried with nothing sent at all?** A timeout often starts at the
  first byte. Test it with a connection that says nothing, beside one that says half of something.
- **ANKKA-13. Does one request carry two credentials?** A certificate and a bearer token, or a token
  that names who acts and the caller that sends it. Say which one decides; whether a refusal of one
  can be admitted by the other, in every server that holds its own copy of the decision (HTTP, gRPC,
  MCP, the control plane); and whether the two are compared when they name the same party. A token
  whose sender is not compared works for everyone it is sent to.
- **ANKKA-14. Can whoever asks for consent change what the person sees?** The page or the prompt where
  a person agrees must not be framed or overlaid by another site or by a service on a sibling
  hostname, and text the asker supplied must not redraw it: escape sequences, line breaks and
  characters that turn the direction of text. Say what stops each.
- **ANKKA-15. What ends a request that is still arriving when the permission it opened with is withdrawn?**
  An answer that streams, a request that streams and a two-way call are three cases. Say what bounds
  each, over HTTP and gRPC, when the sender chooses how long it lasts.
- **ANKKA-16. Does a limit count requests where the work is in a list inside them?** Say what one accepted
  request costs in statements, whether its entries may repeat, and which connection pool it holds while
  it runs. The control plane's own tables share the journal's.

## When the change touches a model

Read `references/llm-questions.md` in the skill, and `.claude/rules/agents.md` and `mcp.md` here.
What ankka's own design already settles, and so what a review checks was not undone:

- **CONTROL-1.** Input and output guardrails, judged or not, see the person's message and the final
  reply, never context, history or tool arguments; an output guardrail on a stream runs after the
  text was sent. A result guardrail sees one thing more: what an MCP server's tool answered, before
  the model is told it, and only when that answer is not an error (`ToolRunner.scala`,
  `ResultChecks`). No guardrail sees the arguments a model gives a tool or the result of a tool of
  the service's own. A change or a sample that presents a guardrail as stopping what a tool does is
  a finding.
- **CONTROL-2, PROVIDER-4.** A judged guardrail that could not be made is never a pass and never
  `Forbidden`: it answers `Unavailable`, `Timeout` when the provider did not answer in time, or
  `Internal` when no provider is configured (`Guardrails.scala`, `GuardrailCheckFailed`), and on an
  autonomous agent it is a failed iteration. Its fault is an exception, never a `Left`. What the
  provider answered is verified before it is believed (`Judgment.verify`).
- **TOOL-3, TOOL-4.** Tools run after the handler has returned and its session context is gone: what
  a tool acts for is captured by the handler from the verified request, never read from the model's
  arguments. A writing tool calls an entity command, so the entity's rules apply to the model too.
- **TOOL-5.** An autonomous agent's tools run at least once. A tool that changes something is safe
  to repeat, and one that needs a person's approval says so in its declaration.
- **TOOL-7.** An MCP endpoint is an `HttpEndpoint`; each tool has an ACL, read on every request.
  Tool descriptions and the OpenAPI document are public to whoever may list them.
- **TOOL-8, SPEND-1 to 3.** Cost is counted, not capped: there is no budget on an agent, so a change
  that adds a model call says what bounds it (`maxToolCallSteps`, the model timeout, the judgment
  timeout, which is the only bound a judgment has, an autonomous agent's rules and budget, or a
  limit of the service's own).
- **MEMORY-1, MEMORY-5.** A session about a person starts with that person's data subject, or it can
  never be erased. What was sent to a model provider is beyond any erasure.
- **MEMORY-2.** Session ids are global to a service and name the memory. A session id a caller
  chooses, or can guess, is another caller's conversation: it is derived from the verified caller.
- **PROMPT-1.** A tool's failure message goes to the model, and so may reach the caller: it carries
  no internals. `withContext` content is retrieved content, and is whoever wrote it.
- **PROVIDER-1.** A provider at an address of the developer's own, and the installation's model
  server, are reached under the rules in `.claude/rules/agents.md` and `kubernetes.md`.

## What has been tried

Nothing is recorded yet. A row is added when a security advisory for this repository is published:
what was sent, what it got, the release that fixed it, and the question it now belongs to. A
technique that needed a new question adds one, under the next free id.

| Tried | Result here | Fixed in | Question |
|---|---|---|---|
