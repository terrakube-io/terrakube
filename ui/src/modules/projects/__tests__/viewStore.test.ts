import {
  MAX_SAVED_VIEWS,
  addView,
  loadViews,
  removeView,
  validateViewName,
  viewQuery,
  viewStorageKey,
} from "../viewStore";

const scope = (orgid: string) => ({ account: "alice", orgid });

describe("saved views", () => {
  beforeEach(() => localStorage.clear());

  it("keeps only what is listed, not the page, size or layout", () => {
    const params = new URLSearchParams("q=pay&chip=attention&sort=-name&page=3&size=50&view=table");
    expect(viewQuery(params)).toBe("q=pay&chip=attention&sort=-name");
  });

  it("saves, lists per organization and deletes", () => {
    addView(scope("org-a"), "Failing", "chip=attention");
    addView(scope("org-b"), "Stale", "chip=stale");

    expect(loadViews(scope("org-a"))).toEqual([{ name: "Failing", query: "chip=attention" }]);
    expect(loadViews(scope("org-b"))).toEqual([{ name: "Stale", query: "chip=stale" }]);
    expect(removeView(scope("org-a"), "Failing")).toEqual({
      views: [],
      changed: { name: "Failing", query: "chip=attention" },
    });
    expect(loadViews(scope("org-b"))).toHaveLength(1);
  });

  it("rejects empty, long, duplicate (any case) and too many names", () => {
    const views = [{ name: "Failing", query: "chip=attention" }];
    expect(validateViewName("  ", views)).toMatch(/name/);
    expect(validateViewName("x".repeat(41), views)).toMatch(/40/);
    expect(validateViewName("failing", views)).toMatch(/exists/);
    expect(validateViewName("New", views)).toBeNull();
    const full = Array.from({ length: MAX_SAVED_VIEWS }, (_, i) => ({ name: `v${i}`, query: "q=a" }));
    expect(validateViewName("one more", full)).toMatch(/up to/);
  });

  it("does not add a view that fails validation", () => {
    addView(scope("org"), "Failing", "chip=attention");
    expect(addView(scope("org"), "FAILING", "chip=stale").views).toHaveLength(1);
  });

  it("survives corrupt storage and strips unknown keys on load", () => {
    localStorage.setItem(viewStorageKey(scope("org")), "{not json");
    expect(loadViews(scope("org"))).toEqual([]);
    localStorage.setItem(
      viewStorageKey(scope("org")),
      JSON.stringify([{ name: "A", query: "q=x&page=9" }, { name: 5 }, null])
    );
    expect(loadViews(scope("org"))).toEqual([{ name: "A", query: "q=x" }]);
  });
});
