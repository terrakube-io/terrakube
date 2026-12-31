import { test, expect } from "@playwright/test";

test.use({ viewport: { width: 390, height: 844 } });

// The simple-governance demo project is also used by workspace-compact.spec.ts.
const project =
  "/organizations/70000000-0000-0000-0000-000000000001/projects/70000000-0000-0000-0000-000000000020";

for (const width of [320, 390]) {
  test(`project settings, access and variables fit a ${width}px phone`, async ({
    page,
  }) => {
    await page.setViewportSize({ width, height: 844 });
    const pageWidth = () =>
      page.evaluate(() => document.documentElement.scrollWidth);

    await page.goto(`${project}/settings`);
    await expect(
      page.getByRole("button", { name: "Apply to existing workspaces" }),
    ).toBeVisible();
    expect(await pageWidth()).toBeLessThanOrEqual(width);

    const gaps = await page.locator(".project-page-actions").evaluate((row) => {
      const title = document.querySelector(".page-wrapper-title")!;
      const settings = document.querySelector(".project-settings-panel")!;
      const actions = row.getBoundingClientRect();
      return {
        above:
          actions.top - title.parentElement!.getBoundingClientRect().bottom,
        below: settings.getBoundingClientRect().top - actions.bottom,
      };
    });
    expect(gaps.above).toBeGreaterThanOrEqual(8);
    expect(gaps.below).toBeGreaterThanOrEqual(12);

    await page
      .getByRole("button", { name: "Your access in this project" })
      .click();
    await expect(page.locator(".access-chip-panel")).toBeVisible();
    expect(await pageWidth()).toBeLessThanOrEqual(width);

    await page.goto(`${project}/variables`);
    await expect(page.getByLabel("Collection to attach")).toBeVisible();
    await expect(page.getByLabel("Workspace", { exact: true })).toBeVisible();
    // The tables can scroll independently. The page itself must stay in view.
    await expect(page.locator(".project-settings-panel table")).toBeVisible();
    expect(await pageWidth()).toBeLessThanOrEqual(width);
  });
}

test("settings stay usable at phone width with the navigation in a drawer", async ({
  page,
}) => {
  await page.goto("/organizations");
  await page
    .getByRole("link", { name: "Open organization simple", exact: true })
    .click();
  const orgId = page.url().match(/organizations\/([^/]+)\//)![1];

  await page.goto(`/organizations/${orgId}/settings`);
  await expect(
    page.getByRole("heading", { name: "General settings" }),
  ).toBeVisible();

  // The sidebar no longer takes width: no horizontal overflow, full-width fields.
  expect(
    await page.evaluate(() => document.documentElement.scrollWidth),
  ).toBeLessThanOrEqual(390);
  expect(
    (await page.getByLabel("Name", { exact: true }).boundingBox())!.width,
  ).toBeGreaterThanOrEqual(300);

  // The section list lives in a drawer behind a labelled toggle.
  const toggle = page.getByRole("button", { name: "Open navigation" });
  const teams = page.getByRole("link", { name: "Teams" });
  await expect(teams).toBeHidden();
  await toggle.click();
  await expect(toggle).toHaveAttribute("aria-expanded", "true");
  await expect(page.getByRole("link", { name: "General" })).toHaveAttribute(
    "aria-current",
    "page",
  );

  await page.keyboard.press("Escape");
  await expect(teams).toBeHidden();
  await expect(toggle).toBeFocused();

  // The page behind the open drawer is inert: Tab cycles through the drawer only.
  await toggle.click();
  for (let i = 0; i < 30; i++) {
    await page.keyboard.press("Tab");
    expect(
      await page.evaluate(
        () =>
          document.activeElement === document.body ||
          Boolean(document.activeElement?.closest("#app-sidebar")),
      ),
    ).toBe(true);
  }

  await teams.click();
  await expect(page).toHaveURL(
    new RegExp(`/organizations/${orgId}/settings/teams$`),
  );
  await expect(teams).toBeHidden();
  await expect(toggle).toBeFocused();
});

test("a long module breadcrumb wraps inside the phone viewport", async ({
  page,
}) => {
  const org = "70000000-0000-0000-0000-000000000001";
  const id = "f775cb73-dc91-4c38-b530-22589d735dfd";
  const name = "network".repeat(9);
  // An empty module needs no registry downloads.
  await page.route(`**/organization/${org}/module/${id}**`, (route) =>
    route.fulfill({
      json: {
        data: {
          id,
          type: "module",
          attributes: {
            name,
            provider: "aws",
            registryPath: `simple-governance/${name}/aws`,
          },
        },
      },
    }),
  );
  await page.goto(`/organizations/${org}/registry/${id}`);
  const crumb = page.getByRole("link", { name, exact: true });
  await expect(crumb).toBeVisible();
  await crumb.focus();
  await expect(crumb).toBeFocused();
  expect(
    await crumb.evaluate((el) => el.scrollHeight <= el.clientHeight),
  ).toBe(true);
  expect(
    await page
      .locator(".app-content-scroll")
      .evaluate((el) => el.scrollWidth <= el.clientWidth),
  ).toBe(true);
});

test("the workspaces list fits a phone: actions wrap, rows wrap inside their card", async ({
  page,
}) => {
  await page.goto("/organizations");
  await page.evaluate(() =>
    localStorage.setItem("terrakube.listViewMode", "compact"),
  );
  await page
    .getByRole("link", { name: "Open organization simple", exact: true })
    .click();
  // At phone width the organization's navigation lives in a drawer.
  await expect(page).toHaveURL(/\/organizations\/[^/]+\/overview/);
  await page.getByRole("button", { name: "Open navigation" }).click();
  await page.getByRole("link", { name: "Workspaces", exact: true }).click();
  await expect(page.getByRole("heading", { name: "Workspaces" })).toBeVisible();
  await expect(page.locator(".workspace-row").first()).toBeVisible();

  expect(
    await page.evaluate(() => document.documentElement.scrollWidth),
  ).toBeLessThanOrEqual(390);
  const create = (await page
    .getByRole("link", { name: "New workspace" })
    .boundingBox())!;
  expect(create.x + create.width).toBeLessThanOrEqual(390 - 16);
  await expect(page.locator(".workspace-list-header")).toBeHidden();
  expect(
    await page
      .locator(".workspace-list")
      .evaluate((el) => el.scrollWidth <= el.clientWidth),
  ).toBe(true);
});
