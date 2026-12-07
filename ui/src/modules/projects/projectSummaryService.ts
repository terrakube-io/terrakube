import { Delivery, DeliveryJob, JOB_READ_CAP, summarizeDelivery } from "./deliveryStats";
import axiosInstance from "@/config/axiosConfig";
import { apiPost } from "@/modules/api/apiWrapper";
import { ApiResponse } from "@/modules/api/types";
import containsFilter from "@/modules/workspaces/utils/containsFilter";
import { ProjectSummaryModel } from "@/domain/types";
import quoteRsql from "@/modules/workspaces/utils/quoteRsql";

export type ProjectSummaryQuery = {
  filter?: string;
  search?: string;
  attentionOnly?: boolean;
  // One of the filter chips, and the caller's groups for "My projects".
  chip?: "all" | "attention" | "mine" | "empty" | "stale";
  groups?: string[];
  sort: string;
  page: number;
  pageSize: number;
};

export type ProjectSummaryPage = {
  items: ProjectSummaryModel[];
  totalRecords: number;
};

export const STALE_DAYS = 90;

// The filter behind each chip. "My projects" with no groups matches nothing rather than everything.
export function chipFilter(chip: ProjectSummaryQuery["chip"], groups: string[] = []): string | undefined {
  switch (chip) {
    case "attention":
      return "attentionCount=gt=0";
    case "mine":
      return groups.length ? `projectAccess.name=in=(${groups.map(quoteRsql).join(",")})` : "workspaceCount<0";
    case "empty":
      return "workspaceCount==0";
    case "stale":
      // A project whose workspaces never ran has no last run at all, and `lt` does not match a NULL.
      return `(lastRunAt=lt=${new Date(Date.now() - STALE_DAYS * 24 * 60 * 60 * 1000).toISOString()},lastRunAt=isnull=true);workspaceCount=gt=0`;
    default:
      return undefined;
  }
}

export function buildProjectSummaryFilter(
  query: Pick<ProjectSummaryQuery, "search" | "attentionOnly" | "chip" | "groups">
): string {
  const parts: string[] = [];
  const search = query.search?.trim();
  if (search) {
    const value = containsFilter(search);
    if (value) parts.push(`(name=ini=${value},description=ini=${value})`);
  }
  if (query.attentionOnly) parts.push("attentionCount=gt=0");
  const chip = chipFilter(query.chip, query.groups);
  if (chip) parts.push(chip);
  return parts.join(";");
}

// The databases disagree on where a null sorts, so a project that never ran would lead the list on one and trail it on
// another. Sorting by hasRun first puts those projects last, whichever way the last run is ordered.
export function withNeverRunLast(sort: string): string {
  return sort
    .split(",")
    .flatMap((term) => (term.slice(1) === "lastRunAt" ? ["-hasRun", term] : [term]))
    .join(",");
}

// Server-side paged and sorted list. Always sends "after" because Elide rejects "first" without it.
export async function listProjectSummaries(
  organizationId: string,
  query: ProjectSummaryQuery
): Promise<ApiResponse<ProjectSummaryPage>> {
  // Elide rejects a null filter variable, so the argument is left out when there is nothing to filter.
  const filter = query.filter ?? buildProjectSummaryFilter(query);
  const body = {
    query: `query ProjectSummaries($orgId: String!, $first: StringOrInt, $after: StringOrInt, $sort: String${filter ? ", $filter: String" : ""}) {
      organization(ids: [$orgId]) {
        edges {
          node {
            projectSummary(first: $first, after: $after, sort: $sort${filter ? ", filter: $filter" : ""}) {
              edges {
                node {
                  id name description ownerTeam workspaceCount completedCount failedCount runningCount queuedCount
                  waitingApprovalCount neverRunCount nonCompliantCount hardViolationCount softViolationCount compliantCount exemptedCount lockedCount attentionCount driftedCount cliDrivenCount vcsDrivenCount noRunStatusCount lastRunAt queuedJobCount queuedSince teamCount
                }
              }
              pageInfo { totalRecords }
            }
          }
        }
      }
    }`,
    variables: {
      orgId: organizationId,
      first: String(query.pageSize),
      after: String((query.page - 1) * query.pageSize),
      sort: withNeverRunLast(query.sort),
      ...(filter ? { filter } : {}),
    },
  };

  const tempData = await apiPost<unknown, any>("/graphql/api/v1", body, {
    dataWrapped: true,
    contentType: "application/json",
  });

  if (tempData.isError) {
    return {
      isError: true,
      responseCode: tempData.responseCode,
      error: tempData.error,
      data: { items: [], totalRecords: 0 },
    };
  }

  const connection = tempData.data?.organization?.edges?.[0]?.node?.projectSummary;
  const items: ProjectSummaryModel[] = (connection?.edges ?? []).map((edge: any) => ({
    ...edge.node,
    description: edge.node.description ?? undefined,
    lastRunAt: edge.node.lastRunAt ?? undefined,
    queuedSince: edge.node.queuedSince ?? undefined,
  }));

  return {
    isError: false,
    responseCode: tempData.responseCode,
    data: { items, totalRecords: connection?.pageInfo?.totalRecords ?? items.length },
  };
}

export async function getProjectSummary(
  organizationId: string,
  projectId: string
): Promise<ApiResponse<ProjectSummaryModel | null>> {
  const result = await listProjectSummaries(organizationId, {
    filter: `id==${quoteRsql(projectId)}`,
    sort: "+name",
    page: 1,
    pageSize: 1,
  });
  if (result.isError) {
    return { isError: true, responseCode: result.responseCode, error: result.error, data: null };
  }
  return { isError: false, responseCode: result.responseCode, data: result.data?.items[0] ?? null };
}

export type ProjectIndexCounts = { all: number; attention: number; mine: number; empty: number; stale: number };

// The numbers on the filter chips, in one request: each is the total of a differently filtered, one-row page.
export async function getProjectIndexCounts(
  organizationId: string,
  groups: string[]
): Promise<ApiResponse<ProjectIndexCounts>> {
  // The filters travel as variables: the groups are names the identity provider chose, and quoting them inside the
  // query text would mean escaping twice.
  const filters: Record<string, string | undefined> = {
    all: undefined,
    attention: chipFilter("attention"),
    ...(groups.length ? { mine: chipFilter("mine", groups) } : {}),
    empty: chipFilter("empty"),
    stale: chipFilter("stale"),
  };
  const aliases = Object.keys(filters);
  const filtered = aliases.filter((alias) => filters[alias]);
  const count = (alias: string) =>
    `${alias}: projectSummary(first: "1", after: "0"${filters[alias] ? `, filter: $${alias}` : ""}) { pageInfo { totalRecords } }`;
  const body = {
    query: `query ($orgId: String!${filtered.map((alias) => `, $${alias}: String`).join("")}) {
      organization(ids: [$orgId]) { edges { node {
        ${aliases.map(count).join("\n        ")}
      } } }
    }`,
    variables: {
      orgId: organizationId,
      ...Object.fromEntries(filtered.map((alias) => [alias, filters[alias]])),
    },
  };
  const result = await apiPost<unknown, any>("/graphql/api/v1", body, {
    dataWrapped: true,
    contentType: "application/json",
  });
  const empty: ProjectIndexCounts = { all: 0, attention: 0, mine: 0, empty: 0, stale: 0 };
  if (result.isError) return { isError: true, responseCode: result.responseCode, error: result.error, data: empty };
  const node = result.data?.organization?.edges?.[0]?.node ?? {};
  const total = (alias: string) => node[alias]?.pageInfo?.totalRecords ?? 0;
  return {
    isError: false,
    responseCode: result.responseCode,
    data: {
      all: total("all"),
      attention: total("attention"),
      mine: total("mine"),
      empty: total("empty"),
      stale: total("stale"),
    },
  };
}

// The workspaces that are in no project, rolled up like a project so the index can show them as one entry.
export async function getUnassignedSummary(organizationId: string): Promise<ApiResponse<ProjectSummaryModel>> {
  const base = "project=isnull=true";
  const count = (alias: string, extra?: string) =>
    `${alias}: workspace(first: "1", after: "0", filter: "${extra ? `${base};${extra}` : base}") { pageInfo { totalRecords } }`;
  const body = {
    query: `query ($orgId: String!) {
      organization(ids: [$orgId]) { edges { node {
        ${count("total")}
        ${count("completed", "lastJobStatus=in=('completed','noChanges')")}
        ${count("failed", "lastJobStatus=='failed'")}
        ${count("running", "lastJobStatus=='running'")}
        ${count("queued", "lastJobStatus=in=('pending','approved','queue')")}
        ${count("waiting", "lastJobStatus=='waitingApproval'")}
        ${count("never", "(lastJobStatus=='NeverExecuted',lastJobStatus=isnull=true)")}
        ${count("nonCompliant", "policyComplianceStatus=='NON_COMPLIANT'")}
        ${count("compliant", "policyComplianceStatus=='COMPLIANT'")}
        ${count("locked", "locked==true")}
        ${count("drifted", "driftStatus=='drifted'")}
        ${count("attention", "(lastJobStatus=in=('failed','waitingApproval'),policyComplianceStatus=='NON_COMPLIANT',driftStatus=='drifted')")}
        ${count("cli", "branch=='remote-content';vcs=isnull=true;ssh=isnull=true")}
        ${count("noStatus", "branch=='remote-content';vcs=isnull=true;ssh=isnull=true;executionMode==local;lastJobStatus=='NeverExecuted'")}
        latest: workspace(first: "1", after: "0", sort: "-lastJobDate", filter: "${base};lastJobDate=isnull=false") { edges { node { lastJobDate } } }
      } } }
    }`,
    variables: { orgId: organizationId },
  };
  const result = await apiPost<unknown, any>("/graphql/api/v1", body, {
    dataWrapped: true,
    contentType: "application/json",
  });
  const blank: ProjectSummaryModel = {
    id: "unassigned",
    name: "Unassigned",
    description: "Workspaces with no project",
    workspaceCount: 0,
    completedCount: 0,
    failedCount: 0,
    runningCount: 0,
    queuedCount: 0,
    waitingApprovalCount: 0,
    neverRunCount: 0,
    nonCompliantCount: 0,
    hardViolationCount: 0,
    softViolationCount: 0,
    compliantCount: 0,
    exemptedCount: 0,
    queuedJobCount: 0,
    lockedCount: 0,
    driftedCount: 0,
    attentionCount: 0,
    driftedCount: 0,
    cliDrivenCount: 0,
    vcsDrivenCount: 0,
    noRunStatusCount: 0,
    teamCount: 0,
  };
  if (result.isError) return { isError: true, responseCode: result.responseCode, error: result.error, data: blank };
  const node = result.data?.organization?.edges?.[0]?.node ?? {};
  const total = (alias: string) => node[alias]?.pageInfo?.totalRecords ?? 0;
  return {
    isError: false,
    responseCode: result.responseCode,
    data: {
      ...blank,
      workspaceCount: total("total"),
      completedCount: total("completed"),
      failedCount: total("failed"),
      runningCount: total("running"),
      queuedCount: total("queued"),
      waitingApprovalCount: total("waiting"),
      neverRunCount: total("never"),
      nonCompliantCount: total("nonCompliant"),
      compliantCount: total("compliant"),
      lockedCount: total("locked"),
      driftedCount: total("drifted"),
      attentionCount: total("attention"),
      driftedCount: total("drifted"),
      cliDrivenCount: total("cli"),
      vcsDrivenCount: total("total") - total("cli"),
      noRunStatusCount: total("noStatus"),
      lastRunAt: node.latest?.edges?.[0]?.node?.lastJobDate ?? undefined,
    },
  };
}

// The runs a project's workspaces started in the last days, for the delivery numbers. Job's read permission is
// evaluated in memory, so Elide rejects first/after ("Cannot paginate job"): the window and its default cap bound it.
const NEAR_CAP = 0.9;

export type DeliveryWithPrevious = Delivery & {
  /** The same numbers for the window before this one, or null when it was not read whole. */
  previous: Delivery | null;
};

export async function getDelivery(
  organizationId: string,
  projectId: string,
  days = 30
): Promise<ApiResponse<DeliveryWithPrevious>> {
  // Two windows are read at once: the one asked for, and the one before it, so the numbers have a baseline.
  const dayMs = 24 * 60 * 60 * 1000;
  const windowStart = Date.now() - days * dayMs;
  const since = new Date(windowStart - days * dayMs).toISOString();
  const body = {
    query: `query ($orgId: String!, $filter: String) {
      organization(ids: [$orgId]) { edges { node {
        job(sort: "-createdDate", filter: $filter) {
          edges { node { status createdDate updatedDate approvedAt } }
        }
      } } }
    }`,
    variables: {
      orgId: organizationId,
      filter: `workspace.project.id==${quoteRsql(projectId)};createdDate=ge=${since}`,
    },
  };
  const result = await apiPost<unknown, any>("/graphql/api/v1", body, {
    dataWrapped: true,
    contentType: "application/json",
  });
  if (result.isError) {
    return { isError: true, responseCode: result.responseCode, error: result.error, data: undefined as never };
  }
  const connection = result.data?.organization?.edges?.[0]?.node?.job;
  const all: DeliveryJob[] = (connection?.edges ?? []).map((edge: any) => edge.node);
  // A run without a usable start is in neither window: it must not pad the earlier one.
  const windows = all.map((job) => ({ job, at: job.createdDate ? new Date(job.createdDate).getTime() : NaN }));
  const jobs = windows.filter(({ at }) => Number.isFinite(at) && at >= windowStart).map(({ job }) => job);
  const earlier = windows
    .filter(({ at }) => Number.isFinite(at) && at < windowStart && at >= windowStart - days * dayMs)
    .map(({ job }) => job);
  // Job cannot be paged, and the newest runs come first. A read that came back with the cap's worth of rows was cut
  // short at its oldest end: that is the earlier window, unless it did not even reach back to it.
  // Elide checks who may read a job after the rows are read, so a read that was cut at the cap can come back with a few
  // rows less than the cap. Anything near the cap is therefore treated as cut. The exact answer is a count from the
  // server, and Job cannot give one.
  const capped = all.length >= JOB_READ_CAP * NEAR_CAP;
  const current = summarizeDelivery(jobs, jobs.length, capped && earlier.length === 0 ? jobs.length : undefined);
  return {
    isError: false,
    responseCode: result.responseCode,
    // A window with no runs is a result too: 40 runs against none is the comparison that matters.
    data: { ...current, previous: capped ? null : summarizeDelivery(earlier, earlier.length) },
  };
}

export async function getCurrentGroups(): Promise<string[]> {
  const url = `${new URL(window._env_.REACT_APP_TERRAKUBE_API_URL).origin}/access-token/v1/teams/current-teams`;
  const response = await axiosInstance.get(url);
  return response.data?.groups ?? [];
}

export type ProjectWorkspaceBrief = {
  id: string;
  name: string;
  lastJobStatus: string;
  lastJobDate?: string;
  policyComplianceStatus?: string;
  driftStatus?: string | null;
  driftAdd?: number | null;
  driftChange?: number | null;
  driftDestroy?: number | null;
  driftJobId?: number | null;
};

export type AttentionWorkspace = ProjectWorkspaceBrief;

// The first few workspaces of a project matching an extra filter, newest run first.
async function listProjectWorkspaceBriefs(
  organizationId: string,
  projectId: string,
  extraFilter: string | null,
  limit = 5
): Promise<ApiResponse<ProjectWorkspaceBrief[]>> {
  const body = {
    query: `query ($orgId: String!, $first: StringOrInt, $filter: String) {
      organization(ids: [$orgId]) {
        edges { node { workspace(first: $first, after: "0", sort: "-lastJobDate", filter: $filter) {
          edges { node { id name lastJobStatus lastJobDate policyComplianceStatus driftStatus driftAdd driftChange driftDestroy driftJobId } }
        } } }
      }
    }`,
    variables: {
      orgId: organizationId,
      first: String(limit),
      filter: `project.id==${quoteRsql(projectId)}${extraFilter ? `;${extraFilter}` : ""}`,
    },
  };
  const result = await apiPost<unknown, any>("/graphql/api/v1", body, {
    dataWrapped: true,
    contentType: "application/json",
  });
  if (result.isError) {
    return { isError: true, responseCode: result.responseCode, error: result.error, data: [] };
  }
  const edges = result.data?.organization?.edges?.[0]?.node?.workspace?.edges ?? [];
  return {
    isError: false,
    responseCode: result.responseCode,
    data: edges.map((edge: any) => ({
      id: edge.node.id,
      name: edge.node.name,
      lastJobStatus: edge.node.lastJobStatus,
      lastJobDate: edge.node.lastJobDate ?? undefined,
      policyComplianceStatus: edge.node.policyComplianceStatus ?? undefined,
      driftStatus: edge.node.driftStatus ?? null,
      driftAdd: edge.node.driftAdd ?? null,
      driftChange: edge.node.driftChange ?? null,
      driftDestroy: edge.node.driftDestroy ?? null,
      driftJobId: edge.node.driftJobId ?? null,
    })),
  };
}

// Failed, waiting for approval, breaking policy, or drifted.
export function listAttentionWorkspaces(organizationId: string, projectId: string, limit = 5) {
  return listProjectWorkspaceBriefs(
    organizationId,
    projectId,
    "(lastJobStatus=in=('failed','waitingApproval'),policyComplianceStatus=='NON_COMPLIANT',driftStatus=='drifted')",
    limit
  );
}

// Workspaces that have run, most recent first.
export function listRecentWorkspaces(organizationId: string, projectId: string, limit = 5) {
  return listProjectWorkspaceBriefs(organizationId, projectId, "lastJobStatus!='NeverExecuted'", limit);
}
