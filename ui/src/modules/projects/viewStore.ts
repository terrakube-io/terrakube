export type SavedView = { name: string; query: string };

export const MAX_SAVED_VIEWS = 12;
export const MAX_VIEW_NAME = 40;

const KEYS = ["q", "chip", "sort"];

export type ViewScope = { account: string; orgid: string };
export const viewStorageKey = ({ account, orgid }: ViewScope) =>
  `terrakube-saved-views:projects:v2:${account}:${orgid}`;

/** Only the parts that describe what is listed, never the page, the page size or cards versus table. */
export function viewQuery(params: URLSearchParams): string {
  const out = new URLSearchParams();
  KEYS.forEach((key) => {
    const value = params.get(key);
    if (value) out.set(key, value);
  });
  return out.toString();
}

export function loadViews(scope: ViewScope): SavedView[] {
  try {
    const parsed = JSON.parse(localStorage.getItem(viewStorageKey(scope)) ?? "[]");
    if (!Array.isArray(parsed)) return [];
    return parsed
      .filter((item) => item && typeof item.name === "string" && typeof item.query === "string")
      .slice(0, MAX_SAVED_VIEWS)
      .map((item) => ({ name: item.name, query: viewQuery(new URLSearchParams(item.query)) }));
  } catch {
    return [];
  }
}

type ViewChange = { views: SavedView[]; changed: SavedView } | { views: SavedView[]; error: string };

function persist(scope: ViewScope, views: SavedView[], changed: SavedView): ViewChange {
  try {
    localStorage.setItem(viewStorageKey(scope), JSON.stringify(views));
    return { views, changed };
  } catch {
    return { views: loadViews(scope), error: "This browser could not save the change." };
  }
}

/** Returns an error to show, or null when the name can be used. */
export function validateViewName(name: string, views: SavedView[]): string | null {
  const trimmed = name.trim();
  if (!trimmed) return "Give the view a name.";
  if (trimmed.length > MAX_VIEW_NAME) return `Use ${MAX_VIEW_NAME} characters or fewer.`;
  if (views.some((view) => view.name.toLowerCase() === trimmed.toLowerCase())) return "A view with this name exists.";
  if (views.length >= MAX_SAVED_VIEWS) return `You can keep up to ${MAX_SAVED_VIEWS} views. Delete one first.`;
  return null;
}

export function addView(scope: ViewScope, name: string, query: string): ViewChange {
  const views = loadViews(scope);
  const error = validateViewName(name, views);
  if (error) return { views, error };
  const added = { name: name.trim(), query };
  return persist(scope, [...views, added], added);
}

export function removeView(scope: ViewScope, name: string): ViewChange {
  const views = loadViews(scope);
  const removed = views.find((view) => view.name === name);
  if (!removed) return { views, error: "This view is no longer saved." };
  return persist(
    scope,
    views.filter((view) => view !== removed),
    removed
  );
}
