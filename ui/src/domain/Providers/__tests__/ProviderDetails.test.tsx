import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter, Route, Routes } from "react-router-dom";
import { ProviderDetails } from "../ProviderDetails";
import { deleteHostedProvider, deleteProviderCascade, deleteVersion, getProvider } from "../providerService";

const permissions = { manageProvider: false };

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

const renderPage = () =>
  render(
    <MemoryRouter initialEntries={["/organizations/org-1/registry/providers/p1"]}>
      <Routes>
        <Route
          path="/organizations/:orgid/registry/providers/:providerid"
          element={<ProviderDetails organizationName="acme" />}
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
    expect(dialog).toHaveTextContent(/lock file/);
    expect(deleteVersion).not.toHaveBeenCalled();
    fireEvent.change(within(dialog).getByLabelText("Type the name to confirm"), { target: { value: "1.1.0" } });
    fireEvent.click(within(dialog).getByRole("button", { name: "Delete version" }));

    await waitFor(() => expect(deleteVersion).toHaveBeenCalledWith("org-1", "p1", "v1"));
  });

  it("deletes a hosted provider in one request", async () => {
    renderPage();
    fireEvent.click(await screen.findByRole("button", { name: /Manage provider/ }));
    fireEvent.click(await screen.findByRole("menuitem", { name: /Delete provider/ }));
    const dialog = await screen.findByRole("dialog");
    fireEvent.change(within(dialog).getByLabelText("Type the name to confirm"), { target: { value: "internal" } });
    fireEvent.click(within(dialog).getByRole("button", { name: "Delete provider" }));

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
