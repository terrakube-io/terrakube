import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter, Route, Routes } from "react-router-dom";
import { copyValue } from "@/modules/utils/clipboard";
import { ProviderDetails } from "../ProviderDetails";
import { deleteHostedProvider, deleteProviderCascade, deleteVersion, getProvider } from "../providerService";

const permissions = { manageProvider: false };

jest.mock("@/modules/utils/clipboard", () => ({ copyValue: jest.fn().mockResolvedValue(undefined) }));
jest.mock("@/modules/permissions/useOrgPermissions", () => ({
  useOrgPermissions: () => ({ permissions, loading: false }),
}));
jest.mock("../providerService", () => ({
  getProvider: jest.fn(),
  listPublishEvents: jest.fn(() =>
    Promise.resolve([
      {
        id: "e2",
        type: "provider_publish_event",
        attributes: {
          action: "platform_published",
          providerName: "internal",
          versionNumber: "1.1.0",
          detail: "linux_amd64",
          actor: "alice@example.com",
          createdDate: "2026-12-02T10:05:00Z",
        },
      },
      {
        id: "e1",
        type: "provider_publish_event",
        attributes: {
          action: "version_verified",
          providerName: "internal",
          versionNumber: "1.1.0",
          detail: "signed with key 34365D9472D7468F",
          actor: "alice@example.com",
          createdDate: "2026-12-02T10:00:00Z",
        },
      },
    ])
  ),
  deleteProviderCascade: jest.fn(() => Promise.resolve()),
  deleteHostedProvider: jest.fn(() => Promise.resolve()),
  deleteVersion: jest.fn(() => Promise.resolve()),
  deleteImplementation: jest.fn(() => Promise.resolve()),
  updateVersionStatus: jest.fn(),
  updateVersionProtocols: jest.fn(),
  uploadReleaseFile: jest.fn(),
  findVersion: jest.fn(),
}));

const importedProvider = {
  data: {
    id: "p1",
    type: "provider",
    attributes: { name: "random", description: "", registryNamespace: "hashicorp", imported: true },
  },
  included: [{ id: "v1", type: "version", attributes: { versionNumber: "3.6.0", protocols: "5.0" } }],
};

const hostedProvider = {
  data: { id: "p1", type: "provider", attributes: { name: "internal", description: "Our provider", hosted: true } },
  included: [
    {
      id: "v1",
      type: "version",
      attributes: {
        versionNumber: "1.1.0",
        protocols: "5.0",
        status: "active",
        verified: true,
        createdBy: "alice@example.com",
        createdDate: "2026-12-02T10:00:00Z",
      },
      relationships: {
        implementation: {
          data: [
            { id: "i1", type: "implementation" },
            { id: "i2", type: "implementation" },
          ],
        },
        signingKey: { data: { id: "k1", type: "provider_signing_key" } },
        documentation: { data: null },
      },
    },
    {
      id: "v2",
      type: "version",
      attributes: {
        versionNumber: "1.2.0",
        protocols: "5.0",
        status: "active",
        verified: false,
        createdBy: "bob@example.com",
        createdDate: "2026-12-03T10:00:00Z",
      },
      relationships: { implementation: { data: [] }, signingKey: { data: null }, documentation: { data: null } },
    },
    {
      id: "i1",
      type: "implementation",
      attributes: { os: "linux", arch: "amd64", filename: null, sizeBytes: 1048576 },
    },
    {
      id: "i2",
      type: "implementation",
      attributes: { os: "darwin", arch: "arm64", filename: null, sizeBytes: 1048576 },
    },
    { id: "k1", type: "provider_signing_key", attributes: { keyId: "34365D9472D7468F", fingerprint: "ABC" } },
  ],
};

const renderPage = (organizationName = "acme") =>
  render(
    <MemoryRouter initialEntries={["/organizations/org-1/registry/providers/p1"]}>
      <Routes>
        <Route
          path="/organizations/:orgid/registry/providers/:providerid"
          element={<ProviderDetails organizationName={organizationName} />}
        />
        <Route path="/organizations/:orgid/registry" element={<div>Registry page</div>} />
      </Routes>
    </MemoryRouter>
  );

describe("ProviderDetails delete action", () => {
  beforeEach(() => (getProvider as jest.Mock).mockResolvedValue(importedProvider));

  it.each([
    [false, "true"],
    [true, "false"],
  ])("is disabled without manageProvider (manageProvider=%s)", async (allowed, ariaDisabled) => {
    permissions.manageProvider = allowed;
    renderPage();
    fireEvent.click(await screen.findByRole("button", { name: /Manage provider/ }));

    const item = await screen.findByRole("menuitem", { name: /Delete provider/ });
    expect(item.getAttribute("aria-disabled")).toBe(ariaDisabled);
    fireEvent.click(item);
    if (allowed) expect(await screen.findByRole("dialog")).toBeInTheDocument();
    else expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });

  it("withholds configuration for versions that have no platform yet", async () => {
    renderPage();
    const usage = await screen.findByRole("region", { name: "Usage" });
    expect(usage).toHaveTextContent("No platform packages");
    expect(within(usage).queryByRole("button", { name: "Copy configuration" })).not.toBeInTheDocument();
  });

  it("defaults to an active stable release that has a platform", async () => {
    const version = (versionNumber: string, status: string = "active") => ({
      id: versionNumber,
      type: "version",
      attributes: { versionNumber, status, protocols: "5.0" },
      relationships: { implementation: { data: [{ id: "platform" }] } },
    });
    (getProvider as jest.Mock).mockResolvedValue({
      ...importedProvider,
      included: [
        ...importedProvider.included,
        version("4.0.0-rc.1"),
        version("3.5.0", "deprecated"),
        version("3.4.0"),
        { id: "platform", type: "implementation", attributes: { os: "linux", arch: "amd64" } },
      ],
    });
    renderPage();
    const usage = await screen.findByRole("region", { name: "Usage" });
    expect(usage).toHaveTextContent('version = "3.4.0"');
    expect(within(usage).getByRole("button", { name: "Copy configuration" })).toBeEnabled();
    fireEvent.mouseDown(screen.getByRole("combobox", { name: "Version" }));
    fireEvent.click(await screen.findByText("3.6.0 (no platforms)", { selector: ".ant-select-item-option-content" }));
    expect(usage).toHaveTextContent("No platform packages");
    expect(usage).toHaveTextContent("Use version 3.4.0 instead.");
    expect(within(usage).queryByRole("button", { name: "Copy configuration" })).not.toBeInTheDocument();
    fireEvent.mouseDown(screen.getByRole("combobox", { name: "Version" }));
    fireEvent.click(
      await screen.findByText("4.0.0-rc.1 (prerelease)", { selector: ".ant-select-item-option-content" })
    );
    expect(usage).toHaveTextContent('version = "4.0.0-rc.1"');
  });

  it("keeps the public registry documentation link for an imported provider", async () => {
    permissions.manageProvider = false;
    renderPage();
    const link = await screen.findByRole("link", { name: /Provider documentation/ });
    expect(link).toHaveAttribute("href", "https://registry.terraform.io/providers/hashicorp/random/latest/docs");
    expect(screen.queryByRole("heading", { name: "Versions" })).not.toBeInTheDocument();
  });
});

describe("ProviderDetails for a hosted provider", () => {
  beforeEach(() => {
    jest.clearAllMocks();
    permissions.manageProvider = true;
    (getProvider as jest.Mock).mockResolvedValue(hostedProvider);
  });

  const versionRow = async (version: string) => {
    const section = await screen.findByRole("region", { name: "Versions" });
    return within(section).getByText(version).closest("tr")!;
  };

  it("withholds provider installation without a configured registry address", async () => {
    const previous = window._env_;
    window._env_ = { ...previous, REACT_APP_REGISTRY_URI: "" };
    try {
      renderPage();
      expect(await screen.findByRole("region", { name: "Usage" })).toHaveTextContent(/configure the registry address/);
      expect(screen.queryByRole("button", { name: "Copy provider address" })).not.toBeInTheDocument();
      expect(screen.queryByRole("button", { name: "Copy configuration" })).not.toBeInTheDocument();
      expect(screen.queryByText(/registry\.example\.com/)).not.toBeInTheDocument();
    } finally {
      window._env_ = previous;
    }
  });

  it("withholds the address and configuration until the organization name loads", async () => {
    renderPage("");
    await screen.findByRole("region", { name: "Usage" });
    expect(screen.queryByRole("button", { name: "Copy provider address" })).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Copy configuration" })).not.toBeInTheDocument();
    expect(screen.queryByText(/\/\/internal/)).not.toBeInTheDocument();
  });

  it("copies a valid local name without changing the source of a provider starting with a digit", async () => {
    (getProvider as jest.Mock).mockResolvedValue({
      ...hostedProvider,
      data: { ...hostedProvider.data, attributes: { ...hostedProvider.data.attributes, name: "1password" } },
    });
    renderPage();
    fireEvent.click(await screen.findByRole("button", { name: "Copy configuration" }));
    expect(await screen.findByText("Configuration copied")).toBeVisible();
    expect(copyValue).toHaveBeenCalledWith(
      expect.stringContaining('provider-1password = {\n      source  = "terrakube-registry.test/acme/1password"')
    );
  });

  it("shows platforms, size, publisher, publish time, status, and signing key for each version", async () => {
    renderPage();
    expect(await screen.findByText("Custom")).toBeInTheDocument();

    const row = await versionRow("1.1.0");
    expect(within(row).getByText("linux/amd64")).toBeInTheDocument();
    expect(within(row).getByText("darwin/arm64")).toBeInTheDocument();
    expect(within(row).getByText("2.0 MiB")).toBeInTheDocument();
    expect(within(row).getByText("alice@example.com")).toBeInTheDocument();
    expect(within(row).getByText(/2026/)).toBeInTheDocument();
    expect(within(row).getByText("Active")).toBeInTheDocument();
    expect(within(row).getByText("34365D9472D7468F")).toBeInTheDocument();
  });

  it("copies a published stable release by default and the exact prerelease on request", async () => {
    const previous = window._env_;
    const preview = {
      id: "v-preview",
      type: "version",
      attributes: { versionNumber: "2.0.0-preview.pr42.g7a153fe", verified: true, protocols: "5.0" },
      relationships: { implementation: { data: [{ id: "i1" }] } },
    };
    (getProvider as jest.Mock).mockResolvedValue({
      ...hostedProvider,
      included: [preview, ...hostedProvider.included],
    });
    window._env_ = { ...previous, REACT_APP_REGISTRY_URI: "https://registry.example.com:8443" };
    try {
      renderPage();
      const usage = await screen.findByRole("region", { name: "Usage" });
      expect(usage).toHaveTextContent('version = "1.1.0"');
      fireEvent.mouseDown(screen.getByRole("combobox", { name: "Version" }));
      fireEvent.click(
        await screen.findByText(`${preview.attributes.versionNumber} (prerelease)`, {
          selector: ".ant-select-item-option-content",
        })
      );
      expect(usage).toHaveTextContent("Prerelease");
      await act(async () => {
        fireEvent.click(within(usage).getByRole("button", { name: "Copy configuration" }));
      });
      expect(copyValue).toHaveBeenCalledWith(
        expect.stringContaining(
          'source  = "registry.example.com:8443/acme/internal"\n      version = "2.0.0-preview.pr42.g7a153fe"'
        )
      );
    } finally {
      window._env_ = previous;
    }
  });

  it.each([true, false])("keeps invalid legacy rows manageable without a snippet (valid release %s)", async (mixed) => {
    const versions = (mixed ? ["main", "1.2.3"] : ["main"]).map((versionNumber) => ({
      id: versionNumber,
      type: "version",
      attributes: { versionNumber, protocols: "5.0" },
      relationships: { implementation: { data: [{ id: "i1" }] } },
    }));
    (getProvider as jest.Mock).mockResolvedValue({
      ...importedProvider,
      included: [...versions, { id: "i1", type: "implementation", attributes: { os: "linux", arch: "amd64" } }],
    });
    renderPage();
    const usage = await screen.findByRole("region", { name: "Usage" });
    if (mixed) {
      expect(usage).toHaveTextContent('version = "1.2.3"');
      fireEvent.mouseDown(screen.getByRole("combobox", { name: "Version" }));
      fireEvent.click(await screen.findByText("main", { selector: ".ant-select-item-option-content" }));
    }
    expect(usage).toHaveTextContent("not a valid provider release");
    expect(usage).not.toHaveTextContent('version = "main"');
    expect(within(usage).queryByRole("button", { name: "Copy configuration" })).not.toBeInTheDocument();
  });

  it("does not offer install instructions for an unpublished version", async () => {
    (getProvider as jest.Mock).mockResolvedValue({
      ...hostedProvider,
      included: hostedProvider.included.filter((item) => item.type === "version" && item.id !== "v1"),
    });
    renderPage();
    const usage = await screen.findByRole("region", { name: "Usage" });
    expect(usage).toHaveTextContent("This version is not published");
    expect(within(usage).queryByRole("button", { name: "Copy configuration" })).not.toBeInTheDocument();
  });

  it("keeps verified versions without packages visible and never recommends a preview as a replacement", async () => {
    (getProvider as jest.Mock).mockResolvedValue({
      ...hostedProvider,
      included: [
        { id: "draft", type: "version", attributes: { versionNumber: "1.0.0", verified: true } },
        {
          id: "other",
          type: "version",
          attributes: { versionNumber: "2.0.0-rc.1", verified: true },
          relationships: { implementation: { data: [{ id: "platform" }] } },
        },
        { id: "platform", type: "implementation", attributes: { os: "linux", arch: "amd64" } },
      ],
    });
    renderPage();
    const usage = await screen.findByRole("region", { name: "Usage" });
    expect(usage).toHaveTextContent('version = "2.0.0-rc.1"');
    fireEvent.mouseDown(screen.getByRole("combobox", { name: "Version" }));
    fireEvent.click(await screen.findByText("1.0.0 (no platforms)", { selector: ".ant-select-item-option-content" }));
    expect(usage).toHaveTextContent("No platform packages");
    expect(usage).not.toHaveTextContent("2.0.0-rc.1");
    expect(within(usage).queryByRole("button", { name: "Copy configuration" })).not.toBeInTheDocument();
  });

  it("marks a draft version as incomplete", async () => {
    renderPage();
    const row = await versionRow("1.2.0");
    expect(within(row).getByText("Incomplete")).toBeInTheDocument();
    expect(within(await versionRow("1.1.0")).queryByText("Incomplete")).not.toBeInTheDocument();
  });

  it("asks for confirmation before deleting a version and warns about init failures", async () => {
    renderPage();
    const row = await versionRow("1.1.0");
    fireEvent.click(within(row).getByRole("button", { name: "Actions for version 1.1.0" }));
    fireEvent.click(await screen.findByRole("menuitem", { name: /Delete version/ }));

    const dialog = await screen.findByRole("dialog");
    expect(dialog).toHaveTextContent(/fail at\s+init/);
    expect(dialog).toHaveTextContent("Keep the lock file");
    expect(dialog).toHaveTextContent("Publish changed packages under a new version");
    expect(dialog).not.toHaveTextContent("init -upgrade");
    expect(deleteVersion).not.toHaveBeenCalled();
    fireEvent.change(within(dialog).getByLabelText("Type the name to confirm"), { target: { value: "1.1.0" } });
    fireEvent.click(within(dialog).getByRole("button", { name: "Delete version" }));
    expect(await screen.findByText("Version 1.1.0 deleted")).toBeVisible();

    await waitFor(() => expect(deleteVersion).toHaveBeenCalledWith("org-1", "p1", "v1"));
  });

  it("deletes a hosted provider in one request", async () => {
    renderPage();
    fireEvent.click(await screen.findByRole("button", { name: /Manage provider/ }));
    fireEvent.click(await screen.findByRole("menuitem", { name: /Delete provider/ }));
    const dialog = await screen.findByRole("dialog");
    fireEvent.change(within(dialog).getByLabelText("Type the name to confirm"), { target: { value: "internal" } });
    fireEvent.click(within(dialog).getByRole("button", { name: "Delete provider" }));
    expect(await screen.findByText("Provider internal deleted")).toBeVisible();

    await waitFor(() => expect(deleteHostedProvider).toHaveBeenCalledWith("org-1", "p1"));
    expect(deleteProviderCascade).not.toHaveBeenCalled();
  });

  it("lists the activity of the provider", async () => {
    renderPage();
    const activity = await screen.findByRole("list", { name: "Activity" });
    expect(within(activity).getByText(/published platform linux_amd64/)).toBeInTheDocument();
    expect(within(activity).getByText(/verified version 1.1.0/)).toBeInTheDocument();
    expect(within(activity).getAllByText("alice@example.com")).toHaveLength(2);
  });

  it("links to the documentation of the selected version", async () => {
    renderPage();
    const link = await screen.findByRole("link", { name: "Documentation" });
    expect(link).toHaveAttribute("href", "/organizations/org-1/registry/providers/p1/docs/1.1.0");
  });

  it("offers Publish version only to managers", async () => {
    permissions.manageProvider = false;
    renderPage();
    expect(await screen.findByRole("button", { name: /Publish version/ })).toBeDisabled();
  });
});
