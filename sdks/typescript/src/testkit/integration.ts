// The integration testkit: this process, a real sidecar, a real Postgres.
//
// Starts Postgres with the platform's schema (copied out of the sidecar image, so a test can never pass
// against a schema the platform does not have), the `ankka-sidecar` image pointed at this process through
// `host.docker.internal`, and this process's server. `http` talks to the sidecar's HTTP port, where the
// declared routes are served; `restart` replaces the sidecar container against the same database, which
// is how a test proves durability rather than caching.
//
// Needs Docker, and `testcontainers` with `@testcontainers/postgresql` installed (optional peers of this
// package). The image is `$ANKKA_SIDECAR_IMAGE` when that is set. Otherwise a released SDK uses the sidecar
// published with it, `ghcr.io/ankka-cloud/ankka-sidecar:<this SDK's version>` — public, so Docker
// pulls it on first use — and an unreleased one (version `0.0.0`, a checkout of the ankka repository) uses
// `ankka-sidecar:latest`, the image `sbt sidecar/Docker/publishLocal` builds.

import { execFileSync } from "node:child_process"
import { randomBytes } from "node:crypto"
import { chmodSync, mkdtempSync, readdirSync, rmSync, statSync } from "node:fs"
import { tmpdir } from "node:os"
import { join } from "node:path"
import type { StartedNetwork, StartedTestContainer } from "testcontainers"
import type { StartedPostgreSqlContainer } from "@testcontainers/postgresql"
import type { ComponentClient } from "../client.ts"
import type { SseFrame } from "./unit.ts"
import { serviceRefs, type Acting, type Caller, type ServiceRef } from "../context.ts"
import type { ServiceBuilder } from "../service.ts"
import type { Server } from "../server/server.ts"
import { chooseStorage, type Buckets } from "../storage.ts"
import { Instant } from "../time.ts"
import { VERSION } from "../version.ts"

const POSTGRES_IMAGE = "postgres:17-alpine"
const HTTP_PORT = 9000
const CALLBACK_PORT = 9011
// The sidecar's local console endpoint, where `kit.keyring` files erasures and outages: named with
// ANKKA_OBSERVABILITY_ADDRESS so Docker can publish it, where a service run on a machine binds it to
// loopback on an ephemeral port.
const LOCAL_ENDPOINT_PORT = 9012

/**
 * One statement that searches every column of every table of the service's database, cast to text,
 * for each value as written, as base64 (standard and URL-safe, unpadded) and as lower-case hex in the
 * lower-cased text: the rules of the JVM kit's `PersonalAssertions`, the same forms. Each row is
 * `<index of the value> <form> <schema>.<table>.<column>`.
 */
export function personalValueQuery(values: readonly string[]): string {
  const quote = (text: string) => `'${text.replaceAll("'", "''")}'`
  const rows = values.flatMap((value, i) => {
    const data = Buffer.from(value, "utf8")
    const forms: Record<string, string> = {
      plain: value,
      base64: data.toString("base64").replace(/=+$/, ""),
      base64url: data.toString("base64url"),
      hex: data.toString("hex"),
    }
    return Object.entries(forms).map(([name, form]) => `(${i}, ${quote(name)}, ${quote(form)})`)
  })
  return (
    "SELECT f.i || ' ' || f.form_name || ' ' || c.table_schema || '.' || c.table_name || '.' || c.column_name " +
    `FROM information_schema.columns c CROSS JOIN (VALUES ${rows.join(", ")}) AS f(i, form_name, form) ` +
    "WHERE c.table_schema NOT IN ('pg_catalog', 'information_schema') " +
    "AND (xpath('/row/n/text()', query_to_xml(format('SELECT count(*) AS n FROM %I.%I WHERE strpos(%s, %L) > 0', " +
    "c.table_schema, c.table_name, " +
    "CASE WHEN f.form_name = 'hex' THEN format('lower(%I::text)', c.column_name) ELSE format('%I::text', c.column_name) END, " +
    "f.form), false, true, '')))[1]::text::int > 0 " +
    "ORDER BY c.table_schema, c.table_name, c.ordinal_position, f.i"
  )
}

/** The JVM kit's failure message for what `personalValueQuery` found, or `undefined` for nothing. */
export function personalValueFailure(values: readonly string[], output: string): string | undefined {
  const found = output
    .split("\n")
    .filter((line) => line.trim() !== "")
    .map((line) => {
      const [i, form, ...where] = line.split(" ")
      return `  '${values[Number(i)]}' as ${form} in ${where.join(" ")}`
    })
  return found.length === 0 ? undefined : `a personal value can be read back from what the service kept:\n${found.join("\n")}`
}

/**
 * The keyring of the kit's sidecar (feature 042): the runtime's local keyring, kept in the kit's
 * database, reached through the sidecar's local console endpoint. `erase` destroys a data subject's key
 * at once and sends the notice, as an applied erasure request does; `outage` makes the keyring refuse
 * every request as unavailable, erasures included, until it ends or `recover` ends it. An outage is the
 * sidecar's: `kit.restart()` ends it.
 */
export class KitKeyring {
  readonly #url: () => string

  constructor(url: () => string) {
    this.#url = url
  }

  async #post(path: string, body: unknown): Promise<Record<string, unknown>> {
    const r = await fetch(this.#url() + path, { method: "POST", headers: { "content-type": "application/json" }, body: JSON.stringify(body) })
    const text = await r.text()
    if (r.status !== 200) throw new Error(`${path} answered ${r.status}: ${text}`)
    return JSON.parse(text) as Record<string, unknown>
  }

  /** Erases `subject` in the service's project now; the notice's sequence, once the sidecar has carried it out (or after ten seconds). Throws in an outage. */
  async erase(subject: string, rerun = false): Promise<number> {
    return Number((await this.#post("/_ankka/erasures", { subject, rerun })).seq)
  }

  /** Refuses every request as unavailable for `seconds`: a subject whose key the sidecar holds is still read and written; one it does not hold is refused, `ErrorCode.Unavailable`. */
  async outage(seconds: number): Promise<void> {
    if (!(seconds > 0)) throw new Error("an outage lasts more than 0 seconds; recover() ends one")
    await this.#post("/_ankka/keyring/outage", { seconds })
  }

  /** Ends an outage now. */
  async recover(): Promise<void> {
    await this.#post("/_ankka/keyring/outage", { seconds: 0 })
  }
}

/**
 * An authenticated route is refused at discovery when the sidecar lists no issuer. The kit lists this one
 * unless the test's `env` lists its own, so `personHeaders` needs no setup; no token is verified against
 * it, and its address answers nothing.
 */
const KIT_ISSUER: Readonly<Record<string, string>> = {
  ANKKA_AUTH_ISSUERS: "ankka",
  ANKKA_AUTH_ANKKA_ISSUER: "https://issuer.invalid",
  ANKKA_AUTH_ANKKA_JWKS_URL: "https://issuer.invalid/keys",
  ANKKA_AUTH_ANKKA_AUDIENCE: "kit",
}

/** Which service the one under test is, unless the test's `env` says: the JVM kit's own. */
const KIT_SERVICE: ServiceRef = { project: "local", name: "ankka-test" }

/** A caller as the platform writes it: `gateway`, `service:<project>/<name>`, `machine:<organization>/<name>` or `local`. */
function encodeCaller(caller: Caller): string {
  switch (caller.kind) {
    case "service":
      return `service:${caller.project}/${caller.name}`
    case "machine":
      return `machine:${caller.organization}/${caller.name}`
    default:
      return caller.kind
  }
}

/** What a person is signed in with, for `kit.personHeaders`; every part may be left out. */
export interface PersonOptions {
  readonly name?: string
  readonly email?: string
  readonly emailVerified?: boolean
  readonly roles?: readonly string[]
  readonly claims?: Readonly<Record<string, string>>
  /** The name the service lists the person's issuer by; `ankka` when absent. */
  readonly issuer?: string
}

/** The service acting for a person, for `kit.actingHeaders`. */
export interface ActingOptions {
  readonly project: string
  readonly service: string
  /** The service's own word for what the leave is for. */
  readonly reference: string
  /** The leave's id; `leave-<reference>` when absent. */
  readonly leave?: string
  /** The leave allows changes at these services: name `kit.serviceRef` for the one under test. A read-only leave when absent. */
  readonly changesAt?: readonly ServiceRef[]
  /** What the leave allows: `change` with `changesAt`, and `read` without, when absent. */
  readonly allows?: string
}

/** The header the sidecar reads a person from, outside a cluster, from whoever holds its local caller token. */
function principalHeaders(token: string, subject: string, person: PersonOptions, acting?: Omit<Acting, "allowsChanges">): Record<string, string> {
  // The runtime's own JSON of a principal: what is absent is left out.
  const principal = {
    subject,
    ...(person.name !== undefined ? { name: person.name } : {}),
    ...(person.email !== undefined ? { email: person.email } : {}),
    emailVerified: person.emailVerified ?? false,
    roles: [...(person.roles ?? [])],
    claims: { ...(person.claims ?? {}) },
    issuer: person.issuer ?? "ankka",
    ...(acting !== undefined ? { acting } : {}),
  }
  return { "X-Ankka-Local-Principal": `${token} ${Buffer.from(JSON.stringify(principal), "utf8").toString("base64url")}` }
}

/** A leave the service asked for, and the code that answers it. */
export interface LeaveAsked {
  readonly code: string
  readonly project: string
  readonly service: string
  readonly reference: string
  /** The organizations asked for; `null` for every one the person is a member of. */
  readonly organizations: readonly string[] | null
  /** `"read"`, or `"change"` at `services`. */
  readonly allows: string
  readonly services: readonly ServiceRef[]
  readonly openUntil: Instant
}

/**
 * The people the service asks for a leave (protocol 1.25): `kit.leaves`. The service asks as it would of
 * the control plane, the test answers for the person, and the tokens the service then takes are real and
 * signed. A desk in the kit's sidecar stands in for the control plane: `reads` is empty, a read of the
 * control plane is refused, `changes` says what the service under test told when a leave names it, and
 * `kit.restart()` forgets every leave.
 */
export class KitLeaves {
  readonly #url: () => string
  readonly #token: string
  readonly #seen = new Set<string>()

  constructor(url: () => string, token: string) {
    this.#url = url
    this.#token = token
  }

  async #ask(method: string, path: string, body?: unknown): Promise<unknown> {
    const r = await fetch(`${this.#url()}/_ankka/desk${path}`, {
      method,
      headers: { authorization: `Bearer ${this.#token}`, ...(body !== undefined ? { "content-type": "application/json" } : {}) },
      ...(body !== undefined ? { body: JSON.stringify(body) } : {}),
    })
    const text = await r.text()
    if (!r.ok) throw new Error(`the desk answered ${method} ${path} with ${r.status}: ${text}`)
    return text === "" ? undefined : JSON.parse(text)
  }

  /** The oldest leave asked for that `next` has not answered with yet, waiting for one. */
  async next(withinMillis = 30_000): Promise<LeaveAsked> {
    const deadline = Date.now() + withinMillis
    for (;;) {
      const open = (await this.#ask("GET", "/requests")) as { code: string; service: { project: string; name: string }; reference: string; organizations?: string[]; openUntil: string; allows?: string; services?: ServiceRef[] }[]
      const asked = open.find((r) => !this.#seen.has(r.code))
      if (asked) {
        this.#seen.add(asked.code)
        return Object.freeze({
          code: asked.code,
          project: asked.service.project,
          service: asked.service.name,
          reference: asked.reference,
          organizations: asked.organizations ?? null,
          allows: asked.allows ?? "read",
          services: serviceRefs(asked.services),
          openUntil: Instant.parse(asked.openUntil),
        })
      }
      if (Date.now() >= deadline) throw new Error(`the service asked for no leave within ${withinMillis} ms`)
      await new Promise((resolve) => setTimeout(resolve, 100))
    }
  }

  /** Gives the leave asked for under `code`, as `person`; answers the leave's id. */
  async give(code: string, person: string): Promise<string> {
    return ((await this.#ask("POST", `/requests/${encodeURIComponent(code)}/give`, { subject: person })) as { id: string }).id
  }

  async decline(code: string): Promise<void> {
    await this.#ask("POST", `/requests/${encodeURIComponent(code)}/decline`)
  }

  /**
   * Ends the leave, as the person who gave it. The service is given no new token under it; one the runtime
   * already took is handed out until ten seconds before its life is up, as in a cluster: five minutes, or
   * one under a leave that allows changes.
   */
  async end(leave: string): Promise<void> {
    await this.#ask("POST", `/leaves/${encodeURIComponent(leave)}/end`)
  }
}

export interface AnkkaTestKitOptions {
  /** The sidecar image; `sidecarImage()` by default. */
  readonly image?: string
  /** Environment for the sidecar container: `ANKKA_MODEL_SCRIPT` scripts its model. */
  readonly env?: Readonly<Record<string, string>>
  readonly postgresImage?: string
  /** How long to wait for the sidecar to report healthy; 120s by default. */
  readonly readyTimeoutMs?: number
  readonly log?: (message: string) => void
  /**
   * The service's buckets. By default the store `ANKKA_STORAGE_BACKEND=memory` gives this process: in
   * memory, with the buckets `service.json` in the working directory declares (the unnamed one, and no
   * named one, when there is no such file). `kit.storage` is the same store.
   */
  readonly storage?: Buckets
}

/** What `http` answers with. */
export class HttpResponse {
  readonly status: number
  readonly headers: globalThis.Headers
  readonly body: Uint8Array

  constructor(status: number, headers: globalThis.Headers, body: Uint8Array) {
    this.status = status
    this.headers = headers
    this.body = body
    Object.freeze(this)
  }

  text(): string {
    return new TextDecoder().decode(this.body)
  }

  json(): unknown {
    return JSON.parse(this.text())
  }
}

/** A small HTTP client over `fetch` for the sidecar's routes. */
export class Http {
  readonly baseUrl: string

  constructor(baseUrl: string) {
    this.baseUrl = baseUrl
    Object.freeze(this)
  }

  async request(method: string, path: string, body?: unknown, headers: Record<string, string> = {}): Promise<HttpResponse> {
    const init: RequestInit = { method, headers: { ...headers } }
    if (body !== undefined) {
      if (body instanceof Uint8Array) init.body = body
      else if (typeof body === "string") {
        init.body = body
        ;(init.headers as Record<string, string>)["content-type"] ??= "text/plain; charset=utf-8"
      } else {
        init.body = JSON.stringify(body)
        ;(init.headers as Record<string, string>)["content-type"] ??= "application/json"
      }
    }
    const r = await fetch(this.baseUrl + path, init)
    return new HttpResponse(r.status, r.headers, new Uint8Array(await r.arrayBuffer()))
  }

  get(path: string, headers?: Record<string, string>): Promise<HttpResponse> {
    return this.request("GET", path, undefined, headers)
  }
  post(path: string, body?: unknown, headers?: Record<string, string>): Promise<HttpResponse> {
    return this.request("POST", path, body, headers)
  }
  put(path: string, body?: unknown, headers?: Record<string, string>): Promise<HttpResponse> {
    return this.request("PUT", path, body, headers)
  }
  delete(path: string, headers?: Record<string, string>): Promise<HttpResponse> {
    return this.request("DELETE", path, undefined, headers)
  }

  /** The text frames of an SSE response, each `data:` line decoded from its JSON. A named event is left out: `sseEvents` has it. */
  async sse(path: string, headers?: Record<string, string>): Promise<string[]> {
    return (await this.sseEvents(path, headers)).filter((f) => f.event === undefined).map((f) => JSON.parse(f.data) as string)
  }

  /**
   * Every frame of an SSE response, in order, as sent: its `event:` name when it has one, and its `data:`
   * text undecoded (a text frame's is a JSON string; a named event's, the JSON of its value).
   */
  async sseEvents(path: string, headers?: Record<string, string>): Promise<SseFrame[]> {
    const r = await this.get(path, headers)
    const frames: SseFrame[] = []
    for (const block of r.text().split("\n\n")) {
      let event: string | undefined
      const data: string[] = []
      for (const line of block.split("\n")) {
        if (line.startsWith("event:")) event = line.slice(6).trim()
        else if (line.startsWith("data:")) data.push(line.slice(5).trim())
      }
      if (data.length > 0) frames.push(event === undefined ? { data: data.join("\n") } : { event, data: data.join("\n") })
    }
    return frames
  }
}

/** Another service started on this kit's database, from `startBeside`. */
export interface Beside {
  readonly http: Http
  logs(): Promise<string>
  stop(): Promise<void>
}

export const PUBLISHED_SIDECAR = "ghcr.io/ankka-cloud/ankka-sidecar"

/**
 * The sidecar the testkit starts when it is not told: see the top of this file. A release publishes the SDK
 * and the sidecar under one version, so a released SDK's own version names the sidecar it was tested with.
 */
export function sidecarImage(version: string = VERSION): string {
  const explicit = process.env.ANKKA_SIDECAR_IMAGE
  if (explicit) return explicit
  return version === "0.0.0" ? "ankka-sidecar:latest" : `${PUBLISHED_SIDECAR}:${version}`
}

/** The DDL as files, from `/opt/docker/ddl` in the sidecar image, without running the image. */
function copyDdl(image: string, into: string): void {
  const id = execFileSync("docker", ["create", image], { encoding: "utf8" }).trim()
  try {
    execFileSync("docker", ["cp", `${id}:/opt/docker/ddl/.`, into], { stdio: "pipe" })
  } finally {
    try {
      execFileSync("docker", ["rm", "-f", id], { stdio: "ignore" })
    } catch {
      // the container may already be gone
    }
  }
  // Readable by the container's own `postgres` user: the entrypoint lists the directory under `set -e`
  // before initdb, and a private directory fails that check on Linux (Docker Desktop hides it).
  chmodSync(into, 0o755)
  for (const f of readdirSync(into)) if (statSync(join(into, f)).isFile()) chmodSync(join(into, f), 0o644)
}

async function logsOf(container: StartedTestContainer | undefined): Promise<string> {
  if (!container) return ""
  try {
    const stream = await container.logs()
    return await new Promise<string>((resolve) => {
      let out = ""
      stream.on("data", (line: string) => (out += line))
      stream.on("end", () => resolve(out))
      stream.on("error", () => resolve(out))
      setTimeout(() => resolve(out), 2000)
    })
  } catch {
    return "(no logs could be read)"
  }
}

export class AnkkaTestKit {
  readonly #service: ServiceBuilder
  readonly #image: string
  readonly #env: Readonly<Record<string, string>>
  readonly #postgresImage: string
  readonly #readyTimeoutMs: number
  readonly #log: (message: string) => void
  #ddlDir: string | undefined
  #network: StartedNetwork | undefined
  #postgres: StartedPostgreSqlContainer | undefined
  #sidecar: StartedTestContainer | undefined
  #server: Server | undefined
  #processPort = 0
  #http: Http | undefined
  #localUrl: string | undefined

  /** The sidecar's keyring: erase a data subject, start or end an outage (feature 042). */
  readonly keyring: KitKeyring = new KitKeyring(() => {
    if (!this.#localUrl) throw new Error("the testkit is not started")
    return this.#localUrl
  })

  // What the sidecar reads a caller, a person and the desk's answers by; the kit's alone.
  readonly #callerToken: string

  /** Whoever answers for a person when the service asks to act as them (1.25). */
  readonly leaves: KitLeaves

  /**
   * The headers that make a request arrive from `caller`, as a certificate would name it in a cluster, so a
   * route's `Acl.allowCallers` applies: `kit.http.get("/stock", kit.callerHeaders({ kind: "service", project:
   * "local", name: "orders" }))`. A request without them arrives from the local machine, which every such rule
   * admits. The service under test is itself `kit.serviceRef`.
   */
  callerHeaders(caller: Caller): Record<string, string> {
    return { "X-Ankka-Local-Caller": `${this.#callerToken} ${encodeCaller(caller)}` }
  }

  /**
   * The headers that make a request arrive signed in as a person, at a route whose access rule is
   * `Acl.authenticated`, with no issuer to give a token: `kit.http.get("/me", kit.personHeaders("ada"))`.
   */
  personHeaders(subject: string, person: PersonOptions = {}): Record<string, string> {
    return principalHeaders(this.#callerToken, subject, person)
  }

  /**
   * The headers that make a request arrive from a service acting for `person` under a leave. The route
   * answers it as it would in a cluster: a read-only leave opens a GET and a route marked `onlyReads`,
   * and no route marked `refusesActing`. With `changesAt`, a leave that allows changes opens those and a
   * route marked `changesForPerson`, when it names `kit.serviceRef`, and nothing when it does not.
   */
  actingHeaders(person: string, by: ActingOptions, options: PersonOptions = {}): Record<string, string> {
    const { project, service, reference, leave = `leave-${reference}`, changesAt = [], allows = changesAt.length > 0 ? "change" : "read" } = by
    return principalHeaders(this.#callerToken, person, options, { project, service, leave, reference, allows, services: serviceRefs(changesAt) })
  }

  /**
   * Which service the one under test is, as a leave that allows changes names it: `local/ankka-test`, unless
   * `ANKKA_SERVICE_PROJECT` and `ANKKA_SERVICE_NAME` in the kit's `env` say otherwise.
   */
  get serviceRef(): ServiceRef {
    return Object.freeze({ project: this.#env.ANKKA_SERVICE_PROJECT ?? KIT_SERVICE.project, name: this.#env.ANKKA_SERVICE_NAME ?? KIT_SERVICE.name })
  }

  /** The component client every handler in `service` uses, pointed at the sidecar's mapped callback port. */
  readonly client: ComponentClient
  /** The buckets the service holds: what a handler kept, a test reads here, and what a test puts here a handler reads. */
  readonly storage: Buckets

  private constructor(service: ServiceBuilder, options: AnkkaTestKitOptions) {
    this.storage = options.storage ?? chooseStorage({ ...process.env, ANKKA_STORAGE_BACKEND: "memory" }).buckets
    this.#service = service
    this.#image = options.image ?? sidecarImage()
    this.#env = options.env ?? {}
    this.#callerToken = this.#env.ANKKA_LOCAL_CALLER_TOKEN || randomBytes(32).toString("hex")
    this.leaves = new KitLeaves(() => this.baseUrl, this.#callerToken)
    this.#postgresImage = options.postgresImage ?? POSTGRES_IMAGE
    this.#readyTimeoutMs = options.readyTimeoutMs ?? 120_000
    this.#log = options.log ?? (() => {})
    this.client = service.client
  }

  /** Starts Postgres, this process's server and the sidecar; a start that fails half-way stops what it started. */
  static async start(service: ServiceBuilder, options: AnkkaTestKitOptions = {}): Promise<AnkkaTestKit> {
    const kit = new AnkkaTestKit(service, options)
    try {
      await kit.#start()
    } catch (e) {
      const logs = await logsOf(kit.#sidecar)
      await kit.stop()
      if (logs) throw new Error(`${e instanceof Error ? e.message : String(e)}\n--- sidecar logs ---\n${logs.slice(-4000)}`, { cause: e })
      throw e
    }
    return kit
  }

  /** The sidecar's HTTP surface: the routes this service declared. */
  get http(): Http {
    if (!this.#http) throw new Error("the testkit is not started")
    return this.#http
  }

  get baseUrl(): string {
    return this.http.baseUrl
  }

  /** The JDBC URL of the throwaway database. */
  get jdbcUrl(): string {
    if (!this.#postgres) throw new Error("the testkit is not started")
    return `jdbc:postgresql://${this.#postgres.getHost()}:${this.#postgres.getPort()}/${this.#postgres.getDatabase()}`
  }

  async #start(): Promise<void> {
    const tc = await import("testcontainers")
    const pg = await import("@testcontainers/postgresql")
    this.#ddlDir = mkdtempSync(join(tmpdir(), "ankka-ddl-"))
    copyDdl(this.#image, this.#ddlDir)
    this.#network = await new tc.Network().start()
    this.#postgres = await new pg.PostgreSqlContainer(this.#postgresImage)
      .withDatabase("ankka")
      .withUsername("ankka")
      .withPassword("ankka")
      .withNetwork(this.#network)
      .withNetworkAliases("postgres")
      .withCopyDirectoriesToContainer([{ source: this.#ddlDir, target: "/docker-entrypoint-initdb.d", mode: 0o755 }])
      .start()
    // This process's server, on all interfaces: the sidecar is in a container and dials in.
    this.#server = this.#service.server({ host: "0.0.0.0", port: 0, log: this.#log, storage: this.storage })
    this.#processPort = (await this.#server.start()).port
    await this.#startSidecar()
  }

  async #startSidecar(): Promise<void> {
    const tc = await import("testcontainers")
    const container = await new tc.GenericContainer(this.#image)
      .withNetwork(this.#network!)
      .withExtraHosts([{ host: "host.docker.internal", ipAddress: "host-gateway" }])
      .withEnvironment({
        ANKKA_PROCESS_ADDRESS: `host.docker.internal:${this.#processPort}`,
        ANKKA_SIDECAR_BIND: "0.0.0.0",
        ANKKA_HTTP_PORT: String(HTTP_PORT),
        ANKKA_DB_HOST: "postgres",
        ANKKA_DB_PORT: "5432",
        ANKKA_DB_NAME: "ankka",
        ANKKA_DB_USER: "ankka",
        ANKKA_DB_PASSWORD: "ankka",
        // A fresh secret key per kit, so the secret store works with no setup; the caller's `env`
        // replaces it, and `ANKKA_SECRET_KEY: ""` starts a service with none.
        ANKKA_SECRET_KEY: randomBytes(32).toString("base64"),
        ANKKA_OBSERVABILITY_ADDRESS: `0.0.0.0:${LOCAL_ENDPOINT_PORT}`,
        // The desk, which answers for the control plane and for the people asked: `leaves`.
        ANKKA_LEAVES_DESK: "local",
        ANKKA_SERVICE_PROJECT: this.serviceRef.project,
        ANKKA_SERVICE_NAME: this.serviceRef.name,
        ...("ANKKA_AUTH_ISSUERS" in this.#env ? {} : KIT_ISSUER),
        ...this.#env,
        ANKKA_LOCAL_CALLER_TOKEN: this.#callerToken,
      })
      .withExposedPorts(HTTP_PORT, CALLBACK_PORT, LOCAL_ENDPOINT_PORT)
      // Both ports, not only the health route: it answers as soon as HTTP is bound, which can be
      // before the callback server listens, and Docker's port proxy accepts then resets a
      // connection to a port nothing in the container listens on yet — so a handler's first call
      // after a restart failed UNAVAILABLE. forListeningPorts checks from inside the container.
      .withWaitStrategy(
        tc.Wait.forAll([tc.Wait.forHttp("/_ankka/health", HTTP_PORT).forStatusCode(200), tc.Wait.forListeningPorts()]),
      )
      .withStartupTimeout(this.#readyTimeoutMs)
      .start()
    this.#sidecar = container
    this.client.reconnect(`${container.getHost()}:${container.getMappedPort(CALLBACK_PORT)}`)
    this.#http = new Http(`http://${container.getHost()}:${container.getMappedPort(HTTP_PORT)}`)
    this.#localUrl = `http://${container.getHost()}:${container.getMappedPort(LOCAL_ENDPOINT_PORT)}`
  }

  /**
   * Fails, naming each table and column, when any of `values` can be read back from the service's
   * database as written, as base64 (standard and URL-safe) or as hex: what a personal field must never
   * be (feature 042, FR-030). Every column of every table, cast to text, searched by the kit's Postgres
   * itself with the JVM kit's rules (`personalValueQuery`).
   */
  async assertNoPersonalValue(...values: string[]): Promise<void> {
    if (values.length === 0) return
    if (!this.#postgres) throw new Error("the testkit is not started")
    const r = await this.#postgres.exec(["psql", "-U", "ankka", "-d", "ankka", "-v", "ON_ERROR_STOP=1", "-At", "-c", personalValueQuery(values)])
    if (r.exitCode !== 0) throw new Error(`the database could not be searched: ${r.output}`)
    const failure = personalValueFailure(values, r.stdout ?? r.output)
    if (failure !== undefined) {
      const { AssertionError } = await import("node:assert")
      throw new AssertionError({ message: failure })
    }
  }

  /** Replaces the sidecar against the same database: every instance is gone from memory, so the next read rebuilds from the journal. */
  async restart(): Promise<void> {
    if (this.#sidecar) {
      await this.#sidecar.stop()
      this.#sidecar = undefined
    }
    await this.#startSidecar()
  }

  /** Starts another image against this kit's Postgres — the Scala cart, say, to prove the journal is shared. */
  async startBeside(image: string, env: Readonly<Record<string, string>> = {}, httpPort = HTTP_PORT): Promise<Beside> {
    const tc = await import("testcontainers")
    const container = await new tc.GenericContainer(image)
      .withNetwork(this.#network!)
      .withEnvironment({
        ANKKA_HTTP_PORT: String(httpPort),
        ANKKA_DB_HOST: "postgres",
        ANKKA_DB_PORT: "5432",
        ANKKA_DB_NAME: "ankka",
        ANKKA_DB_USER: "ankka",
        ANKKA_DB_PASSWORD: "ankka",
        ANKKA_SECRET_KEY: randomBytes(32).toString("base64"),
        ...env,
      })
      .withExposedPorts(httpPort)
      .withWaitStrategy(tc.Wait.forHttp("/_ankka/health", httpPort).forStatusCode(200))
      .withStartupTimeout(this.#readyTimeoutMs)
      .start()
    return {
      http: new Http(`http://${container.getHost()}:${container.getMappedPort(httpPort)}`),
      logs: () => logsOf(container),
      stop: async () => {
        await container.stop()
      },
    }
  }

  /** The sidecar container's log so far. */
  sidecarLogs(): Promise<string> {
    return logsOf(this.#sidecar)
  }

  async stop(): Promise<void> {
    if (this.#server) {
      await this.#server.stop().catch(() => undefined)
      this.#server = undefined
    }
    if (this.#sidecar) {
      await this.#sidecar.stop().catch(() => undefined)
      this.#sidecar = undefined
    }
    if (this.#postgres) {
      await this.#postgres.stop().catch(() => undefined)
      this.#postgres = undefined
    }
    if (this.#network) {
      await this.#network.stop().catch(() => undefined)
      this.#network = undefined
    }
    if (this.#ddlDir) {
      rmSync(this.#ddlDir, { recursive: true, force: true })
      this.#ddlDir = undefined
    }
  }

  async [Symbol.asyncDispose](): Promise<void> {
    await this.stop()
  }
}
