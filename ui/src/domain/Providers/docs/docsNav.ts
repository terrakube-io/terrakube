import type { VersionStatusValue } from "@/components/modals/VersionStatusModal";
import { compareVersionsDesc } from "../../Modules/registryHelpers";
import { DocsKind, DocsNavEntry } from "../types";

// Navigation order, as public registries show provider documentation.
const KIND_ORDER: DocsKind[] = [
  "overview",
  "guide",
  "resource",
  "data_source",
  "ephemeral_resource",
  "function",
  "action",
  "list_resource",
];

export const DOCS_KIND_LABELS: Record<DocsKind, string> = {
  overview: "Overview",
  guide: "Guides",
  resource: "Resources",
  data_source: "Data sources",
  ephemeral_resource: "Ephemeral resources",
  function: "Functions",
  action: "Actions",
  list_resource: "List resources",
};

// Directory names of the standard documentation layout, current and legacy, and the kind names themselves.
const DIRECTORY_KINDS: Record<string, DocsKind> = {
  resources: "resource",
  r: "resource",
  "data-sources": "data_source",
  d: "data_source",
  functions: "function",
  guides: "guide",
  "ephemeral-resources": "ephemeral_resource",
  actions: "action",
  "list-resources": "list_resource",
  ...Object.fromEntries(KIND_ORDER.map((kind) => [kind, kind])),
};

const isKind = (value: string | undefined): value is DocsKind => KIND_ORDER.includes(value as DocsKind);

export function parseNavigation(json: string | null | undefined): DocsNavEntry[] {
  if (!json) return [];
  try {
    const entries = JSON.parse(json);
    return Array.isArray(entries) ? entries.filter((e) => isKind(e?.kind) && typeof e.slug === "string") : [];
  } catch {
    return [];
  }
}

export type DocsNavSection = { subcategory: string | null; entries: DocsNavEntry[] };
export type DocsNavGroup = { kind: DocsKind; label: string; sections: DocsNavSection[] };

// Pages without a subcategory first, then subcategories by name, with "Beta" and "Deprecated" last.
const subcategoryRank = (subcategory: string | null) => {
  if (!subcategory) return 0;
  const lower = subcategory.toLowerCase();
  if (lower === "beta") return 2;
  if (lower === "deprecated") return 3;
  return 1;
};

const byTitle = (a: DocsNavEntry, b: DocsNavEntry) => a.title.localeCompare(b.title, undefined, { numeric: true });

export function groupNavigation(entries: DocsNavEntry[]): DocsNavGroup[] {
  return KIND_ORDER.flatMap((kind) => {
    const ofKind = entries.filter((e) => e.kind === kind);
    if (ofKind.length === 0) return [];
    const bySubcategory = new Map<string | null, DocsNavEntry[]>();
    for (const entry of ofKind) {
      const subcategory = entry.subcategory?.trim() || null;
      bySubcategory.set(subcategory, [...(bySubcategory.get(subcategory) ?? []), entry]);
    }
    const sections = [...bySubcategory.entries()]
      .map(([subcategory, list]) => ({ subcategory, entries: list.sort(byTitle) }))
      .sort(
        (a, b) =>
          subcategoryRank(a.subcategory) - subcategoryRank(b.subcategory) ||
          (a.subcategory ?? "").localeCompare(b.subcategory ?? "")
      );
    return [{ kind, label: DOCS_KIND_LABELS[kind], sections }];
  });
}

/** Typing part of a page name narrows the navigation. */
export function filterNavigation(entries: DocsNavEntry[], query: string): DocsNavEntry[] {
  const needle = query.trim().toLowerCase();
  if (!needle) return entries;
  return entries.filter((e) => e.title.toLowerCase().includes(needle) || e.slug.toLowerCase().includes(needle));
}

/** The overview, or the first page of the navigation when there is none. */
export function defaultDocsPage(entries: DocsNavEntry[]): DocsNavEntry | undefined {
  return (
    entries.find((e) => e.kind === "overview") ?? groupNavigation(entries)[0]?.sections[0]?.entries[0] ?? undefined
  );
}

/** The reader's address; it is the shareable link of a page. */
export function buildDocsPath(orgId: string, providerId: string, version?: string, kind?: string, slug?: string) {
  const parts = [version, version && kind, version && kind && slug].filter((p): p is string => !!p);
  return [`/organizations/${orgId}/registry/providers/${providerId}/docs`, ...parts.map(encodeURIComponent)].join("/");
}

/** Decodes a path segment; a malformed escape (a literal "%", say) is kept as written instead of throwing. */
function decodeSegment(segment: string): string {
  try {
    return decodeURIComponent(segment);
  } catch {
    return segment;
  }
}

export type DocsPath = { orgId: string; providerId: string; version?: string; kind?: string; slug?: string };

export function parseDocsPath(pathname: string): DocsPath | null {
  const match =
    /^\/organizations\/([^/]+)\/registry\/providers\/([^/]+)\/docs(?:\/([^/]+))?(?:\/([^/]+))?(?:\/([^/]+))?\/?$/.exec(
      pathname
    );
  if (!match) return null;
  const [, orgId, providerId, version, kind, slug] = match;
  const path: DocsPath = { orgId, providerId };
  if (version) path.version = decodeSegment(version);
  if (kind) path.kind = decodeSegment(kind);
  if (slug) path.slug = decodeSegment(slug);
  return path;
}

export type DocsLinkTarget = { kind: string; slug: string; hash?: string; found: boolean };

const PAGE_EXTENSION = /\.(html\.markdown|html\.md|markdown|md|html)$/i;

/**
 * Resolves a link of a documentation page to a page of the same set: `../resources/widget.md`, `widget.md`,
 * `widget`, and `/docs/resources/widget` all work. Returns null for links that are not page links
 * (anchors, URLs with a scheme, protocol-relative URLs); a page link outside the navigation is `found: false`.
 */
export function resolveDocsLink(
  href: string,
  entries: DocsNavEntry[],
  { currentKind, providerName }: { currentKind?: string; providerName?: string } = {}
): DocsLinkTarget | null {
  const trimmed = href.trim();
  if (!trimmed || trimmed.startsWith("#") || trimmed.startsWith("//") || /^[a-z][a-z\d+.-]*:/i.test(trimmed)) {
    return null;
  }
  const [withoutHash, hash] = trimmed.split(/#(.*)/s);
  const segments = withoutHash
    .split("?")[0]
    .split("/")
    .filter((s) => s && s !== "." && s !== "..");
  if (segments.length === 0) return null;
  const file = decodeSegment(segments[segments.length - 1]).replace(PAGE_EXTENSION, "");
  const directoryKind = segments.length > 1 ? DIRECTORY_KINDS[segments[segments.length - 2]] : undefined;
  const withHash = (target: DocsLinkTarget) => (hash ? { ...target, hash } : target);

  // "my_widget" links to the page of resource "widget" of provider "my".
  const slugs =
    providerName && file.startsWith(`${providerName}_`) ? [file, file.slice(providerName.length + 1)] : [file];
  const findIn = (kind: string) => {
    const slug = slugs.find((s) => entries.some((e) => e.kind === kind && e.slug === s));
    return slug ? withHash({ kind, slug, found: true }) : undefined;
  };

  if (directoryKind) return findIn(directoryKind) ?? withHash({ kind: directoryKind, slug: file, found: false });
  if (file === "index" || file === "docs") {
    return findIn("overview") ?? withHash({ kind: "overview", slug: "index", found: false });
  }
  const sameKind = currentKind ? findIn(currentKind) : undefined;
  if (sameKind) return sameKind;
  const elsewhere = entries.filter((e) => slugs.includes(e.slug));
  if (elsewhere.length === 1) return withHash({ kind: elsewhere[0].kind, slug: elsewhere[0].slug, found: true });
  return withHash({ kind: currentKind ?? "resource", slug: file, found: false });
}

type PublishedCandidate = {
  versionNumber: string;
  verified?: boolean;
  status?: VersionStatusValue;
  platforms: unknown[];
};

/** The version the reader opens by default: the newest one that is verified, has a platform, and is not removed. */
export function latestPublishedVersion<T extends PublishedCandidate>(versions: T[]): T | undefined {
  return versions
    .filter((v) => v.verified && v.platforms.length > 0 && v.status !== "removed")
    .sort((a, b) => compareVersionsDesc(a.versionNumber, b.versionNumber))[0];
}
