import { axe, toHaveNoViolations } from "jest-axe";
import { render, screen, fireEvent } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import WorkspaceTable from "../WorkspaceTable";
import { WorkspaceListItem } from "@/modules/workspaces/types";
import { JobStatus } from "@/domain/types";

const workspaces: WorkspaceListItem[] = [
  {
    id: "ws-1",
    name: "billing-api-staging",
    description: "Handles invoice generation and payment webhooks",
    iacType: "terraform",
    source: "https://github.com/acme/billing",
    normalizedSource: "https://github.com/acme/billing",
    lastStatus: JobStatus.Running,
    lastRun: "2024-06-01T00:00:00.000Z",
    terraformVersion: "1.8.0",
    tags: [
      { tagId: "tag-1", value: "prod" },
      { tagId: "tag-2", value: null },
      { tagId: "tag-3", value: "alice" },
    ],
    projectId: "proj-1",
    projectName: "platform",
    locked: true,
    policyComplianceStatus: "COMPLIANT",
  },
  {
    id: "ws-2",
    name: "auth-service-dev",
    iacType: "terraform",
    source: "",
    branch: "remote-content",
    lastStatus: JobStatus.Failed,
    terraformVersion: "1.9.2",
    locked: false,
  },
];

const organizationTags = [
  { id: "tag-1", name: "env" },
  { id: "tag-2", name: "networking" },
  { id: "tag-3", name: "owner" },
];

const defaultProps = {
  organizationId: "org-1",
  workspaces,
  tags: organizationTags,
  onSelectProject: jest.fn(),
  sortOption: "status" as const,
  onSortChange: jest.fn(),
};

expect.extend(toHaveNoViolations);

function renderTable(props = {}) {
  return render(
    <MemoryRouter>
      <WorkspaceTable {...defaultProps} {...props} />
    </MemoryRouter>
  );
}

describe("WorkspaceTable", () => {
  it("marks a drifted workspace on its row, and reads as a table to assistive technology", () => {
    renderTable({ workspaces: [{ ...workspaces[0], driftStatus: "drifted" }, workspaces[1]] });

    expect(screen.getAllByText("Drifted")).toHaveLength(1);
    expect(screen.getByRole("table", { name: "Workspaces" })).toBeInTheDocument();
    expect(screen.getAllByRole("columnheader").length).toBeGreaterThan(3);
    expect(screen.getAllByRole("row").length).toBe(3);
  });

  it("keeps the link that opens a workspace inside a cell of its row, as a table requires", async () => {
    const { container } = renderTable();

    screen.getAllByRole("row").forEach((row) => {
      Array.from(row.children).forEach((child) =>
        expect(["cell", "columnheader"]).toContain(child.getAttribute("role"))
      );
    });
    expect(await axe(container, { runOnly: ["aria-required-children", "aria-required-parent"] })).toHaveNoViolations();
  });

  it("lets the project chip be used from the keyboard", () => {
    renderTable({ workspaces: [{ ...workspaces[0], projectId: "proj-1", projectName: "platform" }] });

    const chip = screen.getByRole("button", { name: "Show only workspaces in platform" });
    fireEvent.keyDown(chip, { key: "Enter" });
    expect(defaultProps.onSelectProject).toHaveBeenCalledWith("proj-1");
  });

  beforeEach(() => {
    defaultProps.onSelectProject.mockClear();
    (defaultProps.onSortChange as jest.Mock).mockClear();
  });

  it("renders a row per workspace with name and status, with a single header", () => {
    renderTable();
    expect(screen.getByText("billing-api-staging")).toBeInTheDocument();
    expect(screen.getByText("auth-service-dev")).toBeInTheDocument();
    expect(screen.getAllByText("Name")).toHaveLength(1);
    expect(screen.getByText("Policy")).toBeInTheDocument();
  });

  it("renders policy compliance badges in the policy column with links", () => {
    renderTable();
    expect(screen.getByText("Compliant")).toBeInTheDocument();
    expect(screen.getByText("Unknown")).toBeInTheDocument();

    const compliantLink = screen.getByRole("link", { name: /Policy compliance: Compliant/i });
    expect(compliantLink).toHaveAttribute("href", "/organizations/org-1/workspaces/ws-1/settings/policies");
  });

  it("renders the project as a chip on its own line beneath the name", () => {
    const { container } = renderTable();
    expect(screen.getByText("platform")).toBeInTheDocument();
    const line2 = container.querySelector(".workspace-name-line2");
    expect(line2).toContainElement(screen.getByText("platform"));
  });

  it("does not render the workspace description in the row", () => {
    renderTable();
    expect(screen.queryByText("Handles invoice generation and payment webhooks")).not.toBeInTheDocument();
    expect(document.querySelector(".workspace-name-line3")).not.toBeInTheDocument();
  });

  // Next to the name rather than on a line of their own, so the row is no taller than one without tags
  it("opens the tags from an icon beside the name, without the chips themselves", () => {
    const { container } = renderTable();
    const line1 = container.querySelector(".workspace-name-line1");

    expect(line1).toContainElement(screen.getByRole("button", { name: "Show 3 tags" }));
    expect(screen.queryByTitle("env = prod")).not.toBeInTheDocument();
  });

  it("calls onSelectProject with the project id when the project chip is clicked", () => {
    renderTable();
    fireEvent.click(screen.getByText("platform"));
    expect(defaultProps.onSelectProject).toHaveBeenCalledWith("proj-1");
  });

  it("shows a lock icon only for locked workspaces, named Locked", () => {
    renderTable();
    expect(screen.getAllByLabelText("Locked")).toHaveLength(1);
  });

  it("says the status once, in its column, and not again as an icon beside the name", () => {
    const { container } = renderTable();
    expect(container.querySelector(".workspace-status-icon")).not.toBeInTheDocument();
    expect(
      container.querySelector(".workspace-col-status .tk-status-tag, .workspace-col-status .ant-tag")
    ).toBeTruthy();
  });

  it("links to the workspace from the row", () => {
    renderTable();
    const link = screen.getByLabelText("Open workspace billing-api-staging");
    expect(link).toHaveAttribute("href", "/organizations/org-1/workspaces/ws-1");
  });

  it("truncates the source with a title attribute holding the full path", () => {
    renderTable();
    const link = screen.getByText("acme/billing");
    expect(link).toHaveAttribute("title", "acme/billing");
  });

  it("shows pagination in flat mode", () => {
    const { container } = renderTable();
    expect(container.querySelector(".ant-pagination")).toBeInTheDocument();
  });

  it("stays on the current page when a background refresh supplies a new array with the same workspaces", () => {
    const manyWorkspaces: WorkspaceListItem[] = Array.from({ length: 25 }, (_, i) => ({
      id: `bulk-${i}`,
      name: `bulk-workspace-${i}`,
      iacType: "terraform",
      source: "",
    }));

    const { container, rerender } = renderTable({ workspaces: manyWorkspaces });

    fireEvent.click(screen.getByRole("button", { name: "Page 2" }));
    expect(screen.getByText("bulk-workspace-20")).toBeInTheDocument();

    // Simulate a polling refresh: same workspaces, but a brand-new array reference.
    rerender(
      <MemoryRouter>
        <WorkspaceTable {...defaultProps} workspaces={[...manyWorkspaces]} />
      </MemoryRouter>
    );

    expect(screen.getByText("bulk-workspace-20")).toBeInTheDocument();
    expect(container.querySelector(".ant-pagination-item-active")).toHaveTextContent("2");
  });

  it("clamps to the last valid page when a refresh shrinks the workspace list below the current page", () => {
    const manyWorkspaces: WorkspaceListItem[] = Array.from({ length: 25 }, (_, i) => ({
      id: `bulk-${i}`,
      name: `bulk-workspace-${i}`,
      iacType: "terraform",
      source: "",
    }));

    const { rerender } = renderTable({ workspaces: manyWorkspaces });

    fireEvent.click(screen.getByRole("button", { name: "Page 2" }));
    expect(screen.getByText("bulk-workspace-20")).toBeInTheDocument();

    const shrunkWorkspaces = manyWorkspaces.slice(0, 5);
    rerender(
      <MemoryRouter>
        <WorkspaceTable {...defaultProps} workspaces={shrunkWorkspaces} />
      </MemoryRouter>
    );

    expect(screen.getByText("bulk-workspace-0")).toBeInTheDocument();
    expect(screen.queryByText("bulk-workspace-20")).not.toBeInTheDocument();
  });

  it("clicking the Name header sorts ascending when not already active", () => {
    renderTable({ sortOption: "status" });
    fireEvent.click(screen.getByText("Name"));
    expect(defaultProps.onSortChange).toHaveBeenCalledWith("name_asc");
  });

  it("clicking the Name header again toggles to descending when already ascending", () => {
    renderTable({ sortOption: "name_asc" });
    fireEvent.click(screen.getByText("Name"));
    expect(defaultProps.onSortChange).toHaveBeenCalledWith("name_desc");
  });

  it("clicking the Status header applies the single status sort", () => {
    renderTable({ sortOption: "name_asc" });
    fireEvent.click(screen.getByText("Status"));
    expect(defaultProps.onSortChange).toHaveBeenCalledWith("status");
  });

  it("starts the last run column with the newest runs, then flips", () => {
    const { rerender } = renderTable({ sortOption: "name_asc" });
    fireEvent.click(screen.getByText("Last run"));
    expect(defaultProps.onSortChange).toHaveBeenLastCalledWith("lastRun_desc");

    rerender(
      <MemoryRouter>
        <WorkspaceTable {...defaultProps} sortOption="lastRun_desc" />
      </MemoryRouter>
    );
    fireEvent.click(screen.getByText("Last run"));
    expect(defaultProps.onSortChange).toHaveBeenLastCalledWith("lastRun_asc");
  });

  it("offers a checkbox per row and for the page when it is given a selection", () => {
    const onChange = jest.fn();
    const rows = defaultProps.workspaces as WorkspaceListItem[];
    renderTable({ selection: { selected: [], onChange } });

    fireEvent.click(screen.getByLabelText(`Select ${rows[0].name}`));
    expect(onChange).toHaveBeenLastCalledWith([rows[0]]);
    fireEvent.click(screen.getByLabelText("Select this page"));
    expect(onChange).toHaveBeenLastCalledWith(rows);
  });

  it("has no checkboxes without a selection", () => {
    renderTable();

    expect(screen.queryByRole("checkbox")).not.toBeInTheDocument();
  });

  it("sorts from real buttons, and says which way a column is sorted in its name", () => {
    renderTable({ sortOption: "name_asc" });

    const sorted = screen.getByRole("button", { name: "Name, sorted ascending" });
    expect(sorted.tagName).toBe("BUTTON");
    fireEvent.click(sorted);
    expect(defaultProps.onSortChange).toHaveBeenCalledWith("name_desc");
    expect(screen.getByRole("button", { name: "Last run" }).tagName).toBe("BUTTON");
  });

  describe("grouped mode", () => {
    it("shows every row on a server page and labels counts as page-local", () => {
      const items = Array.from({ length: 20 }, (_, i) => ({ ...workspaces[0], id: `ws-${i}`, name: `workspace-${i}` }));
      const { container } = renderTable({
        workspaces: items,
        groups: [{ key: "proj-1", label: "platform", items }],
        page: 2,
        pageSize: 20,
        total: 60,
        onPageChange: jest.fn(),
      });
      expect(container.querySelectorAll(".workspace-row")).toHaveLength(20);
      expect(screen.getByText("20 workspaces on this page")).toBeInTheDocument();
      expect(container.querySelector(".workspace-group-show-more")).not.toBeInTheDocument();
      expect(container.querySelector(".ant-pagination-item-active")).toHaveTextContent("2");
    });

    const groups = [
      { key: "proj-1", label: "platform", items: [workspaces[0]] },
      { key: "__unassigned__", label: "(unassigned)", items: [workspaces[1]] },
    ];

    it("renders one header, a divider per group, and no pagination", () => {
      const { container } = renderTable({ groups });
      expect(screen.getAllByText("Name")).toHaveLength(1);
      const dividers = container.querySelectorAll(".workspace-group-divider");
      expect(dividers).toHaveLength(2);
      expect(dividers[0]).toHaveTextContent("platform");
      expect(dividers[0]).toHaveTextContent("1 workspace");
      expect(dividers[1]).toHaveTextContent("(unassigned)");
      expect(container.querySelector(".ant-pagination")).not.toBeInTheDocument();
    });

    it("renders every workspace across all groups", () => {
      renderTable({ groups });
      expect(screen.getByText("billing-api-staging")).toBeInTheDocument();
      expect(screen.getByText("auth-service-dev")).toBeInTheDocument();
    });

    it("caps a large group at 10 rows with a 'Show N more' link, which expands it", () => {
      const bigGroupItems: WorkspaceListItem[] = Array.from({ length: 12 }, (_, i) => ({
        id: `bulk-${i}`,
        name: `bulk-workspace-${i}`,
        iacType: "terraform",
        source: "",
      }));
      const bigGroups = [{ key: "proj-1", label: "platform", items: bigGroupItems }];

      renderTable({ groups: bigGroups });

      expect(screen.getByText("bulk-workspace-0")).toBeInTheDocument();
      expect(screen.getByText("bulk-workspace-9")).toBeInTheDocument();
      expect(screen.queryByText("bulk-workspace-10")).not.toBeInTheDocument();
      expect(screen.getByText("Show 2 more workspaces")).toBeInTheDocument();

      fireEvent.click(screen.getByText("Show 2 more workspaces"));

      expect(screen.getByText("bulk-workspace-10")).toBeInTheDocument();
      expect(screen.getByText("bulk-workspace-11")).toBeInTheDocument();
      expect(screen.getByText("Show less")).toBeInTheDocument();
    });

    describe("collapsible groups", () => {
      const onToggleGroup = jest.fn();
      const onSetGroupsCollapsed = jest.fn();
      const collapsibleProps = (extra = {}) => ({
        groups,
        page: 1,
        pageSize: 20,
        total: 2,
        onPageChange: jest.fn(),
        collapsedGroups: new Set<string>(),
        onToggleGroup,
        onSetGroupsCollapsed,
        ...extra,
      });

      beforeEach(() => {
        onToggleGroup.mockClear();
        onSetGroupsCollapsed.mockClear();
      });

      it("renders each heading as a toggle that starts expanded", () => {
        renderTable(collapsibleProps());
        const toggles = screen.getAllByRole("button", { expanded: true });
        const headings = toggles.filter((toggle) => toggle.classList.contains("workspace-group-toggle"));
        expect(headings).toHaveLength(2);
        expect(headings[0]).toHaveTextContent("platform");
        expect(headings[1]).toHaveTextContent("(unassigned)");
        expect(screen.getByText("billing-api-staging")).toBeInTheDocument();
      });

      it("hides the rows of a collapsed group but keeps its heading and page-scoped count", () => {
        renderTable(collapsibleProps({ collapsedGroups: new Set(["proj-1"]) }));
        const toggle = screen.getByRole("button", { name: /^platform/ });

        expect(toggle).toHaveAttribute("aria-expanded", "false");
        expect(toggle).toHaveTextContent("1 workspace on this page");
        expect(screen.queryByText("billing-api-staging")).not.toBeInTheDocument();
        expect(screen.getByText("auth-service-dev")).toBeInTheDocument();
      });

      it("collapses the unassigned group like any other", () => {
        renderTable(collapsibleProps({ collapsedGroups: new Set(["__unassigned__"]) }));
        expect(screen.getByRole("button", { name: /\(unassigned\)/ })).toHaveAttribute("aria-expanded", "false");
        expect(screen.queryByText("auth-service-dev")).not.toBeInTheDocument();
        expect(screen.getByText("billing-api-staging")).toBeInTheDocument();
      });

      it("toggles a group when its heading button is clicked", () => {
        renderTable(collapsibleProps());
        const toggle = screen.getByRole("button", { name: /^platform/ });

        fireEvent.click(toggle);
        expect(onToggleGroup).toHaveBeenCalledWith("proj-1");
        expect(toggle.tagName).toBe("BUTTON");
        expect(toggle).toHaveAttribute("type", "button");
      });

      it("points the toggle at the region it shows and hides", () => {
        const { container } = renderTable(collapsibleProps({ collapsedGroups: new Set(["proj-1"]) }));
        const toggle = screen.getByRole("button", { name: /^platform/ });
        const panel = container.querySelector(`[id="${toggle.getAttribute("aria-controls")}"]`);
        expect(panel).toBeInTheDocument();
        expect(panel).toBeEmptyDOMElement();
      });

      it("leaves the project chip, row links and tag buttons working in an expanded group", () => {
        const { container } = renderTable(collapsibleProps());
        fireEvent.click(container.querySelector(".workspace-clickable-tag")!);
        expect(defaultProps.onSelectProject).toHaveBeenCalledWith("proj-1");
        expect(onToggleGroup).not.toHaveBeenCalled();
        expect(screen.getByLabelText("Open workspace billing-api-staging")).toBeInTheDocument();
        expect(screen.getByRole("button", { name: "Show 3 tags" })).toBeInTheDocument();
      });

      it("expands and collapses every group on the page", () => {
        renderTable(collapsibleProps());
        fireEvent.click(screen.getByRole("button", { name: "Collapse all" }));
        expect(onSetGroupsCollapsed).toHaveBeenLastCalledWith(["proj-1", "__unassigned__"], true);
        fireEvent.click(screen.getByRole("button", { name: "Expand all" }));
        expect(onSetGroupsCollapsed).toHaveBeenLastCalledWith(["proj-1", "__unassigned__"], false);
      });

      it("keeps every group open and the controls off while forced open, without changing the choices", () => {
        const collapsedGroups = new Set(["proj-1"]);
        const { rerender } = renderTable(collapsibleProps({ collapsedGroups, groupsForcedOpen: true }));
        const toggle = screen.getByRole("button", { name: /^platform/ });

        expect(toggle).toHaveAttribute("aria-expanded", "true");
        expect(toggle).toHaveAttribute("aria-disabled", "true");
        expect(screen.getByText("billing-api-staging")).toBeInTheDocument();
        expect(screen.getByRole("button", { name: "Expand all" })).toBeDisabled();
        expect(screen.getByRole("button", { name: "Collapse all" })).toBeDisabled();

        fireEvent.click(toggle);
        expect(onToggleGroup).not.toHaveBeenCalled();

        rerender(
          <MemoryRouter>
            <WorkspaceTable {...defaultProps} {...collapsibleProps({ collapsedGroups })} />
          </MemoryRouter>
        );
        expect(screen.queryByText("billing-api-staging")).not.toBeInTheDocument();
        expect(screen.getByRole("button", { name: /^platform/ })).toHaveAttribute("aria-expanded", "false");
      });

      it("keeps the heading static when no toggle handler is given", () => {
        renderTable({ groups });
        expect(screen.queryByRole("button", { name: /^platform/ })).not.toBeInTheDocument();
        expect(screen.queryByRole("button", { name: "Collapse all" })).not.toBeInTheDocument();
      });
    });
  });

  describe("Estimated Monthly Cost column", () => {
    it("displays formatted cost or em-dash and toggles cost_desc -> cost_asc on header click", () => {
      const onSortChange = jest.fn();
      const pricedWorkspaces: WorkspaceListItem[] = [
        { ...workspaces[0], currentMonthlyCost: 210.5, costCurrency: "USD" },
        { ...workspaces[1], currentMonthlyCost: null },
      ];
      const { rerender } = renderTable({ workspaces: pricedWorkspaces, onSortChange, sortOption: "name_asc" });

      expect(screen.getByText("$210.50/mo")).toBeInTheDocument();
      expect(screen.getByText("—")).toBeInTheDocument();

      const header = screen.getByRole("button", { name: /Est\. Monthly Cost/i });
      fireEvent.click(header);
      expect(onSortChange).toHaveBeenCalledWith("cost_desc");

      rerender(
        <MemoryRouter>
          <WorkspaceTable
            {...defaultProps}
            workspaces={pricedWorkspaces}
            onSortChange={onSortChange}
            sortOption="cost_desc"
          />
        </MemoryRouter>
      );
      fireEvent.click(screen.getByRole("button", { name: /Est\. Monthly Cost/i }));
      expect(onSortChange).toHaveBeenCalledWith("cost_asc");
    });
  });
});
