import { act, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter, useLocation } from "react-router-dom";
import { message } from "antd";
import ProjectWorkspaces from "../ProjectWorkspaces";
import workspaceService from "@/modules/workspaces/workspaceService";
import { usePolling } from "@/hooks";
import { JobStatus } from "@/domain/types";
import { WorkspaceListItem } from "@/modules/workspaces/types";
import { formatDateTimeWithZone } from "@/modules/utils/dates";

jest.mock("@/hooks", () => ({ usePolling: jest.fn() }));
jest.mock("@/modules/workspaces/workspaceService", () => ({
  listWorkspacePage: jest.fn(),
  listWorkspaces: jest.fn(),
  getCostSummary: jest.fn().mockResolvedValue({ isError: false, responseCode: 200, data: undefined }),
}));
let mockFilterProps: any;
jest.mock("@/modules/workspaces/components/WorkspaceFilter", () => ({
  __esModule: true,
  default: (props: unknown) => {
    mockFilterProps = props;
    return null;
  },
}));
jest.mock("../projectService", () => ({
  __esModule: true,
  default: { listProjectDefaultTags: jest.fn().mockResolvedValue([{ id: "d1", tagId: "t-env", value: "prod" }]) },
}));
jest.mock("antd", () => ({
  ...jest.requireActual("antd"),
  message: { error: jest.fn(), warning: jest.fn(), destroy: jest.fn() },
}));

const twoHoursAgo = new Date(Date.now() - 2 * 60 * 60 * 1000).toISOString();

const workspace = (overrides: Partial<WorkspaceListItem> = {}): WorkspaceListItem => ({
  id: "ws-1",
  name: "network-production",
  iacType: "terraform",
  source: "https://github.com/acme/network",
  normalizedSource: "https://github.com/acme/network",
  lastStatus: JobStatus.Completed,
  lastRun: twoHoursAgo,
  projectId: "proj-1",
  ...overrides,
});

const page = (workspaces: WorkspaceListItem[], totalRecords = workspaces.length) => ({
  isError: false,
  responseCode: 200,
  data: {
    organizationName: "acme",
    workspaces,
    pageInfo: { hasNextPage: false, totalRecords },
    statusCounts: {},
    policyCounts: {},
  },
});

const failure = (status = "Failed to load workspaces", errorMessage = "The API is not reachable") => ({
  isError: true,
  responseCode: 500,
  error: { status, message: errorMessage },
  data: undefined,
});

const listWorkspacePage = workspaceService.listWorkspacePage as jest.Mock;

function Where() {
  const location = useLocation();
  return <div data-testid="where">{location.pathname + location.search}</div>;
}

function renderTab(projectId = "proj-1", canManage = false, path = "/projects/proj-1/workspaces") {
  return render(
    <MemoryRouter initialEntries={[path]}>
      <ProjectWorkspaces orgid="org-1" projectId={projectId} canManage={canManage} />
      <Where />
    </MemoryRouter>
  );
}

const lastRequest = () => listWorkspacePage.mock.calls[listWorkspacePage.mock.calls.length - 1]![0];
const poll = () =>
  act(async () => (usePolling as jest.Mock).mock.calls[(usePolling as jest.Mock).mock.calls.length - 1]![0]());

describe("ProjectWorkspaces", () => {
  beforeEach(() => {
    jest.clearAllMocks();
    localStorage.clear();
    listWorkspacePage.mockResolvedValue(page([workspace()]));
    (workspaceService.getCostSummary as jest.Mock).mockResolvedValue({
      isError: false,
      responseCode: 200,
      data: undefined,
    });
  });

  it("asks the server for one page of this project and never loads the whole organization", async () => {
    renderTab();

    expect(await screen.findByText("network-production")).toBeInTheDocument();
    expect(listWorkspacePage).toHaveBeenCalledTimes(1);
    expect(listWorkspacePage).toHaveBeenCalledWith(
      {
        organizationId: "org-1",
        first: 20,
        after: 0,
        projectId: "proj-1",
        sort: "name_asc",
        search: undefined,
        status: "All",
        policyStatus: "All",
        driftStatus: "All",
        tagFilters: [],
      },
      true
    );
    expect(workspaceService.listWorkspaces).not.toHaveBeenCalled();
  });

  it("shows the name link, status, last run and repository", async () => {
    renderTab();

    const link = await screen.findByRole("link", { name: "Open workspace network-production" });
    expect(link).toHaveAttribute("href", "/organizations/org-1/workspaces/ws-1");
    const row = link.closest(".workspace-row") as HTMLElement;
    expect(within(row).getByText("2 hours ago")).toBeInTheDocument();
    const repository = within(row).getByRole("link", { name: "acme/network" });
    expect(repository).toHaveAttribute("href", "https://github.com/acme/network");
    expect(repository).toHaveAttribute("target", "_blank");
  });

  it("uses the columns of the organization list, without the project", async () => {
    listWorkspacePage.mockResolvedValue(page([workspace({ projectName: "Payments" })]));
    renderTab();
    await screen.findByText("network-production");

    expect(screen.getAllByRole("columnheader").map((column) => column.textContent)).toEqual([
      "Name",
      "Status",
      "Policy",
      "Last run",
      "Version",
      "Source",
      "Est. cost/mo",
    ]);
    expect(screen.queryByText("Payments")).not.toBeInTheDocument();
  });

  it("displays estimated monthly cost, rollup card, and supports sorting by cost", async () => {
    listWorkspacePage.mockResolvedValue(page([workspace({ currentMonthlyCost: 125.4, costCurrency: "USD" })]));
    (workspaceService.getCostSummary as jest.Mock).mockResolvedValueOnce({
      isError: false,
      responseCode: 200,
      data: {
        organizationId: "org-1",
        projectId: "proj-1",
        totalWorkspaces: 8,
        pricedWorkspaces: 4,
        estimated: true,
        currencyTotals: [{ currency: "USD", totalMonthlyCost: 640.0, pricedCount: 4 }],
        projectTotals: [],
      },
    });
    renderTab();

    expect(await screen.findByText("Estimated Project Monthly Spend")).toBeInTheDocument();
    expect(screen.getByText("$640.00/mo")).toBeInTheDocument();
    expect(screen.getByText("$125.40/mo")).toBeInTheDocument();

    await userEvent.click(screen.getByText("Est. cost/mo"));
    await waitFor(() => expect(lastRequest().sort).toBe("cost_desc"));
    await userEvent.click(screen.getByText("Est. cost/mo"));
    await waitFor(() => expect(lastRequest().sort).toBe("cost_asc"));
  });

  it("keeps controls visible and shows cost empty state when cost sort returns 0 priced workspaces", async () => {
    listWorkspacePage
      .mockResolvedValueOnce(page([workspace({ currentMonthlyCost: null })], 1))
      .mockResolvedValueOnce(page([], 0));
    renderTab();

    await screen.findByText("network-production");
    await userEvent.click(screen.getByText("Est. cost/mo"));

    expect(await screen.findByText("No workspaces have a cost estimate yet.")).toBeInTheDocument();
    expect(screen.queryByText("No workspaces in this project.")).not.toBeInTheDocument();
    expect(screen.getByText("Showing only workspaces with a cost estimate")).toBeInTheDocument();
  });

  it("shows the workflow instead of a repository for CLI and API driven workspaces", async () => {
    listWorkspacePage.mockResolvedValue(
      page([
        workspace({ id: "ws-cli", name: "cli-driven", branch: "remote-content" }),
        workspace({ id: "ws-empty", name: "no-source", source: "", normalizedSource: undefined }),
      ])
    );
    renderTab();

    await screen.findByText("cli-driven");
    expect(screen.getAllByText("CLI or API")).toHaveLength(2);
    expect(screen.queryByRole("link", { name: "acme/network" })).not.toBeInTheDocument();
  });

  it("shows Never run for a workspace without a run", async () => {
    listWorkspacePage.mockResolvedValue(page([workspace({ lastRun: undefined, lastStatus: undefined })]));
    renderTab();

    expect((await screen.findAllByText("Never run")).length).toBeGreaterThan(0);
  });

  it("shows the exact time with the timezone when the last run is focused", async () => {
    renderTab();

    const time = await screen.findByText("2 hours ago");
    act(() => time.focus());
    expect(await screen.findByRole("tooltip")).toHaveTextContent(formatDateTimeWithZone(twoHoursAgo));
  });

  it.each([
    ["Last run", "lastRun_desc", "lastRun_asc"],
    ["Version", "terraformVersion_asc", "terraformVersion_desc"],
    ["Source", "source_asc", "source_desc"],
  ])("sorts by %s on the server in both directions and restarts at the first page", async (column, first, second) => {
    listWorkspacePage.mockResolvedValue(page([workspace()], 45));
    renderTab();
    await screen.findByText("network-production");
    await userEvent.click(screen.getByRole("button", { name: "Page 2" }));
    await waitFor(() => expect(lastRequest()).toEqual(expect.objectContaining({ after: 20, sort: "name_asc" })));

    const header = () => within(document.querySelector(".workspace-list-header") as HTMLElement);
    await userEvent.click(header().getByText(column));
    await waitFor(() => expect(lastRequest()).toEqual(expect.objectContaining({ after: 0, sort: first })));

    await userEvent.click(header().getByText(column));
    await waitFor(() => expect(lastRequest()).toEqual(expect.objectContaining({ sort: second })));
  });

  it("toggles the name order without a way to clear it", async () => {
    renderTab();
    await screen.findByText("network-production");

    const name = () => within(document.querySelector(".workspace-list-header") as HTMLElement).getByText("Name");
    await userEvent.click(name());
    await waitFor(() => expect(lastRequest().sort).toBe("name_desc"));
    await userEvent.click(name());
    await waitFor(() => expect(lastRequest().sort).toBe("name_asc"));
  });

  it("pages on the server and sizes the page from the selector", async () => {
    listWorkspacePage.mockResolvedValue(page([workspace()], 45));
    renderTab();
    await screen.findByText("network-production");

    await userEvent.click(screen.getByRole("button", { name: "Page 3" }));
    await waitFor(() => expect(lastRequest()).toEqual(expect.objectContaining({ first: 20, after: 40 })));
  });

  it("goes back to the last page when the page it is on no longer exists", async () => {
    listWorkspacePage.mockResolvedValueOnce(page([workspace()], 45));
    renderTab();
    await screen.findByText("network-production");

    listWorkspacePage.mockResolvedValueOnce(page([], 10));
    await userEvent.click(screen.getByRole("button", { name: "Page 3" }));
    await waitFor(() => expect(lastRequest()).toEqual(expect.objectContaining({ after: 0 })));
  });

  it("says so when the project has no workspaces", async () => {
    listWorkspacePage.mockResolvedValue(page([]));
    renderTab();

    expect(await screen.findByText("No workspaces in this project.")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "New workspace" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Add unassigned" })).toBeInTheDocument();
  });

  it("shows a failed first load as an error with a retry, not as an empty project", async () => {
    listWorkspacePage.mockResolvedValueOnce(failure("Failed to load workspaces", "The API is not reachable"));
    renderTab();

    expect(await screen.findByText(/The API is not reachable/)).toBeInTheDocument();
    expect(screen.queryByText("No workspaces assigned to this project yet.")).not.toBeInTheDocument();

    await userEvent.click(screen.getByRole("button", { name: "Try again" }));
    expect(await screen.findByText("network-production")).toBeInTheDocument();
    expect(screen.queryByText("The API is not reachable")).not.toBeInTheDocument();
  });

  it("keeps the rows and says so when a later page or sort fails", async () => {
    listWorkspacePage.mockResolvedValue(page([workspace()], 45));
    renderTab();
    await screen.findByText("network-production");

    listWorkspacePage.mockResolvedValueOnce(failure("Failed", "Timed out"));
    await userEvent.click(screen.getByRole("button", { name: "Page 2" }));

    await waitFor(() => expect(message.error).toHaveBeenCalledWith("Timed out"));
    expect(screen.getByText("network-production")).toBeInTheDocument();
  });

  it("refreshes quietly: new data replaces the rows and a failure changes nothing", async () => {
    renderTab();
    await screen.findByText("network-production");
    expect(usePolling).toHaveBeenCalledWith(expect.any(Function), expect.objectContaining({ interval: 10000 }));

    listWorkspacePage.mockResolvedValueOnce(page([workspace({ id: "ws-2", name: "network-staging" })]));
    (workspaceService.getCostSummary as jest.Mock).mockResolvedValueOnce({
      isError: false,
      responseCode: 200,
      data: {
        organizationId: "org-1",
        projectId: "proj-1",
        totalWorkspaces: 4,
        pricedWorkspaces: 2,
        estimated: true,
        currencyTotals: [{ currency: "USD", totalMonthlyCost: 300, pricedCount: 2 }],
        projectTotals: [],
      },
    });
    await poll();
    expect(await screen.findByText("network-staging")).toBeInTheDocument();
    expect(screen.getByText("$300.00/mo")).toBeInTheDocument();

    listWorkspacePage.mockResolvedValueOnce(failure());
    await poll();
    expect(message.error).not.toHaveBeenCalled();
    expect(screen.getByText("network-staging")).toBeInTheDocument();
  });

  it("ignores a slow response that was overtaken by a newer request", async () => {
    let resolveFirst: (value: unknown) => void = () => {};
    listWorkspacePage.mockReturnValueOnce(new Promise((resolve) => (resolveFirst = resolve)));
    renderTab();

    listWorkspacePage.mockResolvedValueOnce(page([workspace({ id: "ws-2", name: "newer-result" })]));
    await poll();
    expect(await screen.findByText("newer-result")).toBeInTheDocument();

    await act(async () => resolveFirst(page([workspace({ name: "stale-result" })])));
    expect(screen.queryByText("stale-result")).not.toBeInTheDocument();
    expect(screen.getByText("newer-result")).toBeInTheDocument();
  });

  describe("filters", () => {
    it("sends the status, policy, search and tag filters to the server and starts again at the first page", async () => {
      listWorkspacePage.mockResolvedValue(page([workspace()], 45));
      renderTab();
      await screen.findByText("network-production");

      act(() => mockFilterProps.onStatusChange("failed"));
      await waitFor(() => expect(lastRequest()).toEqual(expect.objectContaining({ status: "failed", after: 0 })));
      act(() => mockFilterProps.onPolicyStatusChange("NON_COMPLIANT"));
      await waitFor(() => expect(lastRequest()).toEqual(expect.objectContaining({ policyStatus: "NON_COMPLIANT" })));
      act(() => mockFilterProps.onTagFiltersChange([{ tagId: "t1", value: "prod" }]));
      await waitFor(() =>
        expect(lastRequest()).toEqual(expect.objectContaining({ tagFilters: [{ tagId: "t1", value: "prod" }] }))
      );
    });

    it("says no workspaces match when filters hide every row, not that the project is empty", async () => {
      renderTab();
      await screen.findByText("network-production");
      listWorkspacePage.mockResolvedValue(page([]));

      act(() => mockFilterProps.onStatusChange("failed"));

      expect(await screen.findByText("No workspaces match these filters.")).toBeInTheDocument();
      expect(screen.queryByText("No workspaces in this project.")).not.toBeInTheDocument();
    });

    it("offers Clear filters when they hide every row, and clearing them asks for the unfiltered list", async () => {
      renderTab();
      await screen.findByText("network-production");
      listWorkspacePage.mockResolvedValue(page([]));
      act(() => mockFilterProps.onStatusChange("failed"));
      await screen.findByText("No workspaces match these filters.");

      listWorkspacePage.mockResolvedValue(page([workspace()]));
      await userEvent.click(screen.getByRole("button", { name: "Clear filters" }));

      expect(await screen.findByText("network-production")).toBeInTheDocument();
      expect(lastRequest()).toEqual(expect.objectContaining({ status: "All", search: undefined, tagFilters: [] }));
    });
  });

  it("marks inherited tags in the popover without adding them to the row", async () => {
    listWorkspacePage.mockResolvedValue(
      page([workspace({ tags: [{ tagId: "t-env", value: "prod" }, { tagId: "t-own" }] })])
    );
    renderTab();

    await screen.findByText("network-production");
    expect(screen.queryByText("from project")).not.toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Show 2 tags" }));
    expect(await screen.findAllByText("from project")).toHaveLength(1);
  });

  describe("bulk selection", () => {
    it("is not offered without permission", async () => {
      renderTab("proj-1", false);
      await screen.findByText("network-production");

      expect(screen.queryAllByRole("checkbox")).toHaveLength(0);
    });

    it("shows the bulk bar for ticked rows and covers this page only", async () => {
      listWorkspacePage.mockResolvedValue(
        page([workspace({ id: "a", name: "alpha" }), workspace({ id: "b", name: "beta" })], 18)
      );
      renderTab("proj-1", true);
      await screen.findByText("alpha");

      const boxes = screen.getAllByRole("checkbox");
      await userEvent.click(boxes[1]);
      await userEvent.click(boxes[2]);

      expect(screen.getByText("2 of 18 selected")).toBeInTheDocument();
      expect(screen.getByText("(this page only)")).toBeInTheDocument();
    });
  });

  it("lets cards be ticked too, so bulk actions work in both views and the count is announced", async () => {
    listWorkspacePage.mockResolvedValue(
      page([workspace({ id: "a", name: "alpha" }), workspace({ id: "b", name: "beta" })], 2)
    );
    renderTab("proj-1", true);
    await screen.findByText("alpha");
    await userEvent.click(screen.getByText("Cards"));

    await userEvent.click(await screen.findByRole("checkbox", { name: "Select alpha" }));

    expect(screen.getByText("1 workspace selected")).toBeInTheDocument();
    expect(screen.getByText("1 of 2 selected")).toBeInTheDocument();
  });

  it("says nothing matches in the cards view too, with a way back, and has a box for the whole page", async () => {
    listWorkspacePage.mockResolvedValue(
      page([workspace({ id: "a", name: "alpha" }), workspace({ id: "b", name: "beta" })], 2)
    );
    renderTab("proj-1", true);
    await screen.findByText("alpha");
    await userEvent.click(screen.getByText("Cards"));

    await userEvent.click(await screen.findByRole("checkbox", { name: "Select this page" }));
    expect(screen.getByText("2 of 2 selected")).toBeInTheDocument();
    await userEvent.click(screen.getByRole("checkbox", { name: "Select this page" }));
    expect(screen.queryByText(/of 2 selected/)).not.toBeInTheDocument();

    listWorkspacePage.mockResolvedValue(page([], 0));
    act(() => mockFilterProps.onStatusChange("failed"));
    expect(await screen.findByText("No workspaces match these filters.")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Clear filters" })).toBeInTheDocument();
  });

  it("keeps the pager for a project that fits one page of 20 but not one page of 10", async () => {
    listWorkspacePage.mockResolvedValue(page([workspace()], 15));
    renderTab("proj-1", true, "/projects/proj-1/workspaces?size=10&view=cards");
    await screen.findByText("network-production");
    await userEvent.click(screen.getByText("Cards"));

    expect(await screen.findByRole("button", { name: "Page 2" })).toBeInTheDocument();
  });

  it("says when a refresh failed, so the stamp is not mistaken for current", async () => {
    renderTab("proj-1", true);
    await screen.findByText("network-production");
    expect(screen.getByText(/^Updated /)).toBeInTheDocument();

    listWorkspacePage.mockResolvedValue({ isError: true, responseCode: 500, error: { message: "down" } });
    await poll();

    expect(await screen.findByText(/Could not refresh, showing the list from/)).toBeInTheDocument();
    listWorkspacePage.mockResolvedValue(page([workspace()]));
    await userEvent.click(screen.getByRole("button", { name: "Try again" }));
    expect(await screen.findByText(/^Updated /)).toBeInTheDocument();
  });

  it("opens in the view that was last chosen, here or on the organization list", async () => {
    const first = renderTab();
    await screen.findByText("network-production");
    await userEvent.click(screen.getByText("Cards"));
    first.unmount();

    renderTab();

    expect(await screen.findByRole("link", { name: "Open workspace network-production" })).toBeInTheDocument();
    expect(screen.queryByRole("table")).not.toBeInTheDocument();
  });

  it("shows a skeleton, not an empty state, while the first page loads", async () => {
    listWorkspacePage.mockReturnValue(new Promise(() => {}));
    renderTab();

    expect(await screen.findByRole("status", { name: "Loading workspaces" })).toBeInTheDocument();
    expect(screen.queryByText("No workspaces assigned to this project yet.")).not.toBeInTheDocument();
  });

  it("says when the list was read, and stops refreshing while rows are selected", async () => {
    listWorkspacePage.mockResolvedValue(page([workspace({ id: "a", name: "alpha" })], 1));
    renderTab("proj-1", true);
    await screen.findByText("alpha");
    expect(screen.getByText(/^Updated /)).toBeInTheDocument();
    expect((usePolling as jest.Mock).mock.calls.at(-1)![1]).toEqual(expect.objectContaining({ enabled: true }));

    await userEvent.click(screen.getAllByRole("checkbox")[1]);

    expect(screen.getByText("Not refreshing while rows are selected")).toBeInTheDocument();
    expect((usePolling as jest.Mock).mock.calls.at(-1)![1]).toEqual(expect.objectContaining({ enabled: false }));
  });

  it("nests no link inside another in the cards: the card link sits beside the card", async () => {
    renderTab();
    await screen.findByText("network-production");

    await userEvent.click(screen.getByText("Cards"));

    const cardLink = await screen.findByRole("link", { name: "Open workspace network-production" });
    expect(cardLink).toHaveAttribute("href", "/organizations/org-1/workspaces/ws-1");
    expect(document.querySelectorAll("a a")).toHaveLength(0);
    expect(cardLink).toBeEmptyDOMElement();
  });

  describe("selecting every match", () => {
    const rowsOfPage = (after: number, count: number) =>
      Array.from({ length: count }, (_, index) =>
        workspace({ id: `ws-${after + index}`, name: `ws-${after + index}` })
      );

    it("offers it once the whole page is ticked, and selects the matches of every page", async () => {
      listWorkspacePage.mockImplementation((request: { first: number; after: number }) =>
        Promise.resolve(
          request.first === 100
            ? page(rowsOfPage(request.after, Math.min(100, 250 - request.after)), 250)
            : page(rowsOfPage(0, 2), 250)
        )
      );
      renderTab("proj-1", true);
      await screen.findByText("ws-0");

      expect(screen.queryByRole("button", { name: /Select all/ })).not.toBeInTheDocument();
      const boxes = screen.getAllByRole("checkbox");
      await userEvent.click(boxes[1]);
      await userEvent.click(boxes[2]);
      await userEvent.click(await screen.findByRole("button", { name: "Select all 250 matching" }));

      expect(await screen.findByText("250 of 250 selected")).toBeInTheDocument();
      expect(screen.getByText("(across all pages)")).toBeInTheDocument();
      expect(listWorkspacePage).toHaveBeenCalledWith(expect.objectContaining({ first: 100, after: 200 }), false);
    });

    it("clears an all-pages selection when the page box of the cards view is unticked", async () => {
      listWorkspacePage.mockImplementation((request: { first: number; after: number }) =>
        Promise.resolve(
          request.first === 100
            ? page(rowsOfPage(request.after, Math.min(100, 250 - request.after)), 250)
            : page(rowsOfPage(0, 2), 250)
        )
      );
      renderTab("proj-1", true);
      await screen.findByText("ws-0");
      await userEvent.click(screen.getByText("Cards"));

      await userEvent.click(await screen.findByRole("checkbox", { name: "Select this page" }));
      await userEvent.click(await screen.findByRole("button", { name: "Select all 250 matching" }));
      expect(await screen.findByText("250 of 250 selected")).toBeInTheDocument();

      await userEvent.click(screen.getByRole("checkbox", { name: "Select this page" }));

      // Nothing is ticked on screen, so nothing is left selected out of sight under "this page only".
      expect(screen.queryByText(/of 250 selected/)).not.toBeInTheDocument();
    });

    it("selects a workspace once when it moves onto two pages while the pages are read", async () => {
      listWorkspacePage.mockImplementation((request: { first: number; after: number }) =>
        Promise.resolve(
          request.first === 100
            ? page(request.after === 0 ? rowsOfPage(0, 100) : rowsOfPage(99, 50), 150)
            : page(rowsOfPage(0, 2), 150)
        )
      );
      renderTab("proj-1", true);
      await screen.findByText("ws-0");

      const boxes = screen.getAllByRole("checkbox");
      await userEvent.click(boxes[1]);
      await userEvent.click(boxes[2]);
      await userEvent.click(await screen.findByRole("button", { name: "Select all 150 matching" }));

      // ws-99 came back on both pages and is counted once.
      expect(await screen.findByText("149 of 150 selected")).toBeInTheDocument();
    });

    it("keeps saying every match is selected when ticking the page box puts the last unticked ones back", async () => {
      listWorkspacePage.mockImplementation((request: { first: number; after: number }) =>
        Promise.resolve(
          request.first === 100
            ? page(rowsOfPage(request.after, Math.min(100, 250 - request.after)), 250)
            : page(rowsOfPage(0, 2), 250)
        )
      );
      renderTab("proj-1", true);
      await screen.findByText("ws-0");
      await userEvent.click(screen.getByText("Cards"));
      await userEvent.click(await screen.findByRole("checkbox", { name: "Select this page" }));
      await userEvent.click(await screen.findByRole("button", { name: "Select all 250 matching" }));
      await screen.findByText("250 of 250 selected");

      await userEvent.click(screen.getByRole("checkbox", { name: "Select ws-0" }));
      await userEvent.click(screen.getByRole("checkbox", { name: "Select ws-1" }));
      expect(await screen.findByText("248 of 250 selected")).toBeInTheDocument();
      await userEvent.click(screen.getByRole("checkbox", { name: "Select this page" }));

      expect(await screen.findByText("250 of 250 selected")).toBeInTheDocument();
      expect(screen.getByText("(across all pages)")).toBeInTheDocument();
    });

    it("does not offer it when more workspaces match than a bulk action reaches, and says why", async () => {
      listWorkspacePage.mockResolvedValue(page(rowsOfPage(0, 2), 900));
      renderTab("proj-1", true);
      await screen.findByText("ws-0");

      const boxes = screen.getAllByRole("checkbox");
      await userEvent.click(boxes[1]);
      await userEvent.click(boxes[2]);

      expect(await screen.findByRole("button", { name: "Select all 900 matching" })).toBeDisabled();
      expect(screen.getByRole("group", { name: /up to 500 workspaces/ })).toBeInTheDocument();
    });
  });

  it("switches to cards", async () => {
    renderTab();
    await screen.findByText("network-production");

    await userEvent.click(screen.getByText("Cards"));

    expect(screen.queryByRole("table")).not.toBeInTheDocument();
    expect(screen.getByText("network-production")).toBeInTheDocument();
  });

  it("pages the cards on the server too, so a project with many workspaces is not cut at ten", async () => {
    listWorkspacePage.mockResolvedValue(page([workspace()], 45));
    renderTab();
    await screen.findByText("network-production");
    await userEvent.click(screen.getByText("Cards"));

    await userEvent.click(await screen.findByRole("button", { name: "Page 3" }));

    await waitFor(() => expect(lastRequest()).toEqual(expect.objectContaining({ first: 20, after: 40 })), {
      timeout: 20000,
    });
  }, 30000);

  it("keeps the page from the address after the search delay, because the search did not change", async () => {
    jest.useFakeTimers();
    try {
      renderTab("proj-1", false, "/projects/proj-1/workspaces?page=3&size=20");
      await act(async () => {
        jest.advanceTimersByTime(1000);
      });

      expect(lastRequest()).toEqual(expect.objectContaining({ first: 20, after: 40 }));
    } finally {
      jest.useRealTimers();
    }
  });

  describe("the filters live in the address", () => {
    it("opens already filtered when linked to from a number", async () => {
      renderTab(
        "proj-1",
        false,
        "/projects/proj-1/workspaces?status=failed&policy=NON_COMPLIANT&q=net&tag=t1~prod&tag=t2&sort=lastRun_desc&page=2&size=20"
      );

      await screen.findByText("network-production");
      expect(lastRequest()).toEqual(
        expect.objectContaining({
          status: "failed",
          policyStatus: "NON_COMPLIANT",
          search: "net",
          sort: "lastRun_desc",
          after: 20,
          first: 20,
          tagFilters: [
            { tagId: "t1", value: "prod" },
            { tagId: "t2", value: undefined },
          ],
        })
      );
      expect(mockFilterProps.status).toBe("failed");
      expect(mockFilterProps.search).toBe("net");
    });

    it("ignores values it does not know", async () => {
      renderTab("proj-1", false, "/projects/proj-1/workspaces?status=bogus&policy=nope&sort=x&page=zero&size=3");

      await screen.findByText("network-production");
      expect(lastRequest()).toEqual(
        expect.objectContaining({ status: "All", policyStatus: "All", sort: "name_asc", first: 20, after: 0 })
      );
    });

    it("writes a changed filter into the address and keeps a plain address plain", async () => {
      renderTab();
      await screen.findByText("network-production");
      expect(screen.getByTestId("where")).toHaveTextContent(/^\/projects\/proj-1\/workspaces$/);

      act(() => mockFilterProps.onStatusChange("waitingApproval"));

      await waitFor(() => expect(screen.getByTestId("where")).toHaveTextContent("status=waitingApproval"));
      act(() => mockFilterProps.onTagFiltersChange([{ tagId: "t1", value: "prod" }]));
      await waitFor(() => expect(screen.getByTestId("where")).toHaveTextContent("tag=t1%7Eprod"));
      act(() => mockFilterProps.onStatusChange("All"));
      await waitFor(() => expect(screen.getByTestId("where")).not.toHaveTextContent("status="));
    });
  });
});
