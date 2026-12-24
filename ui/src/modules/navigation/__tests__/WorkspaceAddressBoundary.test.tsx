import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { createBrowserRouter, Outlet, RouterProvider, useLocation, useParams, useRoutes } from "react-router-dom";
import { useWorkspaceLink } from "../workspaceAddress";
import { workspacePage } from "@/domain/Home/pageKey";
import { WorkspaceAddressBoundary } from "../WorkspaceAddressBoundary";
import { findWorkspaceByName, resolveOrganization } from "../navigationService";

jest.mock("../navigationService");
const orgId = "00000000-0000-4000-8000-000000000001";
const workspaceId = "00000000-0000-4000-8000-000000000002";
const internal = `/organizations/${orgId}/workspaces/${workspaceId}`;
const named = "/organizations/example/workspaces/networking";
function Page() {
  const params = useParams();
  useWorkspaceLink(params.orgid!, params.id, "example", "networking");
  return <output>{JSON.stringify([params.orgid, params.id, useLocation().pathname])}</output>;
}
// A tab renders its own routes with a location override. Its inner navigator
// drops masks, so address changes must use the outer browser router.
function WorkspaceTab() {
  return useRoutes([{ path: ":id/states", element: <Page /> }], useLocation().pathname);
}

function open(path: string, base = "/", nested = false) {
  window._env_.REACT_APP_BASE_PATH = base;
  window.history.replaceState(null, "", path);
  const router = createBrowserRouter(
    [
      {
        element: (
          <WorkspaceAddressBoundary>
            <Outlet />
          </WorkspaceAddressBoundary>
        ),
        children: nested
          ? [{ path: "/organizations/:orgid/workspaces/*", element: <WorkspaceTab /> }]
          : ["runs/:runid", "states"].map((section) => ({
              path: "/organizations/:orgid/workspaces/:id/" + section,
              element: <Page />,
              handle: workspacePage,
            })),
      },
    ],
    { basename: base }
  );
  render(<RouterProvider router={router} />);
}
beforeEach(() => {
  jest.clearAllMocks();
  jest.mocked(resolveOrganization).mockResolvedValue({ id: orgId, name: "example" });
  jest.mocked(findWorkspaceByName).mockResolvedValue({ id: workspaceId, name: "networking" });
});
afterEach(() => {
  jest.restoreAllMocks();
  window._env_.REACT_APP_BASE_PATH = "/";
  window.history.replaceState(null, "", "/");
});
it.each(["runs/42", "states"])(
  "opens a shared %s link with UUID params and preserves the public address",
  async (section) => {
    const path = "/ui" + named + "/" + section + "?tab=logs#output";
    const replace = jest.spyOn(window.history, "replaceState");
    const push = jest.spyOn(window.history, "pushState");
    open(path, "/ui/");
    expect(await screen.findByRole("status")).toHaveTextContent(
      JSON.stringify([orgId, workspaceId, internal + "/" + section])
    );
    expect(findWorkspaceByName).toHaveBeenCalledWith(orgId, "networking");
    const writes = [...replace.mock.calls, ...push.mock.calls].map((call) => call[2]).filter(Boolean);
    expect(writes.length).toBeGreaterThan(0);
    expect(writes.every((url) => url === path)).toBe(true);
    expect(window.location.pathname + window.location.search + window.location.hash).toBe(path);
  }
);
it.each([true, false])("opens a legacy UUID link without a name lookup (nested router: %s)", async (nested) => {
  open(internal + "/states", "/", nested);
  expect(await screen.findByRole("status")).toHaveTextContent(workspaceId);
  await waitFor(() => expect(window.location.pathname).toBe(named + "/states"));
  expect(resolveOrganization).not.toHaveBeenCalled();
});
it.each(["organization", "workspace"])("shows the same rename guidance for a missing %s", async (missing) => {
  if (missing === "organization") jest.mocked(resolveOrganization).mockResolvedValue(null);
  else jest.mocked(findWorkspaceByName).mockResolvedValue(null);
  open(named + "/states");
  expect(await screen.findByText("Workspace not found")).toBeInTheDocument();
  expect(screen.getByText(/organization or workspace may have been renamed/i)).toBeInTheDocument();
  expect(screen.queryByText(workspaceId, { exact: false })).toBeNull();
});

it.each([
  [`/organizations/example/workspaces/${workspaceId}`, 1, 0],
  [`/organizations/${orgId}/workspaces/networking`, 0, 1],
] as const)("resolves only the name in %s", async (path, orgLookups, workspaceLookups) => {
  open(path + "/states");
  expect(await screen.findByRole("status")).toHaveTextContent(
    JSON.stringify([orgId, workspaceId, internal + "/states"])
  );
  await waitFor(() => expect(window.location.pathname).toBe(named + "/states"));
  expect(resolveOrganization).toHaveBeenCalledTimes(orgLookups);
  expect(findWorkspaceByName).toHaveBeenCalledTimes(workspaceLookups);
});

it("retries a failed lookup without leaving the shared link", async () => {
  jest.mocked(findWorkspaceByName).mockRejectedValueOnce(new Error("GraphQL request failed"));
  const path = named + "/runs/42?tab=logs#output";
  open(path);
  fireEvent.click(await screen.findByRole("button", { name: /Try again/ }));
  expect(await screen.findByRole("status")).toHaveTextContent(internal + "/runs/42");
  expect(findWorkspaceByName).toHaveBeenCalledTimes(2);
  expect(window.location.pathname + window.location.search + window.location.hash).toBe(path);
});
