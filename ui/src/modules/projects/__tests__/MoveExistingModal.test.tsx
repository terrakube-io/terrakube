import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import MoveExistingModal from "../MoveExistingModal";

const mockList = jest.fn();
jest.mock("@/modules/workspaces/workspaceService", () => ({
  __esModule: true,
  default: { listWorkspacePage: (...args: unknown[]) => mockList(...args) },
}));
const mockMove = jest.fn();
const mockRemove = jest.fn();
jest.mock("../bulkWorkspaceActions", () => ({
  moveWorkspaces: (...args: unknown[]) => mockMove(...args),
  removeWorkspacesFromProject: (...args: unknown[]) => mockRemove(...args),
}));
const mockReport = jest.fn();
jest.mock("../bulkOutcomeReport", () => ({ reportBulkOutcome: (...args: unknown[]) => mockReport(...args) }));
jest.mock("../MoveImpact", () => ({ __esModule: true, default: () => null }));

const page = (names: string[], total = names.length) => ({
  isError: false,
  data: { workspaces: names.map((name) => ({ id: name, name })), pageInfo: { totalRecords: total } },
});

const renderModal = (props = {}) =>
  render(
    <MoveExistingModal
      orgid="org"
      projectId="p1"
      projectName="payments"
      open
      onClose={jest.fn()}
      onMoved={jest.fn()}
      {...props}
    />
  );

describe("MoveExistingModal", () => {
  beforeEach(() => {
    jest.resetAllMocks();
    mockMove.mockResolvedValue({ succeeded: ["a"], failed: [] });
  });

  it("offers no Undo to someone who may not take workspaces out of a project", async () => {
    mockList.mockResolvedValue(page(["a"]));
    renderModal({ canRemove: false });
    fireEvent.mouseDown(await screen.findByLabelText("Workspaces to move"));
    fireEvent.click(await screen.findByTitle("a"));
    fireEvent.click(screen.getByRole("button", { name: /Move 1 workspace/ }));

    await waitFor(() => expect(mockReport).toHaveBeenCalled());
    expect(mockReport.mock.calls[0][3]).toBeUndefined();
  });

  it("offers Undo when the person may remove workspaces", async () => {
    mockList.mockResolvedValue(page(["a"]));
    renderModal({ canRemove: true });
    fireEvent.mouseDown(await screen.findByLabelText("Workspaces to move"));
    fireEvent.click(await screen.findByTitle("a"));
    fireEvent.click(screen.getByRole("button", { name: /Move 1 workspace/ }));

    await waitFor(() => expect(mockReport).toHaveBeenCalled());
    expect(typeof mockReport.mock.calls[0][3]).toBe("function");
  });

  it("says so when every match could not be loaded", async () => {
    mockList
      .mockResolvedValueOnce(page(["a"], 40))
      .mockResolvedValueOnce({ isError: true, error: { message: "boom" } });
    renderModal();

    fireEvent.click(await screen.findByRole("button", { name: /Select all 40 unassigned/ }));

    await waitFor(() => expect(mockList).toHaveBeenCalledTimes(2));
    await waitFor(() => expect(screen.getByRole("button", { name: /Select all 40 unassigned/ })).toBeEnabled());
  });
  it("does not leave Select all spinning when a new search replaces the one it was waiting on", async () => {
    mockList.mockResolvedValueOnce(page(["a"], 40)).mockReturnValueOnce(new Promise(() => undefined));
    mockList.mockResolvedValue(page(["b"], 30));
    renderModal();

    fireEvent.click(await screen.findByRole("button", { name: /Select all 40 unassigned/ }));
    await waitFor(() => expect(mockList).toHaveBeenCalledTimes(2));
    fireEvent.change(await screen.findByLabelText("Workspaces to move"), { target: { value: "b" } });

    await waitFor(() => expect(mockList).toHaveBeenCalledTimes(3));
    const all = await screen.findByRole("button", { name: /Select all 30 unassigned/ });
    await waitFor(() => expect(all).not.toHaveClass("ant-btn-loading"));
  });
});
