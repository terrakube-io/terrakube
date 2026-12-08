import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import axiosInstance from "@/config/axiosConfig";
import { triggerDriftCheck } from "@/modules/workspaces/driftService";
import { Workspace } from "../../../types";
import { WorkspaceDriftDetection } from "../DriftDetection";

jest.mock("@/config/axiosConfig", () => ({
  __esModule: true,
  default: {
    patch: jest.fn(),
  },
  getErrorMessage: (err: any) => err?.message || "Error",
}));

jest.mock("@/modules/workspaces/driftService", () => ({
  triggerDriftCheck: jest.fn(),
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
    (axiosInstance.patch as jest.Mock).mockResolvedValue({ data: {} });
    (triggerDriftCheck as jest.Mock).mockResolvedValue({ jobId: "99", status: "pending" });
  });

  it("saves opt-in drift settings via JSON:API PATCH", async () => {
    const onUpdate = jest.fn();
    render(
      <MemoryRouter>
        <WorkspaceDriftDetection workspace={makeWorkspace()} manageWorkspace={true} onWorkspaceUpdate={onUpdate} />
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
              driftScheduleMode: "NIGHTLY_BATCH",
              driftCron: null,
              driftTimezone: "UTC",
              driftAutoRemediate: false,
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
        />
      </MemoryRouter>
    );

    expect(screen.getByText("Drift detection auto-paused")).toBeInTheDocument();
    expect(screen.getByText(/5 consecutive failed runs/)).toBeInTheDocument();
    expect(screen.getByRole("link", { name: /View last failed check/i })).toHaveAttribute(
      "href",
      "/organizations/org-456/workspaces/ws-123/runs"
    );
    expect(screen.getByRole("button", { name: "Resume drift detection" })).not.toHaveClass("ant-btn-primary");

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
});
