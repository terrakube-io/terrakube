import { render } from "@testing-library/react";
import { JobStatus } from "@/domain/types";
import { statusColors } from "../workspaceStatusColors";
import { getWorkspaceStatusIcon } from "../workspaceStatusIcon";
import { getWorkspaceStatusText } from "../workspaceStatusText";

describe("a discarded run", () => {
  it("is neutral, not an error", () => {
    expect(statusColors[JobStatus.Rejected]).toBe("#6e6e6e");
    expect(statusColors[JobStatus.Failed]).toBe("var(--tk-status-error)");

    const { container } = render(getWorkspaceStatusIcon(JobStatus.Rejected));
    expect(container.querySelector(".anticon-minus-circle")).toBeInTheDocument();
    expect(getWorkspaceStatusText(JobStatus.Rejected)).toBe("Discarded");
  });
});
