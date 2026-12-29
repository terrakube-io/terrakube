import { latestPublishedVersion } from "../versionInfo";
import {
  buildDocsPath,
  defaultDocsPage,
  filterNavigation,
  groupNavigation,
  parseDocsPath,
  parseNavigation,
  resolveDocsLink,
} from "../docs/docsNav";
import { DocsNavEntry } from "../types";

const nav: DocsNavEntry[] = [
  { kind: "overview", slug: "index", title: "Internal Provider", subcategory: null },
  { kind: "resource", slug: "legacy", title: "internal_legacy", subcategory: "Deprecated" },
  { kind: "resource", slug: "preview", title: "internal_preview", subcategory: "Beta" },
  { kind: "resource", slug: "widget", title: "internal_widget", subcategory: null },
  { kind: "resource", slug: "network", title: "internal_network", subcategory: "Networking" },
  { kind: "resource", slug: "account", title: "internal_account", subcategory: "Accounts" },
  { kind: "data_source", slug: "widget", title: "internal_widget", subcategory: null },
  { kind: "guide", slug: "getting-started", title: "Getting started", subcategory: null },
  { kind: "function", slug: "parse", title: "parse", subcategory: null },
];

describe("parseNavigation", () => {
  it("reads the navigation JSON and tolerates a missing or broken value", () => {
    expect(parseNavigation(JSON.stringify(nav))).toEqual(nav);
    expect(parseNavigation(undefined)).toEqual([]);
    expect(parseNavigation("not json")).toEqual([]);
  });
});

describe("groupNavigation", () => {
  it("groups by kind, then subcategory, with Beta and Deprecated last", () => {
    const groups = groupNavigation(nav);
    expect(groups.map((g) => g.label)).toEqual(["Overview", "Guides", "Resources", "Data sources", "Functions"]);
    const resources = groups.find((g) => g.kind === "resource")!;
    expect(resources.sections.map((s) => s.subcategory)).toEqual([
      null,
      "Accounts",
      "Networking",
      "Beta",
      "Deprecated",
    ]);
    expect(resources.sections[0].entries.map((e) => e.slug)).toEqual(["widget"]);
  });
});

describe("filterNavigation", () => {
  it("narrows the list to names that contain the typed text", () => {
    expect(filterNavigation(nav, "WIDG").map((e) => `${e.kind}/${e.slug}`)).toEqual([
      "resource/widget",
      "data_source/widget",
    ]);
    expect(filterNavigation(nav, "  ")).toEqual(nav);
    expect(filterNavigation(nav, "nothing")).toEqual([]);
  });
});

describe("reader paths", () => {
  it("are built and parsed for version, kind, and slug", () => {
    expect(buildDocsPath("org-1", "p1")).toBe("/organizations/org-1/registry/providers/p1/docs");
    expect(buildDocsPath("org-1", "p1", "1.0.0")).toBe("/organizations/org-1/registry/providers/p1/docs/1.0.0");
    const path = buildDocsPath("org-1", "p1", "1.0.0+build.1", "data_source", "widget");
    expect(path).toBe("/organizations/org-1/registry/providers/p1/docs/1.0.0%2Bbuild.1/data_source/widget");
    expect(parseDocsPath(path)).toEqual({
      orgId: "org-1",
      providerId: "p1",
      version: "1.0.0+build.1",
      kind: "data_source",
      slug: "widget",
    });
    expect(parseDocsPath("/organizations/org-1/registry/providers/p1/docs")).toEqual({
      orgId: "org-1",
      providerId: "p1",
    });
    expect(parseDocsPath("/organizations/org-1/registry/providers/p1")).toBeNull();
  });

  it("keeps a malformed percent escape in a path segment as written", () => {
    expect(parseDocsPath("/organizations/org-1/registry/providers/p1/docs/1.0.0/resource/100%")).toEqual({
      orgId: "org-1",
      providerId: "p1",
      version: "1.0.0",
      kind: "resource",
      slug: "100%",
    });
  });
});

describe("defaultDocsPage", () => {
  it("is the overview, or the first page without one", () => {
    expect(defaultDocsPage(nav)).toEqual(nav[0]);
    expect(defaultDocsPage(nav.slice(1))).toMatchObject({ kind: "guide", slug: "getting-started" });
    expect(defaultDocsPage([])).toBeUndefined();
  });
});

describe("resolveDocsLink", () => {
  const options = { currentKind: "resource" as const, providerName: "internal" };

  it.each([
    ["../resources/widget.md", "resource", "widget"],
    ["../data-sources/widget.md", "data_source", "widget"],
    ["widget.md", "resource", "widget"],
    ["widget", "resource", "widget"],
    ["./network.html.markdown", "resource", "network"],
    ["/docs/resources/widget", "resource", "widget"],
    ["/docs/guides/getting-started", "guide", "getting-started"],
    ["../r/widget.html.md", "resource", "widget"],
    ["../index.md", "overview", "index"],
    ["internal_widget", "resource", "widget"],
    ["getting-started.md", "guide", "getting-started"],
  ])("resolves %s to a page of the set", (href, kind, slug) => {
    expect(resolveDocsLink(href, nav, options)).toEqual({ kind, slug, found: true });
  });

  it("keeps the fragment of an in-set link", () => {
    expect(resolveDocsLink("../resources/widget.md#argument-reference", nav, options)).toEqual({
      kind: "resource",
      slug: "widget",
      hash: "argument-reference",
      found: true,
    });
  });

  it("resolves a target outside the navigation to not found", () => {
    expect(resolveDocsLink("../resources/missing.md", nav, options)).toEqual({
      kind: "resource",
      slug: "missing",
      found: false,
    });
    expect(resolveDocsLink("missing", nav, options)).toEqual({ kind: "resource", slug: "missing", found: false });
  });

  it("leaves external links and anchors alone", () => {
    expect(resolveDocsLink("https://example.com/docs/resources/widget", nav, options)).toBeNull();
    expect(resolveDocsLink("mailto:team@example.com", nav, options)).toBeNull();
    expect(resolveDocsLink("#example-usage", nav, options)).toBeNull();
    expect(resolveDocsLink("javascript:alert(1)", nav, options)).toBeNull();
  });

  it("keeps a malformed percent escape as written instead of throwing", () => {
    expect(resolveDocsLink("100%.md", nav, options)).toEqual({ kind: "resource", slug: "100%", found: false });
    expect(resolveDocsLink("../resources/%E0%A4%A.md", nav, options)).toEqual({
      kind: "resource",
      slug: "%E0%A4%A",
      found: false,
    });
  });
});

describe("latestPublishedVersion", () => {
  it("prefers a stable release over previews but supports preview-only providers", () => {
    const published = (versionNumber: string) => ({ versionNumber, verified: true, platforms: [{}] });
    const previews = [published("3.0.0-rc.2"), published("3.0.0-rc.10")];
    expect(latestPublishedVersion([...previews, published("1.10.0+build-7")])?.versionNumber).toBe("1.10.0+build-7");
    expect(latestPublishedVersion(previews)?.versionNumber).toBe("3.0.0-rc.10");
  });
  it("accepts provider versions above the module parser's integer limit", () => {
    const large = { versionNumber: "2147483648.0.0", verified: true, platforms: [{}] };
    expect(latestPublishedVersion([large, { ...large, versionNumber: "9.0.0" }])).toEqual(large);
  });

  it("is the newest verified version with a platform that is not removed", () => {
    const versions = [
      { versionNumber: "1.0.0", verified: true, status: "active" as const, platforms: [{}] },
      { versionNumber: "1.10.0", verified: true, status: "removed" as const, platforms: [{}] },
      { versionNumber: "1.9.0", verified: false, status: "active" as const, platforms: [] },
      { versionNumber: "1.2.0", verified: true, status: "deprecated" as const, platforms: [{}] },
      { versionNumber: "1.3.0", verified: true, status: "active" as const, platforms: [] },
    ];
    expect(latestPublishedVersion(versions)?.versionNumber).toBe("1.2.0");
    expect(latestPublishedVersion([])).toBeUndefined();
  });
});
