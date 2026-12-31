import { test, expect } from "@playwright/test";

test("saved views keep keyboard focus on a phone", async ({ page }) => {
  await page.setViewportSize({ width: 320, height: 844 });
  // Use the simple-governance demo organisation. Only browser preferences change.
  await page.goto(
    "/organizations/70000000-0000-0000-0000-000000000001/projects?sort=-name",
  );

  await page.getByRole("button", { name: /Views/ }).press("Enter");
  await page
    .getByRole("menuitem", { name: /Save current view/ })
    .press("Enter");
  // The Enter that opened the dialog must not also activate its Close button.
  const input = page.getByLabel("View name");
  await expect(input).toBeFocused();
  const name = "W".repeat(40);
  await input.fill(name);
  await input.press("Enter");

  const applied = page.getByRole("button", { name: new RegExp(name) });
  await expect(applied).toBeVisible();
  const overflow = () =>
    page
      .locator(".app-content-scroll")
      .evaluate((el) => el.scrollWidth > el.clientWidth);
  expect(await overflow()).toBe(false);
  await applied.press("Enter");
  await page.getByRole("menuitem", { name: /Delete a view/ }).press("Enter");

  const dialog = page.getByRole("dialog", { name: "Delete a saved view" });
  const remove = dialog.getByRole("button", { name: `Delete view ${name}` });
  await remove.press("Enter");
  const undo = dialog.getByRole("button", { name: "Undo" });
  await expect(undo).toBeFocused();
  await expect(undo).toHaveAccessibleDescription(`Deleted ${name}`);
  await page.keyboard.press("Enter");
  await expect(remove).toBeFocused();
  await page.keyboard.press("Escape");
  await expect(dialog).toBeHidden();
  await expect(applied).toBeVisible();
  expect(await overflow()).toBe(false);
});
