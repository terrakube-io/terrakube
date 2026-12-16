import { render, screen, waitFor } from "@testing-library/react";
import { MemoryRouter, Route, Routes } from "react-router-dom";
import axiosInstance from "../../../config/axiosConfig";
import organizationService from "@/modules/organizations/organizationService";
import projectService from "@/modules/projects/projectService";
import { CreateWorkspace } from "../Create";

jest.mock("../../../config/axiosConfig", () => ({
  __esModule: true,
  default: { get: jest.fn(), post: jest.fn() },
  getErrorMessage: (err: any) => err?.message || "Error",
}));

jest.mock("@/config/apiUrls", () => ({
  apiUrl: (path: string) => `https://api.example.com${path}`,
}));

jest.mock("@/modules/organizations/organizationService", () => ({
  __esModule: true,
  default: {
    getOrganizationNameGraphQL: jest.fn().mockResolvedValue("Acme"),
  },
}));

jest.mock("@/modules/projects/projectService", () => ({
  __esModule: true,
  default: {
    listProjects: jest.fn(),
    getProject: jest.fn(),
  },
}));

jest.mock("@/components/layout/PageWrapper/PageWrapper", () => ({
  __esModule: true,
  default: ({ children }: { children: React.ReactNode }) => <div>{children}</div>,
}));

const axiosGet = axiosInstance.get as jest.Mock;
const listProjects = projectService.listProjects as jest.Mock;
const getProject = projectService.getProject as jest.Mock;

const setupMocks = (defaultProjectId: string | null) => {
  axiosGet.mockImplementation((url: string) => {
    if (url.endsWith("/index.json")) {
      return Promise.resolve({ data: { versions: { "1.9.0": {} } } });
    }
    if (url.includes("/ssh") || url.includes("/template") || url.includes("/vcs")) {
      return Promise.resolve({ data: { data: [] } });
    }
    if (url.startsWith("organization/org-1?")) {
      return Promise.resolve({
        data: {
          data: {
            id: "org-1",
            attributes: { default_project_id: defaultProjectId },
          },
        },
      });
    }
    return Promise.resolve({ data: { data: [] } });
  });

  listProjects.mockResolvedValue({
    isError: false,
    data: [
      { id: "proj-1", name: "Platform" },
      { id: "proj-2", name: "Data" },
    ],
  });

  getProject.mockResolvedValue({
    isError: false,
    data: {},
  });
};

const renderCreate = (initialEntry = "/organizations/org-1/workspaces/create") =>
  render(
    <MemoryRouter initialEntries={[initialEntry]}>
      <Routes>
        <Route path="/organizations/:orgid/workspaces/create" element={<CreateWorkspace />} />
      </Routes>
    </MemoryRouter>
  );

describe("CreateWorkspace default project pre-selection", () => {
  beforeEach(() => {
    jest.resetAllMocks();
    (organizationService.getOrganizationNameGraphQL as jest.Mock).mockResolvedValue("Acme");
  });

  it("pre-selects the organization default_project_id when no projectId query param is provided", async () => {
    setupMocks("proj-1");
    renderCreate();

    await waitFor(() => {
      expect(
        screen.getByText(
          "Pre-selected from the organization's default project. You can change it or choose (No project)."
        )
      ).toBeInTheDocument();
    });
    expect(screen.getByText("Platform")).toBeInTheDocument();
    expect(getProject).toHaveBeenCalledWith("org-1", "proj-1");
  });

  it("prefers the projectId query param over the organization default_project_id", async () => {
    setupMocks("proj-1");
    renderCreate("/organizations/org-1/workspaces/create?projectId=proj-2");

    await waitFor(() => {
      expect(getProject).toHaveBeenCalledWith("org-1", "proj-2");
    });
    expect(screen.getByText("Data")).toBeInTheDocument();
    expect(
      screen.queryByText(
        "Pre-selected from the organization's default project. You can change it or choose (No project)."
      )
    ).not.toBeInTheDocument();
  });

  it("leaves the project unselected when organization default_project_id is null", async () => {
    setupMocks(null);
    renderCreate();

    await waitFor(() => {
      expect(listProjects).toHaveBeenCalledWith("org-1");
    });
    expect(getProject).not.toHaveBeenCalled();
    expect(screen.getByText("Optional. Assigning a project lets you group and filter workspaces.")).toBeInTheDocument();
  });
});
