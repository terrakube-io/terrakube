import { render, screen } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import PageWrapper from "../PageWrapper";

jest.mock("@/hooks/useOrganizationName", () => ({ useOrganizationName: () => "acme" }));

describe("PageWrapper breadcrumbs", () => {
  it("renders crumbs that link to the same page without duplicate React keys", () => {
    // The workspace page links both the organization crumb and "Workspaces" to the workspace list.
    const errors = jest.spyOn(console, "error").mockImplementation(() => {});
    try {
      render(
        <MemoryRouter initialEntries={["/organizations/org-1/workspaces/ws-1"]}>
          <PageWrapper
            title="networking"
            breadcrumbs={[
              { label: "acme", path: "/organizations/org-1/workspaces" },
              { label: "Workspaces", path: "/organizations/org-1/workspaces" },
              { label: "networking", path: "/organizations/org-1/workspaces/ws-1" },
              { label: "Overview" },
            ]}
          >
            body
          </PageWrapper>
        </MemoryRouter>
      );

      expect(screen.getByRole("link", { name: "Workspaces" })).toBeInTheDocument();
      expect(errors.mock.calls.flat().join(" ")).not.toMatch(/same key/);
    } finally {
      errors.mockRestore();
    }
  });
});
