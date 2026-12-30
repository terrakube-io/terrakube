import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { copyValue } from "@/modules/utils/clipboard";
import { MemoryRouter, Route, Routes, useLocation, useNavigate } from "react-router-dom";
import axiosInstance, { axiosAuxiliary } from "../../../config/axiosConfig";
import { Registry } from "../Registry";

jest.mock("../../../config/axiosConfig", () => ({
  __esModule: true,
  default: { get: jest.fn(), post: jest.fn() },
  axiosAuxiliary: { get: jest.fn() },
  getErrorMessage: (err: any) => err?.message || "Error",
}));

jest.mock("@/modules/utils/clipboard", () => ({ copyValue: jest.fn().mockResolvedValue(undefined) }));

const Location = () => <span data-testid="location">{useLocation().search}</span>;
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
  const read = (_url: string, { params }: { params: { include: string } }) =>
    Promise.resolve({
      data: {
        data: { attributes: { name: "acme" } },
        included: params.include === "module" ? modules : [...providers.data, ...providers.included],
      },
    });
  (axiosInstance.get as jest.Mock).mockImplementation(read);
  (axiosAuxiliary.get as jest.Mock).mockImplementation(read);
  return render(
    <MemoryRouter initialEntries={initialEntries} initialIndex={initialEntries.length - 1}>
      <BackButton />
      <Location />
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
    jest.clearAllMocks();
    permissions = { manageModule: true, manageProvider: false };
  });

  const previousEnv = window._env_;
  afterEach(() => {
    window._env_ = previousEnv;
    localStorage.removeItem("terrakube.listViewMode");
  });

  it("loads just the selected tab, includes rows beyond 500 and reuses both lists", async () => {
    const modules = Array.from({ length: 505 }, (_, i) => moduleItem("m-" + i, "network-" + (i + 1)));
    const providers = Array.from({ length: 505 }, (_, i) => ({
      id: "p-" + i,
      type: "provider",
      attributes: { name: "dns-" + (i + 1), hosted: false, imported: true },
    }));
    renderRegistry(modules, ["/organizations/org-1/registry?view=cards"], { data: providers, included: [] });
    const input = await screen.findByLabelText("Search modules");
    expect(axiosInstance.get).toHaveBeenCalledTimes(1);
    expect(axiosInstance.get).toHaveBeenCalledWith("organization/org-1", {
      signal: expect.any(AbortSignal),
      params: {
        include: "module",
        "fields[organization]": "name",
        "fields[module]": "name,description,provider,latestVersion,downloadQuantity,updatedDate",
      },
    });
    fireEvent.change(input, { target: { value: "NETWORK-505" } });
    expect(screen.getByRole("link", { name: "network-505/aws" })).toHaveAttribute(
      "href",
      "/organizations/org-1/registry/m-504"
    );

    fireEvent.click(screen.getByRole("tab", { name: "Providers" }));
    fireEvent.change(await screen.findByLabelText("Search providers"), { target: { value: "dns-505" } });
    expect(screen.getByRole("link", { name: "dns-505" })).toHaveAttribute(
      "href",
      "/organizations/org-1/registry/providers/p-504"
    );
    expect(axiosAuxiliary.get).toHaveBeenCalledWith("organization/org-1", {
      auxClass: "registry-catalogue",
      signal: expect.any(AbortSignal),
      params: {
        include: "provider.version",
        "fields[organization]": "name",
        "fields[provider]": "name,description,hosted,imported,registryNamespace",
        "fields[version]": "versionNumber,status,verified,provider,implementation",
      },
    });
    fireEvent.click(screen.getByRole("button", { name: "back" }));
    expect(await screen.findByLabelText("Search modules")).toHaveValue("NETWORK-505");
    expect(axiosInstance.get).toHaveBeenCalledTimes(1);
    expect(axiosAuxiliary.get).toHaveBeenCalledTimes(1);
  });

  it("changes the default release filter in the URL and clears it without losing focus", async () => {
    const release = moduleItem("m1", "vpc");
    const preview = moduleItem("m2", "edge");
    preview.attributes.latestVersion = "2.1.0-preview.pr12.gb234562237ab";
    const pending = moduleItem("m3", "bucket");
    pending.attributes.latestVersion = "main";
    renderRegistry(
      [release, preview, pending],
      ["/organizations/org-1/registry?release=prerelease&source=aws&view=cards"]
    );
    expect(await screen.findByRole("link", { name: "edge/aws" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: /Prerelease.*1/ })).toHaveAttribute("aria-pressed", "true");
    expect(screen.queryByRole("link", { name: "vpc/aws" })).not.toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: /No release.*1/ }));
    expect(screen.getByRole("link", { name: "bucket/aws" })).toBeVisible();
    expect(screen.getByTestId("location")).toHaveTextContent("release=unpublished");
    fireEvent.click(screen.getByRole("button", { name: "Clear filters" }));
    expect(screen.getByLabelText("Search modules")).toHaveFocus();
    expect(screen.getByRole("heading", { name: "Modules (3)" })).toBeInTheDocument();
    expect(screen.getByTestId("location")).toHaveTextContent("?view=cards");
  });

  it("resets search on the registry link and restores the query on Back", async () => {
    renderRegistry([moduleItem("m1", "network"), moduleItem("m2", "logging")]);
    const input = await screen.findByLabelText("Search modules");
    await userEvent.type(input, "network");
    expect(input).toHaveValue("network");
    expect(screen.getByTestId("location")).toHaveTextContent("q=network");
    fireEvent.click(screen.getByRole("link", { name: "Registry" }));
    await waitFor(() => expect(input).toHaveValue(""));
    expect(screen.getByTestId("location")).toBeEmptyDOMElement();
    expect(screen.getByRole("heading", { name: "Modules (2)" })).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "back" }));
    await waitFor(() => expect(input).toHaveValue("network"));
    expect(screen.getByRole("heading", { name: "Modules (1)" })).toBeInTheDocument();
  });

  it.each(["compact", "cards"])("distinguishes same-name modules by provider in %s view", async (view) => {
    window._env_ = { ...previousEnv, REACT_APP_REGISTRY_URI: "https://registry.example.test" };
    const azure = moduleItem("m2", "network");
    azure.attributes.provider = "azurerm";
    renderRegistry([moduleItem("m1", "network"), azure], ["/organizations/org-1/registry?view=" + view]);
    for (const [provider, id] of [
      ["aws", "m1"],
      ["azurerm", "m2"],
    ]) {
      const label = "network/" + provider;
      expect(await screen.findByRole("link", { name: label })).toHaveAttribute(
        "href",
        "/organizations/org-1/registry/" + id
      );
      await userEvent.click(screen.getByRole("button", { name: "Copy source address for " + label }));
      expect(copyValue).toHaveBeenLastCalledWith("registry.example.test/acme/" + label);
    }
  });

  it("keeps one copy notice across entries and replaces it when copying fails", async () => {
    window._env_ = { ...previousEnv, REACT_APP_REGISTRY_URI: "https://registry.example.test" };
    renderRegistry([moduleItem("m1", "network"), moduleItem("m2", "storage")]);
    const network = await screen.findByRole("button", { name: "Copy source address for network/aws" });
    const storage = screen.getByRole("button", { name: "Copy source address for storage/aws" });
    await userEvent.click(network);
    expect(await screen.findByText("Source address copied")).toBeVisible();
    await userEvent.click(storage);
    expect(screen.getAllByText("Source address copied")).toHaveLength(1);
    jest.mocked(copyValue).mockRejectedValueOnce(new Error("Clipboard unavailable"));
    await userEvent.click(network);
    expect(await screen.findByText("Could not copy the source address")).toBeVisible();
    expect(screen.queryByText("Source address copied")).not.toBeInTheDocument();
  });

  it("starts at the requested page and size, then resets paging for a keyboard search", async () => {
    renderRegistry(
      Array.from({ length: 49 }, (_, i) => moduleItem("m-" + i, "network-" + (i + 1))),
      ["/organizations/org-1/registry?size=24&page=2&view=cards"]
    );
    expect(await screen.findByRole("link", { name: "network-25/aws" })).toBeVisible();
    expect(screen.queryByRole("link", { name: "network-1/aws" })).not.toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "Modules (49), page 2 of 3" })).toBeInTheDocument();
    fireEvent.keyDown(window, { key: "/" });
    const input = screen.getByLabelText("Search modules");
    expect(input).toHaveFocus();
    await userEvent.type(input, "network-1/aws");
    expect(input).toHaveValue("network-1/aws");
    expect(input).toHaveFocus();
    expect(screen.getByRole("link", { name: "network-1/aws" })).toBeVisible();
    expect(screen.getByTestId("location")).not.toHaveTextContent("page=");
    expect(screen.getByTestId("location")).toHaveTextContent("size=24");
  });

  it.each([
    ["modules", "network/aws", "acme/network/aws", "compact"],
    ["providers", "random", "acme/random", "cards"],
  ])("can search a copied %s source without following the detail link", async (tab, name, path, view) => {
    window._env_ = { ...previousEnv, REACT_APP_REGISTRY_URI: "https://registry.example.test:8443/discovery" };
    renderRegistry([moduleItem("m1", "network")], ["/organizations/org-1/registry?tab=" + tab + "&view=" + view]);
    const address = "registry.example.test:8443/" + path;
    await userEvent.click(await screen.findByRole("button", { name: "Copy source address for " + name }));
    expect(copyValue).toHaveBeenCalledWith(address);
    const input = screen.getByLabelText("Search " + tab);
    fireEvent.change(input, { target: { value: address } });
    expect(screen.getByRole("link", { name })).toBeVisible();
    fireEvent.change(input, { target: { value: address.replace("8443", "8444") } });
    expect(screen.queryByRole("link", { name })).not.toBeInTheDocument();
  });

  it("does not offer a placeholder registry address when the host is not configured", async () => {
    window._env_ = { ...previousEnv, REACT_APP_REGISTRY_URI: "" };
    renderRegistry([moduleItem("m1", "network")]);
    expect(await screen.findByRole("link", { name: "network/aws" })).toBeVisible();
    expect(screen.queryByRole("button", { name: /Copy source/ })).not.toBeInTheDocument();
  });

  it("distinguishes a failed read from an empty registry and can retry", async () => {
    jest.mocked(axiosInstance.get).mockRejectedValueOnce(new Error("Unavailable"));
    renderRegistry([moduleItem("m1", "network")]);
    fireEvent.click(await screen.findByRole("button", { name: "Try again" }));
    expect(await screen.findByRole("link", { name: "network/aws" })).toBeVisible();
    expect(axiosInstance.get).toHaveBeenCalledTimes(2);
  });

  it("keeps a working tab available when loading the other catalogue fails", async () => {
    renderRegistry([moduleItem("m1", "network")], ["/organizations/org-1/registry?tab=providers"]);
    expect(await screen.findByRole("link", { name: "random" })).toBeVisible();
    jest.mocked(axiosAuxiliary.get).mockRejectedValueOnce({ response: { status: 503 } });
    fireEvent.click(screen.getByRole("tab", { name: "Modules" }));
    expect(await screen.findByText("Could not load modules")).toBeVisible();
    fireEvent.click(screen.getByRole("tab", { name: "Providers" }));
    expect(await screen.findByRole("link", { name: "random" })).toBeVisible();
    fireEvent.click(screen.getByRole("tab", { name: "Modules" }));
    expect(await screen.findByRole("link", { name: "network/aws" })).toBeVisible();
    expect(axiosInstance.get).toHaveBeenCalledTimes(1);
    expect(axiosAuxiliary.get).toHaveBeenCalledTimes(2);
  });

  it("discards an outstanding request after switching organisations", async () => {
    let finish!: (value: unknown) => void;
    (axiosInstance.get as jest.Mock).mockReturnValueOnce(
      new Promise((resolve) => {
        finish = resolve;
      })
    );
    renderRegistry([moduleItem("m2", "current")], ["/organizations/org-2/registry", "/organizations/org-1/registry"]);
    const signal = (axiosInstance.get as jest.Mock).mock.calls[0][1].signal;
    fireEvent.click(screen.getByRole("button", { name: "back" }));
    expect(await screen.findByRole("link", { name: "current/aws" })).toBeVisible();
    expect(signal.aborted).toBe(true);
    await act(async () =>
      finish({ data: { data: { attributes: { name: "former" } }, included: [moduleItem("m1", "other")] } })
    );
    expect(screen.queryByRole("link", { name: "other/aws" })).not.toBeInTheDocument();
    expect(screen.getByRole("link", { name: "current/aws" })).toBeVisible();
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
    expect(screen.getByRole("link", { name: "vpc/aws" })).toBeInTheDocument();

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
