import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { message } from "antd";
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
let mockIncluded: {
  id: string;
  type: string;
  attributes: { version: string; gitTag?: string; commit?: string; status?: string };
}[] = [stable];
const mockPost = jest.fn();
const mockStatus = jest.fn();
const mockGet = jest.fn();
const mockDetails = jest.fn();
const mockPatch = jest.fn();

const initial = 8;
const completed = 9;

function moduleResponse(moduleId: string) {
  return {
    data: {
      data: {
        id: moduleId,
        type: "module",
        attributes: {
          name: moduleId === "m1" ? "network" : "cluster",
          provider: "aws",
          registryPath: moduleId === "m1" ? "acme/network/aws" : "acme/cluster/aws",
          latestVersion: "1.0.0",
          ...mockModuleAttributes,
        },
      },
      included: mockIncluded,
    },
  };
}

const status = (refreshRevision: number) => ({ data: { data: { id: "m1", attributes: { refreshRevision } } } });
const emptyDetails = { submodules: [], variables: [], outputs: [], resources: [], readme: null };
const mockRequest = (url: string, config: unknown) => {
  if (url.includes("/details")) return mockDetails(url, config);
  if (url.includes("fields[module]")) return mockStatus(url, config);
  return mockGet(url, config);
};

beforeEach(() => {
  permissions.manageModule = true;
  mockGet
    .mockReset()
    .mockImplementation((url: string) => Promise.resolve(moduleResponse(url.includes("/m2?") ? "m2" : "m1")));
  mockDetails.mockReset().mockResolvedValue({ data: emptyDetails });
  mockPatch.mockReset();
  mockStatus.mockReset().mockResolvedValue(status(initial));
  mockPost.mockReset().mockResolvedValue({ status: 202, data: { refreshRevision: initial } });
});

jest.mock("@/modules/utils/clipboard", () => ({ copyValue: jest.fn().mockResolvedValue(undefined) }));
jest.mock("@/modules/permissions/useOrgPermissions", () => ({
  useOrgPermissions: () => ({ permissions, loading: false }),
}));
jest.mock("../../../config/axiosConfig", () => ({
  __esModule: true,
  default: {
    get: (...args: [string, unknown]) => mockGet(...args),
    delete: jest.fn(),
    patch: (...args: unknown[]) => mockPatch(...args),
  },
  axiosAuxiliary: {
    get: (...args: [string, unknown]) => mockRequest(...args),
    post: (...args: unknown[]) => mockPost(...args),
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
    jest.useRealTimers();
  });

  it.each(["", "not-a-url", "ftp://registry.example.test"])(
    "withholds module install details without a configured registry address (%s)",
    async (address) => {
      window._env_ = { ...previous, REACT_APP_REGISTRY_URI: address };
      renderPage();
      expect(await screen.findByRole("region", { name: "Usage" })).toHaveTextContent(/configure the registry address/);
      expect(screen.queryByRole("tab", { name: "Readme" })).not.toBeInTheDocument();
      expect(screen.queryByRole("button", { name: "Copy module address" })).not.toBeInTheDocument();
      expect(screen.queryByRole("button", { name: "Copy configuration" })).not.toBeInTheDocument();
      expect(screen.queryByText(/registry\.example\.com/)).not.toBeInTheDocument();
      expect(mockDetails).not.toHaveBeenCalled();
    }
  );

  it("requests only the fields used by the module, VCS badge and version list", async () => {
    renderPage();
    await screen.findByRole("region", { name: "Usage" });

    expect(mockGet).toHaveBeenCalledTimes(1);
    expect(mockGet.mock.calls[0][1].params).toEqual({
      "fields[module]":
        "name,description,provider,source,tagPrefix,folder,downloadQuantity,registryPath,latestVersion,createdDate,updatedDate,lastRefresh,lastRefreshError,refreshRevision",
      "fields[module_version]": "version,commit,gitTag,status,deprecationMessage,previewBranch,previewSha256",
      "fields[vcs]": "vcsType",
    });
  });

  const oldModule =
    "Invalid value: module does not contain the fields: [lastRefresh, lastRefreshError, refreshRevision]";
  const oldVersion = "Invalid value: module_version does not contain the fields: [previewBranch, previewSha256]";
  const elideError = (status: number, detail: string, method = "get") => ({
    isAxiosError: true,
    config: { method },
    message: "Failed to load the module",
    response: { status, data: { errors: [{ detail }] } },
  });

  it.each([oldModule, oldVersion])("falls back to the existing read once on an older API (%s)", async (detail) => {
    mockGet.mockRejectedValueOnce(elideError(400, detail));
    renderPage();

    await screen.findByRole("region", { name: "Usage" });
    expect(mockGet).toHaveBeenCalledTimes(2);
    const [[url, request], [retry, fallback]] = mockGet.mock.calls;
    expect(request.params["fields[module_version]"]).toContain("gitTag");
    expect(retry).toEqual(url);
    expect(fallback.signal).toBe(request.signal);
    expect(fallback.params).toBeUndefined();
    expect(mockPost).not.toHaveBeenCalled();
  });

  const oldRevision = "Invalid value: module does not contain the fields: [refreshRevision]";

  it.each([oldModule, oldVersion])("keeps status and deletion on 2.34.4 after %s", async (detail) => {
    mockGet.mockRejectedValueOnce(elideError(400, detail));
    renderPage();
    const manage = await screen.findByRole("button", { name: /Manage module/ });
    expect(screen.getByRole("note")).toHaveTextContent("version checks, preview publishing, and sharing");
    expect(screen.queryByRole("button", { name: "Check for new versions" })).toBeNull();
    manage.focus();
    await userEvent.keyboard("{ArrowDown}");
    const status = await screen.findByRole("menuitem", { name: /Change status/ });
    await waitFor(() => expect(status).toHaveFocus());
    expect(screen.getByRole("menuitem", { name: /Delete module/ })).not.toHaveAttribute("aria-disabled", "true");
    expect(screen.getAllByRole("menuitem")).toHaveLength(2);
    await userEvent.keyboard("{Escape}");
    await waitFor(() => expect(manage).toHaveFocus());
    expect(mockPost).not.toHaveBeenCalled();
    expect(mockGet).toHaveBeenCalledTimes(2);
  });

  it.each([oldRevision, oldVersion])(
    "retains beta version checks before the first refresh after %s",
    async (detail) => {
      mockGet.mockRejectedValueOnce(elideError(400, detail));
      mockModuleAttributes.lastRefresh = null;
      mockIncluded = [];
      mockPost.mockResolvedValueOnce({ status: 202 });
      renderPage();
      fireEvent.click(await screen.findByRole("button", { name: "Check for new versions" }));
      expect(await screen.findByText(/Version check queued/)).toBeVisible();
      expect(mockPost).toHaveBeenCalledTimes(1);
      expect(mockStatus).not.toHaveBeenCalled();
      expect(screen.getByRole("note")).toHaveTextContent("preview publishing and sharing");
      fireEvent.click(screen.getByRole("button", { name: /Manage module/ }));
      expect(await screen.findByRole("menuitem", { name: /Delete module/ })).not.toHaveAttribute(
        "aria-disabled",
        "true"
      );
      expect(screen.getAllByRole("menuitem")).toHaveLength(1);
      expect(screen.queryByRole("separator")).toBeNull();
    }
  );

  it("supports revision checks without sharing or previews on an API with only the poller", async () => {
    mockGet.mockRejectedValueOnce(elideError(400, oldVersion));
    mockModuleAttributes.refreshRevision = 0;
    renderPage();
    fireEvent.click(await screen.findByRole("button", { name: /Manage module/ }));
    expect(await screen.findByRole("menuitem", { name: /Change status/ })).not.toHaveAttribute("aria-disabled", "true");
    expect(screen.queryByRole("menuitem", { name: /Publish preview|Share module/ })).toBeNull();
    expect(screen.getByRole("button", { name: "Check for new versions" })).toBeEnabled();
  });

  it("allows a first grant even without releases or existing grants on an older API", async () => {
    mockIncluded = [];
    const { data } = moduleResponse("m1");
    const resource = { ...data.data, relationships: { share: { data: [] } } };
    mockGet
      .mockRejectedValueOnce(elideError(400, oldVersion))
      .mockResolvedValueOnce({ data: { ...data, data: resource } });
    renderPage();
    fireEvent.click(await screen.findByRole("button", { name: /Manage module/ }));
    expect(await screen.findByRole("menuitem", { name: /Share module/ })).not.toHaveAttribute("aria-disabled", "true");
    expect(screen.queryByRole("menuitem", { name: /Publish preview/ })).toBeNull();
    expect(mockGet).toHaveBeenCalledTimes(2);
  });

  it("recognizes nullable preview metadata when the fallback lands on a newer replica", async () => {
    const { data } = moduleResponse("m1");
    const attributes = { ...data.data.attributes, refreshRevision: 0 };
    const resource = { ...data.data, attributes, relationships: { share: { data: [] } } };
    const row = { ...stable, attributes: { ...stable.attributes, previewBranch: null, previewSha256: null } };
    mockGet.mockRejectedValueOnce(elideError(400, oldRevision)).mockResolvedValueOnce({
      data: { data: resource, included: [row] },
    });
    renderPage();
    fireEvent.click(await screen.findByRole("button", { name: /Manage module/ }));
    expect(await screen.findByRole("menuitem", { name: /Publish preview/ })).not.toHaveAttribute(
      "aria-disabled",
      "true"
    );
    expect(screen.getByRole("menuitem", { name: /Share module/ })).not.toHaveAttribute("aria-disabled", "true");
    expect(screen.queryByRole("note")).toBeNull();
  });

  it("keeps current actions for an empty sparse response without probing for capabilities", async () => {
    mockIncluded = [];
    renderPage();
    fireEvent.click(await screen.findByRole("button", { name: /Manage module/ }));
    expect(await screen.findByRole("menuitem", { name: /Publish preview/ })).not.toHaveAttribute(
      "aria-disabled",
      "true"
    );
    expect(screen.getByRole("menuitem", { name: /Share module/ })).not.toHaveAttribute("aria-disabled", "true");
    expect(screen.getByRole("button", { name: "Check for new versions" })).toBeEnabled();
    expect(screen.queryByRole("note")).toBeNull();
    expect(mockGet).toHaveBeenCalledTimes(1);
  });

  it("keeps the legacy explanation private to managers and resets capabilities on navigation", async () => {
    permissions.manageModule = false;
    mockGet.mockRejectedValueOnce(elideError(400, oldModule));
    renderPage();
    await screen.findByRole("region", { name: "Usage" });
    expect(screen.queryByRole("note")).toBeNull();
    permissions.manageModule = true;
    fireEvent.click(screen.getByRole("link", { name: "Other module" }));
    expect(await screen.findByRole("button", { name: "Check for new versions" })).toBeEnabled();
    expect(screen.queryByRole("note")).toBeNull();
  });

  it.each([
    [400, "Invalid request"],
    [401, oldModule],
    [403, oldModule],
    [429, oldVersion],
    [503, oldModule],
  ] as const)("does not retry a %i unrelated to the field list", async (status, detail) => {
    mockGet.mockRejectedValueOnce(elideError(status, detail));
    renderPage();
    expect(await screen.findByText("Failed to load the module")).toBeInTheDocument();
    expect(mockGet).toHaveBeenCalledTimes(1);
    expect(mockDetails).not.toHaveBeenCalled();
  });

  it("stops if the compatibility read also fails", async () => {
    mockGet.mockRejectedValueOnce(elideError(400, oldModule)).mockRejectedValueOnce(elideError(400, oldVersion));
    renderPage();
    expect(await screen.findByText("Failed to load the module")).toBeInTheDocument();
    expect(mockGet).toHaveBeenCalledTimes(2);
    expect(mockDetails).not.toHaveBeenCalled();
  });

  it("does not retry a read cancelled during navigation", async () => {
    let fail!: (reason: unknown) => void;
    mockGet.mockImplementationOnce(
      () =>
        new Promise((_, reject) => {
          fail = reject;
        })
    );
    const view = renderPage();
    view.unmount();
    await act(async () => fail(elideError(400, oldVersion)));
    expect(mockGet).toHaveBeenCalledTimes(1);
  });

  it("keeps the same fields and the refresh deadline when the version check completes", async () => {
    await check();
    await complete();
    const [, first] = mockGet.mock.calls[0];
    const [, refreshed] = mockGet.mock.calls[1];
    expect(refreshed.params).toEqual(first.params);
    expect(refreshed.params["fields[module]"]).toContain("refreshRevision");
    expect(refreshed.auxClass).toBe("module-refresh");
    expect(refreshed.timeout).toBe(10_000);
    expect(mockPost).toHaveBeenCalledTimes(1);
  });

  it("can refresh against a replica without previews without queueing another sync", async () => {
    await check();
    mockGet.mockRejectedValueOnce(elideError(400, oldVersion));
    await complete();

    expect(screen.getByRole("status")).toHaveTextContent("No version changes.");
    expect(mockGet).toHaveBeenCalledTimes(3);
    expect(mockGet.mock.calls[2][1].params).toBeUndefined();
    expect(mockGet.mock.calls[2][1].signal).toBe(mockGet.mock.calls[1][1].signal);
    expect(mockPost).toHaveBeenCalledTimes(1);
  });

  it("keeps the queued check without overwriting the selection if the fallback also lacks a revision", async () => {
    await check();
    const fallback = moduleResponse("m1");
    fallback.data.included = [];
    mockGet.mockRejectedValueOnce(elideError(400, oldVersion)).mockResolvedValueOnce(fallback);
    await complete();
    expect(screen.getByRole("status")).toHaveTextContent("Version check queued.");
    expect(screen.getByRole("region", { name: "Usage" })).toHaveTextContent('version = "1.0.0"');
    expect(mockPost).toHaveBeenCalledTimes(1);
    expect(mockGet).toHaveBeenCalledTimes(3);
  });

  it.each(["poll", "snapshot"])("keeps the current version if an older API handles the %s", async (request) => {
    await check();
    if (request === "poll") {
      mockStatus.mockRejectedValueOnce(
        elideError(400, "Invalid value: module does not contain the fields: [refreshRevision]")
      );
    } else {
      mockGet.mockRejectedValueOnce(elideError(400, oldModule));
    }
    mockIncluded = [];
    await complete();
    await advance(90_000);

    expect(screen.getByRole("status")).toHaveTextContent("Version check queued. Reload the page");
    expect(screen.getByRole("region", { name: "Usage" })).toHaveTextContent('version = "1.0.0"');
    expect(screen.getByRole("button", { name: "Check for new versions" })).toBeEnabled();
    expect(mockPost).toHaveBeenCalledTimes(1);
    expect(mockStatus).toHaveBeenCalledTimes(1);
    expect(mockGet).toHaveBeenCalledTimes(request === "poll" ? 1 : 2);
  });

  it("does not report a failed sync request as queued", async () => {
    mockPost.mockRejectedValueOnce(elideError(400, oldModule, "post"));
    await check();
    expect(screen.getByRole("status")).toHaveTextContent("Could not check versions.");
    expect(mockPost).toHaveBeenCalledTimes(1);
    expect(mockStatus).not.toHaveBeenCalled();
  });

  it("warns about the whole module when deleting from a submodule", async () => {
    window._env_ = { ...previous, REACT_APP_REGISTRY_URI: "https://registry.example.test:8443" };
    mockDetails.mockResolvedValue({ data: { ...emptyDetails, submodules: ["private"] } });
    renderPage();
    fireEvent.mouseDown(await screen.findByRole("combobox", { name: "Submodule" }));
    fireEvent.click(await screen.findByText("modules/private"));
    expect(screen.getByRole("region", { name: "Usage" })).toHaveTextContent("acme/network/aws//modules/private");
    fireEvent.click(screen.getByRole("button", { name: /Manage module/ }));
    fireEvent.click(await screen.findByRole("menuitem", { name: /Delete module/ }));
    const dialog = await screen.findByRole("dialog");
    expect(dialog).toHaveTextContent("network module and its only version");
    expect(dialog).toHaveTextContent("registry.example.test:8443/acme/network/aws");
    expect(dialog).not.toHaveTextContent("//modules/private");
  });

  it.each([
    { rows: [], scope: "network module from the acme registry" },
    { rows: [stable, preview], scope: "network module and all 2 versions from the acme registry" },
  ])("describes the deletion of the $scope without a registry address", async ({ rows, scope }) => {
    window._env_ = { ...previous, REACT_APP_REGISTRY_URI: "" };
    mockIncluded = rows;
    renderPage();
    fireEvent.click(await screen.findByRole("button", { name: /Manage module/ }));
    fireEvent.click(await screen.findByRole("menuitem", { name: /Delete module/ }));
    const dialog = await screen.findByRole("dialog");
    expect(dialog).toHaveTextContent(scope);
    expect(dialog).toHaveTextContent("Configurations that use this module");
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

    it("ignores a failed restore still in flight when a different version is selected", async () => {
      mockIncluded = [removed, { ...removed, id: "older", attributes: { version: "0.9.0", status: "removed" } }];
      let rejectRead!: (error: unknown) => void;
      mockDetails.mockReturnValueOnce(
        new Promise((_, reject) => {
          rejectRead = reject;
        })
      );
      renderPage();
      await changeStatus(false);
      await advance(0);
      expect(screen.getByText(/Restoring module details/)).toBeVisible();
      expect(mockDetails).toHaveBeenCalledTimes(1);

      fireEvent.mouseDown(screen.getByRole("combobox", { name: "Version" }));
      fireEvent.click(await screen.findByText("0.9.0 (removed)", { selector: ".ant-select-item-option-content" }));
      await act(async () => rejectRead({ response: { status: 500 } }));
      await advance(60_000);

      expect(screen.getAllByText(/Not available because this version was removed/)[0]).toBeVisible();
      expect(screen.queryByText("The module details could not be loaded.")).not.toBeInTheDocument();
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

  it("queues a version check from the keyboard through the sync endpoint", async () => {
    renderPage();
    const button = await screen.findByRole("button", { name: "Check for new versions" });
    button.focus();
    await userEvent.keyboard("{Enter}");

    await waitFor(() =>
      expect(mockPost).toHaveBeenCalledWith(
        "https://terrakube-api.test/module/v1/organization/org-1/module/m1/sync",
        undefined,
        expect.objectContaining({ signal: expect.any(AbortSignal) })
      )
    );
  });

  async function click(element: HTMLElement) {
    await act(async () => {
      fireEvent.click(element);
    });
  }

  async function check() {
    jest.useFakeTimers();
    const view = renderPage();
    const button = await screen.findByRole("button", { name: "Check for new versions" });
    await click(button);
    return view;
  }

  function advance(ms: number) {
    return act(async () => jest.advanceTimersByTimeAsync(ms));
  }

  async function complete(delay = 2_000, revision = completed) {
    mockModuleAttributes.refreshRevision = revision;
    mockStatus.mockResolvedValue(status(revision));
    await advance(delay);
  }

  it("keeps a removed version unavailable if an older version list arrives after the status change", async () => {
    await check();
    let finish!: (response: unknown) => void;
    mockGet.mockImplementationOnce(
      () =>
        new Promise((resolve) => {
          finish = resolve;
        })
    );
    await complete();
    const stale = moduleResponse("m1");
    await click(screen.getByRole("button", { name: "Manage module" }));
    await click(screen.getByRole("menuitem", { name: /Change status/ }));
    await click(screen.getByRole("radio", { name: "Removed" }));
    await click(await screen.findByRole("button", { name: "Remove version 1.0.0" }));
    await advance(100);
    const usage = screen.getByRole("region", { name: "Usage" });
    expect(usage).toHaveTextContent("no longer served by the registry");
    await act(async () => finish(stale));
    expect(usage).toHaveTextContent("no longer served by the registry");
    expect(screen.getByText("Not available because this version was removed from the registry.")).toBeInTheDocument();
    mockIncluded = [{ ...stable, attributes: { ...stable.attributes, status: "removed" } }, preview];
    await advance(4_000);
    expect(screen.getByRole("button", { name: "View " + preview.attributes.version })).toBeEnabled();
    expect(usage).toHaveTextContent("no longer served by the registry");
    expect(mockPost).toHaveBeenCalledTimes(1);
  });

  it("keeps polling after a status save without scheduling another check", async () => {
    await check();
    await changeStatus(true);
    await advance(100);
    expect(mockPatch).toHaveBeenCalledTimes(1);
    expect(screen.getByRole("button", { name: "Checking versions…" })).toBeDisabled();

    mockIncluded = [{ ...stable, attributes: { ...stable.attributes, status: "removed" } }, preview];
    await complete();
    expect(screen.getByRole("button", { name: "View " + preview.attributes.version })).toBeEnabled();
    expect(screen.getByRole("region", { name: "Usage" })).toHaveTextContent("no longer served by the registry");
    expect(mockPost).toHaveBeenCalledTimes(1);
  });

  it("waits for a new check and reloads once, then offers a new preview without switching versions", async () => {
    mockModuleAttributes.lastRefresh = "2026-12-26T12:00:00Z";
    await check();
    expect(mockPost).toHaveBeenCalledTimes(1);
    expect(mockStatus).not.toHaveBeenCalled();
    const busy = screen.getByRole("button", { name: "Checking versions…" });
    expect(busy).toBeDisabled();
    fireEvent.click(busy);
    await advance(2_000);
    expect(mockStatus).toHaveBeenCalledTimes(1);
    expect(mockStatus.mock.calls[0][0]).toBe("organization/org-1/module/m1?fields[module]=refreshRevision");
    expect(mockPost).toHaveBeenCalledTimes(1);
    expect(mockGet).toHaveBeenCalledTimes(1);
    mockIncluded = [stable, preview];
    await complete(4_000);
    expect(screen.getByRole("status")).toHaveTextContent("Found 1 new version.");
    expect(screen.getByRole("status")).toHaveTextContent("registry");
    const usage = screen.getByRole("region", { name: "Usage" });
    expect(usage).toHaveTextContent('version = "1.0.0"');
    expect(mockDetails).toHaveBeenCalledTimes(1);
    expect(mockGet).toHaveBeenCalledTimes(2);
    await click(screen.getByRole("button", { name: "View " + preview.attributes.version }));
    expect(usage).toHaveTextContent(preview.attributes.version);
    await advance(100_000);
    expect(mockStatus).toHaveBeenCalledTimes(2);
    expect(mockGet).toHaveBeenCalledTimes(2);
    expect(mockGet).toHaveBeenLastCalledWith(
      "organization/org-1/module/m1?include=vcs,version",
      expect.objectContaining({ auxClass: "module-refresh" })
    );
  });

  it("lets a user retry the archive separately when the registry is still catching up", async () => {
    await check();
    mockIncluded = [stable, preview];
    await complete();
    mockDetails.mockRejectedValueOnce(new Error("Registry unavailable"));
    await click(screen.getByRole("button", { name: "View " + preview.attributes.version }));
    expect(screen.getByText("The module details could not be loaded.")).toBeInTheDocument();
    await click(screen.getByRole("button", { name: "Retry module details" }));
    expect(screen.getByText("This module has no README.")).toBeInTheDocument();
    expect(mockPost).toHaveBeenCalledTimes(1);
    expect(mockDetails).toHaveBeenCalledTimes(3);
  });

  it("shows the first version when a previously pending module refreshes", async () => {
    mockIncluded = [];
    mockPost.mockResolvedValueOnce({ status: 202, data: { refreshRevision: 0 } });
    await check();
    expect(mockDetails).not.toHaveBeenCalled();
    mockIncluded = [preview, stable];
    await complete();
    expect(screen.getByRole("status")).toHaveTextContent("Found 2 new versions.");
    expect(screen.getByRole("region", { name: "Usage" })).toHaveTextContent('version = "1.0.0"');
    expect(mockDetails).toHaveBeenCalledTimes(1);
  });

  it("keeps a preview chosen while the check is in flight, even after finding a newer stable release", async () => {
    mockIncluded = [stable, preview];
    await check();
    fireEvent.mouseDown(screen.getByRole("combobox", { name: "Version" }));
    await click(screen.getByText(preview.attributes.version + " (prerelease)"));
    mockIncluded = [...mockIncluded, { ...stable, id: "v3", attributes: { version: "2.0.0" } }];
    await complete();
    expect(screen.getByRole("button", { name: "View 2.0.0" })).toBeEnabled();
    expect(screen.getByRole("region", { name: "Usage" })).toHaveTextContent(preview.attributes.version);
    expect(mockDetails).toHaveBeenCalledTimes(2);
  });

  it.each([
    { description: "unchanged", status: undefined, message: "No version changes." },
    { description: "deprecated", status: "deprecated", message: "Version list updated." },
  ])(
    "keeps a selected submodule and a loaded archive when the version is $description",
    async ({ status, message }) => {
      mockDetails.mockResolvedValue({ data: { ...emptyDetails, submodules: ["private"] } });
      await check();
      const selector = screen.getByRole("combobox", { name: "Submodule" });
      fireEvent.mouseDown(selector);
      await click(screen.getByText("modules/private"));
      expect(mockDetails).toHaveBeenCalledTimes(2);
      mockIncluded = [{ ...stable, attributes: { ...stable.attributes, status } }];
      await complete();
      expect(screen.getByRole("status")).toHaveTextContent(message);
      expect(screen.getByRole("region", { name: "Usage" })).toHaveTextContent("acme/network/aws//modules/private");
      expect(mockDetails).toHaveBeenCalledTimes(2);
    }
  );

  it("removes a disappeared version and ignores its late details", async () => {
    let resolveDetails!: (value: unknown) => void;
    mockDetails.mockImplementationOnce(
      () =>
        new Promise((resolve) => {
          resolveDetails = resolve;
        })
    );
    await check();
    mockIncluded = [];
    await complete();
    expect(mockDetails.mock.calls[0][1].signal.aborted).toBe(true);
    await act(async () => resolveDetails({ data: { ...emptyDetails, submodules: ["obsolete"] } }));
    expect(screen.getByRole("status")).toHaveTextContent("Version list updated.");
    expect(screen.queryByRole("combobox", { name: "Submodule" })).not.toBeInTheDocument();
    expect(screen.getByRole("region", { name: "Usage" })).toHaveTextContent("No versions published");
  });

  it("stops serving the selected version when it has been removed", async () => {
    await check();
    mockIncluded = [{ ...stable, attributes: { ...stable.attributes, status: "removed" } }, preview];
    await complete();
    const usage = screen.getByRole("region", { name: "Usage" });
    expect(usage).toHaveTextContent("Version 1.0.0 is no longer served by the registry.");
    expect(usage).not.toHaveTextContent("Copy configuration");
    expect(mockDetails).toHaveBeenCalledTimes(1);
  });

  it("updates the version menu and stable recommendation when a refresh changes only status", async () => {
    const older = { id: "older", type: "module_version", attributes: { version: "0.9.0" } };
    mockIncluded = [stable, preview, older];
    await check();
    mockIncluded = [{ ...stable, attributes: { ...stable.attributes, status: "removed" } }, preview, older];
    await complete();

    const usage = screen.getByRole("region", { name: "Usage" });
    expect(usage).toHaveTextContent("Use version 0.9.0 instead.");
    fireEvent.mouseDown(screen.getByRole("combobox", { name: "Version" }));
    const option = await screen.findByText("1.0.0 (removed)", { selector: ".ant-select-item-option-content" });
    await waitFor(() => expect(option).toBeVisible());
    expect(mockDetails).toHaveBeenCalledTimes(1);
  });

  it.each(["v1", "replacement"])(
    "keeps refreshed tag and commit for %s when a status write finishes late",
    async (id) => {
      let finishSave!: () => void;
      mockPatch.mockReturnValueOnce(
        new Promise<void>((resolve) => {
          finishSave = resolve;
        })
      );
      await check();
      await changeStatus(true);
      await waitFor(() => expect(mockPatch).toHaveBeenCalledTimes(1));
      mockIncluded = [
        { ...stable, id, attributes: { version: "1.0.0", gitTag: "net/v1.0.0", commit: "b".repeat(40) } },
      ];
      await complete();
      expect(screen.getByText("net/v1.0.0")).toBeVisible();
      const success = jest.spyOn(message, "success");
      try {
        await act(async () => finishSave());
        if (id === stable.id) expect(success).toHaveBeenCalledWith(expect.stringContaining("Version 1.0.0 removed"));
        else expect(success).not.toHaveBeenCalled();
      } finally {
        success.mockRestore();
      }

      expect(screen.getByText("net/v1.0.0")).toBeVisible();
      expect(screen.getByTitle("b".repeat(40))).toBeVisible();
      const usage = screen.getByRole("region", { name: "Usage" });
      if (id === stable.id) expect(usage).toHaveTextContent("no longer served by the registry");
      else expect(usage).toHaveTextContent('version = "1.0.0"');
    }
  );

  it("retries a cached 404 when a check discovers that another manager restored the current version", async () => {
    mockIncluded = [{ ...stable, attributes: { ...stable.attributes, status: "removed" } }];
    mockDetails.mockRejectedValueOnce({ response: { status: 404 } });
    await check();
    expect(mockDetails).not.toHaveBeenCalled();
    mockIncluded = [stable];
    await complete();
    expect(screen.getByText(/Restoring module details/)).toBeVisible();
    await advance(1_000);
    expect(screen.getByText("This module has no README.")).toBeVisible();
    expect(mockDetails).toHaveBeenCalledTimes(2);
    expect(mockPost).toHaveBeenCalledTimes(1);
  });

  it("identifies a moved tag even when the number of versions is unchanged", async () => {
    await check();
    mockIncluded = [{ ...stable, attributes: { ...stable.attributes, commit: "updated" } }];
    await complete();
    expect(screen.getByRole("status")).toHaveTextContent("Version list updated.");
    expect(mockDetails).toHaveBeenCalledTimes(2);
  });

  it("restores the selected submodule after retrying a moved tag", async () => {
    mockDetails.mockResolvedValue({ data: { ...emptyDetails, submodules: ["private"] } });
    await check();
    fireEvent.mouseDown(screen.getByRole("combobox", { name: "Submodule" }));
    await click(screen.getByText("modules/private"));
    mockIncluded = [{ ...stable, attributes: { ...stable.attributes, commit: "updated" } }];
    mockDetails.mockRejectedValueOnce(new Error("Registry unavailable"));
    await complete();

    const usage = screen.getByRole("region", { name: "Usage" });
    expect(usage).toHaveTextContent("acme/network/aws//modules/private");
    expect(screen.getByRole("button", { name: "Copy module address" })).toBeDisabled();
    expect(screen.getByRole("button", { name: "Copy configuration" })).toBeDisabled();
    await click(screen.getByRole("button", { name: "Retry module details" }));
    expect(screen.getByRole("button", { name: "Copy module address" })).toBeEnabled();
    expect(screen.getByRole("button", { name: "Copy configuration" })).toBeEnabled();
    expect(mockDetails.mock.calls.at(-2)?.[1].params).toBeUndefined();
    expect(mockDetails.mock.calls.at(-1)?.[1].params).toEqual({ submodule: "private" });
    expect(screen.getByRole("region", { name: "Usage" })).toHaveTextContent("acme/network/aws//modules/private");
    expect(mockPost).toHaveBeenCalledTimes(1);
  });

  it("keeps the submodule only if the updated archive still contains it", async () => {
    mockDetails.mockResolvedValue({ data: { ...emptyDetails, submodules: ["private"] } });
    await check();
    fireEvent.mouseDown(screen.getByRole("combobox", { name: "Submodule" }));
    await click(screen.getByText("modules/private"));
    mockIncluded = [{ ...stable, attributes: { ...stable.attributes, commit: "updated" } }];
    await complete();
    expect(screen.getByRole("region", { name: "Usage" })).toHaveTextContent("acme/network/aws//modules/private");
    expect(mockDetails).toHaveBeenCalledTimes(4);
    await click(screen.getByRole("button", { name: "Check for new versions" }));
    mockIncluded = [stable];
    mockDetails.mockResolvedValue({ data: emptyDetails });
    await complete(2_000, completed + 1);
    expect(screen.getByRole("region", { name: "Usage" })).not.toHaveTextContent("//modules/private");
    expect(screen.queryByRole("combobox", { name: "Submodule" })).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Copy configuration" })).toBeEnabled();
  });

  it("shows a repository error and clears it after a successful retry", async () => {
    await check();
    mockModuleAttributes.lastRefreshError = "Repository unavailable";
    await complete();
    expect(screen.getByText("Repository unavailable")).toBeInTheDocument();
    expect(screen.getByRole("status")).toHaveTextContent("Could not read versions");
    await click(screen.getByRole("button", { name: "Check for new versions" }));
    mockModuleAttributes.lastRefreshError = null;
    await complete(2_000, completed + 1);
    expect(screen.queryByText("Repository unavailable")).not.toBeInTheDocument();
    expect(screen.getByRole("status")).toHaveTextContent("No version changes.");
  });

  it("reports a queue failure locally and allows retry", async () => {
    mockPost.mockRejectedValueOnce(new Error("Access denied"));
    await check();
    expect(screen.getByRole("status")).toHaveTextContent("Access denied");
    expect(screen.getByRole("button", { name: "Check for new versions" })).toBeEnabled();
    await advance(60_000);
    expect(mockPost).toHaveBeenCalledTimes(1);
    expect(mockStatus).not.toHaveBeenCalled();
  });

  it("keeps the current snapshot when the completed check returns stale data", async () => {
    await check();
    mockStatus.mockResolvedValue(status(completed));
    mockIncluded = [];
    mockModuleAttributes.refreshRevision = initial;
    await advance(2_000);
    expect(screen.getByRole("status")).toHaveTextContent("out of date");
    expect(screen.getByRole("region", { name: "Usage" })).toHaveTextContent('version = "1.0.0"');
    expect(screen.getByRole("button", { name: "Check for new versions" })).toBeEnabled();
  });

  it("reports a failed poll locally, without repeating the POST or replacing the version list", async () => {
    await check();
    mockStatus.mockRejectedValueOnce(new Error("Checks unavailable"));
    await advance(120_000);
    expect(screen.getByRole("status")).toHaveTextContent("Checks unavailable");
    expect(mockPost).toHaveBeenCalledTimes(1);
    expect(mockGet).toHaveBeenCalledTimes(1);
    expect(mockStatus).toHaveBeenCalledTimes(1);
  });

  it("waits past a scheduled refresh committed after the page loaded but before sync", async () => {
    mockModuleAttributes.refreshRevision = initial;
    mockPost.mockResolvedValueOnce({ status: 202, data: { refreshRevision: completed } });
    mockStatus.mockResolvedValue(status(completed));
    await check();
    await advance(2_000);
    expect(screen.queryByText("No version changes.")).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Checking versions…" })).toBeDisabled();
    expect(mockGet).toHaveBeenCalledTimes(1);

    mockIncluded = [stable, preview];
    await complete(4_000, completed + 1);
    expect(screen.getByRole("button", { name: "View " + preview.attributes.version })).toBeEnabled();
    expect(mockPost).toHaveBeenCalledTimes(1);
    expect(mockGet).toHaveBeenCalledTimes(2);
  });

  it.each(["2026-12-27T20:00:00Z", "2026-12-27T19:59:59Z"])(
    "recognizes completion by revision even if the clock reads %s",
    async (time) => {
      mockModuleAttributes.lastRefresh = "2026-12-27T20:00:00Z";
      mockModuleAttributes.refreshRevision = initial;
      await check();
      mockModuleAttributes.lastRefresh = time;
      mockIncluded = [stable, preview];
      await complete();
      expect(screen.getByRole("button", { name: "View " + preview.attributes.version })).toBeEnabled();
      expect(mockGet).toHaveBeenCalledTimes(2);
      expect(mockPost).toHaveBeenCalledTimes(1);
    }
  );

  it.each([-1, 1.5, Number.MAX_SAFE_INTEGER + 1])(
    "does not treat an invalid revision %s as complete",
    async (value) => {
      await check();
      mockStatus.mockResolvedValue(status(value));
      await advance(2_000);
      expect(screen.getByRole("status")).toHaveTextContent("Invalid refresh revision.");
      expect(mockGet).toHaveBeenCalledTimes(1);
    }
  );

  it("reports a queued check without assuming completion on an older API", async () => {
    mockPost.mockResolvedValueOnce({ status: 202 });
    await check();
    await advance(90_000);
    expect(screen.getByRole("status")).toHaveTextContent("Version check queued.");
    expect(mockStatus).not.toHaveBeenCalled();
    expect(mockGet).toHaveBeenCalledTimes(1);
  });

  it("uses the newer revision if the page is ahead of the queued response", async () => {
    mockModuleAttributes.refreshRevision = completed;
    await check();
    mockStatus.mockResolvedValue(status(completed));
    await advance(2_000);
    expect(mockGet).toHaveBeenCalledTimes(1);
    expect(screen.getByRole("button", { name: "Checking versions…" })).toBeDisabled();
  });

  it("times out when the completion revision stays unchanged", async () => {
    await check();
    await advance(91_000);
    expect(screen.getByRole("status")).toHaveTextContent("still be running");
    expect(mockGet).toHaveBeenCalledTimes(1);
    expect(mockStatus.mock.calls.length).toBeLessThanOrEqual(12);
    const requests = mockStatus.mock.calls.length;
    await advance(60_000);
    expect(mockStatus).toHaveBeenCalledTimes(requests);
    await click(screen.getByRole("button", { name: "Check for new versions" }));
    await complete();
    expect(screen.getByRole("status")).toHaveTextContent("No version changes.");
    expect(mockPost).toHaveBeenCalledTimes(2);
  });

  it("never overlaps polls and aborts a stalled request on unmount", async () => {
    mockStatus.mockImplementationOnce(() => new Promise(() => {}));
    const view = await check();
    await advance(30_000);
    expect(mockStatus).toHaveBeenCalledTimes(1);
    const signal = mockStatus.mock.calls[0][1].signal;
    expect(signal.aborted).toBe(false);
    view.unmount();
    expect(signal.aborted).toBe(true);
  });

  it("ignores a previous module's in-flight check after navigation", async () => {
    let resolveStatus!: (value: unknown) => void;
    mockStatus.mockImplementationOnce(
      () =>
        new Promise((resolve) => {
          resolveStatus = resolve;
        })
    );
    await check();
    await advance(2_000);
    await click(screen.getByRole("link", { name: "Other module" }));
    expect(mockStatus.mock.calls[0][1].signal.aborted).toBe(true);
    await act(async () => resolveStatus(status(completed)));
    await advance(60_000);
    expect(mockGet).toHaveBeenCalledTimes(2);
    expect(mockPost).toHaveBeenCalledTimes(1);
    expect(screen.getByRole("region", { name: "Usage" })).toHaveTextContent("acme/cluster/aws");
  });

  it("offers the version check only with manageModule", async () => {
    permissions.manageModule = false;
    renderPage();

    expect(await screen.findByText("Last checked")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Check for new versions" })).not.toBeInTheDocument();
    expect(mockStatus).not.toHaveBeenCalled();
    expect(mockPost).not.toHaveBeenCalled();
  });
});
