import { JobStatus } from "../../domain/types";

/** A tag on a workspace. Key-only tags keep the value empty. */
export type WorkspaceTagBinding = {
  tagId: string;
  value?: string | null;
};

/** One row of the tag filter: a key, optionally narrowed to a value. */
export type WorkspaceTagFilter = {
  tagId: string;
  value?: string;
};

export type WorkspaceListItem = {
  id: string;
  lastRun?: string;
  lastStatus?: JobStatus;
  name: string;
  description?: string;
  branch?: string;
  iacType: string;
  source: string;
  normalizedSource?: string;
  terraformVersion?: string;
  tags?: WorkspaceTagBinding[];
  projectId?: string;
  projectName?: string;
  locked?: boolean;
  /** "drifted" when the last drift check found changes. */
  driftStatus?: string;
  policyComplianceStatus?: string;
  currentMonthlyCost?: number | null;
  costCurrency?: string | null;
  costUpdatedAt?: string | null;
  /** The id of the caller's star on this workspace, when they starred it. */
  favoriteId?: string;
};

export type ListWorkspacesResponse = {
  organizationId: string;
  organizationName: string;
  workspaces: WorkspaceListItem[];
};

export type WorkspacePageInfo = {
  endCursor?: string;
  hasNextPage: boolean;
  totalRecords: number;
};

export type WorkspacePageResponse = {
  organizationName: string;
  workspaces: WorkspaceListItem[];
  pageInfo: WorkspacePageInfo;
  statusCounts: Record<string, number>;
  policyCounts: Record<string, number>;
};

export type WorkspacePageRequest = {
  organizationId: string;
  first: number;
  after: number;
  search?: string;
  status?: string;
  policyStatus?: string;
  /** Only the workspaces whose last drift check found changes. */
  drift?: boolean;
  /** Only the workspaces this user (by email) starred. */
  starredBy?: string;
  tagFilters?: WorkspaceTagFilter[];
  projectId?: string | null;
  sort:
    | "name_asc"
    | "name_desc"
    | "lastRun_desc"
    | "lastRun_asc"
    | "status"
    | "source_asc"
    | "source_desc"
    | "terraformVersion_asc"
    | "terraformVersion_desc"
    | "cost_desc"
    | "cost_asc";
};
