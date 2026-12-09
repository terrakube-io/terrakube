import { test, expect } from "@playwright/test";

test("workspace general settings expose execution modes and save changes", async ({ page }) => {
  await page.goto("/organizations");
  await page.getByRole("link", { name: "Open organization simple", exact: true }).click();
  // Opening an organization lands on its overview; the workspace list is one click away.
  await expect(page).toHaveURL(/\/organizations\/[^/]+\/overview/);
  await page.getByRole("link", { name: "Workspaces", exact: true }).first().click();
  await expect(page).toHaveURL(/\/organizations\/[^/]+\/workspaces/);
  // First workspace in the list: its link ends with the workspace UUID.
  const findWorkspacePath = () =>
    page
      .locator("a[href*='/workspaces/']")
      .evaluateAll((links) =>
        links.map((a) => a.getAttribute("href") ?? "").find((href) => /\/workspaces\/[0-9a-f-]{36}$/.test(href))
      );
  await expect.poll(findWorkspacePath).toBeTruthy();
  const workspacePath = await findWorkspacePath();

  await page.goto(`${workspacePath}/settings/general`);
  await expect(page.getByRole("heading", { name: "General settings" })).toBeVisible();

  await expect(page.getByRole("radio", { name: /Organization default|Project default/ })).toBeVisible();
  await expect(page.getByRole("radio", { name: /Agent \(custom\)/ })).toBeVisible();
  await expect(page.getByRole("radio", { name: /Local \(custom\)/ })).toBeVisible();

  const description = page.getByLabel("Description");
  const original = await description.inputValue();
  try {
    await description.fill(`${original} (e2e)`);
    await page.getByRole("button", { name: "Save settings" }).click();
    await expect(page.getByText("Workspace updated successfully")).toBeVisible();
    await page.reload();
    await expect(page.getByLabel("Description")).toHaveValue(`${original} (e2e)`);
  } finally {
    await page.getByLabel("Description").fill(original);
    await page.getByRole("button", { name: "Save settings" }).click();
    await expect(page.getByText("Workspace updated successfully").last()).toBeVisible();
  }
});
