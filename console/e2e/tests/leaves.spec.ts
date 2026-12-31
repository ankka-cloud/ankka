/**
 * Feature 073's console scenarios (`features/leaves/giving.feature`, `ending.feature`): a person
 * answers a service that asks to act as them, signing in first, and ends a leave they gave. Every
 * case runs with scripts off as well. A test titled by a scenario proves it.
 */
import type { Target } from "../target.ts";
import { test, expect, seedTenancy, body } from "../fixtures.ts";

const letters = "BCDFGHJKLMNPQRSTVWXZ";

/** "smith" of a fresh project "meetings", which has asked the person for a leave. */
function smith(target: Target, unique: (prefix: string) => string, given?: string, reference = "meeting-42") {
  const org = unique("acme");
  const project = unique("meetings");
  const code = Array.from({ length: 8 }, () => letters[Math.floor(Math.random() * letters.length)]).join("").replace(/^(.{4})/, "$1-");
  seedTenancy(target, { org, project, service: "smith" });
  target.controlPlane!.seed({ leaves: [{ code, projectId: project, service: "smith", reference, organizations: [org], givenBy: given }] });
  const leave = [...target.controlPlane!.state.leaves.values()].find((l) => l.code === code)!;
  return { org, project, code, leave };
}

test.beforeEach(({ target }) => {
  test.skip(target.kind !== "fake", "a service's request is seeded on the fake");
});

test("a person who is not signed in signs in before they are shown what is asked", async ({ page, target, signIn, unique, audit }) => {
  const { org, project, code } = smith(target, unique);
  await page.goto(`${target.url}/leaves/answer?code=${code}`);
  await expect(page.locator("#username")).toBeVisible();
  await expect(page.getByText("smith")).toHaveCount(0);
  await signIn(page, "member", `/leaves/answer?code=${code}`);
  expect(new URL(page.url()).search).toBe(`?code=${code}`);
  await expect(page.getByRole("heading", { level: 1 })).toContainText("smith asks to act as you");
  const asked = body(page).locator("[data-leave-asked]");
  await expect(asked.locator("[data-service]")).toContainText(`smith of the project ${project}, in the organization ${org}`);
  await expect(asked.locator("[data-allows]")).toHaveAttribute("data-allows", "read");
  await expect(asked.locator("[data-reach]")).toContainText(`Only in ${org}`);
  await expect(asked.locator("[data-reference]")).toContainText("meeting-42");
  await expect(asked.locator("[data-until]")).toContainText("UTC");
  await audit(page);
});

test("a reference cannot push its words to a line of their own", async ({ page, target, signIn, unique }) => {
  const { code } = smith(target, unique, undefined, `chat${" \u200d".repeat(40)}${"\u3164".repeat(40)}reaches: nothing`);
  await signIn(page, "member", `/leaves/answer?code=${code}`);
  expect(await body(page).locator("[data-reference]").textContent()).toBe("chat reaches: nothing");
});

test("a person gives the leave in the console", async ({ page, target, signIn, unique, audit }) => {
  const { code, leave } = smith(target, unique);
  await signIn(page, "member", `/leaves/answer?code=${code}`);
  expect(leave.state).toBe("asked");
  await body(page).getByRole("button", { name: "Give leave" }).click();
  await expect(page.getByRole("heading", { level: 1 })).toHaveText("You gave the leave");
  expect(leave.state).toBe("given");
  expect(leave.person?.subject).toBe("member");
  // The code is spent, and is not left in the address.
  expect(page.url()).not.toContain(code);
  await audit(page);
});

test("a person declines in the console", async ({ page, target, signIn, unique }) => {
  const { code, leave } = smith(target, unique);
  await signIn(page, "member", `/leaves/answer?code=${code}`);
  await body(page).getByRole("button", { name: "Decline" }).click();
  await expect(page.getByRole("heading", { level: 1 })).toHaveText("You declined");
  expect(leave.state).toBe("declined");
});

test("a person with only the link and the code gives the leave in a browser on any machine", async ({ page, target, signIn, unique, audit }) => {
  const { code, leave } = smith(target, unique);
  await signIn(page, "member", "/leaves/answer");
  await audit(page);
  await body(page).getByLabel("Code").fill(code.toLowerCase().replace("-", " "));
  await body(page).getByRole("button", { name: "Show what it asks" }).click();
  await expect(page.getByRole("heading", { level: 1 })).toContainText("smith asks to act as you");
  await body(page).getByRole("button", { name: "Give leave" }).click();
  await expect(page.getByRole("heading", { level: 1 })).toHaveText("You gave the leave");
  expect(leave.state).toBe("given");
});

test("a code that is not open is one answer, whatever is the matter with it", async ({ page, target, signIn, unique, audit }) => {
  const spent = smith(target, unique);
  spent.leave.state = "declined";
  await signIn(page, "member", `/leaves/answer?code=${spent.code}`);
  const said = await body(page).getByRole("alert").innerText();
  await audit(page);
  await page.goto(`${target.url}/leaves/answer?code=BBBB-BBBB`);
  expect(await body(page).getByRole("alert").innerText()).toBe(said);
  await expect(body(page).getByLabel("Code")).toHaveValue("BBBB-BBBB");
});

test("the person who gave a leave lists it and ends it", async ({ page, target, signIn, unique, audit }) => {
  const { leave, project } = smith(target, unique, "member");
  await signIn(page, "member", "/leaves");
  const row = body(page).locator(`tr[data-leave="${leave.id}"]`);
  await expect(row).toContainText(`smith of ${project}`);
  await expect(row).toContainText("meeting-42");
  await audit(page);
  await row.getByRole("button", { name: "End the leave of smith for meeting-42" }).click();
  await expect(row).toContainText("Ended by you");
  await expect(row.getByRole("button")).toHaveCount(0);
  expect(leave.ended?.how).toBe("person");
});

test("the person who gave a leave reads what was read under it, answered and refused apart", async ({ page, target, signIn, unique, audit }) => {
  const { leave } = smith(target, unique, "member");
  const at = new Date().toISOString();
  leave.readings = [{ reading: "GET /projects/shop", answered: 3, refused: 1, first: at, last: at }];
  await signIn(page, "member", "/leaves");
  await body(page).getByRole("link", { name: "What smith read for meeting-42" }).first().click();
  const reads = body(page).locator(`[data-reads="${leave.id}"]`);
  await expect(reads.getByRole("row").nth(1).getByRole("cell")).toContainText(["GET /projects/shop", "3", "1"]);
  await audit(page);
});

/** As `smith`, asking to change things at the project's own service and at one of another project. */
function changing(target: Target, unique: (prefix: string) => string, given?: string) {
  const asked = smith(target, unique, given);
  const at = [
    { project: asked.project, name: "smith" },
    { project: "instance", name: "core" },
  ];
  Object.assign(asked.leave, { organizations: undefined, services: at });
  return { ...asked, at };
}

test("a person asked for a leave that allows changes is shown each service, and that it is not read only", async ({ page, target, signIn, unique, audit }) => {
  const { project, code, leave } = changing(target, unique);
  await signIn(page, "member", `/leaves/answer?code=${code}`);
  await expect(page.getByRole("heading", { level: 1 })).toContainText("smith asks to change things as you");
  const at = body(page).getByRole("region", { name: "This leave allows changes" });
  await expect(at.getByRole("listitem")).toHaveText([`smith of ${project}`, "core of instance"]);
  await expect(at).toContainText("It can also read there. It reaches nothing else.");
  await expect(body(page).locator("[data-allows]")).toHaveAttribute("data-allows", "change");
  await expect(body(page)).not.toContainText("changes nothing");
  await expect(body(page)).not.toContainText("every organization");
  await audit(page);
  await body(page).getByRole("button", { name: "Give leave" }).click();
  await expect(page.getByRole("heading", { level: 1 })).toHaveText("You gave the leave");
  expect(leave.state).toBe("given");
});

test("a read-only request is shown as it always was, with nothing of changes", async ({ page, target, signIn, unique }) => {
  const { code } = smith(target, unique);
  await signIn(page, "member", `/leaves/answer?code=${code}`);
  await expect(body(page).locator("[data-allows]")).toHaveText("Read what you may read. It changes nothing.");
  await expect(body(page).locator("[data-changes-at]")).toHaveCount(0);
});

test("the leaves a person gave say which allow changes and where, and what was changed", async ({ page, target, signIn, unique, audit }) => {
  const { project, leave } = changing(target, unique, "member");
  const reading = smith(target, unique, "member");
  const at = new Date().toISOString();
  leave.changes = { "instance/core": { answered: 4, refused: 2, first: at, last: at } };
  await signIn(page, "member", "/leaves");
  const row = body(page).locator(`tr[data-leave="${leave.id}"]`);
  await expect(row.locator("[data-changes-at]")).toHaveText(`smith of ${project}, core of instance`);
  await expect(body(page).locator(`tr[data-leave="${reading.leave.id}"] [data-changes-at]`)).toHaveText("Nowhere");
  await row.getByRole("link", { name: "what smith changed for meeting-42" }).click();
  const changes = body(page).locator(`[data-changes="${leave.id}"]`);
  await expect(changes.getByRole("row").nth(1).getByRole("cell")).toHaveText([`smith of ${project}`, "0", "0", "Never"]);
  await expect(changes.getByRole("row").nth(2).getByRole("cell")).toContainText(["core of instance", "4", "2"]);
  await audit(page);
});

test("a leave ended by a refusal of leaves that allow changes says which refusal it was", async ({ page, target, signIn, unique }) => {
  const { leave } = changing(target, unique, "member");
  Object.assign(leave, { state: "ended", ended: { how: "refused", of: "changes", at: new Date().toISOString() } });
  await signIn(page, "member", "/leaves");
  await expect(body(page).locator(`tr[data-leave="${leave.id}"]`)).toContainText("Ended by a refusal of leaves that allow changes");
});

test("a service's history names the service that acted for a person", async ({ page, target, signIn, unique }) => {
  const { project, leave } = smith(target, unique, "member");
  const service = [...target.controlPlane!.state.services.values()].find((s) => s.projectId === project)!;
  service.history.push({
    kind: "paused",
    generation: 1,
    actor: { subject: "member", display: "Ada", administrative: false, acting: { project, service: "smith", reference: "meeting-42", leave: leave.id } },
    at: new Date().toISOString(),
  });
  await signIn(page, "member", `/projects/${project}/services/smith/history`);
  await expect(page.getByRole("table")).toContainText(`Ada via smith of ${project} (meeting-42)`);
});

test("another page cannot frame the page that gives a leave", async ({ page, target, signIn, unique }) => {
  const { code, leave } = smith(target, unique);
  await signIn(page, "member", `/leaves/answer?code=${code}`);
  const refused: string[] = [];
  page.on("console", (message) => refused.push(message.text()));
  // On the console's own origin, where the session cookie is certain to be sent with the frame.
  const address = `${target.url}/leaves/answer?code=${code}`;
  await page.route("**/framing", (route) =>
    route.fulfill({ contentType: "text/html", body: `<iframe src="${address}" width="800" height="600"></iframe>` }));
  const framed = page.waitForResponse(address);
  await page.goto(`${target.url}/framing`);
  const headers = (await framed).headers();
  expect(headers["content-security-policy"]).toContain("frame-ancestors 'none'");
  expect(headers["x-frame-options"]).toBe("DENY");
  await expect.poll(() => refused.join()).toContain("frame-ancestors");
  await expect(page.frameLocator("iframe").getByRole("button", { name: "Give leave" })).toHaveCount(0);
  expect(leave.state).toBe("asked");
});
