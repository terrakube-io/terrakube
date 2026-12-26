import { render, screen, fireEvent, waitFor, within } from "@testing-library/react";
import WorkspaceFilter from "../WorkspaceFilter";
import organizationService from "@/modules/organizations/organizationService";
import { WorkspaceTagFilter } from "@/modules/workspaces/types";

jest.mock("@/modules/organizations/organizationService", () => ({
  __esModule: true,
  default: {
    listOrganizationTags: jest.fn().mockResolvedValue([]),
  },
}));

const mockListOrganizationTags = organizationService.listOrganizationTags as jest.Mock;

const baseProps = {
  organizationId: "org-1",
  status: "All",
  onStatusChange: jest.fn(),
  search: "",
  onSearchChange: jest.fn(),
  tagFilters: [] as WorkspaceTagFilter[],
  onTagFiltersChange: jest.fn(),
  projectId: null as string | null,
  onProjectIdChange: jest.fn(),
  groupByProject: true,
  onGroupByProjectChange: jest.fn(),
  onTagsLoaded: jest.fn(),
  sortOption: "name_asc" as const,
  onSortChange: jest.fn(),
};

describe("WorkspaceFilter", () => {
  beforeEach(() => {
    Object.values(baseProps).forEach((v) => {
      if (typeof v === "function") (v as jest.Mock).mockClear?.();
    });
    mockListOrganizationTags.mockResolvedValue([]);
  });

  it("does not apply the compact class by default", () => {
    const { container } = render(<WorkspaceFilter {...baseProps} />);
    expect(container.querySelector(".workspace-filter-container--compact")).not.toBeInTheDocument();
  });

  it("applies the compact class when compact is true", () => {
    const { container } = render(<WorkspaceFilter {...baseProps} compact />);
    expect(container.querySelector(".workspace-filter-container--compact")).toBeInTheDocument();
  });

  it("both views render the same project select; only compact has the group-by-project switch", () => {
    const { rerender } = render(<WorkspaceFilter {...baseProps} projects={[{ id: "p1", name: "platform" }]} />);
    expect(screen.getByText("All projects")).toBeInTheDocument();
    expect(screen.queryByText("Group by project")).not.toBeInTheDocument();

    rerender(<WorkspaceFilter {...baseProps} compact projects={[{ id: "p1", name: "platform" }]} />);
    expect(screen.getByText("All projects")).toBeInTheDocument();
    expect(screen.getByText("Group by project")).toBeInTheDocument();
  });

  it("selecting a project from the compact select calls onProjectIdChange with that project's id", () => {
    render(<WorkspaceFilter {...baseProps} compact projects={[{ id: "p1", name: "platform" }]} />);
    fireEvent.mouseDown(screen.getByText("All projects"));
    fireEvent.click(screen.getByText("platform"));
    expect(baseProps.onProjectIdChange).toHaveBeenCalledWith("p1");
  });

  it("compact project select can be filtered by typing", () => {
    const { container } = render(
      <WorkspaceFilter
        {...baseProps}
        compact
        projects={[
          { id: "p1", name: "platform" },
          { id: "p2", name: "billing-project" },
        ]}
      />
    );

    fireEvent.mouseDown(screen.getByText("All projects"));
    const projectSelect = container.querySelector(".workspace-project-select") as HTMLElement;
    fireEvent.change(within(projectSelect).getByRole("combobox"), { target: { value: "bill" } });

    expect(screen.getByText("billing-project")).toBeInTheDocument();
    expect(screen.queryByText("platform")).not.toBeInTheDocument();
  });

  it("toggling the group-by-project switch calls onGroupByProjectChange", () => {
    render(<WorkspaceFilter {...baseProps} compact groupByProject={true} />);
    fireEvent.click(screen.getByRole("switch"));
    expect(baseProps.onGroupByProjectChange).toHaveBeenCalledWith(false);
  });

  it("calls onStatusChange when a status pill is clicked in legacy (non-compact) mode", () => {
    render(<WorkspaceFilter {...baseProps} />);
    fireEvent.click(screen.getByText("Failed"));
    expect(baseProps.onStatusChange).toHaveBeenCalledWith("failed");
  });

  it("shows a removable chip for each active tag filter, and removing one calls onTagFiltersChange without it", async () => {
    mockListOrganizationTags.mockResolvedValue([{ id: "tag-1", name: "billing" }]);
    render(<WorkspaceFilter {...baseProps} compact tagFilters={[{ tagId: "tag-1", value: "prod" }]} />);

    await waitFor(() => expect(screen.getByTitle("billing = prod")).toBeInTheDocument());

    fireEvent.click(screen.getByLabelText("Remove the tag filter billing = prod"));

    expect(baseProps.onTagFiltersChange).toHaveBeenCalledWith([]);
  });

  it("reopens the tag popover with the active values and applies a value when the box is left", async () => {
    mockListOrganizationTags.mockResolvedValue([{ id: "tag-1", name: "billing" }]);
    render(<WorkspaceFilter {...baseProps} compact tagFilters={[{ tagId: "tag-1", value: "prod" }]} />);

    fireEvent.click(screen.getByRole("button", { name: /Tags/ }));

    const valueInput = await screen.findByPlaceholderText("Any value");
    expect(valueInput).toHaveValue("prod");

    fireEvent.change(valueInput, { target: { value: "staging" } });
    expect(baseProps.onTagFiltersChange).not.toHaveBeenCalled();
    fireEvent.blur(valueInput);

    expect(baseProps.onTagFiltersChange).toHaveBeenCalledWith([{ tagId: "tag-1", value: "staging" }]);
  });

  it("applies a tag row without a value as a key-only filter", async () => {
    mockListOrganizationTags.mockResolvedValue([{ id: "tag-1", name: "billing" }]);
    render(<WorkspaceFilter {...baseProps} compact tagFilters={[{ tagId: "tag-1", value: "prod" }]} />);

    fireEvent.click(screen.getByRole("button", { name: /Tags/ }));
    const valueInput = await screen.findByPlaceholderText("Any value");
    fireEvent.change(valueInput, { target: { value: "  " } });
    fireEvent.blur(valueInput);

    expect(baseProps.onTagFiltersChange).toHaveBeenCalledWith([{ tagId: "tag-1", value: undefined }]);
  });

  it("clears only the tag filters from the popover", async () => {
    mockListOrganizationTags.mockResolvedValue([{ id: "tag-1", name: "billing" }]);
    render(<WorkspaceFilter {...baseProps} tagFilters={[{ tagId: "tag-1", value: "prod" }]} />);

    fireEvent.click(screen.getByRole("button", { name: /Tags/ }));
    fireEvent.click(await screen.findByRole("button", { name: "Clear" }));

    expect(baseProps.onTagFiltersChange).toHaveBeenCalledWith([]);
    expect(baseProps.onStatusChange).not.toHaveBeenCalled();
    expect(baseProps.onProjectIdChange).not.toHaveBeenCalled();
  });

  it("offers no Clear while no tag filter is applied", async () => {
    render(<WorkspaceFilter {...baseProps} />);

    fireEvent.click(screen.getByRole("button", { name: /Tags/ }));

    await screen.findByText("Done");
    expect(screen.queryByRole("button", { name: "Clear" })).not.toBeInTheDocument();
  });

  it("leaves an empty row when the last tag row is removed", async () => {
    mockListOrganizationTags.mockResolvedValue([{ id: "tag-1", name: "billing" }]);
    render(<WorkspaceFilter {...baseProps} tagFilters={[{ tagId: "tag-1", value: "prod" }]} />);

    fireEvent.click(screen.getByRole("button", { name: /Tags/ }));
    expect(await screen.findByPlaceholderText("Any value")).toHaveValue("prod");
    fireEvent.click(screen.getByLabelText("Remove this tag filter"));

    expect(screen.getByPlaceholderText("Any value")).toHaveValue("");
    expect(baseProps.onTagFiltersChange).toHaveBeenCalledWith([]);
  });

  it.each([false, true])("filters live as you type (compact=%s)", (compact) => {
    render(<WorkspaceFilter {...baseProps} compact={compact} />);
    const input = screen.getByLabelText("Search workspaces by name");
    fireEvent.change(input, { target: { value: "billing" } });
    expect(baseProps.onSearchChange).toHaveBeenCalledWith("billing");
  });

  it("compact mode renders status pills", () => {
    const { container } = render(<WorkspaceFilter {...baseProps} compact />);
    expect(container.querySelector(".workspace-status-pills")).toBeInTheDocument();
  });

  it("legacy (non-compact) mode also renders status pills, not a segmented control", () => {
    const { container } = render(<WorkspaceFilter {...baseProps} />);
    expect(container.querySelector(".workspace-status-pills")).toBeInTheDocument();
    expect(container.querySelector(".ant-segmented")).not.toBeInTheDocument();
  });

  it("marks only the active status pill with aria-pressed=true", () => {
    render(<WorkspaceFilter {...baseProps} compact status="failed" />);
    expect(screen.getByText("Failed").closest("button")).toHaveAttribute("aria-pressed", "true");
    expect(screen.getByText("All").closest("button")).toHaveAttribute("aria-pressed", "false");
  });

  it("clicking a status pill in compact mode calls onStatusChange", () => {
    render(<WorkspaceFilter {...baseProps} compact />);
    fireEvent.click(screen.getByText("Failed"));
    expect(baseProps.onStatusChange).toHaveBeenCalledWith("failed");
  });

  it("shows counts on status pills when statusCounts is provided", () => {
    render(<WorkspaceFilter {...baseProps} compact statusCounts={{ All: 12, failed: 3 }} />);
    expect(screen.getByText("12")).toBeInTheDocument();
    expect(screen.getByText("3")).toBeInTheDocument();
  });

  it("offers a Discarded pill that filters on rejected runs", () => {
    render(<WorkspaceFilter {...baseProps} compact statusCounts={{ All: 12, rejected: 4 }} />);
    fireEvent.click(screen.getByRole("button", { name: /Discarded/ }));
    expect(baseProps.onStatusChange).toHaveBeenCalledWith("rejected");
  });

  it("hides statuses with no workspaces, but keeps All and the selected status", () => {
    render(
      <WorkspaceFilter {...baseProps} status="running" statusCounts={{ All: 5, failed: 2, running: 0, completed: 0 }} />
    );
    expect(screen.getByText("All")).toBeInTheDocument();
    expect(screen.getByText("Failed")).toBeInTheDocument();
    expect(screen.getByText("Running")).toBeInTheDocument();
    expect(screen.queryByText("Completed")).not.toBeInTheDocument();
  });

  it("does not show a Clear all action when no filters are active", () => {
    render(<WorkspaceFilter {...baseProps} compact status="All" tagFilters={[]} projectId={null} />);
    expect(screen.queryByText("Clear all")).not.toBeInTheDocument();
  });

  it("shows a Clear all action when a filter is active, and clicking it resets status, tags and project", () => {
    render(
      <WorkspaceFilter
        {...baseProps}
        compact
        status="failed"
        tagFilters={[{ tagId: "tag-1", value: "prod" }]}
        projectId="p1"
      />
    );
    fireEvent.click(screen.getByText("Clear all"));
    expect(baseProps.onStatusChange).toHaveBeenCalledWith("All");
    expect(baseProps.onTagFiltersChange).toHaveBeenCalledWith([]);
    expect(baseProps.onProjectIdChange).toHaveBeenCalledWith(null);
  });

  it("counts a search as an active filter, and Clear all empties the search box and tells the parent", () => {
    render(<WorkspaceFilter {...baseProps} compact search="payments" />);

    expect(screen.getByRole("textbox", { name: "Search workspaces by name" })).toHaveValue("payments");
    fireEvent.click(screen.getByText("Clear all"));

    expect(baseProps.onSearchChange).toHaveBeenCalledWith("");
    expect(screen.getByRole("textbox", { name: "Search workspaces by name" })).toHaveValue("");
  });

  it("follows a search the parent changes, such as a reset or a link", () => {
    const { rerender } = render(<WorkspaceFilter {...baseProps} search="payments" />);
    rerender(<WorkspaceFilter {...baseProps} search="" />);

    expect(screen.getByRole("textbox", { name: "Search workspaces by name" })).toHaveValue("");
  });

  it("offers a Drifted pill with its count where the list can filter by drift, and Clear all turns it off", () => {
    const onDriftedChange = jest.fn();
    render(
      <WorkspaceFilter
        {...baseProps}
        compact
        statusCounts={{ All: 9, drifted: 3 }}
        drifted
        onDriftedChange={onDriftedChange}
      />
    );

    const pill = screen.getByRole("button", { name: /Drifted/ });
    expect(pill).toHaveAttribute("aria-pressed", "true");
    expect(pill).toHaveTextContent("3");
    fireEvent.click(pill);
    expect(onDriftedChange).toHaveBeenCalledWith(false);
    fireEvent.click(screen.getByText("Clear all"));
    expect(onDriftedChange).toHaveBeenLastCalledWith(false);
  });

  it("keeps the Drifted pill when nothing has drifted, so the filter can be found", () => {
    render(
      <WorkspaceFilter {...baseProps} compact statusCounts={{ All: 9, drifted: 0 }} onDriftedChange={jest.fn()} />
    );
    expect(screen.getByRole("button", { name: /Drifted/ })).toBeInTheDocument();
  });

  it("focuses the search box on /", () => {
    render(<WorkspaceFilter {...baseProps} />);
    fireEvent.keyDown(document.body, { key: "/" });
    expect(screen.getByLabelText("Search workspaces by name")).toHaveFocus();
  });

  it("counts a cost sort as narrowing the list, and Clear all puts the sort back", () => {
    render(<WorkspaceFilter {...baseProps} compact sortOption="cost_desc" />);
    fireEvent.click(screen.getByRole("button", { name: "Clear all" }));
    expect(baseProps.onSortChange).toHaveBeenCalledWith("name_asc");
  });

  it("has no Drifted pill where the list does not filter by drift", () => {
    render(<WorkspaceFilter {...baseProps} compact statusCounts={{ All: 9, drifted: 3 }} />);

    expect(screen.queryByRole("button", { name: /Drifted/ })).not.toBeInTheDocument();
  });

  it("renders policy status select with count options and calls onPolicyStatusChange", () => {
    const onPolicyStatusChange = jest.fn();
    render(
      <WorkspaceFilter
        {...baseProps}
        policyStatus="All"
        onPolicyStatusChange={onPolicyStatusChange}
        policyCounts={{ All: 10, COMPLIANT: 6, NON_COMPLIANT: 2, EXEMPTED: 1, UNKNOWN: 1 }}
      />
    );

    expect(screen.getByText(/All policies \(10\)/)).toBeInTheDocument();

    fireEvent.mouseDown(screen.getByText(/All policies \(10\)/));
    expect(screen.getByText(/Compliant \(6\)/)).toBeInTheDocument();
    expect(screen.getByText(/Non-compliant \(2\)/)).toBeInTheDocument();
    expect(screen.getByText(/Exempted \(1\)/)).toBeInTheDocument();
    expect(screen.getByText(/Unknown \(1\)/)).toBeInTheDocument();

    fireEvent.click(screen.getByText(/Non-compliant \(2\)/));
    expect(onPolicyStatusChange).toHaveBeenCalledWith("NON_COMPLIANT");
  });

  it("resets policyStatus to All when Clear all is clicked", () => {
    const onPolicyStatusChange = jest.fn();
    render(
      <WorkspaceFilter
        {...baseProps}
        compact
        policyStatus="NON_COMPLIANT"
        onPolicyStatusChange={onPolicyStatusChange}
      />
    );

    expect(screen.getByText("Clear all")).toBeInTheDocument();
    fireEvent.click(screen.getByText("Clear all"));
    expect(onPolicyStatusChange).toHaveBeenCalledWith("All");
  });

  it("renders drift status select with counts when driftCounts is provided", () => {
    const onDriftStatusChange = jest.fn();
    render(
      <WorkspaceFilter
        {...baseProps}
        driftStatus="All"
        onDriftStatusChange={onDriftStatusChange}
        driftCounts={{ All: 12, drifted: 3, clean: 7, enabled: 10, auto_paused: 2 }}
      />
    );

    expect(screen.getByText(/All drift states \(12\)/)).toBeInTheDocument();
    fireEvent.mouseDown(screen.getByText(/All drift states \(12\)/));
    expect(screen.getByText(/Drifted \(3\)/)).toBeInTheDocument();
    expect(screen.getByText(/Clean \(7\)/)).toBeInTheDocument();
    expect(screen.getByText(/Drift enabled \(10\)/)).toBeInTheDocument();
    expect(screen.getByText(/Drift paused \(2\)/)).toBeInTheDocument();

    fireEvent.click(screen.getByText(/Drifted \(3\)/));
    expect(onDriftStatusChange).toHaveBeenCalledWith("drifted");
  });
});
