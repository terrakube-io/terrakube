import { act, render, screen, waitFor } from "@testing-library/react";
import OrganizationsDetailPage from "../OrganizationDetailsPage";
import workspaceService from "@/modules/workspaces/workspaceService";
import projectService from "@/modules/projects/projectService";
import { usePolling } from "@/hooks";
import { message } from "antd";

jest.mock("react-router-dom", () => ({
  useParams: () => ({ id: "org-2" }),
  Link: ({ children }: { children?: React.ReactNode }) => <span>{children}</span>,
  useHref: (to: string) => to,
  useNavigate: () => jest.fn(),
}));
jest.mock("@/components/layout/PageWrapper/PageWrapper", () => ({
  __esModule: true,
  default: function PageWrapper({ children, actions }: { children?: React.ReactNode; actions?: React.ReactNode }) {
    return (
      <>
        {actions}
        {children}
      </>
    );
  },
}));
jest.mock("@/config/authConfig", () => ({ useAuth: () => ({ user: { profile: { sub: "user-1" } } }) }));
jest.mock("@/hooks", () => ({ usePolling: jest.fn(), useOrganizationJobStatusSubscription: jest.fn() }));
jest.mock("@/modules/workspaces/components/WorkspaceFilter", () => () => null);
let tableProps: any;
jest.mock("@/modules/workspaces/components/WorkspaceTable/WorkspaceTable", () => (props: any) => {
  tableProps = props;
  return null;
});
jest.mock("antd", () => ({ ...jest.requireActual("antd"), message: { error: jest.fn() } }));
jest.mock("@/modules/workspaces/workspaceService", () => ({
  listWorkspacePage: jest.fn(),
  getCostSummary: jest.fn().mockResolvedValue({ isError: false, responseCode: 200, data: undefined }),
}));
jest.mock("@/modules/projects/projectService", () => ({ listProjects: jest.fn() }));

const emptyPage = {
  isError: false,
  data: {
    organizationName: "org",
    workspaces: [],
    pageInfo: { hasNextPage: false, totalRecords: 0 },
    statusCounts: {},
    policyCounts: {},
  },
};

describe("OrganizationDetailsPage project filter", () => {
  beforeEach(() => {
    jest.clearAllMocks();
    sessionStorage.clear();
    (workspaceService.listWorkspacePage as jest.Mock).mockResolvedValue(emptyPage);
  });

  it("drops a project filter left over from another organization", async () => {
    sessionStorage.setItem("projectFilter", "project-from-org-1");
    (projectService.listProjects as jest.Mock).mockResolvedValue({
      isError: false,
      data: [{ id: "project-2", name: "P2" }],
    });

    render(<OrganizationsDetailPage organizationName="org" setOrganizationName={jest.fn()} />);

    await waitFor(() =>
      expect(workspaceService.listWorkspacePage).toHaveBeenLastCalledWith(
        expect.objectContaining({ organizationId: "org-2", projectId: null }),
        expect.anything()
      )
    );
    expect(sessionStorage.getItem("projectFilter")).toBe("");
    expect(tableProps.hideProject).toBe(false);
  });

  it("keeps a project filter that belongs to the organization", async () => {
    sessionStorage.setItem("projectFilter", "project-2");
    (projectService.listProjects as jest.Mock).mockResolvedValue({
      isError: false,
      data: [{ id: "project-2", name: "P2" }],
    });

    render(<OrganizationsDetailPage organizationName="org" setOrganizationName={jest.fn()} />);

    await waitFor(() => expect(projectService.listProjects).toHaveBeenCalled());
    await waitFor(() => expect(workspaceService.listWorkspacePage).toHaveBeenCalled());
    expect(tableProps.hideProject).toBe(true);
    expect(tableProps.groups).toBeUndefined();
    expect(
      (workspaceService.listWorkspacePage as jest.Mock).mock.calls.every(
        ([request]) => request.projectId === "project-2"
      )
    ).toBe(true);
  });

  it("reuses facet counts on page turns and surfaces later failures", async () => {
    (projectService.listProjects as jest.Mock).mockResolvedValue({ isError: false, data: [] });
    (workspaceService.listWorkspacePage as jest.Mock).mockResolvedValue({
      ...emptyPage,
      data: { ...emptyPage.data, pageInfo: { hasNextPage: true, totalRecords: 40 } },
    });
    render(<OrganizationsDetailPage organizationName="org" setOrganizationName={jest.fn()} />);
    await waitFor(() => expect(workspaceService.listWorkspacePage).toHaveBeenCalledWith(expect.anything(), true));
    expect(tableProps).toBeDefined();

    (workspaceService.listWorkspacePage as jest.Mock).mockClear();
    await act(async () => tableProps.onPageChange(2, tableProps.pageSize));
    await waitFor(() =>
      expect(workspaceService.listWorkspacePage).toHaveBeenLastCalledWith(
        expect.objectContaining({ after: tableProps.pageSize }),
        false
      )
    );
    expect(message.error).not.toHaveBeenCalled();

    (workspaceService.listWorkspacePage as jest.Mock).mockResolvedValue({
      isError: true,
      error: { status: "500", message: "boom" },
    });
    await act(async () => tableProps.onPageChange(3, tableProps.pageSize));
    await waitFor(() => expect(message.error).toHaveBeenCalledWith("boom"));
  });

  it("lets the header actions wrap so New workspace stays reachable on narrow screens", async () => {
    (projectService.listProjects as jest.Mock).mockResolvedValue({ isError: false, data: [] });

    render(<OrganizationsDetailPage organizationName="org" setOrganizationName={jest.fn()} />);

    const create = await screen.findByRole("link", { name: /New workspace/ });
    expect(create.closest(".ant-space")).toHaveStyle({ flexWrap: "wrap" });
  });

  it("keeps project group choices per user and organization and passes them to the table", async () => {
    (projectService.listProjects as jest.Mock).mockResolvedValue({ isError: false, data: [] });
    render(<OrganizationsDetailPage organizationName="org" setOrganizationName={jest.fn()} />);
    await waitFor(() => expect(tableProps).toBeDefined());
    expect(tableProps.collapsedGroups.size).toBe(0);
    expect(tableProps.groupsForcedOpen).toBe(false);

    await act(async () => tableProps.onToggleGroup("proj-1"));
    expect(tableProps.collapsedGroups.has("proj-1")).toBe(true);
    expect(sessionStorage.getItem("terrakube.workspaceCollapsedGroups:user-1:org-2")).toBe('["proj-1"]');

    await act(async () => tableProps.onSetGroupsCollapsed(["proj-1", "__unassigned__"], false));
    expect(tableProps.collapsedGroups.size).toBe(0);
  });

  it("forces the groups open while a search is active", async () => {
    sessionStorage.setItem("searchValue", "billing");
    (projectService.listProjects as jest.Mock).mockResolvedValue({ isError: false, data: [] });
    render(<OrganizationsDetailPage organizationName="org" setOrganizationName={jest.fn()} />);
    await waitFor(() => expect(tableProps?.groupsForcedOpen).toBe(true));
  });

  it("refetches facet counts when switching to or from a cost sort", async () => {
    (projectService.listProjects as jest.Mock).mockResolvedValue({ isError: false, data: [] });
    render(<OrganizationsDetailPage organizationName="org" setOrganizationName={jest.fn()} />);
    await waitFor(() => expect(workspaceService.listWorkspacePage).toHaveBeenCalledWith(expect.anything(), true));

    (workspaceService.listWorkspacePage as jest.Mock).mockClear();
    await act(async () => tableProps.onSortChange("cost_desc"));
    await waitFor(() =>
      expect(workspaceService.listWorkspacePage).toHaveBeenLastCalledWith(
        expect.objectContaining({ sort: "cost_desc" }),
        true
      )
    );

    (workspaceService.listWorkspacePage as jest.Mock).mockClear();
    await act(async () => tableProps.onSortChange("cost_asc"));
    await waitFor(() =>
      expect(workspaceService.listWorkspacePage).toHaveBeenLastCalledWith(
        expect.objectContaining({ sort: "cost_asc" }),
        false
      )
    );

    (workspaceService.listWorkspacePage as jest.Mock).mockClear();
    await act(async () => tableProps.onSortChange("name_asc"));
    await waitFor(() =>
      expect(workspaceService.listWorkspacePage).toHaveBeenLastCalledWith(
        expect.objectContaining({ sort: "name_asc" }),
        true
      )
    );
  });

  it.each([
    ["filterValue", "failed"],
    ["driftFilter", "drifted"],
  ])("shows the full organization spend hint with %s and refreshes on poll", async (filter, value) => {
    (projectService.listProjects as jest.Mock).mockResolvedValue({ isError: false, data: [] });
    sessionStorage.setItem(filter, value);
    (workspaceService.getCostSummary as jest.Mock).mockResolvedValue({
      isError: false,
      responseCode: 200,
      data: {
        organizationId: "org-2",
        projectId: null,
        totalWorkspaces: 15,
        pricedWorkspaces: 6,
        estimated: true,
        currencyTotals: [{ currency: "USD", totalMonthlyCost: 980.5, pricedCount: 6 }],
        projectTotals: [],
      },
    });

    render(<OrganizationsDetailPage organizationName="org" setOrganizationName={jest.fn()} />);

    expect(await screen.findByText("Estimated Organization Monthly Spend")).toBeInTheDocument();
    expect(screen.getByText("$980.50/mo")).toBeInTheDocument();
    expect(screen.getByText(/6 of 15 workspaces priced/i)).toBeInTheDocument();
    expect(screen.getByText(/All workspaces \(table filters not applied\)/i)).toBeInTheDocument();

    const pollFn = (usePolling as jest.Mock).mock.calls.at(-1)?.[0];
    expect(pollFn).toEqual(expect.any(Function));
    (workspaceService.getCostSummary as jest.Mock).mockResolvedValueOnce({
      isError: false,
      responseCode: 200,
      data: {
        organizationId: "org-2",
        projectId: null,
        totalWorkspaces: 15,
        pricedWorkspaces: 7,
        estimated: true,
        currencyTotals: [{ currency: "USD", totalMonthlyCost: 1120.0, pricedCount: 7 }],
        projectTotals: [],
      },
    });
    await act(async () => pollFn());
    expect(await screen.findByText("$1,120.00/mo")).toBeInTheDocument();
  });

  it("skips overlapping cost summary polls while a request is in flight and handles __unassigned__ filter", async () => {
    (projectService.listProjects as jest.Mock).mockResolvedValue({ isError: false, data: [] });
    sessionStorage.setItem("projectFilter", "__unassigned__");

    let resolveSummary!: (value: unknown) => void;
    (workspaceService.getCostSummary as jest.Mock).mockImplementation(
      () => new Promise((resolve) => (resolveSummary = resolve))
    );

    render(<OrganizationsDetailPage organizationName="org" setOrganizationName={jest.fn()} />);

    await waitFor(() => expect(workspaceService.getCostSummary).toHaveBeenCalledWith("org-2", "__unassigned__"));
    const pollFn = (usePolling as jest.Mock).mock.calls.at(-1)?.[0];
    await act(async () => pollFn());
    // Still only the initial call while in-flight
    expect(workspaceService.getCostSummary).toHaveBeenCalledTimes(1);

    await act(async () =>
      resolveSummary({
        isError: false,
        responseCode: 200,
        data: {
          organizationId: "org-2",
          projectId: "__unassigned__",
          totalWorkspaces: 3,
          pricedWorkspaces: 1,
          estimated: true,
          currencyTotals: [{ currency: "USD", totalMonthlyCost: 45.0, pricedCount: 1 }],
          projectTotals: [],
        },
      })
    );
    expect(await screen.findByText("Estimated Unassigned Monthly Spend")).toBeInTheDocument();
    expect(screen.getByText("$45.00/mo")).toBeInTheDocument();
  });
});
