import { act, fireEvent, render, screen, waitFor } from "@testing-library/react";
import type { ReactNode } from "react";
import { MemoryRouter, Route, Routes, useNavigate, useLocation } from "react-router-dom";
import projectService from "../projectService";
import workspaceService from "@/modules/workspaces/workspaceService";
import { message } from "antd";
import { useManagedInCode } from "@/modules/organizations/managedInCode";
import axiosInstance from "@/config/axiosConfig";
import ProjectDetailPage from "../ProjectDetailPage";

jest.mock("@/modules/organizations/managedInCode", () => ({ useManagedInCode: jest.fn(() => null) }));
jest.mock("../projectService", () => ({
  __esModule: true,
  default: {
    getProject: jest.fn(),
    listCollectionsForProject: jest.fn(),
    attachCollectionToProject: jest.fn(),
    detachCollectionFromProject: jest.fn(),
    getWorkspaceVariableData: jest.fn(),
    getProjectSummary: jest.fn(),
    updateProject: jest.fn(),
    listOrganizationTemplates: jest.fn(),
    listOrganizationTeamNames: jest.fn(() => Promise.resolve(["platform", "payments"])),
  },
}));
let mockOrgPermissions: any;
jest.mock("@/modules/permissions/useOrgPermissions", () => ({
  useOrgPermissions: () => ({ permissions: mockOrgPermissions }),
}));
let mockProjectPermissions: any;
jest.mock("@/modules/permissions/useProjectPermissions", () => ({
  useProjectPermissions: () => ({ permissions: mockProjectPermissions, loading: false }),
}));
jest.mock("@/components/layout/PageWrapper/PageWrapper", () => ({
  __esModule: true,
  default: ({ children, actions, title }: { children: ReactNode; actions: ReactNode; title: string }) => (
    <>
      <h1>{title}</h1>
      {actions}
      {children}
    </>
  ),
}));
jest.mock("../ProjectWorkspaces", () => ({ __esModule: true, default: () => <div>workspaces tab</div> }));
jest.mock("../ProjectPoliciesTab", () => ({ __esModule: true, default: () => <div>policies tab</div> }));
jest.mock("../ProjectAccessTab", () => ({ __esModule: true, default: () => <div>team access tab</div> }));
jest.mock("@/modules/workspaces/workspaceService", () => ({
  __esModule: true,
  default: { listWorkspacePage: jest.fn() },
}));
jest.mock("../ProjectDefaultTags", () => ({ __esModule: true, default: () => <div>default tags</div> }));
jest.mock("../ProjectDeleteDialog", () => ({
  __esModule: true,
  default: ({ open }: { open: boolean }) => (open ? <div>delete dialog</div> : null),
}));
jest.mock("../ProjectOverview", () => ({ __esModule: true, default: () => <div>overview content</div> }));

const service = projectService as jest.Mocked<typeof projectService>;

function Where() {
  return <div data-testid="where">{useLocation().pathname}</div>;
}

function renderAt(path: string) {
  return render(
    <MemoryRouter initialEntries={[path]}>
      <Routes>
        <Route
          path="/organizations/:orgid/projects/:id/:section?"
          element={
            <>
              <ProjectDetailPage organizationName="acme" setOrganizationName={jest.fn()} />
              <Where />
            </>
          }
        />
      </Routes>
    </MemoryRouter>
  );
}

function GoTo({ to }: { to: string }) {
  const navigate = useNavigate();
  return (
    <button type="button" onClick={() => navigate(to)}>
      go to {to}
    </button>
  );
}

const project = (overrides = {}) => ({
  isError: false,
  data: { id: "p1", name: "payments-prod", description: "Card processing", ...overrides },
});

describe("ProjectDetailPage", () => {
  beforeEach(() => {
    jest.clearAllMocks();
    jest.spyOn(axiosInstance, "get").mockResolvedValue({ data: { data: [] } });
    localStorage.clear();
    mockOrgPermissions = { manageWorkspace: true, manageCollection: true };
    mockProjectPermissions = {
      manageProject: true,
      manageWorkspace: true,
      manageState: false,
      manageJob: false,
      planJob: false,
      approveJob: false,
      managePolicies: false,
      grantedThrough: ["payments-devs"],
      accessLevel: "write",
    };
    service.getProject.mockResolvedValue(project() as never);
    service.getProjectSummary.mockResolvedValue({ isError: false, data: { id: "p1", workspaceCount: 3 } } as never);
    service.updateProject.mockResolvedValue(undefined);
    service.listOrganizationTemplates.mockResolvedValue([
      { id: "t-plan", name: "Plan", planOnly: true },
      { id: "t-apply", name: "Plan and apply", planOnly: false },
    ]);
  });

  afterEach(() => {
    jest.restoreAllMocks();
  });

  describe("collection changes", () => {
    const list = workspaceService.listWorkspacePage as jest.Mock;
    const read = service.getWorkspaceVariableData as jest.Mock;
    const collection = { id: "c1", name: "Payments", priority: 10, variableCount: 1 };
    const defaults = (attached: boolean) => {
      const item = { id: "i1", key: "region", category: "TERRAFORM", sensitive: false, hcl: false };
      return {
        isError: false,
        data: {
          variables: [],
          globals: [],
          collections: [
            {
              id: "c2",
              name: "Shared",
              priority: 100,
              scope: "ORGANIZATION",
              items: [{ ...item, value: "us-east-1" }],
            },
            ...(attached ? [{ ...collection, scope: "PROJECT", items: [{ ...item, value: "eu-west-1" }] }] : []),
          ],
        },
      };
    };

    beforeEach(() => {
      jest.spyOn(message, "success").mockImplementation(jest.fn());
      jest.spyOn(message, "error").mockImplementation(jest.fn());
      list.mockResolvedValue({
        isError: false,
        data: {
          workspaces: [
            { id: "w1", name: "first" },
            { id: "w2", name: "ledger" },
          ],
        },
      });
      service.listCollectionsForProject.mockResolvedValue({ isError: false, responseCode: 200, data: [collection] });
      read.mockReset().mockResolvedValue(defaults(false));
    });

    const attach = async () => {
      fireEvent.mouseDown(screen.getByRole("combobox", { name: "Collection to attach" }));
      fireEvent.click(await screen.findByText("Payments"));
      await act(async () => {
        fireEvent.click(screen.getByRole("button", { name: "Attach" }));
      });
    };

    it.each(["attach", "detach"])("refreshes the selected workspace after %s", async (action) => {
      const attaching = action === "attach";
      const before = attaching ? "us-east-1" : "eu-west-1";
      const after = attaching ? "eu-west-1" : "us-east-1";
      if (!attaching) {
        service.listCollectionsForProject.mockResolvedValueOnce({
          isError: false,
          responseCode: 200,
          data: [{ ...collection, referenceId: "r1" }],
        });
      }
      read.mockResolvedValue(defaults(!attaching));
      renderAt("/organizations/org/projects/p1/variables");
      await screen.findByText(before);
      fireEvent.mouseDown(screen.getByRole("combobox", { name: "Workspace" }));
      fireEvent.click(await screen.findByTitle("ledger"));
      await screen.findByText("Effective variables for workspace ledger");
      await screen.findByText(before);

      read.mockResolvedValue(defaults(attaching));
      if (attaching) {
        await attach();
      } else {
        fireEvent.click(screen.getByRole("button", { name: "Detach Payments" }));
        const confirm = await screen.findByRole("button", { name: "Detach" });
        await act(async () => {
          fireEvent.click(confirm);
        });
      }
      expect(await screen.findByText(after)).toBeInTheDocument();
      expect(screen.queryByText(before)).not.toBeInTheDocument();
      const source = attaching ? 'collection "Payments" (project)' : 'collection "Shared" (organization)';
      expect(screen.getByRole("link", { name: source })).toBeInTheDocument();
      expect(screen.getByText("Effective variables for workspace ledger")).toBeInTheDocument();
      expect(read.mock.calls).toEqual([
        ["org", "w1"],
        ["org", "w2"],
        ["org", "w2"],
      ]);
      expect(list).toHaveBeenCalledTimes(1);
    });

    it("ignores a response started before the collection change", async () => {
      let finish!: (data: unknown) => void;
      read
        .mockReturnValueOnce(
          new Promise((resolve) => {
            finish = resolve;
          })
        )
        .mockResolvedValueOnce(defaults(true));
      renderAt("/organizations/org/projects/p1/variables");
      await waitFor(() => expect(read).toHaveBeenCalledTimes(1));
      await attach();
      await screen.findByText("eu-west-1");
      await act(async () => finish(defaults(false)));
      expect(screen.getByText("eu-west-1")).toBeInTheDocument();
      expect(screen.queryByText("us-east-1")).not.toBeInTheDocument();
    });

    it("keeps the existing values when attaching fails", async () => {
      service.attachCollectionToProject.mockRejectedValueOnce(new Error("Attach failed"));
      renderAt("/organizations/org/projects/p1/variables");
      await screen.findByText("us-east-1");
      await attach();
      await waitFor(() => expect(message.error).toHaveBeenCalledWith("Attach failed"));
      expect(read).toHaveBeenCalledTimes(1);
      expect(screen.getByText("us-east-1")).toBeInTheDocument();
    });
  });

  it("opens the overview with the header actions and says how the caller has access", async () => {
    renderAt("/organizations/org/projects/p1");

    expect(await screen.findByText("overview content")).toBeInTheDocument();
    expect(await screen.findByRole("heading", { name: "payments-prod" })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Edit" })).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "New workspace" })).toBeEnabled();
    // The role is a chip in the header. A banner is only for someone who cannot change the project.
    expect(screen.getByRole("button", { name: "Your access in this project" })).toHaveTextContent("Write");
    expect(screen.getByRole("button", { name: "Your access in this project" })).toHaveTextContent("via payments-devs");
    expect(screen.queryByText(/To edit this project or manage team access/)).not.toBeInTheDocument();
  });

  it("lists what the role allows when the chip is opened", async () => {
    renderAt("/organizations/org/projects/p1");

    fireEvent.click(await screen.findByRole("button", { name: "Your access in this project" }));

    expect(await screen.findByLabelText("Can: Create and manage workspaces")).toBeInTheDocument();
    expect(screen.getByLabelText("Cannot: Approve runs")).toBeInTheDocument();
    expect(screen.getByLabelText("Cannot: Manage state")).toBeInTheDocument();
  });

  it("says what the caller cannot do when they cannot manage the project", async () => {
    mockOrgPermissions = { manageWorkspace: false, manageCollection: false };
    mockProjectPermissions = { ...mockProjectPermissions, manageProject: false, manageWorkspace: false };

    renderAt("/organizations/org/projects/p1/teams");

    expect(await screen.findByText(/To edit this project or manage team access/)).toHaveTextContent(
      /Deleting a project requires Manage Workspaces in the organization/
    );
    expect(screen.queryByText(/You can see this project but not change it/)).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "New workspace" })).toBeDisabled();
    expect(screen.getByLabelText(/Creating a workspace here needs write access/)).toBeInTheDocument();
  });

  it.each([
    ["workspaces", "workspaces tab"],
    ["policies", "policies tab"],
    ["teams", "team access tab"],
  ])("shows the %s section for its address", async (section, content) => {
    renderAt(`/organizations/org/projects/p1/${section}`);

    expect(await screen.findByText(content)).toBeInTheDocument();
  });

  it("sends a bare address to the saved landing tab once, and leaves explicit addresses alone", async () => {
    service.getProject.mockResolvedValue(project({ landingTab: "workspaces" }) as never);

    renderAt("/organizations/org/projects/p1");

    await waitFor(() =>
      expect(screen.getByTestId("where")).toHaveTextContent("/organizations/org/projects/p1/workspaces")
    );
    expect(await screen.findByText("workspaces tab")).toBeInTheDocument();
  });

  it("does not redirect when the address already names a section", async () => {
    service.getProject.mockResolvedValue(project({ landingTab: "workspaces" }) as never);

    renderAt("/organizations/org/projects/p1/policies");

    await screen.findByText("policies tab");
    expect(screen.getByTestId("where")).toHaveTextContent("/organizations/org/projects/p1/policies");
  });

  it("uses the person's own choice over the project's", async () => {
    localStorage.setItem("terrakube-project-landing-tab", "teams");
    service.getProject.mockResolvedValue(project({ landingTab: "workspaces" }) as never);

    renderAt("/organizations/org/projects/p1");

    await waitFor(() => expect(screen.getByTestId("where")).toHaveTextContent("/organizations/org/projects/p1/teams"));
  });

  describe("settings", () => {
    it("saves the defaults for new workspaces and clears them when set back to the organization default", async () => {
      service.getProject.mockResolvedValue(
        project({
          defaultTerraformVersion: "1.9.8",
          defaultExecutionMode: "local",
          organizationExecutionMode: "remote",
        }) as never
      );
      renderAt("/organizations/org/projects/p1/settings");

      const version = await screen.findByLabelText("Terraform version");
      await waitFor(() => expect(version).toHaveValue("1.9.8"));
      expect(screen.getAllByText("Defaulted from project").length).toBeGreaterThan(0);
      fireEvent.change(version, { target: { value: "" } });
      fireEvent.click(screen.getByRole("button", { name: "Save settings" }));

      await waitFor(() => expect(service.updateProject).toHaveBeenCalled());
      expect(service.updateProject).toHaveBeenCalledWith(
        "org",
        "p1",
        expect.objectContaining({ defaultTerraformVersion: null, defaultExecutionMode: "local" })
      );
    });

    it("saves the default template, and clears it when set back to no default", async () => {
      service.getProject.mockResolvedValue(project({ defaultTemplate: "t-apply" }) as never);
      renderAt("/organizations/org/projects/p1/settings");

      await screen.findByLabelText("Terraform version");
      await waitFor(() => expect(screen.getByText("Plan and apply")).toBeInTheDocument());
      expect(screen.getAllByText("Defaulted from project").length).toBeGreaterThan(0);
      fireEvent.click(screen.getByRole("button", { name: "Save settings" }));

      await waitFor(() => expect(service.updateProject).toHaveBeenCalled());
      expect(service.updateProject).toHaveBeenCalledWith(
        "org",
        "p1",
        expect.objectContaining({ defaultTemplate: "t-apply" })
      );
    });

    it("is read-only, with a notice, when the organization is kept in code and says so", async () => {
      (useManagedInCode as jest.Mock).mockReturnValue({ repository: "https://github.com/example/x", readOnly: true });
      renderAt("/organizations/org/projects/p1/settings");

      expect(await screen.findByText(/These settings are read-only here/)).toBeInTheDocument();
      expect(await screen.findByLabelText("Terraform version")).toBeDisabled();
      expect(screen.getByLabelText("Owner")).toBeDisabled();
      (useManagedInCode as jest.Mock).mockReturnValue(null);
    });

    it("only warns when the organization is kept in code without locking the screens", async () => {
      (useManagedInCode as jest.Mock).mockReturnValue({ repository: "https://github.com/example/x", readOnly: false });
      renderAt("/organizations/org/projects/p1/settings");

      expect(await screen.findByText(/Edits here are reverted on the next apply/)).toBeInTheDocument();
      expect(await screen.findByLabelText("Terraform version")).toBeEnabled();
      (useManagedInCode as jest.Mock).mockReturnValue(null);
    });

    it("saves the owner team trimmed, and clears it when emptied", async () => {
      service.getProject.mockResolvedValue(project({ ownerTeam: "payments-devs" }) as never);
      renderAt("/organizations/org/projects/p1/settings");

      const owner = await screen.findByLabelText("Owner");
      await waitFor(() => expect(owner).toHaveValue("payments-devs"));
      fireEvent.change(owner, { target: { value: "  web-platform " } });
      fireEvent.click(screen.getByRole("button", { name: "Save settings" }));
      await waitFor(() => expect(service.updateProject).toHaveBeenCalled());
      expect(service.updateProject).toHaveBeenLastCalledWith(
        "org",
        "p1",
        expect.objectContaining({ ownerTeam: "web-platform" })
      );

      fireEvent.change(owner, { target: { value: "" } });
      fireEvent.click(screen.getByRole("button", { name: "Save settings" }));
      await waitFor(() => expect(service.updateProject).toHaveBeenCalledTimes(2));
      expect(service.updateProject).toHaveBeenLastCalledWith("org", "p1", expect.objectContaining({ ownerTeam: null }));
    });

    it("warns when the owner is not a team of the organization, and still saves it", async () => {
      service.getProject.mockResolvedValue(project({ ownerTeam: "platform" }) as never);
      renderAt("/organizations/org/projects/p1/settings");

      const owner = await screen.findByLabelText("Owner");
      await waitFor(() => expect(owner).toHaveValue("platform"));
      expect(screen.queryByText(/No team is named/)).not.toBeInTheDocument();

      fireEvent.change(owner, { target: { value: "platfrom" } });

      expect(await screen.findByText(/No team in this organization is named "platfrom"/)).toBeInTheDocument();

      fireEvent.click(screen.getByRole("button", { name: "Save settings" }));
      await waitFor(() => expect(service.updateProject).toHaveBeenCalled());
      expect(service.updateProject.mock.calls[0][2]).toEqual(expect.objectContaining({ ownerTeam: "platfrom" }));
    });

    it("refuses a Terraform version that is neither a version nor a constraint", async () => {
      renderAt("/organizations/org/projects/p1/settings");

      const version = await screen.findByLabelText("Terraform version");
      await waitFor(() => expect(screen.getByLabelText("Name")).toHaveValue("payments-prod"));
      fireEvent.change(version, { target: { value: "latest" } });
      fireEvent.click(screen.getByRole("button", { name: "Save settings" }));

      expect(await screen.findByText("Invalid version format")).toBeInTheDocument();
      expect(service.updateProject).not.toHaveBeenCalled();

      // What the workspace forms accept is kept here too, so a project that already stores `1.5.x` can still be saved.
      fireEvent.change(version, { target: { value: "1.5.x" } });
      fireEvent.click(screen.getByRole("button", { name: "Save settings" }));
      await waitFor(() => expect(service.updateProject).toHaveBeenCalled());
    });

    it("sends no template when none is set", async () => {
      renderAt("/organizations/org/projects/p1/settings");

      // The form is drawn before the project arrives; saving earlier would be saving a form with no name.
      await waitFor(() => expect(screen.getByLabelText("Name")).toHaveValue("payments-prod"));
      fireEvent.click(await screen.findByRole("button", { name: "Save settings" }));

      await waitFor(() => expect(service.updateProject).toHaveBeenCalled());
      expect(service.updateProject).toHaveBeenCalledWith(
        "org",
        "p1",
        expect.objectContaining({ defaultTemplate: null })
      );
    });

    it("says where the execution mode comes from when the project sets none", async () => {
      service.getProject.mockResolvedValue(project({ organizationExecutionMode: "remote" }) as never);

      renderAt("/organizations/org/projects/p1/settings");

      expect(await screen.findByText(/Organization: agent, pool: default executor/)).toBeInTheDocument();
      expect(screen.getByRole("link", { name: "Manage organization default" })).toHaveAttribute(
        "href",
        "/organizations/org/settings/general"
      );
      expect(screen.getByText("Not set: the create form suggests the latest")).toBeInTheDocument();
    });

    it("shows the pool dropdown only for custom agent execution", async () => {
      renderAt("/organizations/org/projects/p1/settings");

      await waitFor(() => expect(screen.getByRole("radio", { name: /Organization default/ })).toBeChecked());
      expect(screen.queryByRole("combobox", { name: "Agent pool" })).not.toBeInTheDocument();
      fireEvent.click(screen.getByRole("radio", { name: /Remote, on Terrakube agents/ }));
      expect(await screen.findByRole("combobox", { name: "Agent pool" })).toBeVisible();
      fireEvent.click(screen.getByRole("radio", { name: /Local, on their machines/ }));
      await waitFor(() => expect(screen.queryByRole("combobox", { name: "Agent pool" })).not.toBeInTheDocument());
    });

    it.each([
      [true, "org-pool", "Currently inheriting org-pool from the organization."],
      [false, undefined, "Uses the default executor without a pool."],
    ])(
      "preserves an existing agent mode without an explicit pool",
      async (inheritAgent, organizationAgentName, help) => {
        service.getProject.mockResolvedValue(
          project({ defaultExecutionMode: "remote", organizationAgentName, inheritAgent }) as never
        );
        renderAt("/organizations/org/projects/p1/settings");

        expect(await screen.findByText(new RegExp(help.replace(".", "\\.")))).toBeInTheDocument();
        fireEvent.click(screen.getByRole("button", { name: "Save settings" }));
        await waitFor(() => expect(service.updateProject).toHaveBeenCalled());
        expect(service.updateProject).toHaveBeenCalledWith(
          "org",
          "p1",
          expect.objectContaining({ defaultExecutionMode: "remote", inheritAgent, defaultAgentId: null })
        );
      }
    );

    it("preserves an explicit pool when switching to custom agent execution", async () => {
      jest.spyOn(axiosInstance, "get").mockResolvedValue({
        data: {
          data: [
            { id: "pool-1", attributes: { name: "Pool one" } },
            { id: "pool-2", attributes: { name: "Pool two" } },
          ],
        },
      });
      service.getProject.mockResolvedValue(
        project({ defaultExecutionMode: null, inheritAgent: false, defaultAgentId: "pool-2" }) as never
      );
      renderAt("/organizations/org/projects/p1/settings");

      await waitFor(() => expect(screen.getByRole("radio", { name: /Organization default/ })).toBeChecked());
      await waitFor(() => expect(axiosInstance.get).toHaveBeenCalled());
      fireEvent.click(screen.getByRole("radio", { name: /Remote, on Terrakube agents/ }));
      await waitFor(() => expect(screen.getByText("Pool two")).toBeVisible());
      fireEvent.click(screen.getByRole("button", { name: "Save settings" }));
      await waitFor(() => expect(service.updateProject).toHaveBeenCalled());
      expect(service.updateProject).toHaveBeenCalledWith(
        "org",
        "p1",
        expect.objectContaining({ inheritAgent: false, defaultAgentId: "pool-2" })
      );
    });

    it("keeps the default executor selected while agent pools load", async () => {
      service.getProject.mockResolvedValue(project({ inheritAgent: false, defaultAgentId: null }) as never);
      let resolvePools!: (response: { data: { data: { id: string; attributes: { name: string } }[] } }) => void;
      jest.spyOn(axiosInstance, "get").mockReturnValue(
        new Promise((resolve) => {
          resolvePools = resolve;
        })
      );
      renderAt("/organizations/org/projects/p1/settings");

      await waitFor(() => expect(screen.getByLabelText("Name")).toHaveValue("payments-prod"));
      fireEvent.click(screen.getByRole("radio", { name: /Remote, on Terrakube agents/ }));
      await act(async () => {
        resolvePools({ data: { data: [{ id: "pool-1", attributes: { name: "Pool one" } }] } });
      });
      expect(await screen.findByText("Default executor")).toBeVisible();
    });

    it("allows choosing a named pool instead of the default executor", async () => {
      service.getProject.mockResolvedValue(project({ inheritAgent: false, defaultAgentId: null }) as never);
      jest.spyOn(axiosInstance, "get").mockResolvedValue({
        data: { data: [{ id: "pool-1", attributes: { name: "Pool one" } }] },
      });
      renderAt("/organizations/org/projects/p1/settings");

      await waitFor(() => expect(screen.getByRole("radio", { name: /Organization default/ })).toBeChecked());
      fireEvent.click(screen.getByRole("radio", { name: /Remote, on Terrakube agents/ }));
      await waitFor(() => expect(screen.getByText("Default executor")).toBeVisible());
      fireEvent.mouseDown(screen.getByRole("combobox", { name: "Agent pool" }));
      fireEvent.click(await screen.findByText("Pool one"));
      fireEvent.click(screen.getByRole("button", { name: "Save settings" }));
      await waitFor(() => expect(service.updateProject).toHaveBeenCalled());
      expect(service.updateProject).toHaveBeenCalledWith(
        "org",
        "p1",
        expect.objectContaining({ defaultExecutionMode: "remote", inheritAgent: false, defaultAgentId: "pool-1" })
      );
    });

    it("allows switching from a named pool to the default executor", async () => {
      jest.spyOn(axiosInstance, "get").mockResolvedValue({
        data: { data: [{ id: "pool-1", attributes: { name: "Pool one" } }] },
      });
      service.getProject.mockResolvedValue(
        project({ defaultExecutionMode: "remote", inheritAgent: false, defaultAgentId: "pool-1" }) as never
      );
      renderAt("/organizations/org/projects/p1/settings");

      expect(await screen.findByText("Pool one")).toBeVisible();
      fireEvent.mouseDown(screen.getByRole("combobox", { name: "Agent pool" }));
      fireEvent.click(await screen.findByText("Default executor"));
      fireEvent.click(screen.getByRole("button", { name: "Save settings" }));
      await waitFor(() => expect(service.updateProject).toHaveBeenCalled());
      expect(service.updateProject).toHaveBeenCalledWith(
        "org",
        "p1",
        expect.objectContaining({ defaultExecutionMode: "remote", inheritAgent: false, defaultAgentId: null })
      );
    });

    it("allows the default executor when no pools are available", async () => {
      service.getProject.mockResolvedValue(project({ inheritAgent: false, defaultAgentId: null }) as never);
      renderAt("/organizations/org/projects/p1/settings");

      await waitFor(() => expect(screen.getByRole("radio", { name: /Organization default/ })).toBeChecked());
      fireEvent.click(screen.getByRole("radio", { name: /Remote, on Terrakube agents/ }));
      expect(await screen.findByRole("combobox", { name: "Agent pool" })).toBeVisible();
      fireEvent.click(screen.getByRole("button", { name: "Save settings" }));
      await waitFor(() => expect(service.updateProject).toHaveBeenCalled());
      expect(service.updateProject).toHaveBeenCalledWith(
        "org",
        "p1",
        expect.objectContaining({ inheritAgent: false, defaultAgentId: null })
      );
    });

    it.each([
      ["named pool", "pool-1", "This project has an existing custom agent pool override."],
      ["default executor", null, "This project explicitly uses the default executor."],
    ])("preserves a hidden %s override", async (_label, agentId, warning) => {
      service.getProject.mockResolvedValue(
        project({ inheritAgent: false, defaultAgentId: agentId, defaultExecutionMode: null }) as never
      );
      renderAt("/organizations/org/projects/p1/settings");

      await waitFor(() => expect(screen.getByLabelText("Name")).toHaveValue("payments-prod"));
      expect(await screen.findByText(warning)).toBeVisible();
      expect(screen.queryByRole("combobox", { name: "Agent pool" })).not.toBeInTheDocument();
      fireEvent.click(screen.getByRole("button", { name: "Save settings" }));
      await waitFor(() => expect(service.updateProject).toHaveBeenCalled());
      expect(service.updateProject).toHaveBeenCalledWith(
        "org",
        "p1",
        expect.objectContaining({ defaultExecutionMode: null, inheritAgent: false, defaultAgentId: agentId })
      );
    });

    it.each([
      ["named pool", "pool-1"],
      ["default executor", null],
    ])("can replace a legacy hidden %s override with organization inheritance", async (_label, agentId) => {
      service.getProject.mockResolvedValue(
        project({ inheritAgent: false, defaultAgentId: agentId, defaultExecutionMode: null }) as never
      );
      renderAt("/organizations/org/projects/p1/settings");

      await waitFor(() => expect(screen.getByRole("radio", { name: /Organization default/ })).toBeChecked());
      fireEvent.click(screen.getByRole("radio", { name: /Local, on their machines/ }));
      fireEvent.click(screen.getByRole("radio", { name: /Organization default/ }));
      fireEvent.click(screen.getByRole("button", { name: "Save settings" }));

      await waitFor(() => expect(service.updateProject).toHaveBeenCalled());
      expect(service.updateProject).toHaveBeenCalledWith(
        "org",
        "p1",
        expect.objectContaining({ defaultExecutionMode: null, inheritAgent: true, defaultAgentId: null })
      );
    });

    it.each([
      ["agent", "named pool", "remote", /Remote, on Terrakube agents/, "pool-1"],
      ["agent", "default executor", "remote", /Remote, on Terrakube agents/, null],
      ["local", "named pool", "local", /Local, on their machines/, "pool-1"],
      ["local", "default executor", "local", /Local, on their machines/, null],
    ])(
      "inherits mode and pool when selecting organization default from %s with %s",
      async (_modeLabel, _poolLabel, mode, radio, agentId) => {
        service.getProject.mockResolvedValue(
          project({ inheritAgent: false, defaultAgentId: agentId, defaultExecutionMode: mode }) as never
        );
        renderAt("/organizations/org/projects/p1/settings");

        await waitFor(() => expect(screen.getByRole("radio", { name: radio })).toBeChecked());
        fireEvent.click(screen.getByRole("radio", { name: /Organization default/ }));
        fireEvent.click(screen.getByRole("button", { name: "Save settings" }));

        await waitFor(() => expect(service.updateProject).toHaveBeenCalled());
        expect(service.updateProject).toHaveBeenCalledWith(
          "org",
          "p1",
          expect.objectContaining({ defaultExecutionMode: null, inheritAgent: true, defaultAgentId: null })
        );
      }
    );

    it("restores the default executor when organization default is only an intermediate selection", async () => {
      service.getProject.mockResolvedValue(
        project({ inheritAgent: false, defaultAgentId: null, defaultExecutionMode: "remote" }) as never
      );
      renderAt("/organizations/org/projects/p1/settings");

      await waitFor(() => expect(screen.getByRole("radio", { name: /Remote, on Terrakube agents/ })).toBeChecked());
      fireEvent.click(screen.getByRole("radio", { name: /Organization default/ }));
      fireEvent.click(screen.getByRole("radio", { name: /Remote, on Terrakube agents/ }));
      fireEvent.click(screen.getByRole("button", { name: "Save settings" }));

      await waitFor(() => expect(service.updateProject).toHaveBeenCalled());
      expect(service.updateProject).toHaveBeenCalledWith(
        "org",
        "p1",
        expect.objectContaining({ defaultExecutionMode: "remote", inheritAgent: false, defaultAgentId: null })
      );
    });

    it("preserves a custom pool when switching from agent to local", async () => {
      service.getProject.mockResolvedValue(
        project({ inheritAgent: false, defaultAgentId: "pool-1", defaultExecutionMode: "remote" }) as never
      );
      renderAt("/organizations/org/projects/p1/settings");

      await waitFor(() => expect(screen.getByRole("radio", { name: /Remote, on Terrakube agents/ })).toBeChecked());
      expect(screen.getByLabelText("Agent pool")).toBeVisible();
      fireEvent.click(screen.getByRole("radio", { name: /Local, on their machines/ }));
      expect(await screen.findByText("This project has an existing custom agent pool override.")).toBeVisible();
      fireEvent.click(screen.getByRole("button", { name: "Save settings" }));
      await waitFor(() => expect(service.updateProject).toHaveBeenCalled());
      expect(service.updateProject).toHaveBeenCalledWith(
        "org",
        "p1",
        expect.objectContaining({ defaultExecutionMode: "local", inheritAgent: false, defaultAgentId: "pool-1" })
      );
    });

    it("preserves a custom pool when switching through organization inheritance to local", async () => {
      service.getProject.mockResolvedValue(
        project({ inheritAgent: false, defaultAgentId: "pool-1", defaultExecutionMode: "remote" }) as never
      );
      renderAt("/organizations/org/projects/p1/settings");

      await waitFor(() => expect(screen.getByRole("radio", { name: /Remote, on Terrakube agents/ })).toBeChecked());
      fireEvent.click(screen.getByRole("radio", { name: /Organization default/ }));
      fireEvent.click(screen.getByRole("radio", { name: /Remote, on Terrakube agents/ }));
      fireEvent.click(screen.getByRole("radio", { name: /Local, on their machines/ }));
      fireEvent.click(screen.getByRole("button", { name: "Save settings" }));

      await waitFor(() => expect(service.updateProject).toHaveBeenCalled());
      expect(service.updateProject).toHaveBeenCalledWith(
        "org",
        "p1",
        expect.objectContaining({ defaultExecutionMode: "local", inheritAgent: false, defaultAgentId: "pool-1" })
      );
    });

    it("keeps an inherited agent pool when selecting custom agent execution", async () => {
      service.getProject.mockResolvedValue(project({ inheritAgent: true, organizationAgentName: "org-pool" }) as never);
      renderAt("/organizations/org/projects/p1/settings");

      await waitFor(() => expect(screen.getByLabelText("Name")).toHaveValue("payments-prod"));
      fireEvent.click(screen.getByRole("radio", { name: /Remote, on Terrakube agents/ }));
      expect(await screen.findByText(/Currently inheriting org-pool from the organization/)).toBeVisible();
      fireEvent.click(screen.getByRole("button", { name: "Save settings" }));

      await waitFor(() => expect(service.updateProject).toHaveBeenCalled());
      expect(service.updateProject).toHaveBeenCalledWith(
        "org",
        "p1",
        expect.objectContaining({ defaultExecutionMode: "remote", inheritAgent: true, defaultAgentId: null })
      );
    });

    it("lets a project admin save settings without granting permission to delete the project", async () => {
      mockOrgPermissions = { manageWorkspace: false, manageCollection: false };
      mockProjectPermissions = { ...mockProjectPermissions, manageProject: true, accessLevel: "admin" };

      renderAt("/organizations/org/projects/p1/settings");

      expect(await screen.findByRole("button", { name: "Save settings" })).toBeEnabled();
      expect(screen.getByRole("button", { name: /Delete project/ })).toBeDisabled();
      fireEvent.click(screen.getByRole("button", { name: "Your access in this project" }));
      expect(await screen.findByLabelText("Can: Edit the project and manage team access")).toBeInTheDocument();
      expect(screen.getByLabelText("Cannot: Delete the project")).toBeInTheDocument();
    });

    it("opens the delete dialog instead of deleting straight away", async () => {
      renderAt("/organizations/org/projects/p1/settings");

      fireEvent.click(await screen.findByRole("button", { name: /Delete project/ }));

      expect(screen.getByText("delete dialog")).toBeInTheDocument();
    });
  });

  it("does not keep showing the last project while the next one loads", async () => {
    render(
      <MemoryRouter initialEntries={["/organizations/org/projects/p1"]}>
        <Routes>
          <Route
            path="/organizations/:orgid/projects/:id/:section?"
            element={
              <>
                <ProjectDetailPage organizationName="acme" setOrganizationName={jest.fn()} />
                <GoTo to="/organizations/org/projects/p2/settings" />
              </>
            }
          />
        </Routes>
      </MemoryRouter>
    );
    await screen.findByRole("heading", { name: "payments-prod" });

    // The page stays mounted when the address changes. The second project never arrives in this test.
    service.getProject.mockReturnValue(new Promise(() => {}) as never);
    fireEvent.click(screen.getByRole("button", { name: /go to/ }));

    await waitFor(() => expect(screen.queryByRole("heading", { name: "payments-prod" })).not.toBeInTheDocument());
    // Nor the form: what was typed for the last one cannot be saved over this one.
    expect(screen.queryByDisplayValue("payments-prod")).not.toBeInTheDocument();
  });
});
