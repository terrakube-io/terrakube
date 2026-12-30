import type { UserManager } from "oidc-client-ts";

/** The open workspace tabs of one organization, kept for the browser tab so a reload restores them. */
/** `title` is what the tab's page last called itself, so a restored tab is named before it is opened. */
export type StoredTab = { key: string; path: string; title?: string };
export type StoredTabs = { tabs: StoredTab[]; activeKey: string };

/** At most this many tabs stay open: each one keeps its page mounted, and a workspace page polls its runs. */
export const MAX_WORKSPACE_TABS = 10;

const KEY_PREFIX = "terrakube.workspaceTabs.";
const keyFor = (organizationId: string) => `${KEY_PREFIX}${organizationId}`;

/** The workspace a page of the section belongs to, undefined for the list. */
const workspaceIn = (path: string) => path.split(/[?#]/)[0].split("/")[4] || undefined;

/** `tabs` with one tab on another page. It keeps its name only while it stays on the same workspace. */
export const moveWorkspaceTab = (tabs: StoredTab[], tabKey: string, path: string): StoredTab[] =>
  tabs.map((tab) =>
    tab.key === tabKey
      ? { ...tab, path, title: workspaceIn(tab.path) === workspaceIn(path) ? tab.title : undefined }
      : tab
  );

/** `tabs` without the oldest ones past the cap, never closing `keepKey`. */
function capWorkspaceTabs(tabs: StoredTab[], keepKey: string): StoredTab[] {
  const open = [...tabs];
  while (open.length > MAX_WORKSPACE_TABS) {
    open.splice(
      open.findIndex((item) => item.key !== keepKey),
      1
    );
  }
  return open;
}

/**
 * `tabs` with `tab` opened at the end. Past the cap the oldest tabs close, except `keepKey`, the tab the person
 * is leaving for the new one.
 */
export function openWorkspaceTab(tabs: StoredTab[], tab: StoredTab, keepKey: string): StoredTab[] {
  return capWorkspaceTabs([...tabs, tab], keepKey);
}

/** The stored tabs that can be opened: each needs its own key and a page of this organization's section. */
export function readWorkspaceTabs(organizationId: string): StoredTabs | null {
  const basePath = `/organizations/${organizationId}/workspaces`;
  const keys = new Set<string>();
  const isValid = (tab: Partial<Record<keyof StoredTab, unknown>> | null): tab is StoredTab => {
    if (typeof tab?.key !== "string" || !tab.key || keys.has(tab.key)) return false;
    if (typeof tab.path !== "string" || tab.path.split(/[/?]/, 4).join("/") !== basePath) return false;
    if (tab.title !== undefined && typeof tab.title !== "string") return false;
    keys.add(tab.key);
    return true;
  };
  try {
    const stored = JSON.parse(sessionStorage.getItem(keyFor(organizationId)) ?? "null");
    const tabs: StoredTab[] = stored.tabs.filter(isValid);
    return tabs.length > 0 ? { tabs, activeKey: stored.activeKey } : null;
  } catch {
    return null;
  }
}

export function writeWorkspaceTabs(organizationId: string, tabs: StoredTabs) {
  try {
    sessionStorage.setItem(keyFor(organizationId), JSON.stringify(tabs));
  } catch {
    return; // storage is unavailable, the tabs last until the page reloads
  }
}

/** The tabs to show when the page opens on `path`: the stored ones, with the active tab on that page. */
export function initialWorkspaceTabs(organizationId: string, path: string, newKey: () => string): StoredTabs {
  const stored = readWorkspaceTabs(organizationId);
  if (!stored) {
    const key = newKey();
    return { tabs: [{ key, path }], activeKey: key };
  }
  const matching = stored.tabs.filter((tab) => tab.path === path);
  const open = matching.find((tab) => tab.key === stored.activeKey) ?? matching[0];
  if (open) return { tabs: capWorkspaceTabs(stored.tabs, open.key), activeKey: open.key };
  const activeKey = stored.tabs.some((tab) => tab.key === stored.activeKey) ? stored.activeKey : stored.tabs[0].key;
  return { tabs: capWorkspaceTabs(moveWorkspaceTab(stored.tabs, activeKey, path), activeKey), activeKey };
}

/**
 * Forgets the tabs of every organization when the user goes away: their names are workspace names, which the next
 * user signing in from the same browser tab may not be allowed to see. Returns the unsubscribe function.
 */
export const clearWorkspaceTabsOnSignOut = (userManager: Pick<UserManager, "events">) =>
  userManager.events.addUserUnloaded(() => {
    Object.keys(sessionStorage)
      .filter((key) => key.startsWith(KEY_PREFIX))
      .forEach((key) => sessionStorage.removeItem(key));
  });
