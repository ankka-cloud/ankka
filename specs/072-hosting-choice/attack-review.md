# Attack review: 072, hosting is a choice

Against `.claude/attack-playbook.md`, on `origin/main...a802c6c` (merge base `576b0842`), 2026-12-19.
Line numbers are the commit's.

**Verdict:** fix before release, and fixed: nothing lets a caller read, change or impersonate what they should
not.
**Touched:** CALLER, INPUT, ENFORCE, SECRET, SUPPLY, CONFIG, FAIL, LOGIC, VOLUME, NOTICE. Most are asked of
defaults: the crate and the templates have no route of their own, except `/_ankka/storage`. **Not
touched:** IDENTITY (no token is issued or verified here; the sidecar does both).
**Model:** every group: PROMPT, TOOL, OUTPUT, MEMORY, PROVIDER, SPEND, CONTROL.

## Blocks merge

None.

## Fix before release

Two findings in the Rust process, both fixed on this branch with tests, before any release carried them.
Neither let a caller read, change or impersonate anything. Their details are withheld, as `SECURITY.md`
allows for, and are with the maintainer.

## Notes

- **`ankka::config` hands a process the platform's own settings.** `sdks/rust/ankka/src/config.rs:14` reads
  any variable, while its documentation says a reserved one is `None` and that the platform's settings are
  never in a process's environment. `ANKKA_S3_SECRET_KEY` is there when the service has a bucket. It
  matters only where a service passes a caller's text as the name; no such path is shown. A module is
  refused the same names. Refuse the reserved prefix in both hostings, or correct the sentence.
  (ANKKA-6, ANKKA-7, SECRET-2; read)
  Resolved: the sentence says what a process's environment holds, and never to read a variable a caller named.
- **A panic's words reach the caller.** A route's panic is a 500 with its message
  (`process/server.rs:948`), an MCP tool's goes to the outside model (`:1066`), an agent's tool's to the
  model (`:866`), a guardrail's to the caller. `unwrap()` on an error prints the error. FR-007 asks for it
  and the Go SDK does the same; a Scala route answers `internal error`. The Rust page says "with the
  panic's words" and not that an outside caller reads them: say so there. (CONFIG-3, CONFIG-5, PROMPT-1;
  read)
  Resolved: the Rust page says who reads a panic's words.
- **The approver sample takes who decided from the request body.** `process_only.rs`, `decision`, whose
  lines are outside the `approver-routes` region, so the page shows `decision(&body)?` and not that `by` is
  the caller's claim. The record then names whoever the caller typed. The other languages' samples have the
  same shape. A sentence saying to take `by` from `request.principal()` closes it. (CALLER-2, NOTICE-1; read)
  Resolved: the page says to take the name from the verified caller.
- **The committed lockfile holds `rustls-webpki` 0.103.15** (RUSTSEC-2026-0382, fixed in 0.103.16: distrusted
  emSign intermediates are accepted). It was a test dependency and now verifies the object store's
  certificate. A project from the template resolves its own newer one; the example's image, built
  `--locked`, does not. `tokio` 1.53.1 (RUSTSEC-2026-0386) concerns an API the crate does not call. `cargo
  update -p rustls-webpki -p tokio`. (SUPPLY-1; read, from the OSV database)
  Resolved: both updated.
- **`process::Settings` derives `Debug` over the whole environment** (`process/mod.rs:44`), secrets included.
  Nothing prints it. `Credentials` already hides its secret by hand; do the same. (SECRET-2; read)
  Resolved: `Debug` writes the names alone.

## Checked and found sound

- **CALLER-1, ANKKA-6:** the process binds loopback only (`process/mod.rs`, `Settings::from_env`). The
  sidecar decides every ACL, those of streams and sockets included, before the process hears of a
  request. An endpoint with no ACL does not compile.
- **CALLER-1, CONFIG-2, `/_ankka/storage`:** declared only while the store is a directory, which is not
  chosen where `KUBERNETES_SERVICE_HOST` is set. Its `AllowAll` is backed by an HMAC token over bucket,
  name, access and expiry, compared in constant time and unambiguous when read from the right; a read
  without one is admitted from a public bucket alone.
- **INPUT-4, INPUT-6:** a bucket outside the descriptor is refused, and with no descriptor must be a valid
  bucket name. An object's name is encoded into one file name, and `.`, `..`, control characters and empty
  segments are refused before either store.
- **SECRET-4:** AES-256-GCM with a random 96-bit nonce from the system's source; subject, project and
  manifest bound with lengths; checked against the shared fixtures. SigV4 is held to AWS's vectors, and no
  redirect is followed with a signature.
- **MEMORY-5, FAIL-3, the keyring:** an erasure drops the key before it is acknowledged, a fetch a notice
  overtook is neither held nor answered, and losing the stream of notices drops every key.
- **FAIL-2:** a state is put back when a handler panics; when it is lost, the failure is `Unavailable` and the
  platform opens the instance again, so no command runs from an empty state.
- **CALLER-5 within a worker:** the thread-locals for manifest, home and refusal are set and read inside
  synchronous code, never across an await, so two callers' requests on one worker do not meet there.
- **TOOL-5, CONTROL-4, approvals:** a runtime before 1.11, which would run such a tool at once, is refused
  at discovery. A name declared twice, once with approval and once without, refuses the service. A
  decision is sent again only when no connection was made, so it is not spent twice.
- **CONTROL-1, CONTROL-2:** a guardrail that panics, is missing or cannot run blocks; a result guardrail
  the process does not know blocks; a task rule that fails has decided nothing and fails the call.
- **TOOL-3, TOOL-4, TOOL-7:** a tool is given the runtime's metadata, never the model's. An MCP tool carries
  the verified principal and caller. An MCP server's header names only an `ANKKA_MCP_` variable.
- **PROMPT-1 to 5, OUTPUT-1 to 5, MEMORY-1 to 4, PROVIDER-1 to 4, SPEND-2 to 4:** the loop, the model call,
  memory and their bounds stay in the runtime, unchanged. An event's name is held to one line and its data
  is JSON. A streamed reply leaves before an output guardrail runs, as the playbook records.
- **INPUT-4, NOTICE-3, the operator:** no container's termination policy changed, so no new text reaches a
  status. The module's words are matched and replaced by a fixed sentence; the other new reasons come from
  times and states. All of it is reporting and decides nothing.
- **ANKKA-3:** no descriptor field is added; the renderer's only change names two suffixes.
- **SUPPLY-1, SUPPLY-3:** the new crates come from crates.io, locked by checksum. A module's dependency list
  is held by `module-dependencies.txt`. The release job gains no permission or secret; CI's new
  `docker/setup-qemu-action@v4` is the action and tag the release already uses.
- **INPUT-4, the CLI:** `--hosting` is checked against a list before it names a template directory, and
  commands are argument lists. The `rust-wasm` template's workflows are the old `rust` template's, unchanged.

## Not checked

- Nothing was run against a cluster or a real sidecar.
- The sidecar's own answers, the model providers and `auth-oidc`: outside the change.
- The code inside the new dependencies, beyond public advisories. `cargo audit` is not installed here; the
  lockfile was asked of OSV by name and version.
- The measurement guests (`sidecar/src/test/resources/spike-guests`) beyond reading the script: no suite
  runs them.
- The text of every changed documentation page: only what it says of approvals, panics, sockets and
  settings was read.
