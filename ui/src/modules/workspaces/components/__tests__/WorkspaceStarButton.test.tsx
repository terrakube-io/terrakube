import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import WorkspaceStarButton from "../WorkspaceStarButton";
import workspaceService from "@/modules/workspaces/workspaceService";

jest.mock("@/modules/workspaces/workspaceService", () => ({
  __esModule: true,
  default: {
    starWorkspace: jest.fn(),
    unstarWorkspace: jest.fn(),
  },
}));

const mockStar = workspaceService.starWorkspace as jest.Mock;
const mockUnstar = workspaceService.unstarWorkspace as jest.Mock;

describe("WorkspaceStarButton", () => {
  beforeEach(() => {
    mockStar.mockReset();
    mockUnstar.mockReset();
  });

  it("stars a workspace and reports the new star", async () => {
    mockStar.mockResolvedValue("fav-1");
    const onChange = jest.fn();
    render(<WorkspaceStarButton organizationId="org-1" workspaceId="ws-1" workspaceName="prod" onChange={onChange} />);

    const button = screen.getByRole("button", { name: "Star prod" });
    expect(button).toHaveAttribute("aria-pressed", "false");
    fireEvent.click(button);

    await waitFor(() => expect(button).toHaveAttribute("aria-pressed", "true"));
    expect(mockStar).toHaveBeenCalledWith("org-1", "ws-1");
    expect(onChange).toHaveBeenCalledWith("fav-1");
  });

  it("unstars a starred workspace by its star", async () => {
    mockUnstar.mockResolvedValue(undefined);
    const onChange = jest.fn();
    render(
      <WorkspaceStarButton
        organizationId="org-1"
        workspaceId="ws-1"
        workspaceName="prod"
        favoriteId="fav-1"
        onChange={onChange}
      />
    );

    const button = screen.getByRole("button", { name: "Star prod" });
    expect(button).toHaveAttribute("aria-pressed", "true");
    fireEvent.click(button);

    await waitFor(() => expect(button).toHaveAttribute("aria-pressed", "false"));
    expect(mockUnstar).toHaveBeenCalledWith("org-1", "ws-1", "fav-1");
    expect(onChange).toHaveBeenCalledWith(undefined);
  });

  it("does not open the row or card it sits on", async () => {
    mockStar.mockResolvedValue("fav-1");
    const onPageClick = jest.fn();
    document.addEventListener("click", onPageClick);
    render(<WorkspaceStarButton organizationId="org-1" workspaceId="ws-1" workspaceName="prod" />);

    // fireEvent returns false when the default action was prevented.
    expect(fireEvent.click(screen.getByRole("button", { name: "Star prod" }))).toBe(false);
    await waitFor(() => expect(mockStar).toHaveBeenCalled());
    expect(onPageClick).not.toHaveBeenCalled();
    document.removeEventListener("click", onPageClick);
  });

  it("keeps the star as it was when the request fails", async () => {
    mockStar.mockRejectedValue(new Error("boom"));
    render(<WorkspaceStarButton organizationId="org-1" workspaceId="ws-1" workspaceName="prod" />);

    const button = screen.getByRole("button", { name: "Star prod" });
    fireEvent.click(button);

    await waitFor(() => expect(mockStar).toHaveBeenCalled());
    await waitFor(() => expect(button).not.toHaveClass("ant-btn-loading"));
    expect(button).toHaveAttribute("aria-pressed", "false");
  });
});
