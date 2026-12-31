import { UserManager } from "oidc-client-ts";
import {
  clearWorkspaceTabsOnSignOut,
  initialWorkspaceTabs,
  MAX_WORKSPACE_TABS,
  moveWorkspaceTab,
  readWorkspaceTabs,
} from "../workspaceTabsStore";

const list = "/organizations/org-1/workspaces";
const storageKey = "terrakube.workspaceTabs.org-1";
const store = (value: unknown) => sessionStorage.setItem(storageKey, JSON.stringify(value));

describe("workspaceTabsStore", () => {
  beforeEach(() => sessionStorage.clear());

  it.each([
    ["no tabs", {}],
    ["a tab that is not an object", { tabs: [null], activeKey: "a" }],
    ["a tab without a page", { tabs: [{ key: "a" }], activeKey: "a" }],
    ["a tab without a key", { tabs: [{ path: list }], activeKey: "a" }],
    [
      "a page of another organization",
      { tabs: [{ key: "a", path: "/organizations/org-2/workspaces" }], activeKey: "a" },
    ],
    ["a page outside the section", { tabs: [{ key: "a", path: `${list}-other` }], activeKey: "a" }],
    ["a name that is not text", { tabs: [{ key: "a", path: list, title: {} }], activeKey: "a" }],
  ])("starts with a fresh tab when the saved ones have %s", (_, value) => {
    store(value);
    expect(initialWorkspaceTabs("org-1", list, () => "new")).toEqual({
      tabs: [{ key: "new", path: list }],
      activeKey: "new",
    });
  });

  it("keeps the saved tabs that are valid, once per key", () => {
    const tabs = [
      { key: "a", path: list },
      { key: "b", path: `${list}/ws-b/runs`, title: "payments" },
      { key: "c", path: `${list}?search=x` },
    ];
    store({ tabs: [tabs[0], null, tabs[1], { key: "a", path: `${list}/ws-a` }, tabs[2]], activeKey: "b" });
    expect(readWorkspaceTabs("org-1")).toEqual({ tabs, activeKey: "b" });
  });

  it.each([
    ["the tab of the page being opened", `${list}/ws-0`],
    ["the active tab", `${list}/ws-new`],
  ])("caps the restored tabs, keeping %s and the newest ones", (_, path) => {
    const tabs = Array.from({ length: MAX_WORKSPACE_TABS + 3 }, (_, i) => ({ key: `t${i}`, path: `${list}/ws-${i}` }));
    store({ tabs, activeKey: "t0" });

    const restored = initialWorkspaceTabs("org-1", path, () => "new");

    expect(restored.activeKey).toBe("t0");
    expect(restored.tabs.map((tab) => tab.key)).toEqual(["t0", ...tabs.slice(4).map((tab) => tab.key)]);
    expect(restored.tabs[0].path).toBe(path);
  });

  it("restores the tab that was active when several show the same page", () => {
    const tabs = [
      { key: "a", path: list },
      { key: "b", path: list },
    ];
    store({ tabs, activeKey: "b" });
    expect(initialWorkspaceTabs("org-1", list, () => "new")).toEqual({ tabs, activeKey: "b" });
  });

  it("keeps a tab's name on the same workspace and clears it on another one", () => {
    const tabs = [{ key: "a", path: `${list}/ws-a`, title: "networking" }];
    expect(moveWorkspaceTab(tabs, "a", `${list}/ws-a/runs/9`)[0].title).toBe("networking");
    expect(moveWorkspaceTab(tabs, "a", `${list}/ws-b`)[0].title).toBeUndefined();
    expect(moveWorkspaceTab(tabs, "a", list)[0].title).toBeUndefined();
  });

  it("forgets every organization's tabs on sign-out, and nothing else", async () => {
    const users = new UserManager({ authority: "https://idp.test", client_id: "ui", redirect_uri: "https://ui.test" });
    clearWorkspaceTabsOnSignOut(users);
    store({ tabs: [{ key: "a", path: list }], activeKey: "a" });
    sessionStorage.setItem("terrakube.workspaceTabs.org-2", "{}");
    sessionStorage.setItem("other", "kept");

    await users.removeUser();

    expect(Object.keys(sessionStorage)).toEqual(["other"]);
  });
});
