import { createContext, useContext, useEffect } from "react";
import type { Location, NavigateFunction } from "react-router-dom";
import { withBasePath } from "@/config/basePath";
import { isOrgId } from "@/config/orgId";

// A nested router can render several workspace tabs at once. Only the page at
// the active router location should update the browser address.
export const WorkspaceRouter = createContext<{ location: Location; navigate: NavigateFunction } | null>(null);

function namedWorkspacePath(org: string, workspace: string) {
  // These names collide with static routes or URL path normalization.
  if ([org, workspace].some((name) => !name || [".", ".."].includes(name) || /[/*]/.test(name))) return null;
  if (["create", "import"].includes(workspace.toLowerCase()) || isOrgId(org) || isOrgId(workspace)) return null;
  return `/organizations/${encodeURIComponent(org)}/workspaces/${encodeURIComponent(workspace)}`;
}

export type RunLink = (id: string) => { to: string; mask?: string };

export function useWorkspaceLink(organizationId: string, id?: string, orgName?: string, workspaceName?: string) {
  const router = useContext(WorkspaceRouter);
  const idPath = `/organizations/${organizationId}/workspaces/${id}`;
  const namedPath = orgName && workspaceName ? namedWorkspacePath(orgName, workspaceName) : null;
  useEffect(() => {
    if (!router || !namedPath || !isOrgId(organizationId) || !isOrgId(id)) return;
    const { location, navigate } = router;
    if (location.pathname !== idPath && !location.pathname.startsWith(idPath + "/")) return;
    const mask = withBasePath(namedPath + location.pathname.slice(idPath.length));
    if (location.mask?.pathname === mask) return;
    navigate(
      { pathname: location.pathname, search: location.search, hash: location.hash },
      {
        replace: true,
        state: location.state,
        mask: { pathname: mask, search: location.search, hash: location.hash },
      }
    );
  }, [namedPath, organizationId, id, router, idPath]);

  // Links expose the readable href, but navigating inside the app must keep the UUID params.
  return (suffix = "") => ({
    to: idPath + suffix,
    mask: namedPath ? namedPath + suffix : undefined,
  });
}
