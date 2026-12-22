import { render, screen } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import { WorkspaceTabContext, type WorkspaceTab } from "@/modules/workspaces/tabs/WorkspaceTabContext";
import PageWrapper from "../PageWrapper";

jest.mock("@/hooks/useOrganizationName", () => ({ useOrganizationName: () => "acme" }));

const crumbs = [{ label: "acme", path: "/organizations/org-1/workspaces" }, { label: "Workspaces" }];

function renderInTab(tab: Partial<WorkspaceTab>) {
  const slot = document.createElement("div");
  document.body.appendChild(slot);
  const value: WorkspaceTab = { active: true, crumbSlot: slot, setTitle: jest.fn(), setManageState: jest.fn(), ...tab };
  render(
    <MemoryRouter initialEntries={["/organizations/org-1/workspaces"]}>
      <WorkspaceTabContext.Provider value={value}>
        <div data-testid="tab-pane">
          <PageWrapper title="infra" breadcrumbs={crumbs}>
            page body
          </PageWrapper>
        </div>
      </WorkspaceTabContext.Provider>
    </MemoryRouter>
  );
  return { slot, value };
}

describe("PageWrapper in a workspace tab", () => {
  // The previous test's page restores the title when it unmounts, after afterEach.
  beforeEach(() => {
    document.title = "";
  });

  it("puts the path of the tab on screen above the tabs and names the tab", () => {
    const { slot, value } = renderInTab({ active: true });

    expect(slot).toHaveTextContent("acme/Workspaces");
    expect(screen.getByTestId("tab-pane")).not.toHaveTextContent("acme/Workspaces");
    expect(value.setTitle).toHaveBeenCalledWith("infra");
    expect(document.title).toBe("infra · Terrakube");
  });

  it("leaves the path and the browser tab title to the tab on screen", () => {
    const { slot, value } = renderInTab({ active: false });

    expect(slot).toBeEmptyDOMElement();
    expect(screen.getByText("page body")).toBeInTheDocument();
    expect(value.setTitle).toHaveBeenCalledWith("infra");
    expect(document.title).toBe("");
  });

  it("shows no path below the tabs before the slot above them exists", () => {
    renderInTab({ active: true, crumbSlot: null });

    expect(screen.getByTestId("tab-pane")).not.toHaveTextContent("acme/Workspaces");
    expect(screen.getByText("page body")).toBeInTheDocument();
  });
});
