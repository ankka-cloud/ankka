/**
 * The front page: who you are, as the control plane sees you, and the organizations you can see —
 * yours with your role in each, or every one of them for a platform administrator — and what the
 * installation is: its version, and its cloud when it names one (feature 044), and its broker and
 * longest topic retention (spec 057).
 */
import { redirect, useLoaderData, type ActionFunctionArgs, type LoaderFunctionArgs, type MetaFunction } from "react-router";
import { act, guard, pageData, text, useConsoleContext, withShell } from "../context.ts";
import { ConsoleForm, Field, Submit, useConsole, when } from "../ui/console.tsx";
import { Refused, useRefusal } from "../ui/refused.tsx";
import { ConsoleErrorBoundary } from "../ui/errors.tsx";
import { ConsoleLink } from "../ui/console.tsx";
import { Page } from "../ui/shell.tsx";
import { HostActions, useHostActions } from "../extensions/render.tsx";
import type { InstallationBroker, InstallationRetention, SharedRestoreView } from "../client/schemas.ts";

export const meta: MetaFunction = () => [{ title: "Organizations · ankka" }];

export async function loader({ request, context }: LoaderFunctionArgs) {
  const ctx = useConsoleContext(context);
  return guard(ctx, async () => {
    const [whoami, organizations, installation, hold] = await Promise.all([
      ctx.client.whoami(),
      ctx.client.listOrganizations(),
      ctx.client.installation(),
      // Whether the control plane is held (feature 041); one that cannot say leaves it out.
      ctx.client.restoreHold().catch(() => undefined),
    ]);
    // The shared database host (feature 071) is a platform administrator's to restore and to see restored.
    const chosen = new URL(request.url).searchParams.get("restore");
    const [sharedRestores, sharedRestore] =
      whoami.platformAdmin && installation.database?.backend === "managed"
        ? await Promise.all([ctx.client.listSharedRestores(), chosen ? ctx.client.getSharedRestore(chosen) : null])
        : [null, null];
    const shell = {
      area: "organizations" as const,
      crumbs: [{ label: "Organizations" }],
      primary: { label: "Create an organization", to: "organizations/new", operation: "organization.create" as const },
    };
    return { console: withShell(await pageData(ctx), shell), whoami, organizations, installation, hold, sharedRestores, sharedRestore };
  });
}

export async function action({ request, context }: ActionFunctionArgs) {
  const ctx = useConsoleContext(context);
  const form = await request.formData();
  const intent = text(form, "intent");
  return act(ctx, intent, form, async () => {
    if (intent === "shared-restore") {
      const made = await ctx.client.restoreSharedHost(text(form, "moment").trim());
      return redirect(`${ctx.href("")}?restore=${encodeURIComponent(made.name)}`);
    }
    if (intent === "shared-switch") {
      const to = text(form, "to");
      await ctx.client.switchSharedHost(to);
      // A project that stayed says so on the page: its own phase there, and why.
      return redirect(to === "shared" ? ctx.href("") : `${ctx.href("")}?restore=${encodeURIComponent(to)}`);
    }
    if (intent !== "release") throw new Response(`unknown operation '${intent}'`, { status: 400 });
    await ctx.client.releaseRestoreHold();
    return redirect(ctx.href(""));
  });
}

const roleWords = { owner: "Owner", member: "Member" } as const;

export default function Front() {
  const { whoami, organizations, installation, hold, sharedRestores, sharedRestore } = useLoaderData<typeof loader>();
  const cloud = installation.cloud ?? null;
  const backups = installation.backups ?? null;
  const hostActions = useHostActions("organization.create");
  const { shows } = useConsole();
  return (
    <Page
      inspector={
        hostActions ? (
          <div className="ac-ops">
            <HostActions operation="organization.create" />
          </div>
        ) : null
      }
    >
      <h1>Organizations</h1>
      <p className="ac-lede">
        Signed in as <strong>{whoami.name ?? whoami.email ?? whoami.subject}</strong>
        {whoami.email && whoami.name ? ` (${whoami.email})` : null}
        {whoami.platformAdmin ? ", a platform administrator: you see every organization in this installation." : "."}
      </p>

      {hold?.held ? (
        <section className="ac-card" aria-labelledby="hold-title" data-held="yes">
          <h2 id="hold-title">The control plane is held</h2>
          <p>
            Its database was restored to {hold.targetTime ? when(hold.targetTime) : "an earlier moment"}, and it changes nothing in the cluster until a platform administrator releases
            it.
          </p>
          {hold.services.length > 0 ? (
            <ul className="ac-topics" aria-label="Services that differ">
              {hold.services.map((d) => (
                <li key={`${d.project}/${d.service}`} data-differs={`${d.project}/${d.service}`}>
                  {d.project}/{d.service}: recorded {d.recordedImage ?? "nothing"}, the cluster runs {d.clusterImage ?? "nothing"}
                </li>
              ))}
            </ul>
          ) : null}
          {hold.unknownProjects.length > 0 ? <p>Projects the database does not know: {hold.unknownProjects.join(", ")}.</p> : null}
          {whoami.platformAdmin && shows("installation.release") ? (
            <ConsoleForm intent="release">
              <Submit intent="release">Release the control plane</Submit>
            </ConsoleForm>
          ) : null}
          <Refused intent="release" />
        </section>
      ) : hold?.releasedAt ? (
        <p data-held="released">
          The control plane was released after its database's restore, {when(hold.releasedAt)}
          {hold.releasedBy ? ` by ${hold.releasedBy}` : ""}.
        </p>
      ) : null}

      {backups ? (
        <p className="ac-hint" data-backups={backups.backupTarget}>
          {backups.notBackedUp ??
            `Backups are kept at least ${backups.retentionDays} days${backups.sharesFailureDomain ? ", in the cluster they back up" : ", with a copy outside the cluster"}.`}
        </p>
      ) : null}

      {organizations.length === 0 ? (
        <p className="ac-empty">
          You are not a member of any organization yet. Create one, or ask an owner to invite {whoami.email ?? "you"}.
        </p>
      ) : (
        <div className="ac-card ac-table-wrap">
          <table className="ac-table">
            <caption className="ac-visually-hidden">Organizations you can see</caption>
            <thead>
              <tr>
                <th scope="col">Name</th>
                <th scope="col">Id</th>
                <th scope="col">Your role</th>
                <th scope="col" className="ac-num">
                  Projects
                </th>
                <th scope="col">State</th>
              </tr>
            </thead>
            <tbody>
              {organizations.map((o) => (
                <tr key={o.id}>
                  <td>
                    <ConsoleLink to={`organizations/${encodeURIComponent(o.id)}`}>{o.name}</ConsoleLink>
                  </td>
                  <td>{o.id}</td>
                  <td>{o.role ? roleWords[o.role] : "Administrator (not a member)"}</td>
                  <td className="ac-num">{o.projects}</td>
                  <td>{o.disabled ? "Disabled" : "Active"}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}

      <section className="ac-card" aria-labelledby="installation">
        <h2 id="installation">This installation</h2>
        <dl className="ac-facts">
          <dt>Platform version</dt>
          <dd>{installation.platformVersion}</dd>
          <dt>Cloud</dt>
          <dd>{cloud ? `${cloud.provider}, account ${cloud.account}` : "None: everything is served by the installation itself"}</dd>
          {cloud ? (
            <>
              <dt>Location</dt>
              <dd>{cloud.location}</dd>
            </>
          ) : null}
          {cloud?.kmsKey ? (
            <>
              <dt>Wrapping key</dt>
              <dd>{cloud.kmsKey}</dd>
            </>
          ) : null}
          {installation.secrets ? (
            <>
              <dt>Secrets kept in</dt>
              <dd>{secretBackendWords[installation.secrets.backend] ?? installation.secrets.backend}</dd>
              <dt>Record of reads kept for</dt>
              <dd>{installation.secrets.recordRetention}</dd>
              <dt>Access log</dt>
              <dd>{installation.secrets.auditLog}</dd>
            </>
          ) : null}
          {installation.broker ? (
            <>
              <dt>Broker</dt>
              <dd>{brokerWords(installation.broker)}</dd>
            </>
          ) : null}
          {installation.retention ? (
            <>
              <dt>Longest topic retention</dt>
              <dd>{retentionWords(installation.retention)}</dd>
            </>
          ) : null}
        </dl>
      </section>

      {sharedRestores ? <SharedHost restores={sharedRestores} chosen={sharedRestore} /> : null}
    </Page>
  );
}

/**
 * The shared database host (feature 071): its restores, what each project's services hold in one, and
 * the switch of every project on it, there and back.
 */
function SharedHost({ restores, chosen }: { restores: SharedRestoreView[]; chosen: SharedRestoreView | null }) {
  const { shows } = useConsole();
  const refusal = useRefusal("shared-restore");
  const switchable = chosen?.phase === "Verified" || chosen?.phase === "InUse";
  return (
    <section className="ac-card" aria-labelledby="shared-host">
      <h2 id="shared-host">The shared database host</h2>
      <p>
        Every project without a database host of its own is on it, so it is restored for all of them at once: beside the one in use, which
        nothing changes until the projects are switched.
      </p>
      {restores.length === 0 ? (
        <p className="ac-empty">It has never been restored.</p>
      ) : (
        <ul className="ac-topics" aria-label="Restores of the shared database host">
          {restores.map((r) => (
            <li key={r.name} data-shared-restore={r.name}>
              <ConsoleLink to={`?restore=${encodeURIComponent(r.name)}`}>{r.name}</ConsoleLink>: to {when(r.moment)}, {r.phase}
            </li>
          ))}
        </ul>
      )}
      {chosen ? (
        <div data-chosen-restore={chosen.name}>
          <h3>{chosen.name}</h3>
          <ul className="ac-topics" aria-label="What each project holds in it">
            {chosen.projects.map((p) => (
              <li key={p.project}>
                {p.project}: {p.phase}
                {p.detail ? `, ${p.detail}` : ""}
                {p.services.map((s) => `; ${s.name} ${s.present ? `${s.journalRows} events` : "had no database"}`).join("")}
              </li>
            ))}
          </ul>
          {switchable && shows("installation.database-switch") ? (
            <div className="ac-inline">
              <ConsoleForm intent="shared-switch">
                <input type="hidden" name="to" value={chosen.name} />
                <Submit intent="shared-switch">Switch every project to it</Submit>
              </ConsoleForm>
              <ConsoleForm intent="shared-switch">
                <input type="hidden" name="to" value="shared" />
                <Submit intent="shared-switch">Switch every project back</Submit>
              </ConsoleForm>
            </div>
          ) : null}
          <Refused intent="shared-switch" />
        </div>
      ) : null}
      {shows("installation.database-restore") ? (
        <details className="ac-more" open={refusal !== undefined || undefined}>
          <summary>Restore the shared database host</summary>
          <ConsoleForm intent="shared-restore" className="ac-form">
            <Field label="Moment" name="moment" placeholder="2026-12-19T09:20:00Z" autoComplete="off" defaultValue={refusal?.values.moment} hint="RFC 3339. One that cannot be reached is refused with the earliest and latest that can." />
            <Refused intent="shared-restore" />
            <div>
              <Submit intent="shared-restore">Restore it</Submit>
            </div>
          </ConsoleForm>
        </details>
      ) : null}
    </section>
  );
}

/** The installation's broker (spec 057), in words; a node count the control plane was not told is said so. */
function brokerWords(broker: InstallationBroker): string {
  const nodes = broker.nodes === undefined ? "nodes not stated" : `${broker.nodes} ${broker.nodes === 1 ? "node" : "nodes"}`;
  return `${nodes}; a topic gets ${broker.defaultCopies} ${broker.defaultCopies === 1 ? "copy" : "copies"}, ${broker.minInSync} in sync, by default`;
}

/** The longest retention a topic may be given (spec 057), in words. */
function retentionWords(retention: InstallationRetention): string {
  if (retention.longest !== undefined) return retention.longest;
  return retention.unbounded ? "Unbounded" : "Not stated";
}

/** The installation's secret store (feature 038), in words; an unknown backend is shown as it is named. */
const secretBackendWords: Record<string, string> = {
  postgres: "Postgres: each service's own database",
  "secret-manager": "Google Secret Manager",
};

export const ErrorBoundary = ConsoleErrorBoundary;
