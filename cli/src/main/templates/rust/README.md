# {{name}}

An [ankka](https://docs.ankka.cloud/) service in Rust. The stub domain is an `Item` with a name and a
count: one event sourced entity (`src/item_entity.rs`), one view for listing (`src/item_rows.rs`), one HTTP
endpoint (`src/api.rs`), and tests at two levels. Replace the domain; keep the shape.

Needs: Rust (stable), and Docker.

Your process makes the decisions: given this command and this state, what should happen. The ankka
**sidecar** beside it owns everything stateful and distributed: the journal, the views, HTTP, timers
and the agent loop. The two talk over gRPC on loopback, and the crate hides that entirely.

A Rust service can also be built to a WebAssembly module, which the platform loads into its own
program: `ankka init --language rust --hosting wasm` starts one, and
[Hosting](https://docs.ankka.cloud/concepts/hosting/) says what each cannot do.

## The sidecar

Running the service locally and the integration test both start the ankka sidecar in Docker:
`ghcr.io/ankka-cloud/ankka-sidecar`, public, at the same version as the crate this project
depends on, pulled the first time it is needed. `ANKKA_SIDECAR_IMAGE` names another image: one built
from a checkout of the ankka repository with `sbt sidecar/Docker/publishLocal`, say.

## Test

```bash
cargo test                              # the entity, the view and the API, in milliseconds
cargo test --features slow              # and the service beside the real sidecar, through Docker
```

`tests/item.rs` runs the entity, the view and the routes with no sidecar at all. `tests/integration.rs`
serves the service in the test's own process, starts Postgres and the sidecar in Docker, and drives it
over HTTP, restarting the sidecar to show the state is durable.

## Run locally

```bash
docker compose up -d                    # Postgres and the sidecar
cargo run                               # your process, on port 9010, where the sidecar finds it

curl -XPOST localhost:9000/items/i1 -H 'content-type: application/json' -d '{"name":"Widget","count":2}'
curl localhost:9000/items/i1
curl localhost:9000/items/
```

On Linux the sidecar's container cannot reach your machine's loopback, where the process listens. There,
write `ankka::process::run_on("0.0.0.0", …)` in `src/main.rs` while you run it locally; on a platform, `run`.

The listing comes from the view, which follows the journal: a new item appears in it a moment after
the write, not in the same instant.

The database schema comes out of the sidecar image, so it always matches the sidecar. Postgres applies
it only to an empty volume: after changing the sidecar's version, `docker compose down -v` first.

## See what it is doing

```bash
ankka local console                     # http://localhost:9889
```

Lists every ankka service running on this machine, this one included, and for each: its registered
components, a form per HTTP route, and the trace of each request it served: which components it went
through and how long each took. It reads an entity's state through the queries it declares (`get-item`)
and refuses to run a command. It is local-only; for a deployed service, `ankka services logs` is the
equivalent.

## Work with a coding agent

This project carries ankka's documentation for the version it was made with, as Agent Skills in
`.claude/skills/`, and a `.mcp.json` that starts `ankka mcp`: the CLI's commands, the services running
on this machine and the same documentation, as tools. Claude Code reads both with no configuration; it
asks once before starting the project's MCP server. The `ankka` CLI must be on your `PATH`.

For Claude Desktop, or for Claude Code in every project rather than this one:

```bash
ankka mcp install --client desktop      # Claude Desktop; quit and reopen it afterwards
ankka mcp install                       # Claude Code, for you, in every project
```

## Build the image

```bash
docker build -t {{name}}:latest .
```

The image holds only your executable: no Rust toolchain, no C library, no shell. On a platform, the sidecar runs
beside it in the same pod.

## Deploy to an ankka platform

`service.json` is the descriptor `ankka services apply` takes. `"hosting": "process"` says the image is
a process for the sidecar to host, and `protocol` is the sidecar protocol this crate speaks; the platform
checks it against its own.

```bash
kind load docker-image {{name}}:latest --name ankka   # a local kind cluster; push to a registry otherwise
ankka services apply -f service.json
ankka services list                                  # Ready
ankka services expose {{name}}
```

**Before exposing:** `ItemApi` declares `Acl::AllowAll`. Exposure changes who can *reach* the
endpoint, not who is *allowed* to: an exposed `AllowAll` endpoint on a real platform is on the
internet.

## Deploy from GitHub

This project carries two workflows. `.github/workflows/ci.yml` lints and tests on every push and pull
request, and needs nothing configured. `.github/workflows/deploy.yml` builds the image, pushes it to
this repository's GitHub Container Registry, and deploys, on a version tag or when you run it by hand.
Until its secrets exist it declines to run rather than failing, so the first push is green.

Four repository secrets, under **Settings → Secrets and variables → Actions**:

| Secret | Value | Where it comes from |
|---|---|---|
| `ANKKA_URL` | the control plane's address | `ankka config get url` |
| `ANKKA_TOKEN` | a deploy token | `ankka organizations tokens create <org> --label github` |
| `ANKKA_PROJECT` | the project to deploy into | `ankka projects list` |
| `ANKKA_CA` | optional: the platform's certificate authority, as PEM | `cat ~/.ankka/local-ca.crt`, for a platform whose certificate is not publicly trusted |

A deploy token acts as a **member** of its organization: it can deploy, pause and restart services, and
it cannot manage members or other tokens. `ankka organizations tokens revoke` stops it.

The cluster has to be able to *pull* the image. A GHCR package is private by default, so either make the
package public, or register the registry for the project once:

```bash
ankka projects registry set <project> --server ghcr.io --username <github user> --password <a read:packages token>
```

Then tag a release:

```bash
git tag v0.1.0 && git push --tags
```

The workflow deploys to `Ready`. It does not expose the service: that is your decision, taken once with
`ankka services expose {{name}}`, and it survives every later deploy.

## Commits and pull requests

Commit messages are [Conventional Commits](https://www.conventionalcommits.org/en/v1.0.0/):
`<type>(<scope>): <description>`, as in `feat(orders): reserve stock when an order is placed`, with
`!` and a `BREAKING CHANGE:` footer when a change breaks an event, a wire format or an API.
`.githooks/commit-msg` refuses anything else and says what to write; enable it once per clone:

```bash
git config core.hooksPath .githooks
```

CI runs the same check over every commit of a pull request, and over its title: the title is the
same kind of header, because the squash merge makes it the commit on `main`. The description follows
`.github/pull_request_template.md` (why, what changed, what is left out, how it is tested, risk and
rollback) in under about three hundred words; the detail goes in a design note or the docs, linked.

## Upgrading ankka

The crate's version is pinned in `Cargo.toml`, in both `[dependencies]` and `[dev-dependencies]`:
change both. The integration test's sidecar follows the crate's version by itself; the sidecar's tag in
`docker-compose.yml` is written once, so move it to the same version, then
`docker compose down -v && docker compose up -d` for the local database. `protocol` in `service.json`
changes only when the crate's does.
