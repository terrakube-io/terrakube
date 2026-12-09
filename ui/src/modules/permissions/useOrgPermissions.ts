import { apiUrl } from "@/config/apiUrls";
import { useEffect, useState } from "react";
import { useParams } from "react-router-dom";
import axiosInstance from "../../config/axiosConfig";

/**
 * Represents the full set of permissions returned by the
 * /access-token/v1/teams/permissions/organization/{orgId} endpoint.
 */
export interface OrgPermissionSet {
  manageState: boolean;
  manageWorkspace: boolean;
  manageModule: boolean;
  manageProvider: boolean;
  manageVcs: boolean;
  manageTemplate: boolean;
  manageCollection: boolean;
  manageJob: boolean;
  planJob: boolean;
  approveJob: boolean;
  managePermission: boolean;
  manageExecutionSettings: boolean;
  managePolicies: boolean;
  manageAnnouncements: boolean;
  superUser: boolean;
  // Which teams grant the access and the highest role among them, when the API says.
  grantedThrough?: string[];
  accessLevel?: string;
}

const defaultPermissions: OrgPermissionSet = {
  manageState: false,
  manageWorkspace: false,
  manageModule: false,
  manageProvider: false,
  manageVcs: false,
  manageTemplate: false,
  manageCollection: false,
  manageJob: false,
  planJob: false,
  approveJob: false,
  managePermission: false,
  manageExecutionSettings: false,
  managePolicies: false,
  manageAnnouncements: false,
  superUser: false,
};

/**
 * Hook that fetches organization-level permissions for the current user.
 * Uses the orgid from the URL params.
 *
 * Returns { permissions, loading } where permissions contains all the
 * granular boolean flags from the backend PermissionSet.
 */
export function useOrgPermissions(orgIdOverride?: string) {
  const { orgid } = useParams<{ orgid: string }>();
  const orgId = orgIdOverride ?? orgid;
  const [permissions, setPermissions] = useState<OrgPermissionSet>(defaultPermissions);
  const [loading, setLoading] = useState(true);

  useEffect(() => {
    if (!orgId) {
      setPermissions(defaultPermissions);
      setLoading(false);
      return;
    }

    let cancelled = false;
    setPermissions(defaultPermissions);
    setLoading(true);

    const url = `${apiUrl("")}/access-token/v1/teams/permissions/organization/${orgId}`;

    axiosInstance
      .get(url)
      .then((response) => {
        if (cancelled) return;
        setPermissions({
          manageState: response.data.manageState ?? false,
          manageWorkspace: response.data.manageWorkspace ?? false,
          manageModule: response.data.manageModule ?? false,
          manageProvider: response.data.manageProvider ?? false,
          manageVcs: response.data.manageVcs ?? false,
          manageTemplate: response.data.manageTemplate ?? false,
          manageCollection: response.data.manageCollection ?? false,
          manageJob: response.data.manageJob ?? false,
          planJob: response.data.planJob ?? false,
          approveJob: response.data.approveJob ?? false,
          managePermission: response.data.managePermission ?? false,
          manageExecutionSettings: response.data.manageExecutionSettings ?? false,
          managePolicies: response.data.managePolicies ?? response.data.managePermission ?? false,
          manageAnnouncements: response.data.manageAnnouncements ?? false,
          superUser: response.data.superUser ?? false,
          grantedThrough: response.data.grantedThrough ?? [],
          accessLevel: response.data.accessLevel ?? undefined,
        });
      })
      .catch(() => {
        // Keep default (all false) on error — user sees read-only UI
      })
      .finally(() => {
        if (!cancelled) {
          setLoading(false);
        }
      });

    return () => {
      cancelled = true;
    };
  }, [orgId]);

  return { permissions, loading };
}
