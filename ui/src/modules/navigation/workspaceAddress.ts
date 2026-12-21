import { createContext, useContext, useEffect } from "react";
import { type Location, useNavigate } from "react-router-dom";
import { withBasePath } from "@/config/basePath";
import { isOrgId } from "@/config/orgId";

// A nested router can render several workspace tabs at once. Only the page at
// the active router location should update the browser address.
export const WorkspaceLocation = createContext<Location | null>(null);

function namedWorkspacePath(org: string, workspace: string) {
  // These names collide with static routes or URL path normalization.
  if ([org, workspace].some((name) => !name || [".", ".."].includes(name) || /[/*]/.test(name))) return null;
  if (["create", "import"].includes(workspace.toLowerCase()) || isOrgId(org)) return null;
  return `/organizations/${encodeURIComponent(org)}/workspaces/${encodeURIComponent(workspace)}`;
}

export function useNamedWorkspacePath(organizationId: string, id?: string, orgName?: string, workspaceName?: string) {
  const location = useContext(WorkspaceLocation);
  const navigate = useNavigate();
  const idPath = `/organizations/${organizationId}/workspaces/${id}`;
  const namedPath = orgName && workspaceName ? namedWorkspacePath(orgName, workspaceName) : null;
  useEffect(() => {
    if (!location || !namedPath || !isOrgId(organizationId) || !isOrgId(id)) return;
    if (location.pathname === idPath || location.pathname.startsWith(idPath + "/")) {
      const mask = withBasePath(namedPath + location.pathname.slice(idPath.length));
      if (location.mask?.pathname !== mask) {
        navigate(
          { pathname: location.pathname, search: location.search, hash: location.hash },
          {
            replace: true,
            state: location.state,
            mask: { pathname: mask, search: location.search, hash: location.hash },
          }
        );
      }
    }
  }, [namedPath, organizationId, id, location, idPath, navigate]);

  return namedPath ?? idPath;
}
