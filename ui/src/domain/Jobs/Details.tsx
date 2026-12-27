import { ApprovalAttribution } from "@/components/display/ApprovalAttribution";
import {
  CheckOutlined,
  CloseOutlined,
  DollarOutlined,
  SafetyCertificateOutlined,
  StopOutlined,
  UserOutlined,
} from "@ant-design/icons";
import {
  Alert,
  Avatar,
  Button,
  Collapse,
  Flex,
  message,
  Modal,
  Radio,
  type RadioChangeEvent,
  Spin,
  Tag,
  Typography,
} from "antd";
import { AxiosResponse } from "axios";
import { cloneElement, useCallback, useEffect, useMemo, useRef, useState } from "react";
import { Link } from "react-router-dom";
import { ORGANIZATION_ARCHIVE } from "../../config/actionTypes";
import axiosInstance, { axiosAuxiliary } from "../../config/axiosConfig";
import { useAbortController, usePolling, useStructuredOutputStream } from "../../hooks";
import WorkspaceStatusTag from "@/components/display/WorkspaceStatusTag";
import { getWorkspaceStatusIcon } from "../../modules/workspaces/utils/workspaceStatusIcon";
import { getWorkspaceStatusText } from "../../modules/workspaces/utils/workspaceStatusText";
import { IncludedItem, InfracostContext, Job, JobStep, PolicyEvaluationContext, Workspace } from "../types";
import {
  ContextAvailability,
  StructuredOutputMarker,
  parseContextAvailability,
  parseNoChangePlanStepId,
  parseStructuredOutputMarker,
  recordReconciliationResult,
} from "./contextAvailability";
import {
  OutputCompleteness,
  getOutputCompleteness,
  isOutputSettled,
  producesStructuredOutput,
  parseDeliveryState,
} from "./outputDelivery";
import { RunDiagnostics } from "./RunDiagnostics";
import { collectRunDiagnostics } from "./collectDiagnostics";
import { apiUrl } from "@/config/apiUrls";
import { hasBlockingPolicyViolations } from "./policyViolations";
import {
  StoredPolicyEvaluation,
  hasUnresolvedPolicyBlock,
  isContextEvaluationOverridden,
  listRunPolicyEvaluations,
} from "./policyOverride";
import { extractInfracostFromContext, infracostFingerprint } from "./infracostContext";
import { parseClosedByTerrakube } from "./closedByTerrakube";
import { shouldStepBeCollapsible, shouldStepBeExpandedByDefault } from "./stepExpansion";
import { isTerminalStatus } from "./stepStatus";
import { StepConsole } from "./StepConsole";
import {
  JobDiagnosticsByStep,
  StructuredApplyOutputByStep,
  StructuredOutputsByStep,
  StructuredPlanOutputByStep,
  computePlanTotals,
  formatPlanSummary,
  normalizeJobDiagnostics,
  normalizeStructuredApplyOutput,
  normalizeStructuredOutputs,
  normalizeStructuredPlanOutput,
  normalizeUITemplates,
} from "./structuredPlan";
import { relativeTime } from "@/modules/utils/dates";
import { formatExecutionDuration } from "./executionDuration";
import { PolicyChecksOutput } from "./PolicyChecksOutput";
import { CostEstimationOutput } from "./CostEstimationOutput";
import { formatCostDelta, formatMonthlyCost } from "@/modules/workspaces/utils/costFormat";
import runVcsLinks, { VcsRunLinks } from "@/modules/workspaces/utils/runVcsLinks";
import VcsRunRef, { JobViaRef } from "@/modules/workspaces/components/VcsRunRef";
import "./runTokens.css";
import "./Details.css";

// How much longer to keep re-checking while the API recovers a step's output from storage.
const RECOVERY_RECONCILE_EXTRA_MS = 240_000;

type Props = {
  jobId: string;
  /** Shown in the run headline so the operator knows which workspace they are approving for. */
  workspaceName?: string;
  /** The `approveJob` permission of the current user; without it the approve and discard actions are not offered. */
  canApprove?: boolean;
};

const INCOMPLETE_VARIABLE_GUARD_STEP_NAME = "Incomplete sensitive variables";

const UI_TYPE_STORAGE_KEY = "terrakube.jobDetails.uiType";

const getStoredUIType = (): "structured" | "console" => {
  try {
    return localStorage.getItem(UI_TYPE_STORAGE_KEY) === "console" ? "console" : "structured";
  } catch {
    // localStorage can throw in private-browsing/storage-restricted contexts - fall back silently.
    return "structured";
  }
};

type IncompleteVariableGuard = {
  title: string;
  variables: string[];
  footer?: string;
  rawMessage: string;
};

export const DetailsJob = ({ jobId, workspaceName, canApprove = false }: Props) => {
  const organizationId = sessionStorage.getItem(ORGANIZATION_ARCHIVE);
  const [loading, setLoading] = useState(false);
  // One flag for approve, discard and cancel: a second click while the PATCH is in flight is a bug, not intent.
  const [actionPending, setActionPending] = useState(false);
  const [job, setJob] = useState<AxiosResponse<Job>>();
  const [jobWorkspaceName, setJobWorkspaceName] = useState<string>();
  const [workspaceSource, setWorkspaceSource] = useState<string>();
  const [workspaceVcsType, setWorkspaceVcsType] = useState<string>();
  const [workspaceDefaultBranch, setWorkspaceDefaultBranch] = useState<string>();
  const [workspaceVcsName, setWorkspaceVcsName] = useState<string>();
  const [steps, setSteps] = useState<JobStep[]>([]);
  const stepsRef = useRef<JobStep[]>(steps);
  stepsRef.current = steps;
  const lastContextDataRef = useRef<Record<string, unknown> | undefined>(undefined);
  const [triggeredBy, setTriggeredBy] = useState<{
    jobId: number;
    workspaceId: string;
    workspaceName: string;
  } | null>(null);
  // Controlled per-step Collapse open/closed state, keyed by step id. Was previously driven by
  // Collapse's uncontrolled defaultActiveKey with `${item.id}-${item.status}` as the element key -
  // every status transition (pending -> running -> completed) therefore remounted the whole step
  // subtree, silently closing any row/attribute the user had expanded in StructuredPlanOutput and
  // resetting its filters. Controlled state keyed by id alone survives status changes; the effect
  // below still auto-opens a step the moment it starts running, same as before, but only if the
  // user hasn't already closed it themselves.
  useEffect(() => {
    const rawData = lastContextDataRef.current;
    if (!rawData || steps.length === 0) return;
    const nextInfracost = extractInfracostFromContext(rawData, steps);
    if (nextInfracost) {
      setInfracost((previous) =>
        previous && infracostFingerprint(previous) === infracostFingerprint(nextInfracost) ? previous : nextInfracost
      );
    }
  }, [steps]);

  const [activeStepKeys, setActiveStepKeys] = useState<Record<string, string[]>>({});
  const initializedStepIds = useRef<Set<string>>(new Set());
  const userToggledStepIds = useRef<Set<string>>(new Set());

  useEffect(() => {
    setActiveStepKeys((previous) => {
      let changed = false;
      const next = { ...previous };

      for (const item of steps) {
        if (!initializedStepIds.current.has(item.id)) {
          initializedStepIds.current.add(item.id);
          next[item.id] = shouldStepBeExpandedByDefault(item) ? ["2"] : [];
          changed = true;
        } else if (
          item.status === "running" &&
          (next[item.id]?.length ?? 0) === 0 &&
          !userToggledStepIds.current.has(item.id)
        ) {
          next[item.id] = ["2"];
          changed = true;
        }
      }

      return changed ? next : previous;
    });
  }, [steps]);

  const [uiType, setUIType] = useState<"structured" | "console">(getStoredUIType);
  const [uiTemplates, setUITemplates] = useState<Record<string, string>>({});
  const [planStructuredOutput, setPlanStructuredOutput] = useState<StructuredPlanOutputByStep>({});
  const [applyStructuredOutput, setApplyStructuredOutput] = useState<StructuredApplyOutputByStep>({});
  const [terraformOutputs, setTerraformOutputs] = useState<StructuredOutputsByStep>({});
  const [jobDiagnostics, setJobDiagnostics] = useState<JobDiagnosticsByStep>({});
  const [policyEvaluation, setPolicyEvaluation] = useState<PolicyEvaluationContext | undefined>(undefined);
  // The API's stored evaluations of this run, which carry the override the context document never
  // learns about. Undefined until they have been read successfully.
  const [storedPolicyEvaluations, setStoredPolicyEvaluations] = useState<StoredPolicyEvaluation[] | undefined>(
    undefined
  );
  const [infracost, setInfracost] = useState<InfracostContext | undefined>(undefined);
  const policyOverridden = useMemo(
    () => isContextEvaluationOverridden(storedPolicyEvaluations, policyEvaluation),
    [storedPolicyEvaluations, policyEvaluation]
  );
  const hasPolicyBlockingViolations = useMemo(() => {
    const contextBlocks = hasBlockingPolicyViolations(policyEvaluation);
    // The context's block stays in place until a stored override matches the step the context
    // names. Evaluations read for an earlier plan say nothing about a later plan's new violation,
    // and they are all that is left when the refresh for the later plan fails.
    if (contextBlocks && !policyOverridden) return true;
    // The API's approval guard decides from the stored evaluations; agree with it whenever they
    // could be read, and fall back to the context alone when they could not.
    return hasUnresolvedPolicyBlock(storedPolicyEvaluations) ?? contextBlocks;
  }, [storedPolicyEvaluations, policyEvaluation, policyOverridden]);
  const [contextAvailability, setContextAvailability] = useState<ContextAvailability>("pending");
  // Sticky: once a persisted context has been seen, a later transient 503 does not un-see it.
  const [contextEverPersisted, setContextEverPersisted] = useState(false);
  // Plan step id of an explicitly persisted no-change plan (sticky once observed).
  const [noChangePlanStepId, setNoChangePlanStepId] = useState<string | undefined>(undefined);
  // What the executor last wrote to the context; it only speaks for the step it names.
  const [outputMarker, setOutputMarker] = useState<StructuredOutputMarker | undefined>(undefined);
  // Non-null while we keep polling context after a terminal job status (bounded reconciliation).
  const [reconcileUntil, setReconcileUntil] = useState<number | null>(null);
  const [recoveryGaveUp, setRecoveryGaveUp] = useState(false);
  const reconcileAttemptRef = useRef(0);
  // Bumped on every re-check so the effect below re-evaluates its deadline even when the re-check
  // changed nothing; otherwise an unchanged answer would end the re-checking after one retry.
  const [reconcileTick, setReconcileTick] = useState(0);
  const previousJobStatusRef = useRef<string | undefined>(undefined);
  const { getSignal: getJobSignal, abort: abortJobRequests } = useAbortController();
  const { getSignal: getContextSignal, abort: abortContextRequests } = useAbortController();
  const { getSignal: getStepDeliverySignal, abort: abortStepDeliveryRequests } = useAbortController();
  const jobRequestRef = useRef(0);
  const contextRequestRef = useRef(0);
  const policyEvaluationRequestRef = useRef(0);
  const stepDeliveryRequestRef = useRef(0);
  const pollRequestRef = useRef(0);

  const isAbortError = (error: unknown) => {
    return error instanceof Error && (error.name === "AbortError" || error.name === "CanceledError");
  };

  const parseIncompleteVariableGuard = (jobOutput?: string): IncompleteVariableGuard | null => {
    if (jobOutput == null) {
      return null;
    }

    const lines = jobOutput
      .split("\n")
      .map((line) => line.trim())
      .filter((line) => line !== "");

    if (lines.length === 0) {
      return null;
    }

    const variables = lines
      .filter((line) => line.startsWith("- "))
      .map((line) => line.slice(2).trim())
      .filter((line) => line !== "");

    const footer = lines.find((line) => line.startsWith("Open the workspace Variables page"));

    if (variables.length === 0 || footer == null) {
      return null;
    }

    return {
      title: lines[0],
      variables,
      footer,
      rawMessage: jobOutput,
    };
  };

  const isIncompleteVariableGuardStep = (stepName?: string) => {
    return stepName === INCOMPLETE_VARIABLE_GUARD_STEP_NAME;
  };

  const renderIncompleteVariableAlert = (guard: IncompleteVariableGuard) => {
    return (
      <Alert
        type="error"
        showIcon
        title="Run stopped before execution"
        description={
          <div className="run-guard">
            <Typography.Text>{guard.title}</Typography.Text>
            {guard.variables.length > 0 && (
              <div className="run-guard-variables">
                {guard.variables.map((variable) => (
                  <Tag key={variable}>
                    <code>{variable}</code>
                  </Tag>
                ))}
              </div>
            )}
            {guard.footer != null && <Typography.Text type="secondary">{guard.footer}</Typography.Text>}
          </div>
        }
      />
    );
  };

  const renderPrCommentErrorAlert = (prCommentError: string, prNumber?: number) => {
    return (
      <Alert
        type="warning"
        showIcon
        title={`Failed to post output to pull request${prNumber ? ` #${prNumber}` : ""}`}
        description={prCommentError}
      />
    );
  };

  const renderJobVariables = (names: string[]) => (
    <details className="run-variables">
      <summary>
        {names.length} run {names.length === 1 ? "variable" : "variables"}
      </summary>
      <p>Provided for this run only. Overrides workspace variables with matching names. Values are hidden.</p>
      <ul className="run-variable-names" aria-label="Run variable names">
        {names.map((name) => (
          <li key={name}>
            <code>{name}</code>
          </li>
        ))}
      </ul>
    </details>
  );

  const onChange = (e: RadioChangeEvent) => {
    const nextUIType = e.target.value as "structured" | "console";
    setUIType(nextUIType);
    try {
      localStorage.setItem(UI_TYPE_STORAGE_KEY, nextUIType);
    } catch {
      // ignore storage errors (private browsing, quota, etc.) - preference just won't persist.
    }
  };

  // How far each plan/apply step's structured result can be trusted (#3693): rows being present
  // does not make a snapshot final.
  const completenessOf = (item: JobStep, isReconciling: boolean): OutputCompleteness =>
    getOutputCompleteness({
      stepId: item.id,
      stepStatus: item.status,
      deliveryState: item.deliveryState,
      marker: outputMarker,
      contextAvailability,
      reconciling: isReconciling,
      recoveryGaveUp,
      explicitNoChange: noChangePlanStepId === item.id,
    });
  const outputCompleteness: Record<string, OutputCompleteness> = {};
  steps.forEach((item) => {
    if (producesStructuredOutput(item, outputMarker)) {
      outputCompleteness[item.id] = completenessOf(item, reconcileUntil != null);
    }
  });
  // Something the run is still expected to deliver, as opposed to a result that is final or that
  // nothing says is unfinished.
  const finalOutputStillExpected = steps.some(
    (item) => producesStructuredOutput(item, outputMarker) && !isOutputSettled(completenessOf(item, true))
  );
  const anyOutputRecovering = steps.some((item) => item.deliveryState === "SPOOLED");
  const planOutputUnconfirmed = steps.some(
    (item) =>
      (/\bplan\b/i.test(item.name) || item.id in planStructuredOutput) &&
      // A plan that is still running has an empty snapshot until its changes arrive, so it is unconfirmed too.
      ["in-progress", "awaiting-final", "recovering", "recovery-stalled", "unavailable", "partial", "expired"].includes(
        outputCompleteness[item.id]
      )
  );
  const runDiagnostics = useMemo(
    () =>
      collectRunDiagnostics({
        steps,
        planStructuredOutput,
        applyStructuredOutput,
        jobDiagnostics,
      }),
    [steps, planStructuredOutput, applyStructuredOutput, jobDiagnostics]
  );

  // Phase/step-aware structured-output evidence, so a transient job-wide 503 does not turn a
  // no-op apply (whose Plan was explicitly empty) into a false "temporarily unavailable".
  const planEvidence = (() => {
    const planEntries = Object.values(planStructuredOutput);
    const anyPlanHasRows = planEntries.some((rows) => Array.isArray(rows) && rows.length > 0);
    const markedNoChange =
      noChangePlanStepId != null &&
      !(Array.isArray(planStructuredOutput[noChangePlanStepId]) && planStructuredOutput[noChangePlanStepId].length > 0);
    // An empty snapshot only means "no changes" once the plan's final output is confirmed; an
    // empty progress snapshot is also what a plan looks like before its changes arrive.
    const inferredNoChange =
      contextEverPersisted &&
      !planOutputUnconfirmed &&
      planEntries.length > 0 &&
      planEntries.every((rows) => Array.isArray(rows) && rows.length === 0);
    return { anyPlanHasRows, associatedPlanIsNoChange: markedNoChange || inferredNoChange };
  })();

  const getStepStructuredData = (item: JobStep) => {
    const template = uiTemplates[item.id] || uiTemplates[String(item.stepNumber)];
    const structuredChanges = planStructuredOutput[item.id] || planStructuredOutput[String(item.stepNumber)];
    const structuredApplyChanges = applyStructuredOutput[item.id] || applyStructuredOutput[String(item.stepNumber)];
    const stepOutputs = terraformOutputs[item.id] || terraformOutputs[String(item.stepNumber)];
    const stepJobDiagnostics = jobDiagnostics[item.id] || jobDiagnostics[String(item.stepNumber)];
    const hasStructuredView = Boolean(template) || Boolean(structuredChanges) || Boolean(structuredApplyChanges);

    return {
      template,
      structuredChanges,
      structuredApplyChanges,
      stepOutputs,
      stepJobDiagnostics,
      hasStructuredView,
      contextEverPersisted,
      completeness: outputCompleteness[item.id],
      associatedPlanIsNoChange: planEvidence.associatedPlanIsNoChange,
      anyPlanHasRows: planEvidence.anyPlanHasRows,
    };
  };

  const renderStepExtra = (item: JobStep) => {
    const guard = parseIncompleteVariableGuard(job?.data?.attributes.output);
    if (guard != null && isIncompleteVariableGuardStep(item.name)) {
      return null;
    }

    const hasStructuredView = getStepStructuredData(item).hasStructuredView;
    const hasCommandExecution = item.executionDurationMs != null || item.executionPhase != null;
    if (!hasStructuredView && !hasCommandExecution) {
      return null;
    }

    // guard so a click inside this toggle never reaches the Collapse header's own click-to-toggle handler.
    return (
      <div
        className="run-panel-extra"
        role="presentation"
        onClick={(event) => event.stopPropagation()}
        onKeyDown={(event) => event.stopPropagation()}
      >
        {hasCommandExecution && (
          <div className="run-panel-execution" aria-label="Command execution duration">
            <Typography.Text type="secondary">Execution</Typography.Text>
            <span>{formatExecutionDuration(item.executionDurationMs)}</span>
          </div>
        )}
        {hasStructuredView && (
          <Radio.Group onChange={onChange} value={uiType} size="small">
            <Radio.Button value="structured">Structured</Radio.Button>
            <Radio.Button value="console">Console</Radio.Button>
          </Radio.Group>
        )}
      </div>
    );
  };

  const renderStepContent = (item: JobStep) => {
    const guard = parseIncompleteVariableGuard(job?.data?.attributes.output);
    const isGuardStep = guard != null && isIncompleteVariableGuardStep(item.name);

    return (
      <StepConsole
        item={item}
        jobId={jobId}
        organizationId={organizationId ?? ""}
        guardMessage={isGuardStep ? item.outputLog : undefined}
        structured={getStepStructuredData(item)}
        uiType={uiType}
        contextAvailability={contextAvailability}
        onRetryStructured={() => void loadContext()}
      />
    );
  };

  const renderStepLabel = (item: JobStep) => {
    return (
      <span className="run-panel-label">
        {getIconStatus(item)}
        <h3 className="run-panel-title">{item.name}</h3>
        <span className="run-panel-status">{getWorkspaceStatusText(item.status)}</span>
      </span>
    );
  };

  const patchStatus = (status: "approved" | "rejected" | "cancelled", successText: string, failText: string) => {
    setActionPending(true);
    return axiosInstance
      .patch(
        `organization/${organizationId}/job/${jobId}`,
        { data: { type: "job", id: jobId, attributes: { status } } },
        { headers: { "Content-Type": "application/vnd.api+json" } }
      )
      .then(async () => {
        message.success(successText);
        await refreshJobDetails();
      })
      .catch((error) => {
        message.error(`${failText}: ${error?.response?.data?.errors?.[0]?.detail ?? error.message}`);
      })
      .finally(() => setActionPending(false));
  };

  const handleCancel = () => patchStatus("cancelled", "Run cancelled", "Could not cancel run");

  // Same icon as WorkspaceStatusTag for the status; its colour comes from .run-status-icon[data-status].
  const getIconStatus = (item: JobStep) => {
    return cloneElement(getWorkspaceStatusIcon(item.status), {
      className: "run-status-icon",
      "data-status": item.status,
      "aria-hidden": true,
    } as Record<string, unknown>);
  };

  const handleApprove = () => patchStatus("approved", "Run approved", "Could not approve run");

  const handleDiscard = () => patchStatus("rejected", "Run discarded", "Could not discard run");

  const sortbyName = (a: JobStep, b: JobStep) => {
    if (a.stepNumber < b.stepNumber) return -1;
    if (a.stepNumber > b.stepNumber) return 1;
    return 0;
  };

  // The upstream run of a job started by a run trigger. Resolved separately because the job
  // only carries the id, and the link needs the workspace it belongs to. Run triggers never
  // cross organizations, so the current one is always the right place to look.
  const upstreamJobId = job?.data?.attributes?.triggeredByJobId;
  useEffect(() => {
    if (!upstreamJobId || !organizationId) {
      setTriggeredBy(null);
      return;
    }
    axiosInstance
      .get(`organization/${organizationId}/job/${upstreamJobId}?include=workspace`)
      .then((response) => {
        const workspace = (response.data.included ?? []).find((item: any) => item.type === "workspace");
        setTriggeredBy({
          jobId: upstreamJobId,
          workspaceId: workspace?.id ?? "",
          workspaceName: workspace?.attributes?.name ?? "",
        });
      })
      // The upstream run may have been pruned from history; the id alone is still worth showing.
      .catch(() => setTriggeredBy({ jobId: upstreamJobId, workspaceId: "", workspaceName: "" }));
  }, [upstreamJobId, organizationId]);

  const loadJob = useCallback(async () => {
    const requestId = ++jobRequestRef.current;
    const signal = getJobSignal();

    try {
      const response = await axiosInstance.get(`organization/${organizationId}/job/${jobId}?include=step,workspace`, {
        signal,
      });
      if (requestId !== jobRequestRef.current) {
        return;
      }

      setJob(response.data);

      const included = response.data.included ?? [];
      const stepEntries = included.filter((item: any) => item.type === "step");
      const jobWorkspaceId = response.data.data.relationships?.workspace?.data?.id;
      const workspaceEntry: Workspace | undefined = included.find(
        (item: IncludedItem<Workspace>) => item.type === "workspace"
      );
      const matchedWorkspace: Workspace | undefined = jobWorkspaceId
        ? included.find((item: IncludedItem<Workspace>) => item.type === "workspace" && item.id === jobWorkspaceId)
        : undefined;
      setJobWorkspaceName(matchedWorkspace?.attributes?.name);
      const incompleteVariableGuard = parseIncompleteVariableGuard(response.data.data.attributes.output);

      // Steps render immediately from their entity data; each StepConsole fetches its own log
      // lazily (on expand) via useStepLog, so first paint never blocks on log fetches and the
      // 5s poll below refreshes step *status* only.
      const stepsPromise = Promise.resolve(
        stepEntries.map((stepItem: any) => ({
          id: stepItem.id,
          stepNumber: stepItem.attributes.stepNumber,
          status: stepItem.attributes.status,
          output: stepItem.attributes.output,
          name: stepItem.attributes.name,
          executionDurationMs: stepItem.attributes.executionDurationMs,
          executionPhase: stepItem.attributes.executionPhase,
          outputLog:
            incompleteVariableGuard != null && isIncompleteVariableGuardStep(stepItem.attributes.name)
              ? incompleteVariableGuard.rawMessage
              : "",
          deliveryState: parseDeliveryState(stepItem.attributes.deliveryState),
        }))
      );

      const workspacePromise = workspaceEntry
        ? (async () => {
            const workspaceResponse = await axiosInstance.get(
              `organization/${organizationId}/workspace/${workspaceEntry.id}`,
              { signal }
            );
            const vcsId = workspaceResponse.data.data.relationships.vcs.data?.id;

            if (!vcsId) {
              return {
                source: workspaceEntry.attributes.source,
                branch: workspaceEntry.attributes.branch,
                vcsName: undefined,
                vcsType: undefined,
              };
            }

            const vcsDataResponse = await axiosInstance.get(`organization/${organizationId}/vcs/${vcsId}`, {
              signal,
            });

            return {
              source: workspaceEntry.attributes.source,
              branch: workspaceEntry.attributes.branch,
              vcsName: vcsDataResponse.data.data.attributes.name,
              vcsType: vcsDataResponse.data.data.attributes.vcsType as string | undefined,
            };
          })()
        : Promise.resolve(undefined);

      const [jobSteps, workspaceData] = await Promise.all([stepsPromise, workspacePromise]);
      if (requestId !== jobRequestRef.current) {
        return;
      }

      if (workspaceData) {
        setWorkspaceSource(workspaceData.source);
        setWorkspaceDefaultBranch(workspaceData.branch);
        setWorkspaceVcsName(workspaceData.vcsName);
        setWorkspaceVcsType(workspaceData.vcsType);
      } else {
        setWorkspaceSource(undefined);
        setWorkspaceDefaultBranch(undefined);
        setWorkspaceVcsName(undefined);
        setWorkspaceVcsType(undefined);
      }

      setSteps(jobSteps.sort(sortbyName));
    } catch (error) {
      if (isAbortError(error)) return;
    }
  }, [getJobSignal, jobId, organizationId]);

  // Only the per-step status and delivery state, for the re-checks after a run ends: the full job
  // reload also fetches the workspace and its VCS, which is wasted work on every retry.
  const loadStepDelivery = useCallback(async () => {
    if (!organizationId || !jobId) {
      return;
    }
    // Its own request counter and signal: sharing the job reload's would cancel that one.
    const requestId = ++stepDeliveryRequestRef.current;
    const signal = getStepDeliverySignal();
    try {
      const response = await axiosInstance.get(`organization/${organizationId}/job/${jobId}?include=step`, { signal });
      if (requestId !== stepDeliveryRequestRef.current) {
        return;
      }
      const stepEntries: any[] = (response.data.included ?? []).filter((item: any) => item.type === "step");
      setSteps((previous) =>
        previous.map((step) => {
          const entry = stepEntries.find((candidate) => candidate.id === step.id);
          return entry
            ? {
                ...step,
                status: entry.attributes.status,
                deliveryState: parseDeliveryState(entry.attributes.deliveryState),
                executionDurationMs: entry.attributes.executionDurationMs,
                executionPhase: entry.attributes.executionPhase,
              }
            : step;
        })
      );
    } catch {
      // Best effort: the next re-check tries again, and the step list itself is untouched.
    }
  }, [getStepDeliverySignal, jobId, organizationId]);

  const loadContext = useCallback(async () => {
    const requestId = ++contextRequestRef.current;
    const signal = getContextSignal();
    const apiOrigin = apiUrl("");

    try {
      const response = await axiosAuxiliary.get(`${apiOrigin}/context/v1/${jobId}`, {
        signal,
        auxClass: "context",
      });
      if (requestId !== contextRequestRef.current) {
        return;
      }
      const availability = parseContextAvailability(response?.data, response?.status);
      setContextAvailability(availability);
      if (availability === "persisted") {
        setContextEverPersisted(true);
      }
      setOutputMarker(parseStructuredOutputMarker(response?.data));
      const noChangeStepId = parseNoChangePlanStepId(response?.data);
      if (noChangeStepId != null) {
        setNoChangePlanStepId(noChangeStepId);
      }
      setUITemplates(normalizeUITemplates(response?.data?.terrakubeUI));
      // Merge (not replace) plan/apply/diagnostics - this REST snapshot can lag behind the live
      // SSE stream (useStructuredOutputStream's effect below), which pushes per-step updates as
      // soon as the executor emits them. Replacing wholesale on every 5s poll would intermittently
      // wipe out a step's just-pushed live data with a stale snapshot that hasn't caught up yet.
      setPlanStructuredOutput((previous) => ({
        ...previous,
        ...normalizeStructuredPlanOutput(response?.data?.planStructuredOutput),
      }));
      setApplyStructuredOutput((previous) => ({
        ...previous,
        ...normalizeStructuredApplyOutput(response?.data?.applyStructuredOutput),
      }));
      setTerraformOutputs(normalizeStructuredOutputs(response?.data?.terraformOutputs));
      setJobDiagnostics((previous) => ({ ...previous, ...normalizeJobDiagnostics(response?.data?.jobDiagnostics) }));
      const contextPolicyEvaluation = response?.data?.policyEvaluation as PolicyEvaluationContext | undefined;
      if (contextPolicyEvaluation) {
        setPolicyEvaluation(contextPolicyEvaluation);
        if (hasBlockingPolicyViolations(contextPolicyEvaluation)) {
          // An override is recorded on the stored evaluation, not in this context document; read it
          // so an overridden run stops offering the override at every later approval gate.
          const policyRequestId = ++policyEvaluationRequestRef.current;
          void listRunPolicyEvaluations(organizationId ?? "", jobId, signal).then((evaluations) => {
            if (evaluations && policyRequestId === policyEvaluationRequestRef.current) {
              setStoredPolicyEvaluations(evaluations);
            }
          });
        }
      }
      const rawData = response?.data as Record<string, unknown> | undefined;
      lastContextDataRef.current = rawData;
      const nextInfracost = extractInfracostFromContext(rawData, stepsRef.current);
      if (nextInfracost) {
        setInfracost((previous) =>
          previous && infracostFingerprint(previous) === infracostFingerprint(nextInfracost) ? previous : nextInfracost
        );
      }
    } catch (error) {
      if (isAbortError(error)) return;
      if (requestId !== contextRequestRef.current) return;
      // A failed/controlled context response must not clear already-loaded structured state and
      // must never bounce the whole page back to its loading spinner.
      const httpStatus = (error as { response?: { status?: number } })?.response?.status;
      setContextAvailability(httpStatus != null && httpStatus >= 500 ? "unavailable" : "pending");
    }
  }, [getContextSignal, jobId, organizationId]);

  const refreshJobDetails = useCallback(async () => {
    const requestId = ++pollRequestRef.current;
    await Promise.all([loadJob(), loadContext()]);
    if (requestId === pollRequestRef.current) {
      setLoading(false);
    }
  }, [loadContext, loadJob]);

  useEffect(() => {
    setLoading(true);
    abortJobRequests();
    abortContextRequests();
    abortStepDeliveryRequests();
    setRecoveryGaveUp(false);
    lastContextDataRef.current = undefined;
    setInfracost(undefined);
    setJobWorkspaceName(undefined);
    policyEvaluationRequestRef.current += 1;
    setStoredPolicyEvaluations(undefined);

    if (!jobId) {
      setLoading(false);
      return;
    }

    void refreshJobDetails();
  }, [abortContextRequests, abortJobRequests, abortStepDeliveryRequests, jobId, refreshJobDetails]);

  usePolling(
    () => {
      void refreshJobDetails();
    },
    {
      interval: 5000,
      enabled: Boolean(jobId) && !isTerminalStatus(job?.data?.attributes.status),
      immediate: false,
    }
  );

  // A terminal job status does not prove its final structured context is persisted yet. On the
  // terminal transition (and on any status transition) re-fetch context, and keep a bounded,
  // context-only reconciliation running - job metadata and console stay untouched by this.
  useEffect(() => {
    const status = job?.data?.attributes.status;
    if (status === previousJobStatusRef.current) {
      return;
    }
    const becameTerminal = !isTerminalStatus(previousJobStatusRef.current) && isTerminalStatus(status);
    previousJobStatusRef.current = status;

    if (!jobId) {
      return;
    }
    void loadContext();
    // Whether the run is already settled is decided by the check below: persisted content alone
    // does not prove the final output arrived.
    if (becameTerminal) {
      reconcileAttemptRef.current = 0;
      setRecoveryGaveUp(false);
      setReconcileUntil(Date.now() + 60_000);
    }
  }, [job?.data?.attributes.status, jobId, loadContext]);

  // Bounded exponential backoff while reconciling. Re-runs whenever loadContext updates
  // contextAvailability, so it schedules the next retry or stops.
  useEffect(() => {
    if (reconcileUntil == null) {
      return;
    }
    // Stop on a confirmed final delivery (or an explicit expiry), not on the first persisted content.
    if (contextAvailability === "persisted" && !finalOutputStillExpected) {
      recordReconciliationResult("persisted");
      setReconcileUntil(null);
      return;
    }
    // Output the API is still recovering from storage gets a longer window than a plain delay.
    const deadline = reconcileUntil + (anyOutputRecovering ? RECOVERY_RECONCILE_EXTRA_MS : 0);
    if (Date.now() >= deadline) {
      recordReconciliationResult(contextAvailability === "unavailable" ? "unavailable" : "expired");
      // Still recovering from storage when the page stops checking: say so, instead of a spinner.
      if (anyOutputRecovering) {
        setRecoveryGaveUp(true);
      }
      setReconcileUntil(null);
      return;
    }
    const delay = Math.min(8000, 1000 * 2 ** reconcileAttemptRef.current);
    const timer = setTimeout(() => {
      reconcileAttemptRef.current += 1;
      setReconcileTick((tick) => tick + 1);
      void loadContext();
      void loadStepDelivery();
    }, delay);
    return () => clearTimeout(timer);
  }, [
    reconcileUntil,
    reconcileTick,
    contextAvailability,
    finalOutputStillExpected,
    anyOutputRecovering,
    loadContext,
    loadStepDelivery,
  ]);

  type LiveStructuredOutput = {
    phase: "plan" | "apply";
    changes: Record<string, unknown>;
    jobDiagnostics: Record<string, unknown>;
  };

  const isJobRunning = job?.data?.attributes.status === "running";
  const liveStructuredOutput = useStructuredOutputStream<LiveStructuredOutput | null>({
    url: `${apiUrl("")}/context/v1/${jobId}/stream`,
    enabled: Boolean(jobId) && (isJobRunning || reconcileUntil != null),
    initial: null,
  });

  useEffect(() => {
    if (liveStructuredOutput == null) {
      return;
    }

    // A live event means the executor just wrote context - re-fetch the authoritative snapshot too.
    void loadContext();

    // Each push only carries the one step (plan or apply) that just changed, keyed by that
    // step's id - merge it into the existing per-step maps rather than replacing them wholesale,
    // otherwise a later push would wipe out an earlier step's already-loaded data.
    setJobDiagnostics((previous) => ({ ...previous, ...normalizeJobDiagnostics(liveStructuredOutput.jobDiagnostics) }));

    if (liveStructuredOutput.phase === "plan") {
      setPlanStructuredOutput((previous) => ({
        ...previous,
        ...normalizeStructuredPlanOutput(liveStructuredOutput.changes),
      }));
    } else {
      setApplyStructuredOutput((previous) => ({
        ...previous,
        ...normalizeStructuredApplyOutput(liveStructuredOutput.changes),
      }));
    }
  }, [liveStructuredOutput, loadContext]);

  // What the approver is signing off on, from the structured plan of every plan step on this run.
  const planTotals = useMemo(() => computePlanTotals(planStructuredOutput), [planStructuredOutput]);

  const planSummary = planTotals ? formatPlanSummary(planTotals) : null;

  // Approve, discard and cancel all ask first, and say what will happen to the infrastructure.
  const [confirmAction, setConfirmAction] = useState<"approve" | "discard" | "cancel" | null>(null);
  const confirmCopy = {
    approve: {
      title: "Approve and apply this run?",
      okText: "Approve and apply",
      danger: false,
      body: planSummary ? (
        <>
          The plan is applied to the workspace: {planSummary}.
          {planTotals && planTotals.delete > 0 && (
            <>
              {" "}
              <strong>
                {planTotals.delete} {planTotals.delete === 1 ? "resource is" : "resources are"} destroyed.
              </strong>
            </>
          )}
        </>
      ) : (
        "The plan is applied to the workspace."
      ),
      onOk: handleApprove,
    },
    discard: {
      title: "Discard this run?",
      okText: "Discard run",
      danger: true,
      body: "The plan is not applied and the run is marked as discarded. Your infrastructure stays as it is.",
      onOk: handleDiscard,
    },
    cancel: {
      title: "Cancel this run?",
      okText: "Cancel run",
      danger: true,
      body: "The run stops where it is. Resources it already changed stay changed, so the next plan may show them as drift.",
      onOk: handleCancel,
    },
  };
  // The confirm modal only stands while the run still allows its action (same conditions as the buttons).
  const currentStatus = job?.data?.attributes.status;
  const isConfirmActionAllowed = (action: "approve" | "discard" | "cancel") =>
    action === "cancel"
      ? currentStatus === "running" || currentStatus === "pending"
      : currentStatus === "waitingApproval" && !hasPolicyBlockingViolations && canApprove;
  const confirmActionAllowed = confirmAction != null && isConfirmActionAllowed(confirmAction);
  const pendingConfirm = confirmAction && confirmActionAllowed ? confirmCopy[confirmAction] : null;

  useEffect(() => {
    if (confirmAction == null || confirmActionAllowed) return;
    setConfirmAction(null);
    // While our own PATCH is in flight the status change is the expected result, not a surprise.
    if (!actionPending) message.info("This run changed status; nothing was sent.");
  }, [confirmAction, confirmActionAllowed, actionPending]);

  useEffect(() => {
    setConfirmAction(null);
  }, [jobId]);

  const policyVerdict = !policyEvaluation
    ? null
    : (policyEvaluation.hardMandatoryViolations ?? 0) > 0
      ? { color: "error", text: "Failed" }
      : policyOverridden
        ? { color: "warning", text: "Overridden" }
        : (policyEvaluation.softMandatoryViolations ?? 0) > 0
          ? { color: "warning", text: "Action required" }
          : { color: "success", text: "Compliant" };

  const renderActionBar = () => {
    const status = job?.data?.attributes.status;
    const approvalTeam = job?.data?.attributes.approvalTeam;

    if (status === "waitingApproval" && !hasPolicyBlockingViolations) {
      return (
        <div className="job-action-bar" role="region" aria-label="Run approval">
          <div className="job-action-bar-text">
            <strong>Waiting for approval.</strong>{" "}
            {planSummary ? (
              <span className="job-action-bar-summary">{planSummary}.</span>
            ) : (
              "The plan is ready to review."
            )}{" "}
            {policyVerdict && (
              <span className="job-action-bar-policy">
                Policy <Tag color={policyVerdict.color}>{policyVerdict.text}</Tag>
              </span>
            )}{" "}
            {approvalTeam ? (
              <>
                Someone from <strong>{approvalTeam}</strong> must approve
                {canApprove ? "" : "; you are not a member"}.
              </>
            ) : canApprove ? (
              ""
            ) : (
              "You do not have permission to approve runs on this workspace."
            )}
          </div>
          {canApprove && (
            <Flex gap="small" wrap>
              <Button
                icon={<CheckOutlined />}
                type="primary"
                loading={actionPending}
                onClick={() => setConfirmAction("approve")}
                data-testid="approve-run"
              >
                Approve
              </Button>
              <Button
                icon={<CloseOutlined />}
                danger
                disabled={actionPending}
                onClick={() => setConfirmAction("discard")}
                data-testid="discard-run"
              >
                Discard run
              </Button>
            </Flex>
          )}
        </div>
      );
    }

    if (status === "running" || status === "pending") {
      return (
        <div className="job-action-bar" role="region" aria-label="Run controls">
          <div className="job-action-bar-text">
            <strong>{status === "running" ? "Running." : "Queued."}</strong> Cancel the run to stop it before it
            finishes.
          </div>
          <Button
            icon={<StopOutlined />}
            danger
            loading={actionPending}
            onClick={() => setConfirmAction("cancel")}
            data-testid="cancel-run"
          >
            Cancel run
          </Button>
        </div>
      );
    }

    return null;
  };

  const renderSourceFacts = (attributes: Job["attributes"], vcs: VcsRunLinks) => {
    if (workspaceDefaultBranch === "remote-content") {
      return <p className="run-facts-note">CLI-driven workflow: no VCS source for this run.</p>;
    }
    const overrideBranch = (attributes as { overrideBranch?: string }).overrideBranch;
    const facts: { label: string; value?: string; mono: boolean; href?: string }[] = [
      { label: "Source", value: workspaceSource, mono: true },
      { label: "Default branch", value: workspaceDefaultBranch, mono: true },
      {
        label: "Run branch",
        value: overrideBranch !== workspaceDefaultBranch ? overrideBranch : undefined,
        mono: true,
      },
      { label: "Pull request", value: vcs.pullRequest?.label, mono: false, href: vcs.pullRequest?.href },
      { label: "Commit", value: attributes.commitId, mono: true, href: vcs.commit?.href },
      { label: "VCS", value: workspaceVcsName, mono: false },
    ].filter((fact) => fact.value);
    if (facts.length === 0) return null;
    return (
      <dl className="run-facts">
        {facts.map((fact) => (
          <div key={fact.label}>
            <dt>{fact.label}</dt>
            <dd>
              <VcsRunRef link={{ label: fact.value ?? "", href: fact.href }}>
                {fact.mono ? <code>{fact.value}</code> : fact.value}
              </VcsRunRef>
            </dd>
          </div>
        ))}
      </dl>
    );
  };

  if (loading || !job?.data || !steps) {
    return (
      <Spin spinning description="Loading run...">
        <div className="run-detail-loading" />
      </Spin>
    );
  }

  const attributes = job.data.attributes;
  const vcs = runVcsLinks({
    source: workspaceSource,
    vcsType: workspaceVcsType,
    via: attributes.via,
    prNumber: attributes.prNumber,
    commitId: attributes.commitId,
  });
  const guard = parseIncompleteVariableGuard(attributes.output);
  // Only a run that is over can have been closed by Terrakube; the line in the output means nothing on one that is not.
  const closedReason =
    attributes.status === "failed" || attributes.status === "cancelled"
      ? parseClosedByTerrakube(attributes.output)
      : null;

  return (
    <div className="run-detail">
      {guard != null && renderIncompleteVariableAlert(guard)}
      {closedReason != null && (
        <Alert type="warning" showIcon title="Run closed by Terrakube" description={closedReason} />
      )}
      {attributes.prCommentError ? renderPrCommentErrorAlert(attributes.prCommentError, attributes.prNumber) : null}
      <header className="run-header">
        <div className="job-headline">
          <WorkspaceStatusTag status={attributes.status} />
          <h2 className="job-headline-title">Run #{job.data.id}</h2>
          {(workspaceName || vcs.commit) && (
            <span className="job-headline-meta">
              {workspaceName}
              {workspaceName && vcs.commit && " · "}
              {vcs.commit && (
                <VcsRunRef link={vcs.commit}>
                  <code>{vcs.commit.label}</code>
                </VcsRunRef>
              )}
            </span>
          )}
        </div>
        <p className="run-byline">
          <Avatar size={20} shape="square" icon={<UserOutlined />} />
          <span>
            <strong>{attributes.createdBy}</strong> triggered a run from{" "}
            <strong>
              <JobViaRef via={attributes.via} pullRequest={vcs.pullRequest} />
            </strong>{" "}
            {attributes.createdDate ? relativeTime(attributes.createdDate) : ""}
            <ApprovalAttribution approvedBy={attributes.approvedBy} approvedAt={attributes.approvedAt} />
          </span>
        </p>
        {renderSourceFacts(attributes, vcs)}
        {attributes.variableNames && attributes.variableNames.length > 0
          ? renderJobVariables(attributes.variableNames)
          : null}
      </header>
      {renderActionBar()}
      {triggeredBy && (
        <Alert
          type="info"
          showIcon
          description={
            <>
              This run started because{" "}
              {triggeredBy.workspaceId ? (
                <Link
                  to={`/organizations/${organizationId}/workspaces/${triggeredBy.workspaceId}/runs/${triggeredBy.jobId}`}
                >
                  run #{triggeredBy.jobId} on {triggeredBy.workspaceName}
                </Link>
              ) : (
                <b>run #{triggeredBy.jobId}</b>
              )}{" "}
              {attributes.via === "WorkspaceDriftRemediate" ? "detected infrastructure drift." : "changed state."}
              {(attributes.cascadeDepth ?? 0) > 1 && ` It is ${attributes.cascadeDepth} triggers deep in the chain.`}
            </>
          }
        />
      )}

      {infracost && (
        <Collapse
          className="run-panel"
          defaultActiveKey={["cost-estimation"]}
          items={[
            {
              key: "cost-estimation",
              label: (() => {
                if (infracost.status === "ERROR") {
                  return (
                    <span className="run-panel-label">
                      <DollarOutlined className="run-panel-icon" aria-hidden />
                      <h3 className="run-panel-title">Cost Estimation (Infracost)</h3>
                      <Tag color="warning">Unavailable</Tag>
                    </span>
                  );
                }
                const delta = formatCostDelta(
                  infracost.diffTotalMonthlyCost,
                  infracost.pastTotalMonthlyCost,
                  infracost.currency
                );
                const tagColor =
                  delta.direction === "increase" ? "red" : delta.direction === "decrease" ? "green" : "default";
                return (
                  <span className="run-panel-label">
                    <DollarOutlined className="run-panel-icon" aria-hidden />
                    <h3 className="run-panel-title">Cost Estimation (Infracost)</h3>
                    <Tag>{formatMonthlyCost(infracost.totalMonthlyCost, infracost.currency)}</Tag>
                    {infracost.diffTotalMonthlyCost != null && <Tag color={tagColor}>{delta.text}</Tag>}
                  </span>
                );
              })(),
              children: <CostEstimationOutput infracost={infracost} />,
            },
          ]}
        />
      )}

      {policyEvaluation && policyVerdict && (
        <Collapse
          className="run-panel"
          defaultActiveKey={["policy-guardrails"]}
          items={[
            {
              key: "policy-guardrails",
              label: (
                <span className="run-panel-label">
                  <SafetyCertificateOutlined className="run-panel-icon" aria-hidden />
                  <h3 className="run-panel-title">Policy checks</h3>
                  <Tag color={policyVerdict.color}>{policyVerdict.text}</Tag>
                </span>
              ),
              children: (
                <PolicyChecksOutput
                  policyEvaluation={policyEvaluation}
                  jobId={jobId}
                  organizationId={organizationId || job.data.relationships?.organization?.data?.id}
                  workspaceId={job.data.relationships?.workspace?.data?.id}
                  workspaceName={jobWorkspaceName}
                  status={attributes.status}
                  approvalTeam={attributes.approvalTeam}
                  canApprove={canApprove}
                  overridden={policyOverridden}
                  onOverrideSuccess={() => {
                    void refreshJobDetails();
                  }}
                  onRejectSuccess={() => {
                    void refreshJobDetails();
                  }}
                />
              ),
            },
          ]}
        />
      )}

      <RunDiagnostics diagnostics={runDiagnostics} />

      {steps.map((item) => {
        // Steps with nothing to show yet (e.g. a pending approval step) still render through
        // Collapse rather than a bare Card - a disabled panel keeps the same arrow/label/extra
        // grid as every expandable step, so rows stay in one aligned column.
        const isCollapsible = shouldStepBeCollapsible(item);

        return (
          <Collapse
            key={item.id}
            className="run-panel"
            activeKey={isCollapsible ? (activeStepKeys[item.id] ?? []) : []}
            onChange={(keys) => {
              userToggledStepIds.current.add(item.id);
              setActiveStepKeys((previous) => ({
                ...previous,
                [item.id]: Array.isArray(keys) ? keys : [keys],
              }));
            }}
            items={[
              {
                key: "2",
                label: renderStepLabel(item),
                collapsible: isCollapsible ? undefined : "disabled",
                extra: renderStepExtra(item),
                children: isCollapsible ? renderStepContent(item) : undefined,
              },
            ]}
          />
        );
      })}

      {pendingConfirm && (
        <Modal
          className="form-modal"
          open
          title={pendingConfirm.title}
          onCancel={() => setConfirmAction(null)}
          footer={
            <Flex gap="small">
              <Button
                type="primary"
                danger={pendingConfirm.danger}
                loading={actionPending}
                onClick={() => {
                  void pendingConfirm.onOk().then(() => setConfirmAction(null));
                }}
                data-testid="confirm-run-action"
              >
                {pendingConfirm.okText}
              </Button>
              <Button onClick={() => setConfirmAction(null)}>Back</Button>
            </Flex>
          }
        >
          <Typography.Paragraph>{pendingConfirm.body}</Typography.Paragraph>
        </Modal>
      )}
    </div>
  );
};
