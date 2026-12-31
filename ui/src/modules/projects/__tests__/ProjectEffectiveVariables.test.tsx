import { act, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import workspaceService from "@/modules/workspaces/workspaceService";
import projectService from "../projectService";
import ProjectEffectiveVariables from "../ProjectEffectiveVariables";

jest.mock("@/modules/workspaces/workspaceService", () => ({
  __esModule: true,
  default: { listWorkspacePage: jest.fn() },
}));
jest.mock("../projectService", () => ({ __esModule: true, default: { getWorkspaceVariableData: jest.fn() } }));

const list = workspaceService.listWorkspacePage as jest.Mock;
const load = projectService.getWorkspaceVariableData as jest.Mock;

const entry = (key: string, value: string | null, extra = {}) => ({
  id: key,
  key,
  value,
  category: "ENV",
  sensitive: false,
  hcl: false,
  ...extra,
});

const renderIt = () =>
  render(
    <MemoryRouter>
      <ProjectEffectiveVariables orgid="org" projectId="p1" />
    </MemoryRouter>
  );

describe("ProjectEffectiveVariables", () => {
  beforeEach(() => {
    jest.clearAllMocks();
    list.mockResolvedValue({ isError: false, data: { workspaces: [{ id: "w1", name: "ledger-db" }] } });
    load.mockResolvedValue({
      isError: false,
      data: {
        projectId: "p1",
        variables: [entry("AWS_REGION", "eu-west-1")],
        globals: [entry("TF_VAR_env", "prod")],
        collections: [
          {
            id: "c1",
            name: "payments-common",
            priority: 1,
            scope: "PROJECT",
            items: [entry("LOG_LEVEL", "info"), entry("DB_PASSWORD", null, { sensitive: true })],
          },
        ],
      },
    });
  });

  it("shows each variable with its source and a link to where it is edited", async () => {
    renderIt();

    expect(await screen.findByText("Effective variables for workspace ledger-db")).toBeInTheDocument();
    expect(await screen.findByText("eu-west-1")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "workspace" })).toHaveAttribute(
      "href",
      "/organizations/org/workspaces/w1/variables"
    );
    expect(screen.getByRole("link", { name: "organisation global" })).toHaveAttribute(
      "href",
      "/organizations/org/settings/variables"
    );
    expect(screen.getAllByRole("link", { name: 'collection "payments-common" (project)' })[0]).toHaveAttribute(
      "href",
      "/organizations/org/settings/collection/edit/c1"
    );
  });

  it("masks sensitive values", async () => {
    renderIt();

    expect(await screen.findByText("(sensitive)")).toBeInTheDocument();
  });

  it("explains the precedence", async () => {
    renderIt();

    expect(await screen.findByText(/Precedence: workspace, then organisation global variables/)).toBeInTheDocument();
  });

  it("explains what an input mapping changes for its category", async () => {
    renderIt();

    const note = await screen.findByText(/template or imported command sets inputsEnv or inputsTerraform/);
    expect(note).toHaveTextContent("skips collections and unmapped organisation globals for that category");
    expect(note).toHaveTextContent("Workspace variables still take precedence");
  });

  it("says when the variables could not be loaded", async () => {
    load.mockResolvedValue({ isError: true, data: undefined });

    renderIt();

    expect(await screen.findByText("Variables could not be loaded for this workspace.")).toBeInTheDocument();
  });

  it("retries the selected workspace without showing a partial table", async () => {
    load.mockResolvedValueOnce({ isError: true });
    renderIt();
    const retry = await screen.findByRole("button", { name: "Retry" });
    expect(screen.queryByRole("table")).not.toBeInTheDocument();
    fireEvent.click(retry);
    expect(await screen.findByText("eu-west-1")).toBeInTheDocument();
    expect(load).toHaveBeenNthCalledWith(2, "org", "w1");
    expect(screen.queryByText("Retry")).not.toBeInTheDocument();
  });

  it("ignores an old retry after a workspace change", async () => {
    list.mockResolvedValue({
      isError: false,
      data: {
        workspaces: [
          { id: "w1", name: "ledger-db" },
          { id: "w2", name: "gateway-eu" },
        ],
      },
    });
    let finish!: (response: unknown) => void;
    load.mockResolvedValueOnce({ isError: true }).mockReturnValueOnce(
      new Promise((resolve) => {
        finish = resolve;
      })
    );
    renderIt();
    fireEvent.click(await screen.findByRole("button", { name: "Retry" }));
    fireEvent.mouseDown(screen.getByRole("combobox", { name: "Workspace" }));
    fireEvent.click(await screen.findByTitle("gateway-eu"));
    expect(await screen.findByText("eu-west-1")).toBeInTheDocument();
    await act(async () => finish({ isError: true }));
    expect(screen.getByText("eu-west-1")).toBeInTheDocument();
    expect(screen.queryByText("Retry")).not.toBeInTheDocument();
  });

  it("reloads when another workspace is chosen", async () => {
    list.mockResolvedValue({
      isError: false,
      data: {
        workspaces: [
          { id: "w1", name: "ledger-db" },
          { id: "w2", name: "gateway-eu" },
        ],
      },
    });
    renderIt();
    await screen.findByText("eu-west-1");

    fireEvent.mouseDown(screen.getByRole("combobox", { name: "Workspace" }));
    fireEvent.click(await screen.findByTitle("gateway-eu"));

    await waitFor(() => expect(load).toHaveBeenCalledWith("org", "w2"));
  });
});
