/**
 * The leaves the signed-in person has given (feature 073): each service that may act as them, what
 * for, until when, and an end to it. A leave that has ended is listed for ninety days with how.
 */
import { redirect, useLoaderData, type ActionFunctionArgs, type LoaderFunctionArgs, type MetaFunction } from "react-router";
import { act, guard, pageData, text, useConsoleContext, withShell } from "../context.ts";
import { ConsoleErrorBoundary } from "../ui/errors.tsx";
import { ConsoleForm, ConsoleLink, Submit, useConsole, when } from "../ui/console.tsx";
import { Page } from "../ui/shell.tsx";
import { Refused } from "../ui/refused.tsx";

export const meta: MetaFunction = () => [{ title: "Your leaves · ankka" }];

export async function loader({ request, context }: LoaderFunctionArgs) {
  const ctx = useConsoleContext(context);
  return guard(ctx, async () => {
    const [leaves, page] = await Promise.all([ctx.client.leaves(), pageData(ctx)]);
    // One leave's counts are read when the page names it, never every leave's.
    const asked = new URL(request.url).searchParams.get("reads");
    const reads = asked && leaves.some((l) => l.id === asked) ? await ctx.client.leaveReads(asked) : null;
    return { console: withShell(page, { area: "leaves", crumbs: [{ label: "Leaves" }] }), leaves, reads };
  });
}

export async function action({ request, context }: ActionFunctionArgs) {
  const ctx = useConsoleContext(context);
  const form = await request.formData();
  const intent = text(form, "intent");
  return act(ctx, intent, form, async () => {
    if (intent !== "leave-end") throw new Response(`unknown operation '${intent}'`, { status: 400 });
    await ctx.client.endLeave(text(form, "leave"));
    return redirect(ctx.href("leaves"));
  });
}

/** How a leave ended, in words; an ending this console does not know is shown as it came. */
const endings: Record<string, string> = {
  service: "by the service",
  person: "by you",
  bound: "at its bound",
  "with-service": "with its service",
  refused: "by a refusal of acting for people",
};

export default function Leaves() {
  const { leaves, reads } = useLoaderData<typeof loader>();
  const read = leaves.find((l) => l.id === reads?.leave);
  const { shows } = useConsole();
  return (
    <Page>
      <h1>Your leaves</h1>
      <p className="ac-lede">
        A leave lets one service act as you, for a while. End one here at any time; a service that shows you a code is answered <ConsoleLink to="leaves/answer">on its own page</ConsoleLink>.
      </p>
      <section className="ac-card" aria-label="Your leaves">
        {leaves.length === 0 ? (
          <p className="ac-empty">You have given no leave.</p>
        ) : (
          <div className="ac-table-wrap">
            <table className="ac-table">
              <caption className="ac-visually-hidden">Your leaves</caption>
              <thead>
                <tr>
                  <th scope="col">Service</th>
                  <th scope="col">What for</th>
                  <th scope="col">Allows</th>
                  <th scope="col">Given</th>
                  <th scope="col">Until</th>
                  <th scope="col">What it read</th>
                  <th scope="col">End</th>
                </tr>
              </thead>
              <tbody>
                {leaves.map((l) => (
                  <tr key={l.id} data-leave={l.id} data-ended={l.ended?.how}>
                    <td>
                      {l.service.name} of {l.service.project}
                    </td>
                    <td>{l.reference}</td>
                    <td>
                      {l.allows === "read" ? "Reading" : l.allows}
                      {l.organizations ? ` in ${l.organizations.join(", ")}` : ""}
                    </td>
                    <td>{when(l.givenAt)}</td>
                    <td>{l.ended ? `Ended ${endings[l.ended.how] ?? l.ended.how}, ${when(l.ended.at)}` : when(l.bound)}</td>
                    <td>
                      <ConsoleLink to={`leaves?reads=${encodeURIComponent(l.id)}`}>
                        Show<span className="ac-visually-hidden">{` what ${l.service.name} read for ${l.reference}`}</span>
                      </ConsoleLink>
                    </td>
                    <td>
                      {!l.ended && shows("leave.end") ? (
                        <ConsoleForm intent="leave-end">
                          <input type="hidden" name="leave" value={l.id} />
                          <Submit intent="leave-end" className="ac-button ac-button-small ac-button-danger" label={`End the leave of ${l.service.name} for ${l.reference}`}>
                            End
                          </Submit>
                        </ConsoleForm>
                      ) : null}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
        <Refused intent="leave-end" />
      </section>
      {reads && read ? (
        <section className="ac-card" aria-labelledby="reads" data-reads={read.id}>
          <h2 id="reads">
            What {read.service.name} read for {read.reference}
          </h2>
          {reads.readings.length === 0 ? (
            <p className="ac-empty">It has read nothing of the control plane under this leave.</p>
          ) : (
            <div className="ac-table-wrap">
              <table className="ac-table">
                <caption className="ac-visually-hidden">What was read under the leave</caption>
                <thead>
                  <tr>
                    <th scope="col">Reading</th>
                    <th scope="col" className="ac-num">
                      Answered
                    </th>
                    <th scope="col" className="ac-num">
                      Refused
                    </th>
                    <th scope="col">Last</th>
                  </tr>
                </thead>
                <tbody>
                  {reads.readings.map((r) => (
                    <tr key={r.reading}>
                      <td>
                        <code>{r.reading}</code>
                      </td>
                      <td className="ac-num">{r.answered}</td>
                      <td className="ac-num">{r.refused}</td>
                      <td>{when(r.last)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </section>
      ) : null}
    </Page>
  );
}

export const ErrorBoundary = ConsoleErrorBoundary;
