import { test, expect, body, ops, seedTenancy } from "../fixtures.ts";
import type { Locator, Page } from "@playwright/test";

/** Clicks and waits for the request to be answered: going on sooner would abandon it. */
async function post(page: Page, button: Locator) {
  await Promise.all([page.waitForResponse((r) => r.request().method() === "POST"), button.click()]);
}

// Feature 071: the shared database host is a platform administrator's to restore and to switch, for
// every project on it at once, and a managed database's credential any member's to issue again.

test("a platform administrator restores the shared database host, switches every project to it, and back", async ({
  page,
  target,
  signIn,
  unique,
  audit,
}) => {
  test.skip(target.kind !== "fake", "the shared database host is the fake's");
  const org = unique("shared-org");
  const project = unique("shared-proj");
  seedTenancy(target, { org, project });
  target.controlPlane!.seed({
    projects: [{ id: project, name: project, organizationId: org, managedHost: "shared" }],
    services: [{ projectId: project, name: "cart", database: "provisioned (managed)" }],
  });
  await signIn(page, "dev");
  const host = body(page).locator("section", { has: page.getByRole("heading", { name: "The shared database host" }) });

  await host.locator("summary", { hasText: "Restore the shared database host" }).click();
  await host.getByLabel("Moment").fill("2999-01-01T00:00:00Z");
  await post(page, host.getByRole("button", { name: "Restore it" }));
  await expect(host.getByText("can be restored between").first()).toBeVisible();

  await host.getByLabel("Moment").fill("2026-10-01T10:00:00Z");
  await post(page, host.getByRole("button", { name: "Restore it" }));
  const chosen = host.locator("[data-chosen-restore]");
  await expect(chosen).toContainText(`${project}: Verified`);
  await expect(chosen).toContainText("cart 1 events");
  await audit(page);

  await post(page, chosen.getByRole("button", { name: "Switch every project to it" }));
  await expect(chosen).toContainText(`${project}: InUse`);
  await post(page, chosen.getByRole("button", { name: "Switch every project back" }));
  await expect(host.locator("[data-shared-restore]").last()).toContainText("Verified");
});

test("nobody else is shown the shared database host", async ({ page, target, signIn, unique }) => {
  test.skip(target.kind !== "fake", "the shared database host is the fake's");
  const org = unique("shared-own-org");
  const project = unique("shared-own");
  seedTenancy(target, { org, project });
  target.controlPlane!.seed({ projects: [{ id: project, name: project, organizationId: org, managedHost: "shared" }] });
  await signIn(page, "owner");
  await expect(body(page).getByRole("heading", { name: "This installation" })).toBeVisible();
  await expect(body(page).getByRole("heading", { name: "The shared database host" })).toHaveCount(0);
});

test("a member issues a managed database's credential again, and one in the cluster has none to issue", async ({ page, target, signIn, unique, audit }) => {
  test.skip(target.kind !== "fake", "the managed database is the fake's");
  const org = unique("dbcred-org");
  const project = unique("dbcred-proj");
  seedTenancy(target, { org, project, service: "plain" });
  target.controlPlane!.seed({ services: [{ projectId: project, name: "cart", database: "provisioned (managed)" }] });
  await signIn(page, "member", `/projects/${project}/services/cart`);
  const again = ops(page).getByRole("button", { name: "Issue database credential again" });
  await audit(page);
  await post(page, again);
  await page.waitForURL(`${target.url}/projects/${project}/services/cart`);
  await page.goto(`${target.url}/projects/${project}/services/cart/history`);
  await expect(page.getByRole("table")).toContainText("Database credential issued again");
  await page.goto(`${target.url}/projects/${project}/services/plain`);
  await expect(ops(page).getByRole("button", { name: "Restart" })).toBeVisible();
  await expect(again).toHaveCount(0);
});
