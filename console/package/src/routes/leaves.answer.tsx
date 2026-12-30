/**
 * Where a person answers a service that asks leave to act as them (feature 073). The address a
 * service is given opens here with the code in it; without one, the page asks for it. The person
 * signs in first, sees who asks, what it may do, for what and until when, and gives the leave or
 * declines. A code that is not open to them is one answer, whatever is the matter with it.
 */
import { redirect, useLoaderData, type ActionFunctionArgs, type LoaderFunctionArgs, type MetaFunction } from "react-router";
import { act, guard, pageData, text, useConsoleContext, withShell } from "../context.ts";
import { ControlPlaneError } from "../client/errors.ts";
import type { LeaveAsked } from "../client/schemas.ts";
import { ConsoleErrorBoundary } from "../ui/errors.tsx";
import { ConsoleLink, Field, Submit, ConsoleForm, useConsole, when } from "../ui/console.tsx";
import { oneLine } from "../ui/one-line.ts";
import { button } from "../ui/primitives/button.ts";
import { Page } from "../ui/shell.tsx";
import { Refused } from "../ui/refused.tsx";

export const meta: MetaFunction = () => [{ title: "A service asks to act as you · ankka" }];

/** A code as it is sent: the spaces a person may type in it say nothing. */
const typed = (code: string | null) => (code ?? "").replace(/\s+/g, "");

export async function loader({ request, context }: LoaderFunctionArgs) {
  const ctx = useConsoleContext(context);
  const query = new URL(request.url).searchParams;
  const code = typed(query.get("code"));
  const answered = query.get("answered");
  return guard(ctx, async () => {
    const page = withShell(await pageData(ctx), { area: "leaves", crumbs: [{ label: "Leaves", to: "leaves" }, { label: "Answer a service" }] });
    let asked: LeaveAsked | undefined;
    let closed: string | undefined;
    if (code !== "") {
      try {
        asked = await ctx.client.leaveAsked(code);
      } catch (e) {
        // Shown on this page, beside the field to try another: not a page that is lost.
        if (!(e instanceof ControlPlaneError) || (e.status !== 404 && e.status !== 429 && e.status !== 403)) throw e;
        closed = e.reason;
      }
    }
    return { console: page, code, asked, closed, answered: answered === "given" || answered === "declined" ? answered : undefined };
  });
}

export async function action({ request, context }: ActionFunctionArgs) {
  const ctx = useConsoleContext(context);
  const form = await request.formData();
  const intent = text(form, "intent");
  const code = typed(text(form, "code"));
  return act(ctx, intent, form, async () => {
    try {
      switch (intent) {
        case "leave-give":
          await ctx.client.giveLeave(code);
          return redirect(ctx.href("leaves/answer?answered=given"));
        case "leave-decline":
          await ctx.client.declineLeave(code);
          return redirect(ctx.href("leaves/answer?answered=declined"));
        default:
          throw new Response(`unknown operation '${intent}'`, { status: 400 });
      }
    } catch (e) {
      // No longer open, or asked too often: the page with that code says which.
      if (e instanceof ControlPlaneError && (e.status === 404 || e.status === 429)) return redirect(ctx.href(`leaves/answer?code=${encodeURIComponent(code)}`));
      throw e;
    }
  });
}

export default function AnswerLeave() {
  const { code, asked, closed, answered } = useLoaderData<typeof loader>();
  const { principal, shows, href } = useConsole();
  const name = principal?.name ?? principal?.email ?? principal?.subject ?? "you";
  if (answered) {
    return (
      <Page>
        <h1>{answered === "given" ? "You gave the leave" : "You declined"}</h1>
        <p className="ac-lede" role="status">
          {answered === "given" ? "The service can act as you until the leave ends. You can end it at any time." : "The service was told, and can do nothing as you."}
        </p>
        <p>
          <ConsoleLink to="leaves">Your leaves</ConsoleLink>
        </p>
      </Page>
    );
  }
  if (!asked) {
    return (
      <Page>
        <h1>Answer a service that asks to act as you</h1>
        <p className="ac-lede">Enter the code the service showed you. You see what it asks before you answer.</p>
        {closed ? (
          <div className="ac-notice" role="alert">
            <p>{closed}</p>
          </div>
        ) : null}
        <form method="get" action={href("leaves/answer")} className="ac-form">
          <Field label="Code" name="code" required autoComplete="off" autoCapitalize="characters" spellCheck={false} placeholder="WDJB-MJHT" defaultValue={closed ? code : undefined} />
          <div>
            <button type="submit" className={button({ variant: "primary" })}>
              Show what it asks
            </button>
          </div>
        </form>
      </Page>
    );
  }
  const changes = asked.allows === "change";
  return (
    <Page>
      <h1>
        <code>{asked.service}</code> asks to {changes ? "change things" : "act"} as you
      </h1>
      <p className="ac-lede">You are signed in as {name}. If you did not start this with the service, decline.</p>
      {changes ? (
        <section className="ac-card ac-leave-changes" aria-labelledby="changes" data-changes-at>
          <h2 id="changes">
            <span aria-hidden="true">⚠ </span>This leave allows changes
          </h2>
          <p>Change things at:</p>
          <ul>
            {asked.services.map((s) => (
              <li key={`${s.project}/${s.name}`}>
                <code>{s.name}</code> of <code>{s.project}</code>
              </li>
            ))}
          </ul>
          <p>It can also read there. It reaches nothing else.</p>
        </section>
      ) : null}
      <dl className="ac-card ac-facts" data-leave-asked>
        <dt>Service</dt>
        <dd data-service>
          <code>{asked.service}</code> of the project <code>{asked.project}</code>, in the organization <code>{asked.organization}</code>
        </dd>
        <dt>What it may do</dt>
        <dd data-allows={asked.allows}>
          {asked.allows === "read"
            ? "Read what you may read. It changes nothing."
            : changes
              ? "Change what you may change, at the services listed above"
              : `${asked.allows} (this version does not know what that allows)`}
        </dd>
        {changes ? null : (
          <>
            <dt>Where</dt>
            <dd data-reach>{asked.organizations ? `Only in ${asked.organizations.join(", ")}` : "In every organization you are a member of"}</dd>
          </>
        )}
        <dt>What for</dt>
        <dd data-reference>
          <code>{oneLine(asked.reference)}</code>
        </dd>
        <dt>Until</dt>
        <dd data-until={asked.until}>{when(asked.until)}, or until you end it</dd>
      </dl>
      <div className="ac-ops">
        {shows("leave.give") ? (
          <ConsoleForm intent="leave-give">
            <input type="hidden" name="code" value={code} />
            <Submit intent="leave-give" primary>
              Give leave
            </Submit>
          </ConsoleForm>
        ) : null}
        {shows("leave.decline") ? (
          <ConsoleForm intent="leave-decline">
            <input type="hidden" name="code" value={code} />
            <Submit intent="leave-decline">Decline</Submit>
          </ConsoleForm>
        ) : null}
      </div>
      <Refused intent="leave-give" />
      <Refused intent="leave-decline" />
    </Page>
  );
}

export const ErrorBoundary = ConsoleErrorBoundary;
