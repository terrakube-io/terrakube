// Shared

import { AuditFieldBase } from "@/modules/types";
import type { VersionStatusValue } from "@/components/modals/VersionStatusModal";
import { NotificationEventType } from "./generated/apiResources";

export type RelationshipItem = {
  data: { type: string; id: string };
};
export type RelationshipArray = {
  data: RelationshipItem[];
};
export type IncludedItem<T> = {
  type: string;
} & T;
export type TofuRelease = {
  tag_name: string;
};

export type AttributeWrapped<T> = {
  id: string;
  attributes: T;
};

/**
 * A resource narrowed to the attributes a `fields[type]=...` query parameter asked for.
 *
 * Naming any field for a type also suppresses that resource's `relationships` block, so both are
 * removed here. Prefer deriving this through {@link sparseFields} rather than writing it directly,
 * so the shape cannot disagree with the request that produced it.
 */
export type Sparse<T extends { attributes: object }, K extends keyof T["attributes"]> = Omit<
  T,
  "attributes" | "relationships"
> & {
  attributes: Pick<T["attributes"], K>;
};

declare const RESOURCE: unique symbol;

/** A `fields[type]=...` query fragment that carries the resource shape it produces. */
export type FieldSet<R> = string & { readonly [RESOURCE]: R };

/** The resource shape a {@link FieldSet} yields. */
export type SparseOf<F> = F extends FieldSet<infer R> ? R : never;

type AttributeName<T extends { attributes: object }> = keyof T["attributes"] & string;

/**
 * Builds a `fields[type]=...` fragment and the response shape it produces from one field list, so
 * the two cannot drift. Interpolates into a URL as an ordinary string.
 *
 *     const ORGANIZATION_FIELDS = sparseFields<Organization>("organization")("name");
 *     type SparseOrganization = SparseOf<typeof ORGANIZATION_FIELDS>;
 *     axiosInstance.get(`organization/${id}?${ORGANIZATION_FIELDS}`);
 *
 * Field names are checked against the resource, so a typo fails to compile rather than reaching the
 * server and quietly returning a resource without it. Applied in two calls because TypeScript
 * cannot infer the field list while the resource type is given explicitly.
 */
export function sparseFields<T extends { attributes: object }>(type: string) {
  return <const K extends readonly AttributeName<T>[]>(...fields: K): FieldSet<Sparse<T, K[number]>> =>
    `fields[${type}]=${fields.join(",")}` as FieldSet<Sparse<T, K[number]>>;
}

// Organization
export type Organization = {
  id: string;
  attributes: OrganizationAttributes;
};

export type OrganizationAttributes = {
  description?: string;
  name: string;
  executionMode?: string;
  default_project_id?: string | null;
  icon?: string;
  projectLandingTab?: string;
  managedInCodeRepository?: string;
  managedInCodeMode?: string;
  prApplyMinRequirement?: PrApplyRequirement;
  workspaceCount?: number;
  workspaceStatusCounts?: Record<string, number>;
};

export type ApiResponse<T> = {
  data: T;
};

export type FlatOrganization = {
  id: string;
} & OrganizationAttributes;

// Templates

export type Template = {
  id: string;
  attributes: TemplateAttributes;
};
export type TemplateAttributes = {
  name: string;
  description: string;
  tcl: string;
  image: string;
  color?: string;
};

// Jobs
export type Job = {
  id: string;
  attributes: JobAttributes;
  relationships?: {
    organization?: { data?: { id: string } };
    workspace?: { data?: { id: string } };
  };
};

export enum JobStatus {
  Pending = "pending",
  WaitingApproval = "waitingApproval",
  Approved = "approved",
  Queue = "queue",
  Running = "running",
  Completed = "completed",
  NoChanges = "noChanges",
  NotExecuted = "notExecuted",
  Rejected = "rejected",
  Cancelled = "cancelled",
  Failed = "failed",
  Unknown = "unknown",
  NeverExecuted = "NeverExecuted",
}

export enum JobVia {
  Ui = "UI",
  Cli = "CLI",
  Github = "Github",
  Gitlab = "Gitlab",
  Bitbucket = "Bitbucket",
  AzureDevops = "AzureDevops",
  Schedule = "Schedule",
  WorkspaceDrift = "WorkspaceDrift",
  WorkspaceDriftRemediate = "WorkspaceDriftRemediate",
  RunTrigger = "RunTrigger",
}

export const formatJobVia = (via?: JobVia | string): string => {
  if (!via) {
    return "UI";
  }
  switch (via) {
    case JobVia.Github:
    case "Github":
      return "GitHub";
    case JobVia.Gitlab:
    case "Gitlab":
    case "GitLab":
      return "GitLab";
    case JobVia.Bitbucket:
    case "Bitbucket":
      return "Bitbucket";
    case JobVia.AzureDevops:
    case "AzureDevops":
    case "Azure DevOps":
      return "Azure DevOps";
    case JobVia.Cli:
    case "CLI":
      return "CLI";
    case JobVia.Schedule:
    case "Schedule":
      return "Schedule";
    case JobVia.WorkspaceDrift:
    case "WorkspaceDrift":
      return "Drift detection";
    case JobVia.WorkspaceDriftRemediate:
    case "WorkspaceDriftRemediate":
      return "Drift remediation";
    case JobVia.Ui:
    case "UI":
      return "UI";
    case JobVia.RunTrigger:
    case "RunTrigger":
      return "Run Trigger";
    default:
      return via;
  }
};

export type JobAttributes = {
  planDurationMs?: number | null;
  applyDurationMs?: number | null;
  status: JobStatus;
  via: JobVia;
  output: string;
  approvalTeam: string;
  approvedBy?: string | null;
  approvedAt?: string | null;
  commitId: string;
  prNumber?: number;
  prCommentError?: string;
  /** Names (never values) of the per-job Terraform variables the run was created with. */
  variableNames?: string[] | null;
  /** Set only on a run started by a run trigger: the upstream run that fired it. */
  triggeredByJobId?: number;
  /** How many triggered runs deep this one is. Zero for a run nobody triggered. */
  cascadeDepth?: number;
  /** What the plan adds, changes and destroys. Null for a plan that has no summary (older, or failed). */
  planAdd?: number | null;
  planChange?: number | null;
  planDestroy?: number | null;
  /** "drift", "clean", or "failed" for a run that was a drift check, empty for every other run. */
  driftResult?: "drift" | "clean" | "failed" | null;
} & AuditFieldBase;

/** Output-delivery outcome of a step, tracked apart from whether the step itself succeeded. */
export type StepDeliveryState = "ACKED" | "SPOOLED" | "RECOVERED" | "EXPIRED" | "NOT_DURABLE";

export type JobStep = {
  executionDurationMs?: number | null;
  executionPhase?: "plan" | "apply" | null;
  id: string;
  name: string;
  stepNumber: number;
  status: JobStatus;
  output: string;
  outputLog: string;
  /**
   * Whether this step's final structured output reached durable storage (#3692). Absent when the
   * API predates the field.
   */
  deliveryState?: StepDeliveryState;
};
export type FlatJob = {
  planDurationMs?: number | null;
  applyDurationMs?: number | null;
  id: string;
  title: string;
  status: JobStatus;
  latestChange: string;
  commitId?: string;
  createdBy: string;
  approvedBy?: string | null;
  approvedAt?: string | null;
  approvalTeam?: string | null;
  via?: JobVia;
  prNumber?: number;
  prCommentError?: string;
  /** Names (never values) of the per-job Terraform variables the run was created with. */
  variableNames?: string[] | null;
  createdDate?: string;
  updatedDate?: string;
  templateReference?: string;
  planAdd?: number | null;
  planChange?: number | null;
  planDestroy?: number | null;
  driftResult?: "drift" | "clean" | "failed" | null;
};
// VCS

export enum VcsType {
  UNKNOWN = "UNKNOWN",
  GITHUB = "GITHUB",
  GITLAB = "GITLAB",
  BITBUCKET = "BITBUCKET",
  AZURE_DEVOPS = "AZURE_DEVOPS",
  AZURE_SP_MI = "AZURE_SP_MI",
  PUBLIC = "PUBLIC",
}

export enum VcsTypeExtended {
  GITHUB = "GITHUB",
  GITHUB_APP = "GITHUB_APP",
  GITHUB_ENTERPRISE = "GITHUB_ENTERPRISE",
  GITLAB = "GITLAB",
  GITLAB_ENTERPRISE = "GITLAB_ENTERPRISE",
  GITLAB_COMMUNITY = "GITLAB_COMMUNITY",
  BITBUCKET = "BITBUCKET",
  BITBUCKET_SERVER = "BITBUCKET_SERVER",
  AZURE_DEVOPS = "AZURE_DEVOPS",
  AZURE_DEVOPS_SERVER = "AZURE_DEVOPS_SERVER",
  PUBLIC = "PUBLIC",
}

export type VcsModel = {
  id: string;
  attributes: VcsAttributes;
};

export type VcsAttributes = {
  name: string;
  vcsType: VcsType;
  description: string;
  clientId: string;
  callback: string;
  endpoint: string;
  apiUrl: string;
  connectionType: VcsConnectionType;
  status: VcsStatus;
} & AuditFieldBase;
export enum VcsConnectionType {
  OAUTH = "OAUTH",
  STANDALONE = "STANDALONE",
}

export type VcsRepositoryGroup = {
  id: string;
  name: string;
};

export type VcsRepositorySummary = {
  name: string;
  fullName: string;
  group: string;
  url: string;
  privateRepo: boolean;
  defaultBranch?: string;
};

export type VcsRepositoryPage = {
  items: VcsRepositorySummary[];
  hasMore: boolean;
  page: number;
};
export enum VcsStatus {
  PENDING = "PENDING",
  COMPLETED = "COMPLETED",
  ERROR = "ERROR",
}

// SSH Keys

export type SshKey = {
  id: string;
  attributes: SshKeyAttributes;
};
export type SshKeyAttributes = {
  name: string;
  description: string;
  sshType: string;
};

// Modules
export type ModuleModel = {
  id: string;
  type: string;
  attributes: ModuleAttributes;
};

export type ModuleAttributes = {
  description: string;
  downloadQuantity: number;
  name: string;
  provider: string;
  source: string;
  folder?: string;
  latestVersion: string;
  versions: string[];
  registryPath: string;
  tagPrefix?: string;
  updatedDate?: string;
  lastRefresh?: string | null;
  refreshRevision?: number;
  nextRefresh?: string | null;
  lastRefreshError?: string | null;
} & AuditFieldBase;

export type ModuleVersionAttributes = {
  version: string;
  commit: string;
  gitTag?: string;
  status?: VersionStatusValue;
  deprecationMessage?: string | null;
};

export type FlatModule = {
  id: string;
} & ModuleAttributes;

// Team

export type Team = {
  id: string;
  attributes: TeamAttributes;
};

export type TeamRole = "admin" | "write" | "plan" | "read" | "custom";

export type TeamAttributes = {
  manageCollection: boolean;
  managePolicies?: boolean;
  manageJob: boolean;
  manageModule: boolean;
  manageProvider: boolean;
  manageState: boolean;
  manageTemplate: boolean;
  manageVcs: boolean;
  manageWorkspace: boolean;
  name: string;
  role?: TeamRole;
  planJob?: boolean;
  approveJob?: boolean;
  destroyJob?: boolean;
};

// Token
export type TeamToken = {
  id: string;
  days: number;
  hours: number;
  minutes: number;
  group: string;
  description: string;
  deleted: boolean;
} & AuditFieldBase;

// Variables

export type VariableCategory = "TERRAFORM" | "ENV";

export type Variable = {
  id: string;
  attributes: VariableAttributes;
};
export type VariableAttributes = {
  key: string;
  value: string;
  hcl: boolean;
  // Legacy rows may still have no category until remediated; see issue #3395.
  category: VariableCategory | null;
  description: string;
  sensitive: boolean;
  incomplete: boolean;
};

export type FlatVariable = {
  id: string;
} & VariableAttributes;

export type CreateVariableForm = {
  sensitive: boolean;
} & UpdateVariableForm;

export type UpdateVariableForm = {
  key: string;
  value: string;
  hcl: boolean;
  category: VariableCategory;
  description: string;
};

// Tags
export type Tag = {
  id: string;
  attributes: TagAttributes;
};
export type TagAttributes = {
  name: string;
};

// Federated
export type Federated = {
  id: string;
  attributes: FederatedAttributes;
};
export type FederatedAttributes = {
  name: string;
  issuerUrl: string;
  audience: string;
};
export type FederatedClaim = {
  id: string;
  attributes: FederatedClaimAttributes;
};
export type FederatedClaimAttributes = {
  claimKey: string;
  claimValue: string;
};

// Notification
export type NotificationChannelType = "SLACK" | "TEAMS" | "WEBHOOK";
export type NotificationMessageStyle = "DETAILED" | "SIMPLE";

export type NotificationConfiguration = {
  id: string;
  attributes: NotificationConfigurationAttributes;
  relationships?: {
    workspace?: { data: { id: string } | null };
  };
};
export type NotificationConfigurationAttributes = {
  name: string;
  description?: string;
  channelType: NotificationChannelType;
  destinationUrl: string;
  signingSecret?: string;
  active: boolean;
  messageStyle?: NotificationMessageStyle;
};
export type NotificationTrigger = {
  id: string;
  attributes: NotificationTriggerAttributes;
};
export type NotificationTriggerAttributes =
  | {
      eventType?: typeof NotificationEventType.JOB_STATUS;
      jobStatus: JobStatus;
    }
  | {
      eventType: typeof NotificationEventType.DRIFT_DETECTED;
      jobStatus: null;
    };

export type ApiWorkspaceTag = {
  id: string;
  attributes: {
    tagId: string;
    name: string;
    // Key-only tags (the original feature, and anything created before values existed) have no value.
    value?: string | null;
  } & AuditFieldBase;
  relationships: any;
  type: string;
};

// Actions
export type Action = {
  id: string;
  attributes: ActionAttributes;
};
export type ActionAttributes = {
  name: string;
  label: string;
  action: string;
  type: string;
  category: string;
  version: string;
  active: boolean;
  displayCriteria: string;
};
export type ActionWithSettings = Action & { settings?: any };

// Schedules
export type Schedule = {
  id: string;
  attributes: ScheduleAttributes;
};

export type ScheduleAttributes = {
  cron: string;
  description?: string;
  enabled: boolean;
  tcl?: string;
  templateReference: string;
  name: string;
} & AuditFieldBase;

export type FlatSchedule = {
  id: string;
} & ScheduleAttributes;

// Run triggers
export type RunTrigger = {
  id: string;
  attributes: RunTriggerAttributes;
  relationships: {
    sourceWorkspace: RelationshipItem;
    destinationWorkspace: RelationshipItem;
    template?: RelationshipItem;
  };
};

export type RunTriggerAttributes = {
  enabled: boolean;
} & AuditFieldBase;

/** One edge as the run trigger table renders it, with the other end already resolved. */
export type RunTriggerRow = {
  id: string;
  enabled: boolean;
  workspaceId: string;
  workspaceName: string;
  templateId?: string;
  templateName?: string;
};

// Projects
export type Project = {
  id: string;
  attributes: ProjectAttributes;
  relationships: { organization: RelationshipItem };
};

export type ProjectAttributes = {
  name: string;
  description?: string;
} & AuditFieldBase;

export type ProjectModel = {
  id: string;
  name: string;
  description?: string;
  // The tab this project opens on, and the organization default it falls back to.
  landingTab?: string;
  organizationLandingTab?: string;
  // Defaults for new workspaces, and the organization default the execution mode falls back to.
  defaultTerraformVersion?: string;
  defaultExecutionMode?: string;
  inheritAgent?: boolean;
  defaultAgentId?: string;
  organizationAgentId?: string;
  organizationAgentName?: string;
  defaultTemplate?: string;
  organizationExecutionMode?: string;
  /** The team that owns the project, by name. */
  ownerTeam?: string;
};

// Computed by the API (project_summary) from the project's non-deleted workspaces.
export type ProjectSummaryModel = {
  id: string;
  name: string;
  description?: string;
  /** The team that owns the project, when it has one. */
  ownerTeam?: string | null;
  workspaceCount: number;
  completedCount: number;
  failedCount: number;
  runningCount: number;
  queuedCount: number;
  waitingApprovalCount: number;
  neverRunCount: number;
  nonCompliantCount: number;
  hardViolationCount: number;
  softViolationCount: number;
  compliantCount: number;
  exemptedCount: number;
  lockedCount: number;
  attentionCount: number;
  driftedCount?: number;
  // Workspaces driven from the CLI or API (no repository), and the ones that run from a repository.
  cliDrivenCount: number;
  vcsDrivenCount: number;
  // CLI workspaces on local execution that never ran in Terrakube (included in neverRunCount): they have no run status.
  noRunStatusCount: number;
  lastRunAt?: string;
  // Jobs still waiting to run, and when the oldest of them entered the queue.
  queuedJobCount: number;
  queuedSince?: string;
  teamCount: number;
};

// Workspaces
export type Workspace = {
  id: string;
  attributes: WorkspaceAttributes;
  relationships: {
    organization: RelationshipItem;
    webhook?: RelationshipItem;
    agent?: RelationshipItem;
    project?: RelationshipItem;
    history?: RelationshipArray;
    vcs?: RelationshipItem;
  };
};
export type WorkspaceAttributes = {
  branch: string;
  defaultTemplate?: string;
  deleted: boolean;
  description?: string;
  executionMode: string;
  inheritExecutionMode?: boolean;
  inheritAgent?: boolean;
  effectiveExecutionMode?: string;
  effectiveAgentId?: string | null;
  folder?: string;
  iacType: string;
  lockDescription?: string;
  locked: boolean;
  moduleSshKey?: string;
  name: string;
  source: string;
  terraformVersion: string;
  globalRemoteState?: boolean;
  projectRemoteState?: boolean;
  sharedIds?: string;
  policyComplianceStatus?: "COMPLIANT" | "NON_COMPLIANT" | "EXEMPTED" | "UNKNOWN";
  currentMonthlyCost?: number | string | null;
  costCurrency?: string | null;
  costUpdatedAt?: string | null;
  lastJobStatus?: string;
  /** "drifted" when the last drift check found changes, "clean" when it found none, empty when never checked. */
  driftStatus?: "drifted" | "clean" | null;
  /** When the current drift was first seen. Empty while clean. */
  driftFirstSeen?: string | null;
  driftLastChecked?: string | null;
  /** The run of the last drift check, so its plan can be opened. */
  driftJobId?: number | null;
  driftDetectionEnabled?: boolean;
  driftScheduleMode?: "NIGHTLY_BATCH" | "CUSTOM";
  driftCron?: string | null;
  driftTimezone?: string | null;
  driftAutoRemediate?: boolean;
  driftConsecutiveFailures?: number | null;
  driftAutoPaused?: boolean | null;
  driftAdd?: number | null;
  driftChange?: number | null;
  driftDestroy?: number | null;
  lastJobDate?: string;
  /** Only plan-only runs may use a branch other than the workspace branch. */
  restrictApplyToConfiguredBranch?: boolean;
  requireApproveToApply?: boolean;
} & AuditFieldBase;

export type Webhook = {
  id: string;
  attributes: WebhookAttributes;
};
export type WebhookAttributes = {
  remoteHookId: string;
  migratedV2: boolean;
  /** Why the last sync of the shared repository webhook failed. Empty when it worked. */
  syncError?: string | null;
};
export enum WebhookEventType {
  PUSH = "PUSH",
  PULL_REQUEST = "PULL_REQUEST",
  PR_COMMENT = "PR_COMMENT",
  PING = "PING",
}
export enum WebhookEventPathType {
  PATTERN = "PATTERN",
  REGEX = "REGEX",
}
export type WebhookEvent = {
  id: string;
  attributes: WebhookEventAttributes;
};
export type WebhookEventAttributes = {
  branch: string;
  path: string;
  pathType: WebhookEventPathType;
  templateId: string;
  priority: number;
  event: WebhookEventType;
  prWorkflowEnabled: boolean;
  prApplyEnabled: boolean;
  prApplyRequirement?: PrApplyRequirement;
};

/** Who may apply from a "terrakube apply" pull request comment, from the least to the most strict. */
export type PrApplyRequirement = "WRITE" | "APPROVED";

// Agent
export type Agent = {
  id: string;
  attributes: AgentAttributes;
};
export type AgentAttributes = {
  name: string;
  description: string;
  url?: string | null;
  dispatchMode?: "PUSH" | "PULL";
  maxConcurrency?: number;
};

// States
export type Resource = {
  name: string;
  provider: string;
  type: string;
  module?: string;
  index?: string | number;
  values: Record<string, any>;
  depends_on: string;
  showDrawer: (data: Resource) => void;
};
export type ErrorResource = {
  name: string;
  provider: string;
  type: unknown;
};

// History

export type JobHistory = AttributeWrapped<JobHistoryAttributes>;
export type JobHistoryAttributes = {
  jobReference: string;
  lineage: string;
  md5: string;
  output: string;
  serial: number;
} & AuditFieldBase;

export type FlatJobHistory = {
  id: string;
  title: string;
  relativeDate: string;
  createdDate: string;
} & JobHistoryAttributes;

// State output
export type StateOutput = {
  format_version: string;
  terraform_version: string;
  values: {
    output: {
      [key: string]: StateOutputValue;
    };
    root_module: {
      resources: StateOutputResource[];
      child_modules: any[];
    };
  };
};
export type StateOutputValue = { sensitive?: boolean; value: string; type: string };

export type StateOutputResource = {
  address: string;
  mode: string;
  type: string;
  name: string;
  provider_name: string;
  schema_version: number;
  values: Record<string, any>;
  depends_on: any;
};

// Policy Governance (OPA)
export type PolicySet = AttributeWrapped<PolicySetAttributes>;

export type PolicySetAttributes = {
  name: string;
  description?: string;
  source?: string;
  branch?: string;
  path?: string;
  enforcementLevel: "hard-mandatory" | "soft-mandatory" | "advisory";
  shadowEnforcementLevel?: string;
  overrideTeam?: string;
  global?: boolean;
} & AuditFieldBase;

export type PolicyAttachment = AttributeWrapped<PolicyAttachmentAttributes>;

export type PolicyAttachmentAttributes = {
  attachmentType: "WORKSPACE" | "PROJECT" | "TAG";
  workspaceId?: string;
  projectId?: string;
  tagId?: string;
} & AuditFieldBase;

export type PolicyExemption = AttributeWrapped<PolicyExemptionAttributes>;

export type PolicyExemptionAttributes = {
  ruleId: string;
  resourceAddress?: string | null;
  ticketReference: string;
  justification: string;
  expiresAt: string;
} & AuditFieldBase;

export type PolicyViolationItem = {
  resourceAddress?: string | null;
  ruleId: string;
  address?: string;
  message?: string;
  status?: string;
  ticketReference?: string;
  justification?: string;
  expiresAt?: string | number;
  suggestedFix?: string;
};

export type PolicyEvaluationResultItem = {
  policySetId?: string;
  policySetName?: string;
  enforcementLevel?: string;
  shadowEnforcementLevel?: string;
  status?: string;
  exitCode?: number;
  passedRules?: number;
  warningRules?: number;
  softMandatoryViolations?: number;
  hardMandatoryViolations?: number;
  shadowHardViolations?: number;
  shadowSoftViolations?: number;
  violations?: PolicyViolationItem[];
  exemptedViolations?: PolicyViolationItem[];
  bufferedLogs?: string[];
};

export type PolicyEvaluationContext = {
  jobId?: number | string;
  stepId?: string;
  totalPolicies?: number;
  status?: string;
  passedRules?: number;
  warningRules?: number;
  softMandatoryViolations?: number;
  hardMandatoryViolations?: number;
  shadowHardViolations?: number;
  shadowSoftViolations?: number;
  results?: PolicyEvaluationResultItem[];
};

export type InfracostCostComponent = {
  name: string;
  unit?: string;
  hourlyQuantity?: string | null;
  monthlyQuantity?: string | null;
  price?: string | null;
  hourlyCost?: number | string | null;
  monthlyCost?: number | string | null;
};

export type InfracostResource = {
  name: string;
  resourceType?: string;
  metadata?: Record<string, unknown>;
  hourlyCost?: number | string | null;
  monthlyCost?: number | string | null;
  costComponents?: InfracostCostComponent[];
  subresources?: InfracostResource[];
};

export type InfracostProjectBreakdown = {
  resources?: InfracostResource[];
  totalHourlyCost?: number | string | null;
  totalMonthlyCost?: number | string | null;
};

export type InfracostProject = {
  name: string;
  metadata?: Record<string, unknown>;
  pastBreakdown?: InfracostProjectBreakdown | null;
  breakdown?: InfracostProjectBreakdown | null;
  diff?: InfracostProjectBreakdown | null;
};

export type InfracostSummaryCounts = {
  totalDetectedResources?: number;
  totalSupportedResources?: number;
  totalUnsupportedResources?: number;
  totalNoPriceResources?: number;
  unsupportedResourceCounts?: Record<string, number>;
  noPriceResourceCounts?: Record<string, number>;
};

export type InfracostContext = {
  status: "SUCCESS" | "ERROR";
  version?: string;
  currency?: string;
  totalMonthlyCost?: number | string | null;
  totalHourlyCost?: number | string | null;
  pastTotalMonthlyCost?: number | string | null;
  pastTotalHourlyCost?: number | string | null;
  diffTotalMonthlyCost?: number | string | null;
  diffTotalHourlyCost?: number | string | null;
  timeGenerated?: string;
  shareUrl?: string;
  errorMessage?: string;
  truncated?: boolean;
  omittedResourceCount?: number;
  summary?: InfracostSummaryCounts;
  projects?: InfracostProject[];
};
