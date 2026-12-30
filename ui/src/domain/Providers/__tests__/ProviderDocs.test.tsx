import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { Link, MemoryRouter, Route, Routes, useLocation } from "react-router-dom";
import ProviderDocs from "../docs/ProviderDocs";
import { getDocumentation, getDocumentationPage, getProvider } from "../providerService";
import { DocsNavEntry } from "../types";

jest.mock("../providerService", () => ({
  getProvider: jest.fn(),
  getDocumentation: jest.fn(),
  getDocumentationPage: jest.fn(),
}));

const version = (
  id: string,
  versionNumber: string,
  extra: { status?: string; deprecationMessage?: string; verified?: boolean; documentation?: string } = {}
) => ({
  id,
  type: "version",
  attributes: {
    versionNumber,
    protocols: "5.0",
    status: extra.status ?? "active",
    deprecationMessage: extra.deprecationMessage ?? null,
    verified: extra.verified ?? true,
  },
  relationships: {
    implementation: { data: [{ id: `i-${id}`, type: "implementation" }] },
    signingKey: { data: null },
    documentation: { data: extra.documentation ? { id: extra.documentation, type: "provider_documentation" } : null },
  },
});

const provider = (versions: ReturnType<typeof version>[]) => ({
  data: { id: "p1", type: "provider", attributes: { name: "internal", description: "", hosted: true } },
  included: [
    ...versions,
    ...versions.map((v) => ({ id: `i-${v.id}`, type: "implementation", attributes: { os: "linux", arch: "amd64" } })),
  ],
});

const nav110: DocsNavEntry[] = [
  { kind: "overview", slug: "index", title: "Internal Provider" },
  { kind: "resource", slug: "gadget", title: "internal_gadget" },
  { kind: "resource", slug: "widget", title: "internal_widget" },
];
const nav100: DocsNavEntry[] = [{ kind: "resource", slug: "widget", title: "internal_widget" }];
const navigations: Record<string, DocsNavEntry[]> = { v100: nav100, v110: nav110 };

const docsRoute = "/organizations/:orgid/registry/providers/:providerid/docs/:version?/:kind?/:slug?";

const Location = () => <output data-testid="location">{useLocation().pathname}</output>;

const renderDocs = (path: string) =>
  render(
    <MemoryRouter initialEntries={[path]}>
      <Routes>
        <Route path={docsRoute} element={<ProviderDocs organizationName="acme" />} />
      </Routes>
      <Link to="/organizations/org-1/registry/providers/p2/docs">Switch provider</Link>
      <Location />
    </MemoryRouter>
  );

const base = "/organizations/org-1/registry/providers/p1/docs";

describe("ProviderDocs", () => {
  // The reader loads the Markdown pipeline lazily; load it once up front so the first test does not race the
  // cold import against findBy's default timeout.
  beforeAll(async () => {
    await Promise.all([
      import("react-markdown"),
      import("remark-gfm"),
      import("rehype-raw"),
      import("rehype-sanitize"),
    ]);
  });

  beforeEach(() => {
    jest.clearAllMocks();
    (getProvider as jest.Mock).mockResolvedValue(
      provider([
        version("v100", "1.0.0", {
          status: "deprecated",
          deprecationMessage: "Upgrade to 1.1.0.",
          documentation: "d100",
        }),
        version("v110", "1.1.0", { documentation: "d110" }),
        version("v120", "1.2.0", { verified: false }),
        version("v200", "2.0.0-rc.2"),
        version("v090", "0.9.0"),
      ])
    );
    (getDocumentation as jest.Mock).mockImplementation(async (_org: string, _provider: string, versionId: string) =>
      navigations[versionId]
        ? {
            id: versionId.replace("v", "d"),
            type: "provider_documentation",
            attributes: {
              navigation: JSON.stringify(navigations[versionId]),
              pageCount: navigations[versionId].length,
            },
          }
        : null
    );
    (getDocumentationPage as jest.Mock).mockImplementation(
      async (_org: string, _provider: string, versionId: string, _doc: string, kind: string, slug: string) => ({
        id: `${versionId}-${kind}-${slug}`,
        type: "provider_documentation_page",
        attributes: { kind, slug, title: `${slug} title`, content: `# ${slug} of ${versionId}\n\nBody of ${slug}.` },
      })
    );
  });

  it("opens the overview of the latest published version without a version in the address", async () => {
    renderDocs(base);
    expect(await screen.findByRole("heading", { name: "index of v110" })).toBeInTheDocument();
    expect(getDocumentation).toHaveBeenCalledWith("org-1", "p1", "v110");
    expect(getDocumentationPage).toHaveBeenCalledWith("org-1", "p1", "v110", "d110", "overview", "index");
    const navigation = screen.getByRole("navigation", { name: "Documentation pages" });
    expect(within(navigation).getByRole("link", { name: "internal_gadget" })).toHaveAttribute(
      "href",
      `${base}/1.1.0/resource/gadget`
    );
  });

  it("ignores a previous provider's delayed response after navigation", async () => {
    let resolveFirst!: (value: ReturnType<typeof provider>) => void;
    (getProvider as jest.Mock).mockReturnValueOnce(
      new Promise((resolve) => {
        resolveFirst = resolve;
      })
    );
    renderDocs(base);
    fireEvent.click(screen.getByRole("link", { name: "Switch provider" }));
    await screen.findByRole("heading", { name: "index of v110" });
    await act(async () => resolveFirst(provider([version("old", "9.9.9")])));
    expect(getDocumentation).not.toHaveBeenCalledWith("org-1", "p2", "old");
    expect(screen.getByRole("heading", { name: "index of v110" })).toBeInTheDocument();
  });

  it("opens the first page when the version has no overview", async () => {
    renderDocs(`${base}/1.0.0`);
    expect(await screen.findByRole("heading", { name: "widget of v100" })).toBeInTheDocument();
    expect(getDocumentationPage).toHaveBeenCalledWith("org-1", "p1", "v100", "d100", "resource", "widget");
  });

  it("lets readers explicitly choose a prerelease without changing the default", async () => {
    renderDocs(base);
    expect(await screen.findByRole("heading", { name: "index of v110" })).toBeInTheDocument();
    fireEvent.mouseDown(screen.getByRole("combobox", { name: "Version" }));
    fireEvent.click(
      await screen.findByText("2.0.0-rc.2 (prerelease)", { selector: ".ant-select-item-option-content" })
    );
    expect(screen.getByTestId("location")).toHaveTextContent(`${base}/2.0.0-rc.2`);
    expect(await screen.findByText("Version 2.0.0-rc.2 has no documentation.")).toBeVisible();
  });

  it("switches version: the address, the navigation, and the page change", async () => {
    renderDocs(`${base}/1.1.0/resource/widget`);
    expect(await screen.findByRole("heading", { name: "widget of v110" })).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "internal_gadget" })).toBeInTheDocument();

    fireEvent.mouseDown(screen.getByRole("combobox", { name: "Version" }));
    fireEvent.click(await waitFor(() => document.querySelector('.ant-select-item-option[title^="1.0.0"]')!));

    expect(await screen.findByRole("heading", { name: "widget of v100" })).toBeInTheDocument();
    expect(screen.getByTestId("location")).toHaveTextContent(`${base}/1.0.0/resource/widget`);
    expect(screen.queryByRole("link", { name: "internal_gadget" })).not.toBeInTheDocument();
  });

  it("says when a version has no documentation and offers the other versions", async () => {
    renderDocs(`${base}/0.9.0`);
    expect(await screen.findByText("Version 0.9.0 has no documentation.")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "1.1.0" })).toHaveAttribute("href", `${base}/1.1.0`);
    expect(screen.getByRole("link", { name: /1\.0\.0/ })).toHaveAttribute("href", `${base}/1.0.0`);
    expect(getDocumentationPage).not.toHaveBeenCalled();
  });

  it("shows page not found inside the reader for a slug outside the navigation", async () => {
    renderDocs(`${base}/1.1.0/resource/missing`);
    expect(await screen.findByText("Page not found")).toBeInTheDocument();
    expect(screen.getByRole("navigation", { name: "Documentation pages" })).toBeInTheDocument();
    expect(getDocumentationPage).not.toHaveBeenCalled();
  });

  it("shows the deprecation message above the page of a deprecated version", async () => {
    renderDocs(`${base}/1.0.0/resource/widget`);
    expect(await screen.findByRole("heading", { name: "widget of v100" })).toBeInTheDocument();
    expect(screen.getByText("Version 1.0.0 is deprecated.")).toBeInTheDocument();
    expect(screen.getByText("Upgrade to 1.1.0.")).toBeInTheDocument();
  });

  it("narrows the navigation by name", async () => {
    renderDocs(`${base}/1.1.0`);
    await screen.findByRole("heading", { name: "index of v110" });
    fireEvent.change(screen.getByLabelText("Filter pages"), { target: { value: "gadg" } });
    expect(screen.getByRole("link", { name: "internal_gadget" })).toBeInTheDocument();
    expect(screen.queryByRole("link", { name: "internal_widget" })).not.toBeInTheDocument();
  });
});
