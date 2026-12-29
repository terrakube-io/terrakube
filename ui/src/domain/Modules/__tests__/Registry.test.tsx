import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter, Route, Routes, useNavigate } from "react-router-dom";
import axiosInstance from "../../../config/axiosConfig";
import { Registry } from "../Registry";

jest.mock("../../../config/axiosConfig", () => ({
  __esModule: true,
  default: { get: jest.fn(), post: jest.fn() },
  getErrorMessage: (err: any) => err?.message || "Error",
}));

const moduleItem = (id: string, name: string, description = "") => ({
  id,
  type: "module",
  attributes: { name, description, provider: "aws", latestVersion: "1.0.0", downloadQuantity: 3 },
});

let permissions = { manageModule: true, manageProvider: false };
jest.mock("@/modules/permissions/useOrgPermissions", () => ({
  useOrgPermissions: () => ({ permissions, loading: false }),
}));

const BackButton = () => {
  const navigate = useNavigate();
  return (
    <button type="button" onClick={() => navigate(-1)}>
      back
    </button>
  );
};

const renderRegistry = (
  modules: unknown[],
  initialEntries = ["/organizations/org-1/registry"],
  providers = {
    data: [{ id: "p-1", type: "provider", attributes: { name: "random", hosted: false, imported: false } }],
    included: [] as unknown[],
  }
) => {
  (axiosInstance.get as jest.Mock).mockImplementation((url: string) =>
    Promise.resolve({
      data: url.includes("/module")
        ? { data: modules }
        : url.includes("/provider")
          ? providers
          : { data: { attributes: { name: "acme" } } },
    })
  );
  return render(
    <MemoryRouter initialEntries={initialEntries} initialIndex={initialEntries.length - 1}>
      <BackButton />
      <Routes>
        <Route
          path="/organizations/:orgid/registry"
          element={<Registry organizationName="acme" setOrganizationName={jest.fn()} />}
        />
        <Route path="/organizations/:orgid/registry/providers/:providerid" element={<div>Provider page</div>} />
      </Routes>
    </MemoryRouter>
  );
};

describe("Registry", () => {
  beforeEach(() => {
    permissions = { manageModule: true, manageProvider: false };
  });

  it("lists only an installable release for a hosted provider and prefers stable", async () => {
    const version = (versionNumber: string, status = "active", verified = true, platforms = 1) => ({
      id: versionNumber,
      type: "version",
      attributes: { versionNumber, status, verified },
      relationships: {
        provider: { data: { id: "p-1" } },
        implementation: { data: Array.from({ length: platforms }, () => ({ id: "i" })) },
      },
    });
    renderRegistry([], ["/organizations/org-1/registry?tab=providers"], {
      data: [{ id: "p-1", type: "provider", attributes: { name: "network", hosted: true, imported: false } }],
      included: [
        version("4.0.0", "removed"),
        version("3.0.0", "active", false),
        version("2.5.0", "active", true, 0),
        version("2.0.0-preview.1"),
        version("1.10.0"),
        version("1.9.0"),
      ],
    });
    expect(await screen.findByText("1.10.0")).toBeInTheDocument();
  });

  it("uses the same active stable version as imported provider details", async () => {
    const version = (versionNumber: string, status = "active", ready = true) => ({
      type: "version",
      id: versionNumber,
      attributes: { versionNumber, status, verified: false },
      relationships: { provider: { data: { id: "p-1" } }, implementation: { data: ready ? [{ id: "i" }] : [] } },
    });
    renderRegistry([], ["/organizations/org-1/registry?tab=providers"], {
      data: [{ id: "p-1", type: "provider", attributes: { name: "network", hosted: false, imported: true } }],
      included: [
        version("3.6.0", "active", false),
        version("4.0.0-rc.1"),
        version("3.5.0", "deprecated"),
        version("3.4.0"),
      ],
    });
    expect(await screen.findByText("3.4.0")).toBeInTheDocument();
  });

  it("counts the modules that match the search", async () => {
    renderRegistry([moduleItem("m-1", "vpc", "Network"), moduleItem("m-2", "eks")]);

    expect(await screen.findByRole("heading", { name: "Modules (2)" })).toBeInTheDocument();
    fireEvent.change(screen.getByLabelText("Search modules"), { target: { value: "network" } });
    expect(screen.getByRole("heading", { name: "Modules (1)" })).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "vpc" })).toBeInTheDocument();

    fireEvent.change(screen.getByLabelText("Search modules"), { target: { value: "nothing" } });
    expect(screen.getByText('No modules match "nothing".')).toBeInTheDocument();
  });

  it("offers to publish a module when the registry is empty", async () => {
    renderRegistry([]);

    expect(await screen.findByText(/There are no modules in acme yet/)).toBeInTheDocument();
    expect(screen.queryByRole("heading", { name: /Modules \(/ })).not.toBeInTheDocument();
  });

  it("loads providers when Back returns to the providers tab", async () => {
    renderRegistry(
      [moduleItem("m-1", "vpc")],
      ["/organizations/org-1/registry?tab=providers", "/organizations/org-1/registry"]
    );
    expect(await screen.findByRole("heading", { name: "Modules (1)" })).toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: "back" }));

    expect(await screen.findByRole("heading", { name: "Providers (1)" })).toBeInTheDocument();
  });

  it("offers publishing only to members who can manage modules", async () => {
    permissions = { manageModule: false, manageProvider: false };
    renderRegistry([]);

    expect(await screen.findByText(/There are no modules in acme yet/)).toBeInTheDocument();
    expect(screen.queryByRole("link", { name: /Publish module/ })).not.toBeInTheDocument();
    expect(screen.getAllByRole("link", { name: /Search public registry/ }).length).toBeGreaterThan(0);
  });

  it("offers Publish provider on the providers tab only to members who can manage providers", async () => {
    renderRegistry([], ["/organizations/org-1/registry?tab=providers"]);
    expect(await screen.findByRole("heading", { name: "Providers (1)" })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /Publish provider/ })).not.toBeInTheDocument();
  });

  it("creates a custom provider and opens it", async () => {
    permissions = { manageModule: true, manageProvider: true };
    (axiosInstance.post as jest.Mock).mockResolvedValue({ data: { data: { id: "p-2", type: "provider" } } });
    renderRegistry([], ["/organizations/org-1/registry?tab=providers"]);

    fireEvent.click(await screen.findByRole("button", { name: /Publish provider/ }));
    const dialog = await screen.findByRole("dialog");
    fireEvent.change(within(dialog).getByLabelText("Name"), { target: { value: "-internal" } });
    fireEvent.click(within(dialog).getByRole("button", { name: "Create provider" }));
    expect(await within(dialog).findByText(/not starting or ending with a hyphen/)).toBeInTheDocument();
    expect(axiosInstance.post).not.toHaveBeenCalled();

    fireEvent.change(within(dialog).getByLabelText("Name"), { target: { value: "internal" } });
    fireEvent.click(within(dialog).getByRole("button", { name: "Create provider" }));
    await waitFor(() =>
      expect(axiosInstance.post).toHaveBeenCalledWith(
        "organization/org-1/provider",
        { data: { type: "provider", attributes: { name: "internal", description: "", hosted: true } } },
        expect.anything()
      )
    );
    expect(await screen.findByText("Provider page")).toBeInTheDocument();
  });
});
