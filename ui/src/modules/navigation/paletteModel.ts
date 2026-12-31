import { matchSorter, rankings } from "match-sorter";

export type PaletteKind = "page" | "organization" | "project" | "workspace" | "action";

export type PaletteItem = {
  key: string;
  kind: PaletteKind;
  title: string;
  /** Where it is, for example the organization a workspace belongs to. */
  subtitle?: string;
  to: string;
  /** What an action does when chosen. Navigation items have none. */
  run?: () => Promise<void>;
};

export const recentStorageKey = (account: string) => `terrakube-palette-recent:v2:${account}`;
const RECENT_LIMIT = 6;

/** Case-insensitive match of every word of the query against the title and subtitle. */
export function matchesQuery(item: Pick<PaletteItem, "title" | "subtitle">, query: string): boolean {
  const words = query.toLowerCase().split(/\s+/).filter(Boolean);
  if (words.length === 0) return true;
  const haystack = `${item.title} ${item.subtitle ?? ""}`.toLowerCase();
  return words.every((word) => haystack.includes(word));
}

/**
 * Every word of the query has to match the title or subtitle, and the best matches come first: a name that is the
 * query, then one that starts with it, then one with a word that starts with it, then one that contains it. Equally
 * good matches keep the order they were given in.
 */
export function rank(items: PaletteItem[], query: string): PaletteItem[] {
  const words = query.trim().split(/\s+/).filter(Boolean);
  if (words.length === 0) return items;
  return words.reduceRight(
    (results, word) =>
      matchSorter(results, word, {
        keys: ["title", "subtitle"],
        threshold: rankings.CONTAINS,
        baseSort: (a, b) => a.index - b.index,
      }),
    items
  );
}

/** The pages of the organization the person is in, always one keystroke away. */
export function pageItems(orgId: string | null, orgName?: string): PaletteItem[] {
  const pages: PaletteItem[] = [{ key: "page:orgs", kind: "page", title: "All organizations", to: "/organizations" }];
  if (!orgId) return pages;
  const where = orgName ? `${orgName}` : undefined;
  return [
    { key: "page:projects", kind: "page", title: "Projects", subtitle: where, to: `/organizations/${orgId}/projects` },
    {
      key: "page:workspaces",
      kind: "page",
      title: "Workspaces",
      subtitle: where,
      to: `/organizations/${orgId}/workspaces`,
    },
    { key: "page:registry", kind: "page", title: "Registry", subtitle: where, to: `/organizations/${orgId}/registry` },
    { key: "page:settings", kind: "page", title: "Settings", subtitle: where, to: `/organizations/${orgId}/settings` },
    ...pages,
  ];
}

const KINDS: PaletteKind[] = ["page", "organization", "project", "workspace"];

// Storage can be edited by anything running on the page, and an item is opened with navigate(item.to), so only an
// address inside the app, with text for a title and a known kind, is accepted.
function isSafeRecent(item: any): item is PaletteItem {
  return (
    item &&
    typeof item.key === "string" &&
    typeof item.title === "string" &&
    (item.subtitle === undefined || typeof item.subtitle === "string") &&
    KINDS.includes(item.kind) &&
    typeof item.to === "string" &&
    item.to.startsWith("/") &&
    !item.to.startsWith("//") &&
    !item.to.includes("\\")
  );
}

export function loadRecents(account: string | undefined): PaletteItem[] {
  if (!account) return [];
  try {
    const parsed = JSON.parse(localStorage.getItem(recentStorageKey(account)) ?? "[]");
    return Array.isArray(parsed) ? parsed.filter(isSafeRecent).slice(0, RECENT_LIMIT) : [];
  } catch {
    return [];
  }
}

/** Remembers what was opened, newest first, once each, so the palette can offer it when empty. */
export function rememberRecent(account: string | undefined, item: PaletteItem): void {
  if (!account) return;
  const next = [item, ...loadRecents(account).filter((existing) => existing.key !== item.key)].slice(0, RECENT_LIMIT);
  try {
    localStorage.setItem(recentStorageKey(account), JSON.stringify(next));
  } catch {
    // Storage is full or blocked: not remembering a recent must never stop the person from getting where they chose.
  }
}
