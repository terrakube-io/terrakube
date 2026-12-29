import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { Link, MemoryRouter, Route, Routes } from "react-router-dom";
import { copyValue } from "@/modules/utils/clipboard";
import { ModuleDetails } from "../Details";

const permissions = { manageModule: false };
const mockModuleAttributes: Record<string, unknown> = {};
const stable = { id: "v1", type: "module_version", attributes: { version: "1.0.0" } };
const preview = {
  id: "v2",
  type: "module_version",
  attributes: {
    version: "2.0.0-preview.pr42.g7a153fe",
    gitTag: "net/v2.0.0-preview.pr42.g7a153fe",
    commit: "7a153feccad51b5bac133b354046959aa0644d98",
  },
};
let mockIncluded: (typeof stable & { attributes: { status?: string } })[] = [stable];
const mockDetails = jest.fn();
const mockPatch = jest.fn();
const mockPost = jest.fn(() => Promise.resolve({}));

jest.mock("@/modules/utils/clipboard", () => ({ copyValue: jest.fn().mockResolvedValue(undefined) }));
jest.mock("@/modules/permissions/useOrgPermissions", () => ({
  useOrgPermissions: () => ({ permissions, loading: false }),
}));
jest.mock("../../../config/axiosConfig", () => ({
  __esModule: true,
  default: {
    get: (url: string) =>
      (url.includes("/details") && mockDetails(url)) ||
      Promise.resolve({
        data: url.includes("/details")
          ? { submodules: [], variables: [], outputs: [], resources: [], readme: null }
          : {
              data: {
                id: "m1",
                type: "module",
                attributes: {
                  name: "network",
                  provider: "aws",
                  registryPath: "acme/network/aws",
                  latestVersion: "1.0.0",
                  ...mockModuleAttributes,
                },
              },
              included: mockIncluded,
            },
      }),
    delete: jest.fn(),
    patch: (...args: unknown[]) => mockPatch(...args),
    post: (...args: unknown[]) => mockPost(...(args as [])),
  },
  getErrorMessage: (error: Error) => error.message,
}));

const renderPage = () =>
  render(
    <MemoryRouter initialEntries={["/organizations/org-1/registry/m1"]}>
      <Link to="/organizations/org-1/registry/m2">Other module</Link>
      <Routes>
        <Route path="/organizations/:orgid/registry/:id" element={<ModuleDetails organizationName="acme" />} />
      </Routes>
    </MemoryRouter>
  );

describe("ModuleDetails delete action", () => {
  it.each([
    [false, "true"],
    [true, "false"],
  ])("is disabled without manageModule (manageModule=%s)", async (allowed, ariaDisabled) => {
    permissions.manageModule = allowed;
    renderPage();
    fireEvent.click(await screen.findByRole("button", { name: /Manage module/ }));

    const item = await screen.findByRole("menuitem", { name: /Delete module/ });
    expect(item.getAttribute("aria-disabled")).toBe(ariaDisabled);
    fireEvent.click(item);
    if (allowed) expect(await screen.findByRole("dialog")).toBeInTheDocument();
    else expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });
});

describe("ModuleDetails version refresh", () => {
  const previous = window._env_;
  afterEach(() => {
    window._env_ = previous;
    Object.keys(mockModuleAttributes).forEach((key) => delete mockModuleAttributes[key]);
    mockIncluded = [stable];
    mockPost.mockClear();
    mockDetails.mockReset();
    mockPatch.mockReset();
  });

  it("uses a stable version even when an earlier API selected the preview", async () => {
    mockModuleAttributes.latestVersion = preview.attributes.version;
    mockIncluded = [preview, stable];
    renderPage();

    const usage = await screen.findByRole("region", { name: "Usage" });
    expect(usage).toHaveTextContent('version = "1.0.0"');
    fireEvent.mouseDown(screen.getByRole("combobox", { name: "Version" }));
    fireEvent.click(
      await screen.findByText(`${preview.attributes.version} (prerelease)`, {
        selector: ".ant-select-item-option-content",
      })
    );
    expect(usage).toHaveTextContent(`version = "${preview.attributes.version}"`);
  });

  it("identifies a preview-only module and copies an exact version", async () => {
    window._env_ = { ...previous, REACT_APP_REGISTRY_URI: "https://registry.example.com:8443" };
    mockModuleAttributes.name = "123.network";
    mockModuleAttributes.registryPath = "acme/123.network/aws";
    mockModuleAttributes.latestVersion = preview.attributes.version;
    mockIncluded = [preview];
    renderPage();

    const usage = await screen.findByRole("region", { name: "Usage" });
    expect(usage).toHaveTextContent("Prerelease");
    expect(usage).toHaveTextContent('version = "2.0.0-preview.pr42.g7a153fe"');
    expect(await screen.findByText(preview.attributes.gitTag)).toBeInTheDocument();
    await act(async () => {
      fireEvent.click(within(usage).getByRole("button", { name: "Copy configuration" }));
    });
    expect(copyValue).toHaveBeenCalledWith(
      expect.stringContaining(
        'module "module_123_network" {\n  source  = "registry.example.com:8443/acme/123.network/aws"\n  version = "2.0.0-preview.pr42.g7a153fe"'
      )
    );
    expect(usage).toHaveTextContent('credentials "registry.example.com:8443"');
  });

  it("excludes invalid tags and removed releases from the default", async () => {
    const removed = { id: "gone", type: "module_version", attributes: { version: "2.0.0", status: "removed" } };
    mockIncluded = [{ id: "bad", type: "module_version", attributes: { version: "branch/x" } }, removed, stable];
    mockModuleAttributes.latestVersion = "2.0.0";
    renderPage();
    const usage = await screen.findByRole("region", { name: "Usage" });
    expect(usage).toHaveTextContent('version = "1.0.0"');
  });

  it("keeps a removed selection when the previous details load late", async () => {
    let resolveDetails!: (value: unknown) => void;
    mockDetails.mockReturnValueOnce(
      new Promise((resolve) => {
        resolveDetails = resolve;
      })
    );
    mockIncluded = [
      stable,
      { id: "gone", type: "module_version", attributes: { version: "2.0.0", status: "removed" } },
    ];
    renderPage();
    fireEvent.mouseDown(await screen.findByRole("combobox", { name: "Version" }));
    fireEvent.click(await screen.findByText("2.0.0 (removed)", { selector: ".ant-select-item-option-content" }));
    await act(async () => resolveDetails({ data: { submodules: [], variables: [], outputs: [], resources: [] } }));
    expect(screen.getAllByText(/Not available because this version was removed/).length).toBeGreaterThan(0);
    expect(mockDetails).toHaveBeenCalledTimes(1);
  });

  async function changeStatus(remove: boolean) {
    fireEvent.click(await screen.findByRole("button", { name: /Manage module/ }));
    fireEvent.click(await screen.findByRole("menuitem", { name: /Change status/ }));
    const dialog = within(await screen.findByRole("dialog"));
    fireEvent.click(await dialog.findByRole("radio", { name: remove ? "Removed" : "Active" }));
    fireEvent.click(await dialog.findByRole("button", { name: remove ? /Remove version/ : "Save" }));
  }

  it("clears a removed release's details and fetches them again on restoration", async () => {
    permissions.manageModule = true;
    let resolveDetails!: (value: unknown) => void;
    mockDetails.mockReturnValueOnce(
      new Promise((resolve) => {
        resolveDetails = resolve;
      })
    );
    renderPage();
    await changeStatus(true);
    expect(await screen.findAllByText(/Not available because this version was removed/)).not.toHaveLength(0);
    await act(async () => resolveDetails({ data: { submodules: [], variables: [], outputs: [], resources: [] } }));
    expect(screen.getAllByText(/Not available because this version was removed/)).not.toHaveLength(0);
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    await changeStatus(false);
    await waitFor(() => expect(mockDetails).toHaveBeenCalledTimes(2));
    expect(screen.queryByText(/Not available because this version was removed/)).not.toBeInTheDocument();
  });

  describe("restoring a removed version", () => {
    const removed = { ...stable, attributes: { ...stable.attributes, status: "removed" } };
    const cached = { response: { status: 404 } };
    const advance = (ms: number) => act(async () => jest.advanceTimersByTimeAsync(ms));

    beforeEach(() => {
      jest.useFakeTimers();
      permissions.manageModule = true;
      mockIncluded = [removed];
    });
    afterEach(() => {
      jest.useRealTimers();
    });

    it("recovers after the registry caches the removal for the full 30 seconds", async () => {
      let firstRead: number;
      mockDetails.mockImplementation(() => {
        firstRead ??= Date.now();
        return Date.now() - firstRead < 30_000
          ? Promise.reject(cached)
          : Promise.resolve({ data: { submodules: [], variables: [], outputs: [], resources: [], readme: null } });
      });
      renderPage();
      await changeStatus(false);
      await advance(29_999);
      expect(screen.getByText(/Restoring module details/)).toBeVisible();
      await advance(2_000);
      expect(screen.getByText("This module has no README.")).toBeVisible();
      expect(mockPatch).toHaveBeenCalledTimes(1);
    });

    it("gives up on a persistent 404", async () => {
      mockDetails.mockRejectedValue(cached);
      renderPage();
      await changeStatus(false);
      await advance(90_000);
      expect(screen.getByText("The module details could not be loaded.")).toBeVisible();
      expect(mockDetails).toHaveBeenCalledTimes(6);
    });

    it.each([403, 500])("does not retry a %i response", async (status) => {
      mockDetails.mockRejectedValue({ response: { status } });
      renderPage();
      await changeStatus(false);
      await advance(60_000);
      expect(mockDetails).toHaveBeenCalledTimes(1);
      expect(screen.getByText("The module details could not be loaded.")).toBeVisible();
    });

    it("does not retry an ordinary details 404", async () => {
      mockIncluded = [stable];
      mockDetails.mockRejectedValue(cached);
      renderPage();
      await advance(60_000);
      expect(mockDetails).toHaveBeenCalledTimes(1);
    });

    it.each(["version", "route", "unmount"])("cancels retries on %s change", async (change) => {
      mockIncluded = [removed, { ...removed, id: "older", attributes: { version: "0.9.0", status: "removed" } }];
      mockDetails.mockRejectedValue(cached);
      const view = renderPage();
      await changeStatus(false);
      await advance(0);
      expect(screen.getByText(/Restoring module details/)).toBeVisible();
      if (change === "version") {
        fireEvent.mouseDown(screen.getByRole("combobox", { name: "Version" }));
        fireEvent.click(await screen.findByText("0.9.0 (removed)", { selector: ".ant-select-item-option-content" }));
      } else if (change === "route") {
        fireEvent.click(screen.getByText("Other module"));
      } else view.unmount();
      await advance(60_000);
      expect(mockDetails).toHaveBeenCalledTimes(1);
    });
  });

  it("keeps the newer selection if a status edit finishes late", async () => {
    permissions.manageModule = true;
    let resolvePatch!: () => void;
    mockPatch.mockReturnValueOnce(
      new Promise<void>((resolve) => {
        resolvePatch = resolve;
      })
    );
    mockIncluded = [stable, { id: "older", type: "module_version", attributes: { version: "0.9.0" } }];
    renderPage();
    const versions = await screen.findByRole("combobox", { name: "Version" });
    await changeStatus(true);
    await waitFor(() => expect(mockPatch).toHaveBeenCalled());
    fireEvent.mouseDown(versions);
    fireEvent.click(await screen.findByText("0.9.0", { selector: ".ant-select-item-option-content" }));
    await act(async () => resolvePatch());
    expect(await screen.findByRole("region", { name: "Usage" })).toHaveTextContent('version = "0.9.0"');
    expect(mockDetails).toHaveBeenCalledTimes(2);
  });

  it("does not offer a pending version as an installable module", async () => {
    mockModuleAttributes.latestVersion = "Version pending";
    mockIncluded = [];
    renderPage();

    const usage = await screen.findByRole("region", { name: "Usage" });
    expect(usage).toHaveTextContent("No versions published");
    expect(usage).not.toHaveTextContent("Version pending");
  });

  it("shows why the last refresh failed", async () => {
    mockModuleAttributes.lastRefreshError = "auth: https://github.com/acme/network.git: not authorized";
    renderPage();

    expect(await screen.findByText("Could not read versions from the repository")).toBeInTheDocument();
    expect(screen.getByText("auth: https://github.com/acme/network.git: not authorized")).toBeInTheDocument();
  });

  it("shows no warning when the last refresh worked", async () => {
    mockModuleAttributes.lastRefresh = new Date().toISOString();
    renderPage();

    expect(await screen.findByText("Last checked")).toBeInTheDocument();
    expect(screen.queryByText("Could not read versions from the repository")).not.toBeInTheDocument();
  });

  it("queues a version check through the sync endpoint", async () => {
    permissions.manageModule = true;
    renderPage();

    fireEvent.click(await screen.findByRole("button", { name: "Check for new versions" }));

    await waitFor(() =>
      expect(mockPost).toHaveBeenCalledWith("https://terrakube-api.test/module/v1/organization/org-1/module/m1/sync")
    );
  });

  it("offers the version check only with manageModule", async () => {
    permissions.manageModule = false;
    renderPage();

    expect(await screen.findByText("Last checked")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Check for new versions" })).not.toBeInTheDocument();
  });
});
