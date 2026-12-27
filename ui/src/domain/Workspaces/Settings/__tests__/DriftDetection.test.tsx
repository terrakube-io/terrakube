import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import axiosInstance from "@/config/axiosConfig";
import { useOrgPermissions } from "@/modules/permissions/useOrgPermissions";
import { resumeDriftDetection, triggerDriftCheck } from "@/modules/workspaces/driftService";
import { Workspace } from "../../../types";
import { WorkspaceDriftDetection } from "../DriftDetection";

jest.mock("@/config/axiosConfig", () => ({
  __esModule: true,
  default: {
    patch: jest.fn(),
  },
  getErrorMessage: (err: any) => err?.message || "Error",
}));

jest.mock("@/modules/permissions/useOrgPermissions", () => ({
  useOrgPermissions: jest.fn(),
}));

jest.mock("@/modules/workspaces/driftService", () => ({
  triggerDriftCheck: jest.fn(),
  resumeDriftDetection: jest.fn(),
  getDriftErrorMessage: (err: any, fallback: string) => err?.response?.data?.message || err?.message || fallback,
}));

const mockNavigate = jest.fn();
jest.mock("react-router-dom", () => ({
  ...jest.requireActual("react-router-dom"),
  useNavigate: () => mockNavigate,
}));

const makeWorkspace = (overrides: Partial<Workspace["attributes"]> = {}): Workspace =>
  ({
    id: "ws-123",
    attributes: {
      name: "infra",
      branch: "main",
      source: "https://github.com/acme/infra.git",
      terraformVersion: "1.9.0",
      iacType: "terraform",
      executionMode: "remote",
      locked: false,
      deleted: false,
      driftDetectionEnabled: false,
      driftScheduleMode: "NIGHTLY_BATCH",
      driftTimezone: "UTC",
      driftAutoRemediate: false,
      driftAutoPaused: false,
      driftConsecutiveFailures: 0,
      ...overrides,
    },
    relationships: {
      organization: { data: { id: "org-456", type: "organization" } },
    },
  }) as unknown as Workspace;

describe("WorkspaceDriftDetection", () => {
  beforeEach(() => {
    jest.clearAllMocks();
    (useOrgPermissions as jest.Mock).mockReturnValue({
      permissions: { manageWorkspace: true },
      loading: false,
    });
    (axiosInstance.patch as jest.Mock).mockResolvedValue({ data: {} });
    (triggerDriftCheck as jest.Mock).mockResolvedValue({ jobId: "99", status: "pending" });
    (resumeDriftDetection as jest.Mock).mockResolvedValue(undefined);
  });

  it("saves only changed drift settings via JSON:API PATCH", async () => {
    const onUpdate = jest.fn();
    render(
      <MemoryRouter>
        <WorkspaceDriftDetection
          workspace={makeWorkspace()}
          manageWorkspace={true}
          planJob={true}
          onWorkspaceUpdate={onUpdate}
        />
      </MemoryRouter>
    );

    const switches = screen.getAllByRole("switch");
    fireEvent.click(switches[0]);
    fireEvent.click(screen.getByRole("button", { name: "Save drift settings" }));

    await waitFor(() => {
      expect(axiosInstance.patch).toHaveBeenCalledWith(
        "organization/org-456/workspace/ws-123",
        {
          data: {
            type: "workspace",
            id: "ws-123",
            attributes: {
              driftDetectionEnabled: true,
            },
          },
        },
        { headers: { "Content-Type": "application/vnd.api+json" } }
      );
    });
    expect(onUpdate).toHaveBeenCalled();
  });

  it("shows auto-paused alert with resume action and triggers on-demand drift check", async () => {
    render(
      <MemoryRouter>
        <WorkspaceDriftDetection
          workspace={makeWorkspace({
            driftDetectionEnabled: true,
            driftAutoPaused: true,
            driftConsecutiveFailures: 5,
          })}
          manageWorkspace={true}
          planJob={true}
        />
      </MemoryRouter>
    );

    expect(screen.getByText("Drift detection paused")).toBeInTheDocument();
    expect(screen.getByText(/5 consecutive failed runs/)).toBeInTheDocument();
    expect(screen.getByRole("link", { name: /View last failed check/i })).toHaveAttribute(
      "href",
      "/organizations/org-456/workspaces/ws-123/runs"
    );
    const resumeButton = screen.getByRole("button", { name: "Resume drift detection" });
    expect(resumeButton).not.toHaveClass("ant-btn-primary");
    fireEvent.click(resumeButton);

    await waitFor(() => {
      expect(resumeDriftDetection).toHaveBeenCalledWith("org-456", "ws-123");
      expect(axiosInstance.patch).not.toHaveBeenCalled();
    });

    fireEvent.click(screen.getByRole("button", { name: /Check for drift now/i }));

    await waitFor(() => {
      expect(triggerDriftCheck).toHaveBeenCalledWith("org-456", "ws-123");
      expect(mockNavigate).toHaveBeenCalledWith("/organizations/org-456/workspaces/ws-123/runs/99");
    });
  });

  it("requires confirmation before enabling unattended auto-remediation when approval is off", async () => {
    render(
      <MemoryRouter>
        <WorkspaceDriftDetection
          workspace={makeWorkspace({
            driftDetectionEnabled: true,
            requireApproveToApply: false,
          })}
          manageWorkspace={true}
          planJob={true}
        />
      </MemoryRouter>
    );

    expect(screen.getByRole("button", { name: "Save drift settings" })).toBeDisabled();

    const switches = screen.getAllByRole("switch");
    fireEvent.click(switches[1]);

    expect(await screen.findByText("Unattended production apply")).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "Save drift settings" }));

    expect(await screen.findAllByText("Enable unattended auto-remediation?")).not.toHaveLength(0);
    expect(axiosInstance.patch).not.toHaveBeenCalled();

    fireEvent.click(screen.getByRole("button", { name: "Enable auto-remediation" }));

    await waitFor(() => {
      expect(axiosInstance.patch).toHaveBeenCalledWith(
        "organization/org-456/workspace/ws-123",
        expect.objectContaining({
          data: expect.objectContaining({
            attributes: expect.objectContaining({ driftAutoRemediate: true }),
          }),
        }),
        expect.anything()
      );
    });
  });

  it("populates custom cron from quick presets and warns before auto-pause", async () => {
    render(
      <MemoryRouter>
        <WorkspaceDriftDetection
          workspace={makeWorkspace({
            driftDetectionEnabled: true,
            driftScheduleMode: "CUSTOM",
            driftCron: "0 0 3 * * ?",
            driftConsecutiveFailures: 2,
            driftJobId: 42,
          })}
          manageWorkspace={true}
          planJob={true}
        />
      </MemoryRouter>
    );

    expect(screen.getByText("Recent drift check failures")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: /View latest run/i })).toHaveAttribute(
      "href",
      "/organizations/org-456/workspaces/ws-123/runs/42"
    );

    fireEvent.click(screen.getByRole("button", { name: "Every 6 hours" }));
    expect(screen.getByDisplayValue("0 0 */6 * * ?")).toBeInTheDocument();
  });

  it("preserves unsaved form edits across workspace poll re-renders and does not reload on Check now", async () => {
    const onUpdate = jest.fn();
    const { rerender } = render(
      <MemoryRouter>
        <WorkspaceDriftDetection
          workspace={makeWorkspace()}
          manageWorkspace={true}
          planJob={true}
          onWorkspaceUpdate={onUpdate}
        />
      </MemoryRouter>
    );

    const switches = screen.getAllByRole("switch");
    fireEvent.click(switches[0]);
    expect(switches[0]).toBeChecked();

    rerender(
      <MemoryRouter>
        <WorkspaceDriftDetection
          workspace={makeWorkspace({ driftLastChecked: "2026-12-01T00:00:00Z" })}
          manageWorkspace={true}
          planJob={true}
          onWorkspaceUpdate={onUpdate}
        />
      </MemoryRouter>
    );

    expect(screen.getAllByRole("switch")[0]).toBeChecked();
    expect(screen.getByRole("button", { name: "Save drift settings" })).toBeEnabled();

    fireEvent.click(screen.getByRole("button", { name: /Check for drift now/i }));
    await waitFor(() => expect(triggerDriftCheck).toHaveBeenCalledWith("org-456", "ws-123"));
    expect(onUpdate).not.toHaveBeenCalled();
    expect(mockNavigate).not.toHaveBeenCalled();
  });

  it("disables auto-remediation and excludes it from PATCH for limited managers", async () => {
    (useOrgPermissions as jest.Mock).mockReturnValue({
      permissions: { manageWorkspace: false },
      loading: false,
    });

    render(
      <MemoryRouter>
        <WorkspaceDriftDetection workspace={makeWorkspace()} manageWorkspace={true} planJob={true} />
      </MemoryRouter>
    );

    const switches = screen.getAllByRole("switch");
    expect(switches[1]).toBeDisabled();
    expect(
      screen.getByText(/Only organization workspace managers can enable or modify auto-remediation/i)
    ).toBeInTheDocument();

    fireEvent.click(switches[0]);
    fireEvent.click(screen.getByRole("button", { name: "Save drift settings" }));

    await waitFor(() => {
      const payload = (axiosInstance.patch as jest.Mock).mock.calls[0][1].data.attributes;
      expect(payload).toEqual({ driftDetectionEnabled: true });
      expect(payload).not.toHaveProperty("driftAutoRemediate");
    });
  });

  it("lets a superuser disable remediation while detection is off", async () => {
    (useOrgPermissions as jest.Mock).mockReturnValue({
      permissions: { superUser: true, manageWorkspace: false },
      loading: false,
    });
    render(
      <MemoryRouter>
        <WorkspaceDriftDetection workspace={makeWorkspace({ driftAutoRemediate: true })} manageWorkspace={false} />
      </MemoryRouter>
    );
    fireEvent.click(screen.getAllByRole("switch")[1]);
    fireEvent.click(screen.getByRole("button", { name: "Save drift settings" }));
    await waitFor(() =>
      expect((axiosInstance.patch as jest.Mock).mock.calls[0][1].data.attributes).toEqual({ driftAutoRemediate: false })
    );
  });

  it("omits a hidden invalid schedule when disabling detection", async () => {
    render(
      <MemoryRouter>
        <WorkspaceDriftDetection
          workspace={makeWorkspace({
            driftDetectionEnabled: true,
            driftScheduleMode: "CUSTOM",
            driftCron: "0 0 3 * * ?",
          })}
          manageWorkspace={true}
        />
      </MemoryRouter>
    );
    fireEvent.change(screen.getByPlaceholderText("0 0 3 * * ?"), { target: { value: "invalid" } });
    await screen.findByText(/Enter a valid 6-field Quartz cron schedule/i);
    fireEvent.click(screen.getAllByRole("switch")[0]);
    await waitFor(() => expect(screen.queryByPlaceholderText("0 0 3 * * ?")).not.toBeInTheDocument());
    expect(screen.getByRole("button", { name: "Save drift settings" })).toBeEnabled();
    fireEvent.click(screen.getByRole("button", { name: "Save drift settings" }));
    await waitFor(() =>
      expect((axiosInstance.patch as jest.Mock).mock.calls[0][1].data.attributes).toEqual({
        driftDetectionEnabled: false,
      })
    );
  });

  it("rejects non-Quartz 5-field cron and both DOM/DOW wildcard expressions", async () => {
    render(
      <MemoryRouter>
        <WorkspaceDriftDetection
          workspace={makeWorkspace({
            driftDetectionEnabled: true,
            driftScheduleMode: "CUSTOM",
            driftCron: "0 0 3 * * ?",
          })}
          manageWorkspace={true}
          planJob={true}
        />
      </MemoryRouter>
    );

    const input = screen.getByPlaceholderText("0 0 3 * * ?");
    fireEvent.change(input, { target: { value: "0 3 * * *" } });
    expect(await screen.findByText(/Enter a valid 6-field Quartz cron schedule/i)).toBeInTheDocument();

    fireEvent.change(input, { target: { value: "0 0 3 * * *" } });
    expect(await screen.findByText(/Enter a valid 6-field Quartz cron schedule/i)).toBeInTheDocument();
  });

  it("disables resume and enabling drift in local effective execution mode, but allows turning existing drift off", async () => {
    render(
      <MemoryRouter>
        <WorkspaceDriftDetection
          workspace={makeWorkspace({
            executionMode: "remote",
            effectiveExecutionMode: "local",
            driftDetectionEnabled: true,
            driftAutoPaused: true,
          })}
          manageWorkspace={true}
          planJob={true}
        />
      </MemoryRouter>
    );

    expect(screen.getByRole("button", { name: "Resume drift detection" })).toBeDisabled();
    const switches = screen.getAllByRole("switch");
    expect(switches[0]).toBeEnabled();
    fireEvent.click(switches[0]);
    fireEvent.click(screen.getByRole("button", { name: "Save drift settings" }));

    await waitFor(() => {
      expect(axiosInstance.patch).toHaveBeenCalledWith(
        "organization/org-456/workspace/ws-123",
        expect.objectContaining({
          data: expect.objectContaining({
            attributes: { driftDetectionEnabled: false },
          }),
        }),
        expect.anything()
      );
    });
  });

  it("requires confirmation when re-enabling detection if driftAutoRemediate was already true and approval is off", async () => {
    render(
      <MemoryRouter>
        <WorkspaceDriftDetection
          workspace={makeWorkspace({
            driftDetectionEnabled: false,
            driftAutoRemediate: true,
            requireApproveToApply: false,
          })}
          manageWorkspace={true}
          planJob={true}
        />
      </MemoryRouter>
    );

    fireEvent.click(screen.getAllByRole("switch")[0]);
    fireEvent.click(screen.getByRole("button", { name: "Save drift settings" }));

    expect(await screen.findAllByText("Enable unattended auto-remediation?")).not.toHaveLength(0);
    expect(axiosInstance.patch).not.toHaveBeenCalled();
  });

  it("disables Check for drift now for plan-only users when driftAutoRemediate is enabled", () => {
    render(
      <MemoryRouter>
        <WorkspaceDriftDetection
          workspace={makeWorkspace({
            driftDetectionEnabled: true,
            driftAutoRemediate: true,
          })}
          manageWorkspace={false}
          planJob={true}
        />
      </MemoryRouter>
    );

    expect(screen.getByRole("button", { name: /Check for drift now/i })).toBeDisabled();
  });
});
