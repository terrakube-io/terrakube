/** The open workspace tabs of one organization, kept for the browser tab so a reload restores them. */
/** `title` is what the tab's page last called itself, so a restored tab is named before it is opened. */
export type StoredTab = { key: string; path: string; title?: string };
export type StoredTabs = { tabs: StoredTab[]; activeKey: string };

/** At most this many tabs stay open: each one keeps its page mounted, and a workspace page polls its runs. */
export const MAX_WORKSPACE_TABS = 10;

const keyFor = (organizationId: string) => `terrakube.workspaceTabs.${organizationId}`;

/**
 * `tabs` with `tab` opened at the end. Past the cap the oldest tabs close, except `keepKey`, the tab the person
 * is leaving for the new one.
 */
export function openWorkspaceTab(tabs: StoredTab[], tab: StoredTab, keepKey: string): StoredTab[] {
  const open = [...tabs, tab];
  while (open.length > MAX_WORKSPACE_TABS) {
    const oldest = open.findIndex((item) => item.key !== keepKey);
    open.splice(oldest, 1);
  }
  return open;
}

export function readWorkspaceTabs(organizationId: string): StoredTabs | null {
  try {
    const stored = JSON.parse(sessionStorage.getItem(keyFor(organizationId)) ?? "null");
    return Array.isArray(stored?.tabs) && stored.tabs.length > 0 ? stored : null;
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
  const open = stored.tabs.find((tab) => tab.path === path);
  if (open) return { ...stored, activeKey: open.key };
  const activeKey = stored.tabs.some((tab) => tab.key === stored.activeKey) ? stored.activeKey : stored.tabs[0].key;
  // The active tab now shows another page: its old name is not this page's.
  return {
    tabs: stored.tabs.map((tab) => (tab.key === activeKey ? { ...tab, path, title: undefined } : tab)),
    activeKey,
  };
}
