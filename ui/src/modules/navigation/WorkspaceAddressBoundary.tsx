import { useEffect, useMemo, useState, type ReactNode } from "react";
import { useLocation, useMatch, useNavigate } from "react-router-dom";
import { isOrgId } from "@/config/orgId";
import { withBasePath } from "@/config/basePath";
import LoadingFallback from "@/components/feedback/LoadingFallback";
import { ErrorState } from "@/components/feedback/ErrorState";
import { WorkspaceRouter } from "./workspaceAddress";
import { findWorkspaceByName, resolveOrganization } from "./navigationService";

function ResolveNames({ org, workspace }: { org: string; workspace: string }) {
  const [error, setError] = useState<number>();
  const location = useLocation();
  const navigate = useNavigate();
  useEffect(() => {
    let active = true;
    async function lookup() {
      const organization = await resolveOrganization(org);
      const found = organization && (await findWorkspaceByName(organization.id, workspace));
      if (!active) return;
      if (!organization || !found) {
        setError(404);
        return;
      }
      const segments = location.pathname.split("/");
      segments[2] = organization.id;
      segments[4] = found.id;
      const { search, hash, state } = location;
      await navigate(
        { pathname: segments.join("/"), search, hash },
        {
          replace: true,
          state,
          mask: { pathname: withBasePath(location.pathname), search, hash },
        }
      );
    }
    lookup().catch(() => {
      if (active) setError(503);
    });
    return () => {
      active = false;
    };
  }, [org, workspace, location, navigate]);
  if (error === 404) {
    return (
      <ErrorState
        status={404}
        title="Workspace not found"
        message="The organization or workspace may have been renamed or removed, or you may not have access. Check the current names or ask for an updated link."
      />
    );
  }
  return error ? <ErrorState status={error} /> : <LoadingFallback />;
}

// A shared name URL resolves before any workspace or shell component sees the params.
// React Router retains the readable URL in history while useParams() exposes UUIDs.
export function WorkspaceAddressBoundary({ children }: { children: ReactNode }) {
  const location = useLocation();
  const navigate = useNavigate();
  const router = useMemo(() => ({ location, navigate }), [location, navigate]);
  const match = useMatch("/organizations/:orgid/workspaces/:id/*");
  const { orgid, id } = match?.params ?? {};
  if (orgid && id && !["create", "import"].includes(id.toLowerCase()) && !(isOrgId(orgid) && isOrgId(id))) {
    return <ResolveNames key={JSON.stringify([orgid, id])} org={orgid} workspace={id} />;
  }
  return <WorkspaceRouter.Provider value={router}>{children}</WorkspaceRouter.Provider>;
}
