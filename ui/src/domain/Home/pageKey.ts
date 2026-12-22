import type { UIMatch } from "react-router-dom";

/**
 * Route `handle` for routes that are tabs of one page. Switching between them keeps the page mounted,
 * with its loaded data, as long as the URL params stay the same, apart from those in `ignoreParams`.
 */
export type PageHandle = { page: string; ignoreParams?: readonly string[] };

/** Routes that render a tab of the workspace page. It follows `runid` itself, so opening a run keeps it mounted. */
export const workspacePage: PageHandle = { page: "workspace", ignoreParams: ["runid"] };

/** Routes of one provider: its details page and its documentation reader, which follows version, kind and slug itself. */
export const providerPage: PageHandle = { page: "provider", ignoreParams: ["version", "kind", "slug"] };

/** The workspace tabs of an organization: they follow the rest of the URL themselves, so only another organization remounts them. */
export const workspaceTabsPage: PageHandle = { page: "workspaceTabs", ignoreParams: ["*"] };

/**
 * Key for the page element: changes when the route changes, unless both routes share a `page` handle,
 * and whenever a param the handle doesn't ignore changes (another organization, workspace...). Pages without
 * a handle remount on every route change, because several of them (organization settings tabs, for example)
 * load their data on mount and expect a fresh mount after a create or edit form navigates back.
 */
export function pageKey(matches: Pick<UIMatch, "id" | "params" | "handle">[]): string {
  const leaf = matches[matches.length - 1];
  if (!leaf) return "";
  const handle = leaf.handle as PageHandle | undefined;
  if (!handle?.page) return `route:${leaf.id}:${JSON.stringify(leaf.params)}`;
  const ignoreParams = handle.ignoreParams ?? [];
  const params = Object.fromEntries(Object.entries(leaf.params).filter(([name]) => !ignoreParams.includes(name)));
  return `${handle.page}:${JSON.stringify(params)}`;
}
