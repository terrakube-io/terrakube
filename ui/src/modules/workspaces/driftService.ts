import { apiUrl } from "@/config/apiUrls";
import axiosInstance, { getErrorMessage } from "@/config/axiosConfig";
import { apiPost } from "@/modules/api/apiWrapper";
import { ApiResponse } from "@/modules/api/types";
import quoteRsql from "./utils/quoteRsql";
import { DRIFT_WINDOW_DAYS, createdWithin } from "./jobWindow";

export type DriftCheck = {
  id: string;
  createdDate?: string;
  result: "drift" | "clean" | "failed";
  add: number | null;
  change: number | null;
  destroy: number | null;
};

export function formatDriftCounts(add?: number | null, change?: number | null, destroy?: number | null): string | null {
  if (add == null || change == null || destroy == null) return null;
  return `+${add} ~${change} -${destroy}`;
}

export function formatDriftCountsAccessible(
  add?: number | null,
  change?: number | null,
  destroy?: number | null
): string | null {
  if (add == null || change == null || destroy == null) return null;
  return `${add} to add, ${change} to change, ${destroy} to destroy`;
}

export function getDriftErrorMessage(err: unknown, fallback: string): string {
  const serverMessage = (err as { response?: { data?: { message?: string } } })?.response?.data?.message;
  return serverMessage || getErrorMessage(err) || fallback;
}

export async function triggerDriftCheck(
  organizationId: string,
  workspaceId: string
): Promise<{ jobId: string; status: string }> {
  const origin = apiUrl("");
  const response = await axiosInstance.post(
    `${origin}/drift/v1/organization/${organizationId}/workspace/${workspaceId}/check`
  );
  return response.data;
}

export async function resumeDriftDetection(organizationId: string, workspaceId: string): Promise<void> {
  const origin = apiUrl("");
  await axiosInstance.post(`${origin}/drift/v1/organization/${organizationId}/workspace/${workspaceId}/resume`);
}

/**
 * The drift checks of a workspace, newest first: the scheduled plan-only runs the API marked as checks.
 * Only the last {@link DRIFT_WINDOW_DAYS} days are read. No first/after: Job's read permission is evaluated in memory, so Elide rejects them ("Cannot paginate job").
 */
export async function listDriftChecks(
  organizationId: string,
  workspaceId: string,
  limit = 10
): Promise<ApiResponse<DriftCheck[]>> {
  const body = {
    query: `query ($orgId: String!, $filter: String) {
      organization(ids: [$orgId]) { edges { node {
        job(sort: "-createdDate", filter: $filter) {
          edges { node { id createdDate driftResult planAdd planChange planDestroy } }
        }
      } } }
    }`,
    variables: {
      orgId: organizationId,
      filter: `workspace.id==${quoteRsql(workspaceId)};driftResult=isnull=false;${createdWithin(DRIFT_WINDOW_DAYS)}`,
    },
  };
  const result = await apiPost<unknown, any>("/graphql/api/v1", body, {
    dataWrapped: true,
    contentType: "application/json",
  });
  if (result.isError) {
    return { isError: true, responseCode: result.responseCode, error: result.error, data: undefined as never };
  }
  const edges = result.data?.organization?.edges?.[0]?.node?.job?.edges ?? [];
  return {
    isError: false,
    responseCode: result.responseCode,
    data: edges.slice(0, limit).map((edge: any) => ({
      id: String(edge.node.id),
      createdDate: edge.node.createdDate ?? undefined,
      result: edge.node.driftResult,
      add: edge.node.planAdd ?? null,
      change: edge.node.planChange ?? null,
      destroy: edge.node.planDestroy ?? null,
    })),
  };
}
