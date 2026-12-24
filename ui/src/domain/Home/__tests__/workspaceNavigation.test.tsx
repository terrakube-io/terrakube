import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { findWorkspaceByName, resolveOrganization } from "@/modules/navigation/navigationService";
import App from "../App";

const org = "00000000-0000-4000-8000-000000000001";
const id = "00000000-0000-4000-8000-000000000002";
const internal = `/organizations/${org}/workspaces/${id}`;
const named = "/ui/organizations/test-org/workspaces/sample-workspace";

jest.mock("@/config/authConfig", () => ({
  useAuth: () => ({
    isAuthenticated: true,
    events: { addAccessTokenExpired: () => () => {}, addUserSignedOut: () => () => {} },
  }),
}));
jest.mock("@/modules/navigation/navigationService");
jest.mock("@/modules/navigation/CommandPalette", () => () => null);
jest.mock("@/modules/organizations/organizationService", () => ({
  listOrganizationSummaries: async () => [{ id: org, name: "test-org" }],
}));
jest.mock("@/modules/announcements/announcementService", () => ({
  fetchAnnouncementsForBanner: async () => ({ announcements: [], serverTimeMs: Date.now() }),
}));

// Keep the app's actual layout and routes, and observe the UUID location seen by its sidebar.
const mockSidebarMounted = jest.fn();
jest.mock(
  "@/components/layout/AppSidebar/AppSidebar",
  () =>
    function Sidebar() {
      const { useEffect } = jest.requireActual("react");
      const { useLocation } = jest.requireActual("react-router-dom");
      useEffect(() => {
        mockSidebarMounted();
      }, []);
      return <aside>{useLocation().pathname}</aside>;
    }
);

jest.mock("../../types.js", () => jest.requireActual("../../types"), { virtual: true });
jest.mock("../../Workspaces/Icons.jsx", () => jest.requireActual("../../Workspaces/Icons"), { virtual: true });
jest.mock("../../Workspaces/ResourceDrawer", () => ({ ResourceDrawer: () => null }));
jest.mock("../../Jobs/Details", () => ({ DetailsJob: ({ jobId }: { jobId: string }) => <p>run {jobId}</p> }));
jest.mock("@/hooks", () => ({ usePolling: jest.fn(), useJobStatusSubscription: jest.fn() }));
jest.mock("@/config/axiosConfig", () => ({
  __esModule: true,
  default: {
    get: async (url: string) => {
      if (url.split("?")[0] !== `organization/${org}/workspace/${id}`) return { data: { data: [] } };
      return {
        data: {
          data: {
            id,
            type: "workspace",
            attributes: { name: "sample-workspace", source: "https://github.com/example/repo.git", branch: "main" },
            relationships: { organization: { data: { id: org } } },
          },
          included: [
            { id: org, type: "organization", attributes: { name: "test-org" } },
            { id: "1", type: "history", attributes: { jobReference: "42", createdDate: "2026-11-11" } },
            { id: "42", type: "job", attributes: { title: "Example run", status: "completed", via: "UI" } },
          ],
        },
      };
    },
  },
}));

it("keeps the themed layout and workspace mounted when following named links under /ui/", async () => {
  jest.mocked(resolveOrganization).mockResolvedValue({ id: org, name: "test-org" });
  jest
    .mocked(findWorkspaceByName)
    .mockRejectedValueOnce(new Error("Request failed"))
    .mockResolvedValue({ id, name: "sample-workspace" });
  localStorage.setItem("terrakube-theme-mode", "dark");
  window._env_.REACT_APP_BASE_PATH = "/ui/";
  window.history.replaceState(null, "", named + "/states");
  render(<App />);
  const sidebar = screen.getByRole("complementary");
  expect(document.documentElement).toHaveAttribute("data-theme", "dark");
  const retry = await screen.findByRole("button", { name: /Try again/ });
  expect(sidebar).toBeInTheDocument();
  fireEvent.click(retry);

  const crumb = await screen.findByRole("link", { name: "sample-workspace" }, { timeout: 5000 });
  jest.mocked(resolveOrganization).mockClear();
  jest.mocked(findWorkspaceByName).mockClear();
  const follow = async (name: string, suffix: string) => {
    const link = await screen.findByRole("link", { name });
    expect(link).toHaveAttribute("href", named + suffix);
    fireEvent.click(link);
    await waitFor(() => expect(sidebar.textContent).toBe(internal + suffix));
    await waitFor(() => expect(window.location.pathname).toBe(named + suffix));
    expect(sidebar).toBeInTheDocument();
    expect(crumb).toBeInTheDocument();
    expect(mockSidebarMounted).toHaveBeenCalledTimes(1);
    expect(resolveOrganization).not.toHaveBeenCalled();
    expect(findWorkspaceByName).not.toHaveBeenCalled();
  };
  await follow("Run #42", "/runs/42");
  expect(await screen.findByText("run 42")).toBeInTheDocument();
  await follow("sample-workspace", "");
  await follow("View all runs", "/runs");
  await follow("Example run", "/runs/42");
  expect(await screen.findByText("run 42")).toBeInTheDocument();
  await follow("sample-workspace", "");
  await follow("See details", "/runs/42");
  expect(await screen.findByText("run 42")).toBeInTheDocument();
});
