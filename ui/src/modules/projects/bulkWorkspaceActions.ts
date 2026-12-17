import { mapWithLimit } from "@/modules/utils/mapWithLimit";
// The auxiliary client keeps a failure local: the default client would replace the whole page with the API error
// screen for one workspace that failed, hiding the per-workspace report below.
import { axiosAuxiliary } from "@/config/axiosConfig";
import { apiPost } from "@/modules/api/apiWrapper";
import quoteRsql from "@/modules/workspaces/utils/quoteRsql";
import workspaceService from "@/modules/workspaces/workspaceService";

export type BulkOutcome = { succeeded: string[]; failed: { id: string; reason: string }[] };

function reasonFor(error: any): string {
  const status = error?.response?.status;
  if (status === 403 || status === 404) return "You do not have permission to change this workspace or project";
  return error?.response?.data?.errors?.[0]?.detail ?? error?.message ?? "Unknown error";
}

// A bulk action on many workspaces must not start all its requests together.
const MAX_PARALLEL_CHANGES = 5;

type ProgressListener = (done: number, total: number) => void;
let progressListener: ProgressListener | undefined;

/** Hears how far the bulk change in flight has got. One bar is on screen at a time, so one listener is enough. */
export function onBulkProgress(listener: ProgressListener): () => void {
  progressListener = listener;
  return () => {
    if (progressListener === listener) progressListener = undefined;
  };
}

// Applies one change per workspace and reports each result, so one failure never hides the others.
async function runBulk(ids: string[], apply: (id: string) => Promise<void>): Promise<BulkOutcome> {
  let done = 0;
  progressListener?.(0, ids.length);
  const results = await mapWithLimit(ids, MAX_PARALLEL_CHANGES, async (id) => {
    try {
      return await apply(id);
    } finally {
      progressListener?.(++done, ids.length);
    }
  });
  const outcome: BulkOutcome = { succeeded: [], failed: [] };
  results.forEach((result, index) => {
    if (result.status === "fulfilled") outcome.succeeded.push(ids[index]);
    else outcome.failed.push({ id: ids[index], reason: reasonFor(result.reason) });
  });
  return outcome;
}

export function moveWorkspaces(orgId: string, ids: string[], projectId: string): Promise<BulkOutcome> {
  return runBulk(ids, (id) => workspaceService.assignWorkspaceToProject(orgId, id, projectId));
}

export function removeWorkspacesFromProject(orgId: string, ids: string[]): Promise<BulkOutcome> {
  return runBulk(ids, (id) => workspaceService.removeWorkspaceFromProject(orgId, id));
}

const JSON_API = { "Content-Type": "application/vnd.api+json" };

// Workspaces that already carry the tag are skipped, so applying it twice never duplicates a binding.
export function addTagToWorkspaces(
  orgId: string,
  workspaces: { id: string; tags?: { tagId: string }[] }[],
  tagId: string,
  value?: string
): Promise<BulkOutcome> {
  const needed = workspaces.filter((workspace) => !workspace.tags?.some((binding) => binding.tagId === tagId));
  return runBulk(
    needed.map((workspace) => workspace.id),
    async (id) => {
      await axiosAuxiliary.post(
        `organization/${orgId}/workspace/${id}/workspaceTag`,
        { data: { type: "workspacetag", attributes: { tagId, value: value?.trim() || null } } },
        { headers: JSON_API }
      );
    }
  );
}

export function setWorkspacesLocked(orgId: string, ids: string[], locked: boolean): Promise<BulkOutcome> {
  return runBulk(ids, async (id) => {
    await axiosAuxiliary.patch(
      `organization/${orgId}/workspace/${id}`,
      { data: { type: "workspace", id, attributes: { locked } } },
      { headers: JSON_API }
    );
  });
}

// One run per workspace from the chosen template, on the workspace's own branch. The runs are independent: a
// workspace that cannot start one (no permission, locked) fails alone and the rest still start.
export function planWorkspaces(orgId: string, ids: string[], templateId: string): Promise<BulkOutcome> {
  return runBulk(ids, async (id) => {
    await axiosAuxiliary.post(
      `organization/${orgId}/job`,
      {
        data: {
          type: "job",
          attributes: { templateReference: templateId, via: "UI" },
          relationships: { workspace: { data: { type: "workspace", id } } },
        },
      },
      { headers: JSON_API }
    );
  });
}

// hardViolations and softViolations are what the run's policy check found: a run with either is for a person to look at.
// add, change and destroy are what the plan of the run will do, null when the run has no plan summary (an older run).
export type WaitingRun = {
  jobId: string;
  workspaceId: string;
  hardViolations: number;
  softViolations: number;
  add: number | null;
  change: number | null;
  destroy: number | null;
};

export type PlanTotals = { add: number; change: number; destroy: number; withoutSummary: number };

// What approving these runs will do in all, and how many of them have no summary to count.
export function planTotals(runs: Pick<WaitingRun, "add" | "change" | "destroy">[]): PlanTotals {
  const totals: PlanTotals = { add: 0, change: 0, destroy: 0, withoutSummary: 0 };
  for (const run of runs) {
    if (run.add === null || run.change === null || run.destroy === null) {
      totals.withoutSummary += 1;
      continue;
    }
    totals.add += run.add;
    totals.change += run.change;
    totals.destroy += run.destroy;
  }
  return totals;
}

// The runs of these workspaces that are waiting for someone to approve them.
export async function findWaitingRuns(orgId: string, workspaceIds: string[]): Promise<WaitingRun[]> {
  if (workspaceIds.length === 0) return [];
  const ids = workspaceIds.map(quoteRsql).join(",");
  const body = {
    query: `query ($orgId: String!, $filter: String) {
      organization(ids: [$orgId]) { edges { node {
        job(filter: $filter) {
          edges { node {
            id
            planApprovalPending
            planAdd
            planChange
            planDestroy
            workspace { edges { node { id } } }
            policyEvaluation { edges { node { hardMandatoryViolations softMandatoryViolations } } }
          } }
        }
      } } }
    }`,
    variables: { orgId, filter: `status=='waitingApproval';workspace.id=in=(${ids})` },
  };
  const result = await apiPost<unknown, any>("/graphql/api/v1", body, {
    dataWrapped: true,
    contentType: "application/json",
  });
  if (result.isError) throw new Error(result.error?.message ?? "Runs waiting for approval could not be listed");
  const edges = result.data?.organization?.edges?.[0]?.node?.job?.edges ?? [];
  return edges
    .filter((edge: any) => !edge.node.planApprovalPending)
    .map((edge: any): WaitingRun => {
      const evaluations = (edge.node.policyEvaluation?.edges ?? []).map((each: any) => each.node);
      const sum = (key: string) => evaluations.reduce((total: number, each: any) => total + (each?.[key] ?? 0), 0);
      return {
        jobId: String(edge.node.id),
        workspaceId: edge.node.workspace?.edges?.[0]?.node?.id,
        hardViolations: sum("hardMandatoryViolations"),
        softViolations: sum("softMandatoryViolations"),
        add: edge.node.planAdd ?? null,
        change: edge.node.planChange ?? null,
        destroy: edge.node.planDestroy ?? null,
      };
    })
    .filter((run: WaitingRun) => Boolean(run.workspaceId));
}

export function approveRuns(orgId: string, jobIds: string[]): Promise<BulkOutcome> {
  return runBulk(jobIds, async (jobId) => {
    await axiosAuxiliary.patch(
      `organization/${orgId}/job/${jobId}`,
      { data: { type: "job", id: jobId, attributes: { status: "approved" } } },
      { headers: JSON_API }
    );
  });
}
