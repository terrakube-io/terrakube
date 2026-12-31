import { test, expect } from "@playwright/test";

// The simple-governance demo has both engines and workspaces assigned to projects.
const org = "/organizations/70000000-0000-0000-0000-000000000001";

const project = `${org}/projects/70000000-0000-0000-0000-000000000020`;

test.use({ viewport: { width: 1728, height: 1000 } });

for (const list of [
  { scope: "organization", path: `${org}/workspaces`, name: "tf-pwd-advisory" },
  {
    scope: "project",
    path: `${project}/workspaces`,
    name: "tofu-pwd-advisory",
  },
]) {
  test(`compact ${list.scope} rows keep the name, version and source on one line`, async ({
    page,
  }) => {
    await page.goto(list.path);
    const row = page.locator(".workspace-row").filter({
      has: page.getByRole("link", { name: `Open workspace ${list.name}`, exact: true }),
    });
    await expect(row).toBeVisible();
    await expect(page.getByRole("button", { name: "Version", exact: true })).toBeVisible();
    await expect(page.getByRole("button", { name: "Source", exact: true })).toBeVisible();

    // Allow for the small difference between the text and icon baselines.
    const cells = await row
      .locator(".workspace-name, .workspace-col-version, .workspace-source-link")
      .evaluateAll((elements) =>
        elements.map((element) => {
          const { top, height } = element.getBoundingClientRect();
          return top + height / 2;
        }),
      );
    expect(cells).toHaveLength(3);
    expect(Math.max(...cells) - Math.min(...cells)).toBeLessThan(3);
    expect((await row.boundingBox())!.height).toBeLessThanOrEqual(48);
  });
}

test("project workspaces still offer page selection on a phone", async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await page.goto(`${project}/workspaces`);
  const all = page.getByRole("checkbox", { name: "Select this page" });
  await all.check();
  await expect(
    page.getByRole("checkbox", { name: "Select tofu-pwd-advisory", exact: true }),
  ).toBeChecked();
  expect(
    await page.locator(".workspace-list").evaluate((list) => list.scrollWidth <= list.clientWidth),
  ).toBe(true);
});

for (const width of [320, 390, 768]) {
  test(`compact Projects keeps names readable at ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 844 });
    await page.goto(`${org}/projects?view=table`);
    const table = page.locator(".projects-table:not(.project-unassigned-table)");
    const name = table.locator(".project-name-cell a").first();
    await expect(name).toBeVisible();
    const dimensions = await name.evaluate((link) => {
      const cell = link.closest("td")!;
      const content = cell.closest(".ant-table-content")!;
      const page = document.querySelector(".app-content-scroll")!;
      return {
        column: cell.clientWidth,
        scrollable: content.scrollWidth > content.clientWidth,
        pageOverflow: page.scrollWidth - page.clientWidth,
      };
    });
    expect(dimensions.column).toBeGreaterThanOrEqual(160);
    expect(dimensions.scrollable).toBe(true);
    expect(dimensions.pageOverflow).toBe(0);
  });
}
