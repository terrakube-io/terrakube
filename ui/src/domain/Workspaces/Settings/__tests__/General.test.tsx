import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import { WorkspaceGeneral } from "../General";
import axiosInstance from "../../../../config/axiosConfig";
import projectService from "@/modules/projects/projectService";

jest.mock("../../../../config/axiosConfig", () => ({
  __esModule: true,
  default: { get: jest.fn(), post: jest.fn(), patch: jest.fn(), delete: jest.fn() },
  getErrorMessage: (err: any) => err?.message || "Error",
}));
jest.mock("@/modules/projects/projectService", () => ({
  __esModule: true,
  default: { listProjects: jest.fn(() => Promise.resolve({ isError: false, data: [] })) },
}));
let mockOrgPermissions = { manageVcs: false, manageWorkspace: true };
jest.mock("@/modules/permissions/useOrgPermissions", () => ({
  useOrgPermissions: () => ({ permissions: mockOrgPermissions }),
}));

const REPO = "https://github.com/acme/infra.git";

const workspace = (source: string, relationships: Record<string, unknown> = {}) =>
  ({
    id: "ws-1",
    attributes: {
      name: "prod",
      source,
      branch: "main",
      iacType: "terraform",
      terraformVersion: "1.9.0",
      restrictApplyToConfiguredBranch: false,
      prPlanChangesOnly: true,
      requireApproveToApply: false,
    },
    relationships: {
      organization: { data: { id: "org-1" } },
      vcs: { data: { type: "vcs", id: "vcs-1" } },
      ...relationships,
    },
  }) as any;

const renderGeneral = (ws: any, onWorkspaceUpdate = jest.fn(), manageWorkspace = true) =>
  render(
    <MemoryRouter>
      <WorkspaceGeneral
        workspaceData={ws}
        orgTemplates={[]}
        manageWorkspace={manageWorkspace}
        onWorkspaceUpdate={onWorkspaceUpdate}
      />
    </MemoryRouter>
  );

const changeRepoAndSave = async (url: string) => {
  fireEvent.change(await screen.findByLabelText("Repository URL"), { target: { value: url } });
  fireEvent.click(screen.getByRole("button", { name: "Save settings" }));
};

const savedSource = () =>
  (axiosInstance.post as jest.Mock).mock.calls[0][1]["atomic:operations"][0].data.attributes.source;

beforeAll(() => {
  window._env_ = { ...window._env_, REACT_APP_TERRAKUBE_API_URL: "http://localhost/api" };
});

beforeEach(() => {
  jest.clearAllMocks();
  mockOrgPermissions = { manageVcs: false, manageWorkspace: true };
  (axiosInstance.get as jest.Mock).mockImplementation((url: string) =>
    Promise.resolve({ data: url.endsWith("index.json") ? { versions: { "1.9.0": {} } } : { data: [] } })
  );
  (axiosInstance.post as jest.Mock).mockResolvedValue({ status: 200 });
  (axiosInstance.patch as jest.Mock).mockResolvedValue({ status: 204 });
  (axiosInstance.delete as jest.Mock).mockResolvedValue({ status: 204 });
});

describe("WorkspaceGeneral inheritance labels", () => {
  it("updates the execution mode inheritance label when the selected project changes", async () => {
    (projectService.listProjects as jest.Mock).mockResolvedValueOnce({
      isError: false,
      data: [{ id: "proj-1", name: "Platform" }],
    });
    renderGeneral(workspace(REPO));

    expect(await screen.findByText("Organization default")).toBeInTheDocument();
    fireEvent.mouseDown(screen.getByLabelText("Project"));
    fireEvent.click(await screen.findByText("Platform"));
    expect(await screen.findByText("Project default")).toBeInTheDocument();

    fireEvent.mouseDown(screen.getByLabelText("Project"));
    fireEvent.click(await screen.findByText("(No project)"));
    expect(await screen.findByText("Organization default")).toBeInTheDocument();
  });
});

describe("WorkspaceGeneral execution settings", () => {
  it("hides the pool selector when the workspace inherits the project settings", async () => {
    const ws = workspace(REPO, { project: { data: { type: "project", id: "proj-1" } } });
    ws.attributes.inheritExecutionMode = true;
    ws.attributes.inheritAgent = true;
    renderGeneral(ws);

    expect(await screen.findByRole("radio", { name: /Project default/ })).toBeChecked();
    expect(screen.queryByRole("combobox", { name: "Agent pool" })).not.toBeInTheDocument();
    expect(screen.queryByText("This workspace has an existing custom agent pool override.")).not.toBeInTheDocument();
  });

  it("preserves an inherited pool when switching to local mode", async () => {
    const ws = workspace(REPO, { agent: { data: { type: "agent", id: "agent-previous" } } });
    ws.attributes.executionMode = "remote";
    ws.attributes.inheritExecutionMode = false;
    ws.attributes.inheritAgent = true;
    renderGeneral(ws);

    fireEvent.click(await screen.findByRole("radio", { name: /Local \(custom\)/ }));
    await waitFor(() => expect(screen.queryByRole("combobox", { name: "Agent pool" })).not.toBeInTheDocument());
    fireEvent.click(screen.getByRole("button", { name: "Save settings" }));

    await waitFor(() => expect(axiosInstance.post).toHaveBeenCalledTimes(1));
    const [url, body] = (axiosInstance.post as jest.Mock).mock.calls[0];
    expect(url).toBe("/operations");
    expect(body["atomic:operations"]).toHaveLength(1);
    const operation = body["atomic:operations"][0];
    expect(operation.href).toBe("/organization/org-1/workspace/ws-1");
    expect(operation.data.attributes).toEqual(
      expect.objectContaining({ executionMode: "local", inheritExecutionMode: false, inheritAgent: true })
    );
    expect(operation.data.relationships.agent.data).toEqual({ type: "agent", id: "agent-previous" });
  });

  it("clears a custom pool override when switching to the project default", async () => {
    const ws = workspace(REPO, {
      project: { data: { type: "project", id: "proj-1" } },
      agent: { data: { type: "agent", id: "agent-1" } },
    });
    ws.attributes.executionMode = "local";
    ws.attributes.inheritExecutionMode = false;
    ws.attributes.inheritAgent = false;
    renderGeneral(ws);

    expect(await screen.findByRole("radio", { name: /Local \(custom\)/ })).toBeChecked();
    expect(screen.queryByRole("combobox", { name: "Agent pool" })).not.toBeInTheDocument();
    fireEvent.click(await screen.findByRole("radio", { name: /Project default/ }));
    await waitFor(() => expect(screen.queryByRole("combobox", { name: "Agent pool" })).not.toBeInTheDocument());
    fireEvent.click(screen.getByRole("button", { name: "Save settings" }));

    await waitFor(() => expect(axiosInstance.post).toHaveBeenCalledTimes(1));
    const [url, body] = (axiosInstance.post as jest.Mock).mock.calls[0];
    expect(url).toBe("/operations");
    expect(body["atomic:operations"]).toHaveLength(1);
    const operation = body["atomic:operations"][0];
    expect(operation.data.attributes).toEqual(
      expect.objectContaining({ executionMode: "local", inheritExecutionMode: true, inheritAgent: true })
    );
    expect(operation.data.relationships.agent.data).toBeNull();
  });

  it("preserves the existing pool when project default is only an intermediate choice", async () => {
    const ws = workspace(REPO, {
      project: { data: { type: "project", id: "proj-1" } },
      agent: { data: { type: "agent", id: "agent-1" } },
    });
    ws.attributes.executionMode = "remote";
    ws.attributes.inheritAgent = false;
    renderGeneral(ws);

    fireEvent.click(await screen.findByRole("radio", { name: /Project default/ }));
    fireEvent.click(screen.getByRole("radio", { name: /Local \(custom\)/ }));
    expect(await screen.findByText("This workspace has an existing custom agent pool override.")).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "Save settings" }));

    await waitFor(() => expect(axiosInstance.post).toHaveBeenCalledTimes(1));
    const operation = (axiosInstance.post as jest.Mock).mock.calls[0][1]["atomic:operations"][0];
    expect(operation.data.attributes).toEqual(
      expect.objectContaining({ executionMode: "local", inheritExecutionMode: false, inheritAgent: false })
    );
    expect(operation.data.relationships.agent.data).toEqual({ type: "agent", id: "agent-1" });
  });

  it.each([null, { type: "agent", id: "agent-previous" }])(
    "restores inherited pool settings after a project default round trip (stored agent: %s)",
    async (agent) => {
      (axiosInstance.get as jest.Mock).mockImplementation((url: string) =>
        Promise.resolve({
          data: url.endsWith("index.json")
            ? { versions: { "1.9.0": {} } }
            : { data: url.endsWith("/agent") ? [{ id: "agent-parent", attributes: { name: "Parent pool" } }] : [] },
        })
      );
      const ws = workspace(REPO, {
        project: { data: { type: "project", id: "proj-1" } },
        agent: { data: agent },
      });
      ws.attributes.executionMode = "remote";
      ws.attributes.inheritExecutionMode = false;
      ws.attributes.inheritAgent = true;
      ws.attributes.effectiveAgentId = "agent-parent";
      renderGeneral(ws);

      expect(
        await screen.findByText("Currently inheriting Parent pool. Selecting a pool overrides inheritance.")
      ).toBeInTheDocument();
      fireEvent.click(screen.getByRole("radio", { name: /Project default/ }));
      fireEvent.click(screen.getByRole("radio", { name: /Agent \(custom\)/ }));
      expect(
        await screen.findByText("Currently inheriting Parent pool. Selecting a pool overrides inheritance.")
      ).toBeInTheDocument();
      fireEvent.click(screen.getByRole("button", { name: "Save settings" }));

      await waitFor(() => expect(axiosInstance.post).toHaveBeenCalledTimes(1));
      const operation = (axiosInstance.post as jest.Mock).mock.calls[0][1]["atomic:operations"][0];
      expect(operation.data.attributes).toEqual(
        expect.objectContaining({ executionMode: "remote", inheritExecutionMode: false, inheritAgent: true })
      );
      expect(operation.data.relationships.agent.data).toEqual(agent);
    }
  );

  it.each([null, { type: "agent", id: "agent-previous" }])(
    "preserves an inherited pool after a local round trip (stored agent: %s)",
    async (agent) => {
      const ws = workspace(REPO, {
        project: { data: { type: "project", id: "proj-1" } },
        agent: { data: agent },
      });
      ws.attributes.executionMode = "remote";
      ws.attributes.inheritExecutionMode = false;
      ws.attributes.inheritAgent = true;
      renderGeneral(ws);

      fireEvent.click(await screen.findByRole("radio", { name: /Local \(custom\)/ }));
      fireEvent.click(screen.getByRole("radio", { name: /Agent \(custom\)/ }));
      fireEvent.click(screen.getByRole("button", { name: "Save settings" }));

      await waitFor(() => expect(axiosInstance.post).toHaveBeenCalledTimes(1));
      const operation = (axiosInstance.post as jest.Mock).mock.calls[0][1]["atomic:operations"][0];
      expect(operation.data.attributes).toEqual(
        expect.objectContaining({ executionMode: "remote", inheritExecutionMode: false, inheritAgent: true })
      );
      expect(operation.data.relationships.agent.data).toEqual(agent);
    }
  );

  it("preserves an existing pool when switching from local to custom agent execution", async () => {
    const ws = workspace(REPO, { agent: { data: { type: "agent", id: "agent-1" } } });
    ws.attributes.executionMode = "local";
    ws.attributes.inheritAgent = false;
    renderGeneral(ws);

    fireEvent.click(await screen.findByRole("radio", { name: /Agent \(custom\)/ }));
    fireEvent.click(screen.getByRole("button", { name: "Save settings" }));

    await waitFor(() => expect(axiosInstance.post).toHaveBeenCalledTimes(1));
    const operation = (axiosInstance.post as jest.Mock).mock.calls[0][1]["atomic:operations"][0];
    expect(operation.data.attributes.inheritAgent).toBe(false);
    expect(operation.data.relationships.agent.data).toEqual({ type: "agent", id: "agent-1" });
  });

  it("preserves a newly selected pool when switching between execution modes", async () => {
    (axiosInstance.get as jest.Mock).mockImplementation((url: string) =>
      Promise.resolve({
        data: url.endsWith("index.json")
          ? { versions: { "1.9.0": {} } }
          : { data: url.endsWith("/agent") ? [{ id: "agent-1", attributes: { name: "Pool one" } }] : [] },
      })
    );
    const ws = workspace(REPO);
    ws.attributes.inheritExecutionMode = true;
    ws.attributes.inheritAgent = true;
    renderGeneral(ws);

    fireEvent.click(await screen.findByRole("radio", { name: /Agent \(custom\)/ }));
    fireEvent.mouseDown(await screen.findByRole("combobox", { name: "Agent pool" }));
    fireEvent.click(await screen.findByText("Pool one"));
    fireEvent.click(screen.getByRole("radio", { name: /Organization default/ }));
    fireEvent.click(screen.getByRole("radio", { name: /Local \(custom\)/ }));
    fireEvent.click(screen.getByRole("radio", { name: /Agent \(custom\)/ }));
    expect(await screen.findByRole("combobox", { name: "Agent pool" })).toBeVisible();
    fireEvent.click(screen.getByRole("button", { name: "Save settings" }));

    await waitFor(() => expect(axiosInstance.post).toHaveBeenCalledTimes(1));
    const operation = (axiosInstance.post as jest.Mock).mock.calls[0][1]["atomic:operations"][0];
    expect(operation.data.attributes.inheritAgent).toBe(false);
    expect(operation.data.relationships.agent.data).toEqual({ type: "agent", id: "agent-1" });
  });

  it("does not warn about a named pool override for the default executor", async () => {
    const ws = workspace(REPO);
    ws.attributes.executionMode = "local";
    ws.attributes.inheritAgent = false;
    renderGeneral(ws);

    expect(await screen.findByRole("radio", { name: /Local \(custom\)/ })).toBeChecked();
    expect(screen.queryByText("This workspace has an existing custom agent pool override.")).not.toBeInTheDocument();
  });

  it.each([
    ["Project default", { project: { data: { type: "project", id: "proj-1" } } }],
    ["Organization default", {}],
  ])("identifies an explicit default executor with %s", async (label, relationships) => {
    const ws = workspace(REPO, relationships);
    ws.attributes.executionMode = "remote";
    ws.attributes.inheritExecutionMode = true;
    ws.attributes.inheritAgent = false;
    renderGeneral(ws);

    expect(await screen.findByText("This workspace explicitly uses the default executor.")).toBeInTheDocument();
    expect(screen.queryByText("This workspace has an existing custom agent pool override.")).not.toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "Save settings" }));
    await waitFor(() => expect(axiosInstance.post).toHaveBeenCalledTimes(1));
    const operation = (axiosInstance.post as jest.Mock).mock.calls[0][1]["atomic:operations"][0];
    expect(operation.data.attributes.inheritAgent).toBe(false);
    expect(operation.data.relationships.agent.data).toBeNull();

    fireEvent.click(screen.getByRole("radio", { name: /Agent \(custom\)/ }));
    fireEvent.click(screen.getByRole("radio", { name: new RegExp(label) }));
    await waitFor(() =>
      expect(screen.queryByText("This workspace explicitly uses the default executor.")).not.toBeInTheDocument()
    );
    fireEvent.click(screen.getByRole("button", { name: "Save settings" }));
    await waitFor(() => expect(axiosInstance.post).toHaveBeenCalledTimes(2));
    const updated = (axiosInstance.post as jest.Mock).mock.calls[1][1]["atomic:operations"][0];
    expect(updated.data.attributes.inheritAgent).toBe(true);
    expect(updated.data.relationships.agent.data).toBeNull();
  });

  it("preserves and identifies an existing override when the inherited mode is already selected", async () => {
    const ws = workspace(REPO, { agent: { data: { type: "agent", id: "agent-1" } } });
    ws.attributes.executionMode = "remote";
    ws.attributes.inheritExecutionMode = true;
    ws.attributes.inheritAgent = false;
    renderGeneral(ws);

    expect(await screen.findByText("This workspace has an existing custom agent pool override.")).toBeInTheDocument();
    expect(screen.queryByRole("combobox", { name: "Agent pool" })).not.toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "Save settings" }));

    await waitFor(() => expect(axiosInstance.post).toHaveBeenCalledTimes(1));
    const operation = (axiosInstance.post as jest.Mock).mock.calls[0][1]["atomic:operations"][0];
    expect(operation.data.attributes.inheritAgent).toBe(false);
    expect(operation.data.relationships.agent.data).toEqual({ type: "agent", id: "agent-1" });

    fireEvent.click(screen.getByRole("radio", { name: /Agent \(custom\)/ }));
    expect(await screen.findByRole("combobox", { name: "Agent pool" })).toBeInTheDocument();
    fireEvent.click(screen.getByRole("radio", { name: /Organization default/ }));
    await waitFor(() => expect(screen.queryByRole("combobox", { name: "Agent pool" })).not.toBeInTheDocument());
  });

  it("selects the default executor when switching to custom agent execution", async () => {
    const ws = workspace(REPO, {
      project: { data: { type: "project", id: "proj-1" } },
      agent: { data: { type: "agent", id: "agent-previous" } },
    });
    ws.attributes.inheritExecutionMode = true;
    ws.attributes.inheritAgent = true;
    renderGeneral(ws);

    fireEvent.click(await screen.findByRole("radio", { name: /Agent \(custom\)/ }));
    await waitFor(() => expect(screen.getByText("Default executor")).toBeVisible());
    fireEvent.click(screen.getByRole("button", { name: "Save settings" }));
    await waitFor(() => expect(axiosInstance.post).toHaveBeenCalledTimes(1));
    const operation = (axiosInstance.post as jest.Mock).mock.calls[0][1]["atomic:operations"][0];
    expect(operation.data.attributes).toEqual(
      expect.objectContaining({ executionMode: "remote", inheritExecutionMode: false, inheritAgent: false })
    );
    expect(operation.data.relationships.agent.data).toBeNull();
  });

  it("preserves an existing inherited agent pool without displaying it as an option", async () => {
    const ws = workspace(REPO);
    ws.attributes.executionMode = "remote";
    ws.attributes.inheritExecutionMode = false;
    ws.attributes.inheritAgent = true;
    renderGeneral(ws);

    expect(await screen.findByText(/Currently inheriting default executor/)).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "Save settings" }));
    await waitFor(() => expect(axiosInstance.post).toHaveBeenCalledTimes(1));
    const operation = (axiosInstance.post as jest.Mock).mock.calls[0][1]["atomic:operations"][0];
    expect(operation.data.attributes.inheritAgent).toBe(true);
  });

  it("saves a selected agent pool instead of the default executor", async () => {
    (axiosInstance.get as jest.Mock).mockImplementation((url: string) =>
      Promise.resolve({
        data: url.endsWith("index.json")
          ? { versions: { "1.9.0": {} } }
          : { data: url.endsWith("/agent") ? [{ id: "agent-1", attributes: { name: "Pool one" } }] : [] },
      })
    );
    const ws = workspace(REPO);
    ws.attributes.inheritExecutionMode = true;
    ws.attributes.inheritAgent = true;
    renderGeneral(ws);

    fireEvent.click(await screen.findByRole("radio", { name: /Agent \(custom\)/ }));
    await waitFor(() => expect(screen.getByText("Default executor")).toBeVisible());
    fireEvent.mouseDown(screen.getByRole("combobox", { name: "Agent pool" }));
    fireEvent.click(await screen.findByText("Pool one"));
    fireEvent.click(screen.getByRole("button", { name: "Save settings" }));
    await waitFor(() => expect(axiosInstance.post).toHaveBeenCalledTimes(1));
    const operation = (axiosInstance.post as jest.Mock).mock.calls[0][1]["atomic:operations"][0];
    expect(operation.data.attributes.inheritAgent).toBe(false);
    expect(operation.data.relationships.agent.data).toEqual({ type: "agent", id: "agent-1" });
  });

  it("prevents editing execution settings without workspace management rights", async () => {
    renderGeneral(workspace(REPO), jest.fn(), false);

    expect(await screen.findByRole("radio", { name: /Local \(custom\)/ })).toBeDisabled();
    expect(screen.getByLabelText("Agent pool")).toBeDisabled();
    expect(screen.getByRole("button", { name: "Save settings" })).toBeDisabled();
    expect(axiosInstance.post).not.toHaveBeenCalled();
  });

  it("reports an active-run conflict without treating the update as successful", async () => {
    const onWorkspaceUpdate = jest.fn();
    const consoleError = jest.spyOn(console, "error").mockImplementation(() => {});
    (axiosInstance.post as jest.Mock).mockRejectedValue(
      Object.assign(new Error("Execution mode cannot change during active runs"), { response: { status: 409 } })
    );
    renderGeneral(workspace(REPO), onWorkspaceUpdate);

    try {
      expect(
        await screen.findByText(/execution mode or agent pool change is blocked while this workspace has active runs/i)
      ).toBeInTheDocument();
      fireEvent.click(await screen.findByRole("radio", { name: /Local \(custom\)/ }));
      fireEvent.click(screen.getByRole("button", { name: "Save settings" }));
      expect(await screen.findByText("Execution mode cannot change during active runs")).toBeInTheDocument();
      expect(onWorkspaceUpdate).not.toHaveBeenCalled();
    } finally {
      consoleError.mockRestore();
    }
  });
});

describe("WorkspaceGeneral repository URL", () => {
  it("saves a new repository URL without a confirmation when there is no webhook", async () => {
    renderGeneral(workspace(REPO));

    await changeRepoAndSave("git@gitlab.com:acme/infra.git");

    await waitFor(() => expect(axiosInstance.post).toHaveBeenCalled());
    expect(savedSource()).toBe("git@gitlab.com:acme/infra.git");
    expect(axiosInstance.delete).not.toHaveBeenCalled();
  });

  it("trims a new repository URL before saving", async () => {
    renderGeneral(workspace(REPO));

    await changeRepoAndSave("  https://gitlab.com/acme/infra.git  ");

    await waitFor(() => expect(axiosInstance.post).toHaveBeenCalled());
    expect(savedSource()).toBe("https://gitlab.com/acme/infra.git");
  });

  it("does not delete the webhook when only repository URL whitespace changes", async () => {
    renderGeneral(workspace(REPO, { webhook: { data: { type: "webhook", id: "hook-1" } } }));

    await changeRepoAndSave(`  ${REPO}  `);

    await waitFor(() => expect(axiosInstance.post).toHaveBeenCalled());
    expect(savedSource()).toBe(REPO);
    expect(axiosInstance.delete).not.toHaveBeenCalled();
    expect(screen.queryByText(/Saving deletes it/)).not.toBeInTheDocument();
  });

  it.each(["request rejection", "unsuccessful response"])(
    "refreshes the deleted webhook and explains an update failure: %s",
    async (failure) => {
      const onWorkspaceUpdate = jest.fn();
      const consoleError = jest.spyOn(console, "error").mockImplementation(() => {});
      if (failure === "request rejection") {
        (axiosInstance.post as jest.Mock).mockRejectedValue(new Error("Update unavailable"));
      } else {
        (axiosInstance.post as jest.Mock).mockResolvedValue({ status: 500 });
      }
      renderGeneral(workspace(REPO, { webhook: { data: { type: "webhook", id: "hook-1" } } }), onWorkspaceUpdate);

      try {
        await changeRepoAndSave("https://gitlab.com/acme/infra.git");
        fireEvent.click(await screen.findByRole("button", { name: "Delete webhook and save" }));

        expect(await screen.findByText(/Workspace update failed after the webhook was deleted/)).toBeInTheDocument();
        expect(onWorkspaceUpdate).toHaveBeenCalledTimes(1);
        expect(onWorkspaceUpdate.mock.invocationCallOrder[0]).toBeLessThan(
          (axiosInstance.post as jest.Mock).mock.invocationCallOrder[0]
        );
      } finally {
        consoleError.mockRestore();
      }
    }
  );

  it("deletes the webhook before pointing the workspace at another repository", async () => {
    renderGeneral(workspace(REPO, { webhook: { data: { type: "webhook", id: "hook-1" } } }));

    await changeRepoAndSave("https://gitlab.com/acme/infra.git");

    expect(await screen.findByText(/Saving deletes it/)).toBeInTheDocument();
    expect(axiosInstance.post).not.toHaveBeenCalled();

    fireEvent.click(screen.getByRole("button", { name: "Delete webhook and save" }));

    await waitFor(() => expect(axiosInstance.post).toHaveBeenCalled());
    expect(axiosInstance.delete).toHaveBeenCalledWith(
      "organization/org-1/workspace/ws-1/webhook/hook-1",
      expect.anything()
    );
    // The API removes the remote hook using the workspace's current repository, so the delete must land first.
    expect((axiosInstance.delete as jest.Mock).mock.invocationCallOrder[0]).toBeLessThan(
      (axiosInstance.post as jest.Mock).mock.invocationCallOrder[0]
    );
    expect(savedSource()).toBe("https://gitlab.com/acme/infra.git");
  });

  it("leaves the workspace unchanged when the webhook cannot be deleted", async () => {
    (axiosInstance.delete as jest.Mock).mockRejectedValue(new Error("424"));
    renderGeneral(workspace(REPO, { webhook: { data: { type: "webhook", id: "hook-1" } } }));

    await changeRepoAndSave("https://gitlab.com/acme/infra.git");
    fireEvent.click(await screen.findByRole("button", { name: "Delete webhook and save" }));

    await waitFor(() => expect(axiosInstance.delete).toHaveBeenCalled());
    expect(axiosInstance.post).not.toHaveBeenCalled();
    expect(axiosInstance.patch).not.toHaveBeenCalled();
  });

  it("retries the update when an earlier save already deleted the webhook", async () => {
    (axiosInstance.delete as jest.Mock).mockRejectedValue({ response: { status: 404 } });
    renderGeneral(workspace(REPO, { webhook: { data: { type: "webhook", id: "hook-1" } } }));

    await changeRepoAndSave("https://gitlab.com/acme/infra.git");
    fireEvent.click(await screen.findByRole("button", { name: "Delete webhook and save" }));

    await waitFor(() => expect(axiosInstance.post).toHaveBeenCalled());
    expect(savedSource()).toBe("https://gitlab.com/acme/infra.git");
  });

  it("also deletes the webhook when only the VCS provider changes", async () => {
    (axiosInstance.get as jest.Mock).mockImplementation((url: string) =>
      Promise.resolve({
        data: url.endsWith("index.json")
          ? { versions: { "1.9.0": {} } }
          : url.endsWith("/vcs")
            ? { data: [{ id: "vcs-2", attributes: { name: "GitLab", vcsType: "GITLAB" } }] }
            : { data: [] },
      })
    );
    renderGeneral(workspace(REPO, { webhook: { data: { type: "webhook", id: "hook-1" } } }));

    fireEvent.mouseDown(await screen.findByLabelText("VCS provider"));
    fireEvent.click(await screen.findByText("GitLab"));
    fireEvent.click(screen.getByRole("button", { name: "Save settings" }));
    fireEvent.click(await screen.findByRole("button", { name: "Delete webhook and save" }));

    await waitFor(() =>
      expect(axiosInstance.patch).toHaveBeenCalledWith(
        "/organization/org-1/workspace/ws-1/relationships/vcs",
        { data: { type: "vcs", id: "vcs-2" } },
        expect.anything()
      )
    );
    expect(axiosInstance.delete).toHaveBeenCalledWith(
      "organization/org-1/workspace/ws-1/webhook/hook-1",
      expect.anything()
    );
  });

  it("does not accept the CLI-driven marker as a repository", async () => {
    renderGeneral(workspace(REPO));

    await changeRepoAndSave("empty");

    expect(await screen.findByText("Enter a Git URL.")).toBeInTheDocument();
    expect(axiosInstance.post).not.toHaveBeenCalled();
  });

  it("hides the field for CLI-driven workspaces and does not send a source", async () => {
    renderGeneral(workspace("empty"));

    expect(await screen.findByLabelText("VCS provider")).toBeInTheDocument();
    expect(screen.queryByLabelText("Repository URL")).not.toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: "Save settings" }));
    await waitFor(() => expect(axiosInstance.post).toHaveBeenCalled());
    expect(savedSource()).toBeUndefined();
  });
});

describe("WorkspaceGeneral branch restriction", () => {
  const savedAttributes = () =>
    (axiosInstance.post as jest.Mock).mock.calls[0][1]["atomic:operations"][0].data.attributes;

  it("saves the setting with the workspace for an organization manager", async () => {
    renderGeneral(workspace(REPO));

    fireEvent.click(
      await screen.findByRole("checkbox", { name: /Only run apply and destroy from the default branch/ })
    );
    fireEvent.click(screen.getByRole("button", { name: "Save settings" }));

    await waitFor(() => expect(axiosInstance.post).toHaveBeenCalled());
    expect(savedAttributes().restrictApplyToConfiguredBranch).toBe(true);
  });

  it("shows the saved value", async () => {
    const restricted = workspace(REPO);
    restricted.attributes.restrictApplyToConfiguredBranch = true;
    renderGeneral(restricted);

    expect(
      await screen.findByRole("checkbox", { name: /Only run apply and destroy from the default branch/ })
    ).toBeChecked();
  });

  it("is read-only and not sent for a manager limited to the workspace", async () => {
    mockOrgPermissions = { manageVcs: false, manageWorkspace: false };
    renderGeneral(workspace(REPO));

    expect(
      await screen.findByRole("checkbox", { name: /Only run apply and destroy from the default branch/ })
    ).toBeDisabled();
    fireEvent.click(screen.getByRole("button", { name: "Save settings" }));

    await waitFor(() => expect(axiosInstance.post).toHaveBeenCalled());
    expect(savedAttributes()).not.toHaveProperty("restrictApplyToConfiguredBranch");
  });

  it("is disabled with an explanation on a CLI-driven workspace, which has no branch to restrict", async () => {
    renderGeneral(workspace("empty", { vcs: undefined }));

    expect(
      await screen.findByRole("checkbox", { name: /Only run apply and destroy from the default branch/ })
    ).toBeDisabled();
    expect(screen.getByText(/This workspace is CLI-driven/)).toBeInTheDocument();
  });

  it("hides the setting and does not send it to a Terrakube that does not report it", async () => {
    const older = workspace(REPO);
    delete older.attributes.restrictApplyToConfiguredBranch;
    renderGeneral(older);

    await screen.findByLabelText("Repository URL");
    expect(
      screen.queryByRole("checkbox", { name: /Only run apply and destroy from the default branch/ })
    ).not.toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "Save settings" }));

    await waitFor(() => expect(axiosInstance.post).toHaveBeenCalled());
    expect(savedAttributes()).not.toHaveProperty("restrictApplyToConfiguredBranch");
  });
});

describe("WorkspaceGeneral pull request plans", () => {
  const savedAttributes = () =>
    (axiosInstance.post as jest.Mock).mock.calls[0][1]["atomic:operations"][0].data.attributes;
  const name = /Show only resource changes/;

  it.each([true, false])("saves the opposite of the current filter setting (%s)", async (enabled) => {
    const data = workspace(REPO);
    data.attributes.prPlanChangesOnly = enabled;
    renderGeneral(data);
    const checkbox = await screen.findByRole("checkbox", { name });
    expect(checkbox).toHaveProperty("checked", enabled);
    fireEvent.click(checkbox);
    fireEvent.click(screen.getByRole("button", { name: "Save settings" }));
    await waitFor(() => expect(axiosInstance.post).toHaveBeenCalled());
    expect(savedAttributes().prPlanChangesOnly).toBe(!enabled);
  });

  it.each(["CLI-driven workspace", "legacy API"])("hides and omits the setting for a %s", async (scenario) => {
    const data = workspace(scenario === "CLI-driven workspace" ? "empty" : REPO);
    if (scenario === "legacy API") delete data.attributes.prPlanChangesOnly;
    renderGeneral(data);

    await screen.findByLabelText("VCS provider");
    expect(screen.queryByRole("checkbox", { name })).not.toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "Save settings" }));
    await waitFor(() => expect(axiosInstance.post).toHaveBeenCalled());
    expect(savedAttributes()).not.toHaveProperty("prPlanChangesOnly");
  });
});

describe("WorkspaceGeneral approve rule", () => {
  const savedAttributes = () =>
    (axiosInstance.post as jest.Mock).mock.calls[0][1]["atomic:operations"][0].data.attributes;
  const name = /Require the approve permission to start an apply with no approval step/;

  it("saves the setting with the workspace for an organization manager", async () => {
    renderGeneral(workspace(REPO));

    fireEvent.click(await screen.findByRole("checkbox", { name }));
    fireEvent.click(screen.getByRole("button", { name: "Save settings" }));

    await waitFor(() => expect(axiosInstance.post).toHaveBeenCalled());
    expect(savedAttributes().requireApproveToApply).toBe(true);
  });

  it("is read-only and not sent for a manager limited to the workspace", async () => {
    mockOrgPermissions = { manageVcs: false, manageWorkspace: false };
    renderGeneral(workspace(REPO));

    expect(await screen.findByRole("checkbox", { name })).toBeDisabled();
    fireEvent.click(screen.getByRole("button", { name: "Save settings" }));

    await waitFor(() => expect(axiosInstance.post).toHaveBeenCalled());
    expect(savedAttributes()).not.toHaveProperty("requireApproveToApply");
  });

  it("is hidden and not sent to a Terrakube that does not report it", async () => {
    const older = workspace(REPO);
    delete older.attributes.requireApproveToApply;
    renderGeneral(older);

    await screen.findByRole("button", { name: "Save settings" });
    expect(screen.queryByRole("checkbox", { name })).not.toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "Save settings" }));

    await waitFor(() => expect(axiosInstance.post).toHaveBeenCalled());
    expect(savedAttributes()).not.toHaveProperty("requireApproveToApply");
  });
});
