/**
 * Feature 073's console scenarios (`features/leaves/giving.feature`, `ending.feature`): a person
 * answers a service that asks to act as them, signing in first, and ends a leave they gave. Every
 * case runs with scripts off as well. A test titled by a scenario proves it.
 */
import type { Target } from "../target.ts";
import { test, expect, seedTenancy, body } from "../fixtures.ts";

const letters = "BCDFGHJKLMNPQRSTVWXZ";

/** "smith" of a fresh project "meetings", which has asked the person for a leave. */
function smith(target: Target, unique: (prefix: string) => string, given?: string) {
  const org = unique("acme");
  const project = unique("meetings");
  const code = Array.from({ length: 8 }, () => letters[Math.floor(Math.random() * letters.length)]).join("").replace(/^(.{4})/, "$1-");
  seedTenancy(target, { org, project, service: "smith" });
  target.controlPlane!.seed({ leaves: [{ code, projectId: project, service: "smith", reference: "meeting-42", organizations: [org], givenBy: given }] });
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
