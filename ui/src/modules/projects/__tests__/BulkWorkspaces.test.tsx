import { Modal, message } from "antd";
import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { axiosAuxiliary } from "@/config/axiosConfig";
import { apiPost } from "@/modules/api/apiWrapper";
import workspaceService from "@/modules/workspaces/workspaceService";
import { WorkspaceListItem } from "@/modules/workspaces/types";
import projectService from "../projectService";
import BulkWorkspaceBar from "../BulkWorkspaceBar";
import {
  addTagToWorkspaces,
  approveRuns,
  findWaitingRuns,
  moveWorkspaces,
  planWorkspaces,
  removeWorkspacesFromProject,
  setWorkspacesLocked,
} from "../bulkWorkspaceActions";

jest.mock("@/config/axiosConfig", () => ({
  __esModule: true,
  default: { post: jest.fn(), patch: jest.fn() },
  axiosAuxiliary: { post: jest.fn(), patch: jest.fn() },
}));
jest.mock("@/modules/workspaces/workspaceService", () => ({
  __esModule: true,
  default: { assignWorkspaceToProject: jest.fn(), removeWorkspaceFromProject: jest.fn() },
}));
jest.mock("@/modules/api/apiWrapper", () => ({ apiPost: jest.fn() }));
jest.mock("../projectService", () => ({
  __esModule: true,
  default: { listProjectSummaries: jest.fn(), listOrganizationTemplates: jest.fn() },
}));
jest.mock("../MoveImpact", () => ({
  __esModule: true,
  default: ({ targetName }: { targetName: string }) => <div>impact for {targetName}</div>,
}));

const assign = workspaceService.assignWorkspaceToProject as jest.Mock;
const remove = workspaceService.removeWorkspaceFromProject as jest.Mock;
const post = axiosAuxiliary.post as jest.Mock;
const patch = axiosAuxiliary.patch as jest.Mock;
const graphql = apiPost as jest.Mock;

const item = (id: string, overrides: Partial<WorkspaceListItem> = {}): WorkspaceListItem => ({
  id,
  name: `ws-${id}`,
  iacType: "terraform",
  source: "empty",
  ...overrides,
});

// A toast left by the test before would put its own Undo button in the page.
const clearToasts = async () => {
  act(() => message.destroy());
  await waitFor(() => expect(screen.queryByRole("button", { name: "Undo" })).not.toBeInTheDocument());
};

describe("bulk workspace actions", () => {
  beforeEach(() => {
    jest.clearAllMocks();
    message.destroy();
  });

  it("reports each workspace separately so one failure does not hide the rest", async () => {
    assign.mockImplementation((_org: string, id: string) =>
      id === "w2" ? Promise.reject({ response: { status: 403 } }) : Promise.resolve()
    );

    const outcome = await moveWorkspaces("org", ["w1", "w2", "w3"], "p2");

    expect(outcome.succeeded).toEqual(["w1", "w3"]);
    expect(outcome.failed).toEqual([{ id: "w2", reason: expect.stringContaining("permission") }]);
    expect(assign).toHaveBeenCalledWith("org", "w1", "p2");
  });

  it("never has more than five changes in flight", async () => {
    let inFlight = 0;
    let peak = 0;
    assign.mockImplementation(async () => {
      inFlight += 1;
      peak = Math.max(peak, inFlight);
      await new Promise((resolve) => setTimeout(resolve, 1));
      inFlight -= 1;
    });

    const outcome = await moveWorkspaces(
      "org",
      Array.from({ length: 20 }, (_, i) => `w${i}`),
      "p2"
    );

    expect(outcome.succeeded).toHaveLength(20);
    expect(peak).toBeLessThanOrEqual(5);
  });

  it("removes workspaces from their project", async () => {
    remove.mockResolvedValue(undefined);

    const outcome = await removeWorkspacesFromProject("org", ["w1"]);

    expect(outcome.succeeded).toEqual(["w1"]);
    expect(remove).toHaveBeenCalledWith("org", "w1");
  });

  it("tags only the workspaces that do not have the tag yet", async () => {
    post.mockResolvedValue({});

    const outcome = await addTagToWorkspaces(
      "org",
      [item("w1", { tags: [{ tagId: "t1" }] }), item("w2"), item("w3", { tags: [{ tagId: "other" }] })],
      "t1",
      " prod "
    );

    expect(outcome.succeeded).toEqual(["w2", "w3"]);
    expect(post).toHaveBeenCalledTimes(2);
    expect(post).toHaveBeenCalledWith(
      "organization/org/workspace/w2/workspaceTag",
      { data: { type: "workspacetag", attributes: { tagId: "t1", value: "prod" } } },
      expect.anything()
    );
  });

  it("locks and unlocks through the workspace attribute", async () => {
    patch.mockResolvedValue({});

    await setWorkspacesLocked("org", ["w1"], true);

    expect(patch).toHaveBeenCalledWith(
      "organization/org/workspace/w1",
      { data: { type: "workspace", id: "w1", attributes: { locked: true } } },
      expect.anything()
    );
  });
});

describe("bulk plan and approve", () => {
  beforeEach(() => {
    jest.clearAllMocks();
    message.destroy();
  });

  it("starts one run per workspace from the template, and a failure on one does not stop the others", async () => {
    post.mockImplementation((_url: string, body: any) =>
      body.data.relationships.workspace.data.id === "w2"
        ? Promise.reject({ response: { status: 403 } })
        : Promise.resolve({})
    );

    const outcome = await planWorkspaces("org", ["w1", "w2", "w3"], "tpl-plan");

    expect(outcome.succeeded).toEqual(["w1", "w3"]);
    expect(outcome.failed[0].id).toBe("w2");
    expect(post).toHaveBeenCalledWith(
      "organization/org/job",
      {
        data: {
          type: "job",
          attributes: { templateReference: "tpl-plan", via: "UI" },
          relationships: { workspace: { data: { type: "workspace", id: "w1" } } },
        },
      },
      expect.anything()
    );
  });

  it("finds the runs that wait for approval on the selected workspaces, without paging arguments", async () => {
    graphql.mockResolvedValue({
      isError: false,
      data: {
        organization: {
          edges: [{ node: { job: { edges: [{ node: { id: 7, workspace: { edges: [{ node: { id: "w1" } }] } } }] } } }],
        },
      },
    });

    const runs = await findWaitingRuns("org", ["w1", "w2"]);

    expect(runs).toEqual([
      { jobId: "7", workspaceId: "w1", hardViolations: 0, softViolations: 0, add: null, change: null, destroy: null },
    ]);
    expect(graphql.mock.calls[0][1].query).toContain("policyEvaluation");
    expect(graphql.mock.calls[0][1].query).toContain("planDestroy");
    const request = graphql.mock.calls[0][1];
    expect(request.variables.filter).toBe(`status=='waitingApproval';workspace.id=in=("w1","w2")`);
    expect(request.query).not.toContain("first:");
  });

  it("does not ask the server when nothing is selected, and reports a failed lookup", async () => {
    expect(await findWaitingRuns("org", [])).toEqual([]);
    expect(graphql).not.toHaveBeenCalled();

    graphql.mockResolvedValue({ isError: true, error: { message: "down" } });
    await expect(findWaitingRuns("org", ["w1"])).rejects.toThrow("down");
  });

  it("approves each run by setting its status", async () => {
    patch.mockResolvedValue({});

    const outcome = await approveRuns("org", ["7", "8"]);

    expect(outcome.succeeded).toEqual(["7", "8"]);
    expect(patch).toHaveBeenCalledWith(
      "organization/org/job/7",
      { data: { type: "job", id: "7", attributes: { status: "approved" } } },
      expect.anything()
    );
  });
});

describe("BulkWorkspaceBar", () => {
  // A confirm dialog opened by one test must not still be on screen in the next.
  afterEach(() => Modal.destroyAll());

  const renderBar = (selected: WorkspaceListItem[], onDone = jest.fn(), canRemove = false) =>
    render(
      <BulkWorkspaceBar
        orgid="org"
        projectId="p1"
        selected={selected}
        total={18}
        tags={[{ id: "t1", name: "env" }]}
        canRemove={canRemove}
        onClear={jest.fn()}
        onDone={onDone}
      />
    );

  const openMore = async () => {
    fireEvent.click(screen.getByRole("button", { name: /More/ }));
    return screen.findByRole("menu");
  };

  beforeEach(() => {
    jest.clearAllMocks();
    (projectService.listProjectSummaries as jest.Mock).mockResolvedValue({
      isError: false,
      data: {
        items: [
          { id: "p1", name: "This project" },
          { id: "p2", name: "Other project" },
        ],
        totalRecords: 2,
      },
    });
  });

  it("shows no actions, only a placeholder that keeps the row height, until a workspace is selected", () => {
    const { container } = renderBar([]);

    expect(screen.queryByRole("button")).not.toBeInTheDocument();
    expect(container.querySelector(".project-bulk-bar-idle")).toBeInTheDocument();
  });

  it("keeps Plan, Approve and Move to project in view and puts the rest under More", async () => {
    renderBar([item("w1")]);

    expect(screen.getByRole("button", { name: "Plan" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Approve" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Move to project" })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Add tag" })).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /Lock/ })).not.toBeInTheDocument();

    const menu = await openMore();
    expect(within(menu).getByRole("menuitem", { name: "Add tag" })).toBeInTheDocument();
    expect(within(menu).getByRole("menuitem", { name: "Lock 1 workspace" })).toBeInTheDocument();
  });

  it("offers Remove from project only to someone who may take workspaces out of projects", async () => {
    const { unmount } = renderBar([item("w1")]);
    const withheld = within(await openMore()).getByRole("menuitem", { name: /Remove from project/ });
    expect(withheld).toHaveAttribute("aria-disabled", "true");
    expect(within(withheld).getByText("Needs Manage Workspaces in the organization")).toBeInTheDocument();
    unmount();

    renderBar([item("w1")], jest.fn(), true);
    expect(within(await openMore()).getByRole("menuitem", { name: "Remove from project" })).not.toHaveAttribute(
      "aria-disabled",
      "true"
    );
  });

  it("says how many are selected and that the selection covers this page only", () => {
    renderBar([item("w1"), item("w2")]);

    expect(screen.getByText("2 of 18 selected")).toBeInTheDocument();
    expect(screen.getByText("(this page only)")).toBeInTheDocument();
  });

  it("offers Lock and Unlock apart, each with the number of workspaces it applies to", async () => {
    const { unmount } = renderBar([item("w1", { locked: true })]);
    const only = within(await openMore());
    expect(only.getByRole("menuitem", { name: "Unlock 1 workspace" })).toBeInTheDocument();
    expect(only.queryByRole("menuitem", { name: /^Lock/ })).not.toBeInTheDocument();
    unmount();

    renderBar([item("w1", { locked: true }), item("w2"), item("w3")]);
    const mixed = within(await openMore());
    expect(mixed.getByRole("menuitem", { name: "Lock 2 workspaces" })).toBeInTheDocument();
    expect(mixed.getByRole("menuitem", { name: "Unlock 1 workspace" })).toBeInTheDocument();
  });

  it("asks before locking the selection, and locks only once that is confirmed", async () => {
    patch.mockResolvedValue({});
    const onDone = jest.fn();
    renderBar([item("w1"), item("w2")], onDone);

    fireEvent.click(within(await openMore()).getByRole("menuitem", { name: "Lock 2 workspaces" }));

    const dialog = await screen.findByRole("dialog", { name: "Lock 2 workspaces?" });
    expect(patch).not.toHaveBeenCalled();

    fireEvent.click(within(dialog).getByRole("button", { name: "Lock" }));

    await waitFor(() => expect(onDone).toHaveBeenCalled());
    expect(patch).toHaveBeenCalledTimes(2);
  });

  it("moves the selection to another project, shows the impact, and never offers the current project", async () => {
    assign.mockResolvedValue(undefined);
    const onDone = jest.fn();
    renderBar([item("w1"), item("w2")], onDone);

    fireEvent.click(screen.getByRole("button", { name: "Move to project" }));
    fireEvent.mouseDown(await screen.findByRole("combobox", { name: "Destination project" }));
    expect(await screen.findByText("Other project")).toBeInTheDocument();
    expect(screen.queryByText("This project")).not.toBeInTheDocument();
    fireEvent.click(screen.getByText("Other project"));
    expect(await screen.findByText("impact for Other project")).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "Move 2 workspaces" }));

    await waitFor(() => expect(onDone).toHaveBeenCalled());
    expect(assign).toHaveBeenCalledTimes(2);
    expect(assign).toHaveBeenCalledWith("org", "w1", "p2");
  });

  it("lists the workspaces being removed and offers Undo, which puts them back in this project", async () => {
    await clearToasts();
    remove.mockResolvedValue(undefined);
    assign.mockResolvedValue(undefined);
    renderBar([item("w1"), item("w2")], jest.fn(), true);

    fireEvent.click(within(await openMore()).getByRole("menuitem", { name: "Remove from project" }));
    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByText("ws-w1, ws-w2")).toBeInTheDocument();
    fireEvent.click(within(dialog).getByRole("button", { name: "Remove" }));

    fireEvent.click(await screen.findByRole("button", { name: "Undo" }));

    await waitFor(() => expect(assign).toHaveBeenCalledTimes(2));
    expect(assign).toHaveBeenCalledWith("org", expect.stringMatching(/^w[12]$/), "p1");
  });

  it("offers Undo after locking, and unlocks the same workspaces again", async () => {
    await clearToasts();
    patch.mockResolvedValue({});
    renderBar([item("w1"), item("w2")]);

    fireEvent.click(within(await openMore()).getByRole("menuitem", { name: "Lock 2 workspaces" }));
    const dialog = await screen.findByRole("dialog", { name: "Lock 2 workspaces?" });
    fireEvent.click(within(dialog).getByRole("button", { name: "Lock" }));

    fireEvent.click(await screen.findByRole("button", { name: "Undo" }));

    await waitFor(() => expect(patch).toHaveBeenCalledTimes(4));
    expect(patch).toHaveBeenLastCalledWith(
      expect.stringContaining("workspace/w"),
      expect.objectContaining({ data: expect.objectContaining({ attributes: { locked: false } }) }),
      expect.anything()
    );
  });

  it("starts a run on every selected workspace once a template is chosen", async () => {
    (projectService.listOrganizationTemplates as jest.Mock).mockResolvedValue([
      { id: "tpl-plan", name: "Plan only", planOnly: true },
      { id: "tpl-apply", name: "Plan and apply", planOnly: false },
    ]);
    post.mockResolvedValue({});
    const onDone = jest.fn();
    renderBar([item("w1"), item("w2")], onDone);

    fireEvent.click(screen.getByRole("button", { name: "Plan" }));
    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByRole("button", { name: "Plan 2 workspaces" })).toBeDisabled();
    expect(within(dialog).getByText(/One plan starts on each workspace/)).toBeInTheDocument();
    fireEvent.mouseDown(within(dialog).getByRole("combobox", { name: "Template" }));
    expect(await screen.findByTitle("Plan only")).toBeInTheDocument();
    // A template that applies is not offered for a bulk plan.
    expect(screen.queryByTitle("Plan and apply")).not.toBeInTheDocument();
    fireEvent.click(screen.getByTitle("Plan only"));
    fireEvent.click(within(dialog).getByRole("button", { name: "Plan 2 workspaces" }));

    await waitFor(() => expect(onDone).toHaveBeenCalled());
    expect(post).toHaveBeenCalledTimes(2);
  });

  it("names the workspaces that failed, keeps just them selected, and clears the selection when none failed", async () => {
    post.mockRejectedValueOnce(new Error("locked by someone"));
    post.mockResolvedValue({});
    (projectService.listOrganizationTemplates as jest.Mock).mockResolvedValue([
      { id: "tpl-plan", name: "Plan only", planOnly: true },
    ]);
    const onKeepSelected = jest.fn();
    const onClear = jest.fn();
    render(
      <BulkWorkspaceBar
        orgid="org"
        projectId="p1"
        selected={[item("w1"), item("w2")]}
        total={2}
        tags={[]}
        onClear={onClear}
        onKeepSelected={onKeepSelected}
        onDone={jest.fn()}
      />
    );

    fireEvent.click(screen.getByRole("button", { name: "Plan" }));
    const dialog = await screen.findByRole("dialog");
    fireEvent.mouseDown(within(dialog).getByRole("combobox", { name: "Template" }));
    fireEvent.click(await screen.findByTitle("Plan only"));
    fireEvent.click(within(dialog).getByRole("button", { name: "Plan 2 workspaces" }));

    await waitFor(() => expect(onKeepSelected).toHaveBeenCalledTimes(1));
    expect(onKeepSelected.mock.calls[0][0]).toHaveLength(1);
    expect(onClear).not.toHaveBeenCalled();
  });

  it("only offers Approve when a selected workspace is waiting for approval", () => {
    const { unmount } = renderBar([item("w1", { lastStatus: "completed" as never })]);
    expect(screen.getByRole("button", { name: "Approve" })).toBeDisabled();
    unmount();

    renderBar([item("w1", { lastStatus: "waitingApproval" as never })]);
    expect(screen.getByRole("button", { name: "Approve" })).toBeEnabled();
  });

  it("lists the runs that wait and approves them", async () => {
    graphql.mockResolvedValue({
      isError: false,
      data: {
        organization: {
          edges: [{ node: { job: { edges: [{ node: { id: 7, workspace: { edges: [{ node: { id: "w1" } }] } } }] } } }],
        },
      },
    });
    patch.mockResolvedValue({});
    const onDone = jest.fn();
    renderBar([item("w1", { lastStatus: "waitingApproval" as never })], onDone);

    fireEvent.click(screen.getByRole("button", { name: "Approve" }));
    expect(
      await screen.findByText(/1 run is waiting for approval on 1 of the selected workspaces/)
    ).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "Approve 1 run" }));

    await waitFor(() => expect(onDone).toHaveBeenCalled());
    expect(patch).toHaveBeenCalledWith("organization/org/job/7", expect.anything(), expect.anything());
  });

  it("leaves plan requests for individual commit review", async () => {
    const workspace = { edges: [{ node: { id: "w1" } }] };
    const job = {
      edges: [
        { node: { id: 7, workspace, planApprovalPending: false } },
        { node: { id: 8, workspace, planApprovalPending: true } },
      ],
    };
    graphql.mockResolvedValue({ isError: false, data: { organization: { edges: [{ node: { job } }] } } });
    patch.mockResolvedValue({});
    const onDone = jest.fn();
    renderBar([item("w1", { lastStatus: "waitingApproval" as never })], onDone);
    fireEvent.click(screen.getByRole("button", { name: "Approve" }));
    fireEvent.click(await screen.findByRole("button", { name: "Approve 1 run" }));
    await waitFor(() => expect(onDone).toHaveBeenCalled());
    expect(patch).toHaveBeenCalledTimes(1);
    expect(patch).toHaveBeenCalledWith("organization/org/job/7", expect.anything(), expect.anything());
  });

  it("holds back runs whose policy check found violations and approves only the others", async () => {
    const run = (id: number, workspace: string, hard: number, soft: number) => ({
      node: {
        id,
        workspace: { edges: [{ node: { id: workspace } }] },
        policyEvaluation: {
          edges: [{ node: { hardMandatoryViolations: hard, softMandatoryViolations: soft } }],
        },
      },
    });
    graphql.mockResolvedValue({
      isError: false,
      data: {
        organization: {
          edges: [{ node: { job: { edges: [run(7, "w1", 0, 0), run(8, "w2", 0, 2), run(9, "w3", 1, 0)] } } }],
        },
      },
    });
    patch.mockResolvedValue({});
    const onDone = jest.fn();
    renderBar(
      [
        item("w1", { lastStatus: "waitingApproval" as never }),
        item("w2", { lastStatus: "waitingApproval" as never }),
        item("w3", { lastStatus: "waitingApproval" as never }),
      ],
      onDone
    );

    fireEvent.click(screen.getByRole("button", { name: "Approve" }));
    expect(await screen.findByText(/2 runs are held back: the policy check found violations/)).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "Approve 1 run" }));

    await waitFor(() => expect(onDone).toHaveBeenCalled());
    expect(patch).toHaveBeenCalledTimes(1);
    expect(patch).toHaveBeenCalledWith("organization/org/job/7", expect.anything(), expect.anything());
  });

  it("shows what each run will do and warns when approving will destroy resources", async () => {
    const run = (id: number, workspace: string, plan: Record<string, number> | null) => ({
      node: {
        id,
        ...(plan ?? {}),
        workspace: { edges: [{ node: { id: workspace } }] },
      },
    });
    graphql.mockResolvedValue({
      isError: false,
      data: {
        organization: {
          edges: [
            {
              node: {
                job: {
                  edges: [
                    run(7, "w1", { planAdd: 3, planChange: 1, planDestroy: 0 }),
                    run(8, "w2", { planAdd: 0, planChange: 2, planDestroy: 4 }),
                    run(9, "w3", null),
                  ],
                },
              },
            },
          ],
        },
      },
    });
    renderBar([
      item("w1", { lastStatus: "waitingApproval" as never }),
      item("w2", { lastStatus: "waitingApproval" as never }),
      item("w3", { lastStatus: "waitingApproval" as never }),
    ]);

    fireEvent.click(screen.getByRole("button", { name: "Approve" }));

    const runs = await screen.findByRole("list", { name: "Runs to approve" });
    expect(within(runs).getByText("3 to add, 1 to change, 0 to destroy")).toBeInTheDocument();
    expect(within(runs).getByText("0 to add, 2 to change, 4 to destroy")).toBeInTheDocument();
    expect(within(runs).getByText("no plan summary")).toBeInTheDocument();
    expect(screen.getByText("Approving will destroy at least 4 resources")).toBeInTheDocument();
    expect(
      screen.getByText(/In all: 3 to add, 3 to change, 4 to destroy\. 1 run has no plan summary and is not counted\./)
    ).toBeInTheDocument();
  });

  it("makes approving runs that destroy resources a deliberate act: a danger button behind a checkbox", async () => {
    graphql.mockResolvedValue({
      isError: false,
      data: {
        organization: {
          edges: [
            {
              node: {
                job: {
                  edges: [
                    {
                      node: {
                        id: 8,
                        planAdd: 0,
                        planChange: 2,
                        planDestroy: 4,
                        workspace: { edges: [{ node: { id: "w1" } }] },
                      },
                    },
                  ],
                },
              },
            },
          ],
        },
      },
    });
    patch.mockResolvedValue({});
    const onDone = jest.fn();
    renderBar([item("w1", { lastStatus: "waitingApproval" as never })], onDone);

    fireEvent.click(screen.getByRole("button", { name: "Approve" }));
    const ok = await screen.findByRole("button", { name: "Approve 1 run" });
    expect(ok).toBeDisabled();
    expect(ok).toHaveClass("ant-btn-dangerous");

    fireEvent.click(screen.getByRole("checkbox", { name: "I understand 4 resources will be destroyed" }));
    expect(ok).toBeEnabled();
    fireEvent.click(ok);

    await waitFor(() => expect(onDone).toHaveBeenCalled());
    expect(patch).toHaveBeenCalledTimes(1);
  });

  it("lists the first few names of a large selection and counts the rest", async () => {
    const many = Array.from({ length: 9 }, (_, index) => item(`w${index}`, { name: `ws-${index}` }));
    renderBar(many);

    fireEvent.click(screen.getByRole("button", { name: "Plan" }));

    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByText("ws-0, ws-1, ws-2, ws-3, ws-4 and 4 more")).toBeInTheDocument();
    expect(within(dialog).queryByText(/ws-8/)).not.toBeInTheDocument();
  });

  it("offers Undo after a move, and puts the workspaces back in this project", async () => {
    await clearToasts();
    assign.mockResolvedValue(undefined);
    const onDone = jest.fn();
    renderBar([item("w1"), item("w2")], onDone);

    fireEvent.click(screen.getByRole("button", { name: "Move to project" }));
    const dialog = await screen.findByRole("dialog");
    fireEvent.mouseDown(within(dialog).getByRole("combobox"));
    fireEvent.click(await screen.findByTitle("Other project"));
    fireEvent.click(within(dialog).getByRole("button", { name: "Move 2 workspaces" }));

    fireEvent.click(await screen.findByRole("button", { name: "Undo" }));

    await waitFor(() => expect(assign).toHaveBeenCalledTimes(4));
    expect(assign).toHaveBeenLastCalledWith("org", expect.stringMatching(/^w[12]$/), "p1");
  });

  it("says approving will not destroy anything when no run destroys", async () => {
    graphql.mockResolvedValue({
      isError: false,
      data: {
        organization: {
          edges: [
            {
              node: {
                job: {
                  edges: [
                    {
                      node: {
                        id: 7,
                        planAdd: 1,
                        planChange: 0,
                        planDestroy: 0,
                        workspace: { edges: [{ node: { id: "w1" } }] },
                      },
                    },
                  ],
                },
              },
            },
          ],
        },
      },
    });
    renderBar([item("w1", { lastStatus: "waitingApproval" as never })]);

    fireEvent.click(screen.getByRole("button", { name: "Approve" }));

    expect(await screen.findByText("Approving will not destroy anything")).toBeInTheDocument();
  });

  it("does not say nothing will be destroyed when a run has no plan summary", async () => {
    graphql.mockResolvedValue({
      isError: false,
      data: {
        organization: {
          edges: [
            {
              node: {
                job: {
                  edges: [
                    {
                      node: {
                        id: 7,
                        planAdd: null,
                        planChange: null,
                        planDestroy: null,
                        workspace: { edges: [{ node: { id: "w1" } }] },
                      },
                    },
                  ],
                },
              },
            },
          ],
        },
      },
    });
    renderBar([item("w1", { lastStatus: "waitingApproval" as never })]);

    fireEvent.click(screen.getByRole("button", { name: "Approve" }));

    expect(await screen.findByText("What approving destroys is not known for every run")).toBeInTheDocument();
    expect(screen.queryByText("Approving will not destroy anything")).not.toBeInTheDocument();
  });

  it("says when nothing is waiting, and offers nothing to approve", async () => {
    graphql.mockResolvedValue({
      isError: false,
      data: { organization: { edges: [{ node: { job: { edges: [] } } }] } },
    });
    renderBar([item("w1", { lastStatus: "waitingApproval" as never })]);

    fireEvent.click(screen.getByRole("button", { name: "Approve" }));

    expect(
      await screen.findByText("None of the selected workspaces has a run waiting for approval.")
    ).toBeInTheDocument();
    expect(within(screen.getByRole("dialog")).getByRole("button", { name: "Approve" })).toBeDisabled();
  });

  it("adds a tag to the selection", async () => {
    post.mockResolvedValue({});
    const onDone = jest.fn();
    renderBar([item("w1")], onDone);

    fireEvent.click(within(await openMore()).getByRole("menuitem", { name: "Add tag" }));
    const dialog = await screen.findByRole("dialog");
    fireEvent.mouseDown(within(dialog).getByRole("combobox", { name: "Tag to add" }));
    fireEvent.click(await screen.findByTitle("env"));
    fireEvent.click(within(dialog).getByRole("button", { name: "Add tag" }));

    await waitFor(() => expect(onDone).toHaveBeenCalled());
    expect(post).toHaveBeenCalledWith(
      "organization/org/workspace/w1/workspaceTag",
      { data: { type: "workspacetag", attributes: { tagId: "t1", value: null } } },
      expect.anything()
    );
  });
  it("offers to select every match once the whole page is ticked, and says what the selection covers", () => {
    const onSelectAll = jest.fn();
    render(
      <BulkWorkspaceBar
        orgid="org"
        projectId="p1"
        selected={[item("w1"), item("w2")]}
        total={18}
        tags={[]}
        onSelectAll={onSelectAll}
        onClear={jest.fn()}
        onDone={jest.fn()}
      />
    );

    fireEvent.click(screen.getByRole("button", { name: "Select all 18 matching" }));

    expect(onSelectAll).toHaveBeenCalledTimes(1);
    expect(screen.getByText("(this page only)")).toBeInTheDocument();
  });

  it("says the selection reaches every page when all matches are selected, and has no select-all button", () => {
    render(
      <BulkWorkspaceBar
        orgid="org"
        projectId="p1"
        selected={[item("w1"), item("w2")]}
        total={2}
        tags={[]}
        scope="all"
        onClear={jest.fn()}
        onDone={jest.fn()}
      />
    );

    expect(screen.getByText("(across all pages)")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /Select all/ })).not.toBeInTheDocument();
  });

  it("explains why select-all is off when more workspaces match than a bulk action reaches", () => {
    render(
      <BulkWorkspaceBar
        orgid="org"
        projectId="p1"
        selected={[item("w1")]}
        total={900}
        tags={[]}
        onSelectAll={jest.fn()}
        selectAllDisabledReason="Narrow the filters first."
        onClear={jest.fn()}
        onDone={jest.fn()}
      />
    );

    expect(screen.getByRole("button", { name: "Select all 900 matching" })).toBeDisabled();
    expect(screen.getByRole("group", { name: /Narrow the filters first\./ })).toBeInTheDocument();
  });
});
