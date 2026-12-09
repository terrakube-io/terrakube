import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { MemoryRouter, Route, Routes } from "react-router-dom";
import axiosInstance from "../../../config/axiosConfig";
import { GeneralSettings } from "../General";

jest.mock("../../../config/axiosConfig", () => ({
  __esModule: true,
  default: { get: jest.fn(), patch: jest.fn(), delete: jest.fn() },
  getErrorMessage: (err: any) => err?.message || "Error",
  isPermissionError: () => false,
}));
jest.mock("@/modules/organizations/useOrganizationSummaries", () => ({
  useOrganizationSummaries: () => ({ removeOrganization: jest.fn(), updateOrganization: jest.fn() }),
}));
jest.mock("@/hooks/useOrganizationName", () => ({ cacheOrganizationName: jest.fn() }));
jest.mock("@/components/settings/ManagedInCodeBanner", () => ({ ManagedInCodeBanner: () => null }));

const get = axiosInstance.get as jest.Mock;
const patch = axiosInstance.patch as jest.Mock;

const organization = (attributes: object = {}) => ({
  data: {
    data: {
      id: "org-1",
      attributes: { name: "aws", description: "d", executionMode: "remote", icon: "cloud:#1677ff", ...attributes },
    },
  },
});

const projectsResponse = (items: Array<{ id: string; name: string }> = []) => ({
  data: {
    data: items.map(({ id, name }) => ({
      id,
      type: "project",
      attributes: { name },
    })),
  },
});

const renderPage = (agentLoadFails = false, manageExecutionPermission = true) => {
  const getOtherResources = get.getMockImplementation();
  get.mockImplementation((url: string) =>
    url.endsWith("/agent")
      ? agentLoadFails
        ? Promise.reject(new Error("Agent access denied"))
        : Promise.resolve({ data: { data: [] } })
      : getOtherResources?.(url)
  );
  return render(
    <MemoryRouter initialEntries={["/organizations/org-1/settings/general"]}>
      <Routes>
        <Route
          path="/organizations/:orgid/settings/general"
          element={<GeneralSettings managePermission manageExecutionPermission={manageExecutionPermission} />}
        />
      </Routes>
    </MemoryRouter>
  );
};

const save = async () => {
  fireEvent.click(await screen.findByRole("button", { name: "Update organization" }));
};

const sentAttributes = () => patch.mock.calls[0][1].data.attributes;

describe("organization General settings, managed in code", () => {
  beforeEach(() => {
    jest.resetAllMocks();
    patch.mockResolvedValue({ status: 204 });
  });

  it("sends the repository trimmed, with the mode, when one is set", async () => {
    get.mockResolvedValue(
      organization({ managedInCodeRepository: "  https://github.com/example/tf  ", managedInCodeMode: "readonly" })
    );
    renderPage();

    await save();

    await waitFor(() => expect(patch).toHaveBeenCalled());
    expect(sentAttributes()).toMatchObject({
      managedInCodeRepository: "https://github.com/example/tf",
      managedInCodeMode: "readonly",
    });
  });

  it("defaults the mode to warn for a repository that has none", async () => {
    get.mockResolvedValue(organization({ managedInCodeRepository: "https://github.com/example/tf" }));
    renderPage();

    await save();

    await waitFor(() => expect(patch).toHaveBeenCalled());
    expect(sentAttributes().managedInCodeMode).toBe("warn");
  });

  it("saves the default agent with the organization settings", async () => {
    get.mockResolvedValue(organization());
    renderPage();

    fireEvent.click(await screen.findByRole("button", { name: "Save execution settings" }));

    await waitFor(() => expect(patch).toHaveBeenCalled());
    expect(patch.mock.calls[0][1].data.relationships.defaultAgent).toEqual({ data: null });
  });

  it("keeps execution settings read-only without the dedicated permission", async () => {
    get.mockResolvedValue(organization());
    renderPage(false, false);

    expect(await screen.findByRole("button", { name: "Save execution settings" })).toBeDisabled();
    expect(screen.getByRole("combobox", { name: "Default agent pool" })).toBeDisabled();
    expect(screen.getByRole("radio", { name: /Agent/ })).toBeDisabled();
    expect(screen.getByRole("button", { name: "Update organization" })).toBeEnabled();
  });

  it("keeps general settings available but prevents pool changes when agent loading fails", async () => {
    get.mockResolvedValue(organization());
    renderPage(true);

    expect(await screen.findByText(/Agent pools could not be loaded/)).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Update organization" })).toBeEnabled();
    expect(screen.getByRole("button", { name: "Save execution settings" })).toBeDisabled();
  });

  it("clears the repository and the mode together when the repository is blank, never sending an empty mode", async () => {
    get.mockResolvedValue(organization({ managedInCodeRepository: "   ", managedInCodeMode: "readonly" }));
    renderPage();

    await save();

    await waitFor(() => expect(patch).toHaveBeenCalled());
    expect(sentAttributes()).toMatchObject({ managedInCodeRepository: null, managedInCodeMode: null });
  });

  it("refuses an address that is not http or https, so it is not saved without the link it would lose", async () => {
    get.mockResolvedValue(organization({ managedInCodeRepository: "github.com/example/tf" }));
    renderPage();

    await save();

    expect(await screen.findByText("Enter an http or https address")).toBeInTheDocument();
    expect(patch).not.toHaveBeenCalled();
  });
});

describe("organization General settings, default project", () => {
  beforeEach(() => {
    jest.resetAllMocks();
    patch.mockResolvedValue({ status: 204 });
  });

  it("disables the default project select when the organization has no projects and omits default_project_id from PATCH", async () => {
    get.mockImplementation((url: string) => {
      if (url.endsWith("/project")) {
        return Promise.resolve(projectsResponse([]));
      }
      return Promise.resolve(organization());
    });
    renderPage();

    const select = await screen.findByRole("combobox", { name: "Default project" });
    expect(select).toBeDisabled();
    expect(
      screen.getByText("No projects exist in this organization yet. Create a project first to set a default.")
    ).toBeInTheDocument();

    await save();

    await waitFor(() => expect(patch).toHaveBeenCalled());
    expect(sentAttributes()).not.toHaveProperty("default_project_id");
  });

  it("sends default_project_id when a project is selected", async () => {
    get.mockImplementation((url: string) => {
      if (url.endsWith("/project")) {
        return Promise.resolve(projectsResponse([{ id: "proj-1", name: "Platform" }]));
      }
      return Promise.resolve(organization());
    });
    renderPage();

    const select = await screen.findByRole("combobox", { name: "Default project" });
    expect(select).not.toBeDisabled();

    fireEvent.mouseDown(select);
    fireEvent.click(await screen.findByText("Platform"));

    await save();

    await waitFor(() => expect(patch).toHaveBeenCalled());
    expect(sentAttributes().default_project_id).toBe("proj-1");
  });

  it("sends default_project_id: null when clearing a previously set default project", async () => {
    get.mockImplementation((url: string) => {
      if (url.endsWith("/project")) {
        return Promise.resolve(projectsResponse([{ id: "proj-1", name: "Platform" }]));
      }
      return Promise.resolve(organization({ default_project_id: "proj-1" }));
    });
    const { container } = renderPage();

    await screen.findByText("Platform");
    const clearButton = container.querySelector(".ant-select-clear");
    expect(clearButton).not.toBeNull();
    fireEvent.mouseDown(clearButton!);
    fireEvent.click(clearButton!);

    await save();

    await waitFor(() => expect(patch).toHaveBeenCalled());
    expect(sentAttributes().default_project_id).toBeNull();
  });
});
