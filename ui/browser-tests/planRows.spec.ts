import { expect, test, type Page } from "@playwright/test";

const ROWS = 12_000;
const MAX_MOUNTED_ROWS = 100;
const lastAddress = `null_resource.item[${ROWS - 1}]`;
const farAddress = "null_resource.item[9000]";

const mountedRows = (page: Page) => page.locator(".resource-row-viewport-row");
const rowFor = (page: Page, address: string) => page.locator(`[data-resource-address="${address}"]`);

for (const layout of ["page", "nested"] as const) {
  test.describe(`plan rows, ${layout} scroll`, () => {
    test.beforeEach(async ({ page }) => {
      await page.goto(`/browser-tests/fixtures/plan-rows/index.html?layout=${layout}&rows=${ROWS}`);
      await expect(mountedRows(page).first()).toBeVisible();
    });

    const scrollToBottom = async (page: Page) => {
      await page.evaluate((nested) => {
        const scroller = nested
          ? (document.querySelector('[data-testid="scroll-panel"]') as HTMLElement)
          : document.scrollingElement!;
        scroller.scrollTop = scroller.scrollHeight;
        if (nested) {
          // Bring the panel itself into view too, as a user scrolling the page would.
          scroller.scrollIntoView({ block: "end" });
        }
      }, layout === "nested");
    };

    test("keeps the mounted row count bounded after layout", async ({ page }) => {
      await page.waitForTimeout(200);
      expect(await mountedRows(page).count()).toBeLessThan(MAX_MOUNTED_ROWS);

      await scrollToBottom(page);
      await expect(rowFor(page, lastAddress)).toBeVisible();
      expect(await mountedRows(page).count()).toBeLessThan(MAX_MOUNTED_ROWS);
    });

    test("scrolls to and expands the last row", async ({ page }) => {
      await scrollToBottom(page);
      const lastRow = rowFor(page, lastAddress);
      await expect(lastRow).toBeVisible();

      const toggle = lastRow.locator(".structured-plan-rowToggle");
      await toggle.click();
      await expect(toggle).toHaveAttribute("aria-expanded", "true");
      const panelId = await toggle.getAttribute("aria-controls");
      const panel = page.locator(`[id="${panelId}"]`);
      await panel.scrollIntoViewIfNeeded();
      await expect(panel).toBeVisible();
      await expect(panel).toContainText("trigger-11999");
    });

    test("navigates to a resource outside the mounted window", async ({ page }) => {
      await expect(rowFor(page, farAddress)).toHaveCount(0);

      const found = await page.evaluate((address) => window.navigateToResource(address), farAddress);

      expect(found).toBe(true);
      const row = rowFor(page, farAddress);
      await expect(row).toBeInViewport();
      expect(await mountedRows(page).count()).toBeLessThan(MAX_MOUNTED_ROWS);
    });

    test("reports a resource that isn't in the plan", async ({ page }) => {
      const found = await page.evaluate(() => window.navigateToResource("null_resource.missing"));
      expect(found).toBe(false);
    });
  });
}
