import { Alert, Button, message, Modal, Pagination, Tag, Tooltip, Typography } from "antd";
import { PolicyResult } from "../runPolicyService";
import RunPolicyTag from "./RunPolicyTag";
import VcsRunRef, { JobViaRef } from "./VcsRunRef";
import runVcsLinks from "../utils/runVcsLinks";
import { FieldTimeOutlined, WarningOutlined } from "@ant-design/icons";
import { FiGitCommit } from "react-icons/fi";
import type { RunLink } from "@/modules/navigation/workspaceAddress";
import { Link, useParams } from "react-router-dom";
import { FlatJob, JobStatus } from "../../../domain/types";
import { useState, useEffect, useMemo, useRef } from "react";
import axiosInstance from "../../../config/axiosConfig";
import { ORGANIZATION_ARCHIVE } from "../../../config/actionTypes";
import RunFilter, { ALL_RUNS } from "./RunFilter";
import WorkspaceStatusTag from "@/components/display/WorkspaceStatusTag";
import PlanSummaryText from "./PlanSummaryText";
import { EmptyState } from "@/components/feedback/EmptyState";
import { formatDateTime, formatDuration } from "@/modules/utils/dates";
import { approveRuns } from "@/modules/projects/bulkWorkspaceActions";
import DisabledReason from "@/modules/projects/DisabledReason";
import { isTerminalStatus } from "@/domain/Jobs/stepStatus";
import "@/domain/Jobs/runTokens.css";
import "./RunList.css";

// Storage keys for persisting pagination and filter state. Each workspace has its own, so a filter set
// on one workspace never hides the runs of another.
const RUNS_PAGE_KEY = "runsCurrentPage";
const RUNS_FILTER_KEY = "runsFilterValue";
const RUNS_TEMPLATE_FILTER_KEY = "runsTemplateFilter";
const scopedKey = (key: string, workspaceId?: string) => (workspaceId ? `${key}:${workspaceId}` : key);
const PAGE_SIZE = 10;

// Safely parse JSON with a fallback value
const safeJsonParse = (jsonString: string | null, fallback: any): any => {
  if (!jsonString) return fallback;

  try {
    return JSON.parse(jsonString);
  } catch {
    return fallback;
  }
};

type Props = {
  /** The workspace the runs belong to. The filters and the page are remembered per workspace. */
  workspaceId?: string;
  /** The workspace's repository, for linking each run's pull request and commit. */
  source?: string;
  /** The workspace's VCS connection type, which names the provider of a self-hosted repository. */
  vcsType?: string;
  jobs: FlatJob[];
  onRunClick: (id: string) => void;
  runLink: RunLink;
  /** Shows an Approve button on a run that waits for approval. Where the person may not approve, leave it off. */
  canApprove?: boolean;
  /** The policy result of each run by id, for the runs that were evaluated. Rows without one show nothing. */
  policyByRun?: Record<string, PolicyResult>;
  /** Whether those results are known. While they are being read a run cannot be approved, and if they could not be read the approval says so. */
  policyState?: PolicyReadState;
  /** Called after a run was approved, so the page can load the run again. */
  onApproved?: () => void;
};

// Only a failed policy check holds a run back, as in the bulk approval: advisory warnings do not block approval.
const heldBack = (policy?: PolicyResult) => policy === "FAILED";

/** Whether the policy results of the runs have been read, are still being read, or could not be read. */
export type PolicyReadState = "loading" | "failed" | "ready";

const POLICY_WARNING: Partial<Record<PolicyResult, string>> = {
  FAILED: "The policy check found violations on this run. Open the run to read the findings before you approve it.",
  WARNING: "The policy check found advisory warnings on this run. They do not block approval.",
  OVERRIDDEN: "A policy violation on this run was overridden.",
};

/** What approving one run does, as the bulk approval says it: the plan's totals, a warning for a destroy, the policy. */
function ApprovalImpact({
  item,
  policy,
  policyState,
}: {
  item: FlatJob;
  policy?: PolicyResult;
  policyState?: PolicyReadState;
}) {
  const known = item.planAdd != null && item.planChange != null && item.planDestroy != null;
  const destroys = known && (item.planDestroy ?? 0) > 0;
  const policyWarning = policy
    ? POLICY_WARNING[policy]
    : policyState === "failed"
      ? "The policy result could not be read. Terrakube still refuses to approve a run that its policy blocks."
      : undefined;
  return (
    <div className="run-approval-impact">
      <p>Approving lets the run go ahead.</p>
      <Alert
        type={destroys || !known ? "warning" : "info"}
        showIcon
        title={
          !known
            ? "What approving destroys is not known: the run has no plan summary"
            : destroys
              ? `Approving will destroy ${item.planDestroy} resource${item.planDestroy === 1 ? "" : "s"}`
              : "Approving will not destroy anything"
        }
        description={
          known ? `${item.planAdd} to add, ${item.planChange} to change, ${item.planDestroy} to destroy.` : undefined
        }
      />
      {policyWarning && <Alert type="warning" showIcon title={policyWarning} />}
    </div>
  );
}

/** Only "clean" is no drift: a check that did not finish says so and is not reported as clean. */
function driftLabel(result: string) {
  if (result === "drift") return "Drift detected";
  if (result === "clean") return "No drift";
  return "Drift check did not finish";
}

/** As in the bulk approval, a run whose policy check failed is read before it is approved, and not approved from here. */
function ApproveButton({ held, reading, onApprove }: { held: boolean; reading: boolean; onApprove: () => void }) {
  const disabled = held || reading;
  return (
    <DisabledReason
      disabled={disabled}
      reason={
        held
          ? "The policy check failed on this run. Open the run and read the findings: a run with soft violations can be approved after they are overridden, and one with hard violations cannot."
          : "The policy result of this run is still being read."
      }
    >
      <Button size="small" type="primary" disabled={disabled} onClick={onApprove}>
        Approve
      </Button>
    </DisabledReason>
  );
}

export default function RunList({
  workspaceId,
  source,
  vcsType,
  jobs,
  onRunClick,
  runLink,
  canApprove = false,
  policyByRun,
  policyState = "ready",
  onApproved,
}: Props) {
  const pageKey = scopedKey(RUNS_PAGE_KEY, workspaceId);
  const filterKey = scopedKey(RUNS_FILTER_KEY, workspaceId);
  const templateFilterKey = scopedKey(RUNS_TEMPLATE_FILTER_KEY, workspaceId);
  const [currentPage, setCurrentPage] = useState<number>(parseInt(sessionStorage.getItem(pageKey) || "1"));
  const [templateNames, setTemplateNames] = useState<{ [key: string]: string }>({});
  const { orgid } = useParams();
  // A deep link has the organization in the URL before anything has put it in sessionStorage.
  const organizationId = orgid ?? sessionStorage.getItem(ORGANIZATION_ARCHIVE);
  const [status, setStatus] = useState<string>(sessionStorage.getItem(filterKey) || ALL_RUNS);
  const [templateIds, setTemplateIds] = useState<string[]>(
    safeJsonParse(sessionStorage.getItem(templateFilterKey), [])
  );
  const [search, setSearch] = useState("");

  useEffect(() => {
    sessionStorage.setItem(pageKey, currentPage.toString());
  }, [pageKey, currentPage]);

  useEffect(() => {
    sessionStorage.setItem(filterKey, status);
    sessionStorage.setItem(templateFilterKey, JSON.stringify(templateIds));
  }, [filterKey, templateFilterKey, status, templateIds]);

  // Load all templates to map template IDs to names
  useEffect(() => {
    if (!organizationId) return;
    // Without the names the filter falls back to "Template <id>".
    axiosInstance
      .get(`organization/${organizationId}/template`)
      .then((response) => {
        const templateMap: { [key: string]: string } = {};
        response.data.data.forEach((template: any) => {
          templateMap[template.id] = template.attributes.name;
        });
        setTemplateNames(templateMap);
      })
      .catch(() => {});
  }, [organizationId]);

  const statusCounts = useMemo(() => {
    const counts: Record<string, number> = { [ALL_RUNS]: jobs.length };
    jobs.forEach((job) => {
      counts[job.status] = (counts[job.status] ?? 0) + 1;
    });
    return counts;
  }, [jobs]);

  const templateOptions = useMemo(
    () =>
      [...new Set(jobs.map((job) => job.templateReference).filter((id): id is string => Boolean(id)))].map((id) => ({
        label: templateNames[id] || `Template ${id}`,
        value: id,
      })),
    [jobs, templateNames]
  );

  const sortedJobs = useMemo(() => {
    const query = search.trim().toLowerCase();
    return jobs
      .filter((job) => status === ALL_RUNS || job.status === status)
      .filter(
        (job) => templateIds.length === 0 || (job.templateReference && templateIds.includes(job.templateReference))
      )
      .filter(
        (job) =>
          !query || [job.title, job.createdBy, job.commitId, `#${job.id}`].some((v) => v?.toLowerCase().includes(query))
      )
      .sort((a, b) => parseInt(b.id) - parseInt(a.id));
  }, [jobs, status, templateIds, search]);

  const paginatedJobs = sortedJobs.slice((currentPage - 1) * PAGE_SIZE, currentPage * PAGE_SIZE);

  // The newest run of the workspace, whatever the filters show.
  const currentId = jobs.reduce((max, job) => Math.max(max, parseInt(job.id)), -1).toString();

  // Back to the first page when the filters leave fewer pages than the saved one.
  useEffect(() => {
    if (currentPage > 1 && Math.ceil(sortedJobs.length / PAGE_SIZE) < currentPage) {
      setCurrentPage(1);
    }
  }, [sortedJobs.length, currentPage]);

  // A second click while the dialog is open would stack another one, and approve the run twice.
  const confirming = useRef(false);
  const approve = (item: FlatJob) => {
    if (confirming.current) return;
    confirming.current = true;
    Modal.confirm({
      afterClose: () => {
        confirming.current = false;
      },
      title: `Approve run #${item.id}?`,
      content: <ApprovalImpact item={item} policy={policyByRun?.[String(item.id)]} policyState={policyState} />,
      okText: "Approve",
      onOk: async () => {
        if (!organizationId) return;
        try {
          const outcome = await approveRuns(organizationId, [item.id]);
          if (outcome.failed.length) message.error(outcome.failed[0].reason);
          else message.success(`Approved run #${item.id}`);
        } catch (err: any) {
          // approveRuns reports a refused approval itself; this is for what it did not expect.
          message.error(err?.message ?? `Run #${item.id} could not be approved`);
        }
        onApproved?.();
      },
    });
  };

  const clearFilters = () => {
    setStatus(ALL_RUNS);
    setTemplateIds([]);
    setSearch("");
  };

  return (
    <section className="run-list-section" aria-labelledby="run-list-title">
      <Typography.Title level={3} id="run-list-title">
        Runs ({jobs.length})
      </Typography.Title>
      {jobs.length === 0 ? (
        <EmptyState description="No runs yet. Use Run now to start the first plan for this workspace." />
      ) : (
        <>
          <RunFilter
            status={status}
            onStatusChange={setStatus}
            statusCounts={statusCounts}
            templateIds={templateIds}
            onTemplateIdsChange={setTemplateIds}
            templateOptions={templateOptions}
            search={search}
            onSearchChange={setSearch}
          />
          {/* The filters are remembered for the session, so a list that looks short says why. */}
          {sortedJobs.length > 0 && (status !== ALL_RUNS || templateIds.length > 0 || search.trim() !== "") && (
            <div className="run-list-filter-note">
              Showing {sortedJobs.length} of {jobs.length} runs.{" "}
              <Button type="link" size="small" onClick={clearFilters}>
                Clear filters
              </Button>
            </div>
          )}
          {sortedJobs.length === 0 ? (
            <EmptyState description="No runs match these filters.">
              <Button onClick={clearFilters}>Clear filters</Button>
            </EmptyState>
          ) : (
            <ul className="run-list">
              {paginatedJobs.map((item) => {
                const vcs = runVcsLinks({
                  source,
                  vcsType,
                  via: item.via,
                  prNumber: item.prNumber,
                  commitId: item.commitId,
                });
                const templateName = item.templateReference ? templateNames[item.templateReference] : undefined;
                const duration = isTerminalStatus(item.status)
                  ? formatDuration(item.createdDate, item.updatedDate)
                  : null;
                return (
                  <li key={item.id} className="run-row">
                    <div className="run-row-body">
                      <div className="run-row-title">
                        <Link
                          {...runLink(item.id)}
                          onClick={() => onRunClick(item.id)}
                          className="run-row-link"
                          title={item.title}
                        >
                          {item.title}
                        </Link>
                        {item.id === currentId && <Tag>Current</Tag>}
                      </div>
                      <p className="run-row-meta">
                        <span>
                          <code>#{item.id}</code>
                        </span>
                        <span>
                          <strong>{item.createdBy}</strong>{" "}
                          <Tooltip title={formatDateTime(item.createdDate)}>
                            <span className="run-row-time">{item.latestChange}</span>
                          </Tooltip>
                        </span>
                        <span>
                          via <JobViaRef via={item.via} pullRequest={vcs.pullRequest} />
                        </span>
                        {item.driftResult && <span>{driftLabel(item.driftResult)}</span>}
                        {item.planAdd != null && (
                          <PlanSummaryText add={item.planAdd} change={item.planChange} destroy={item.planDestroy} />
                        )}
                        {templateName && <span>{templateName}</span>}
                        {vcs.commit && (
                          <span>
                            <FiGitCommit aria-label="commit" />{" "}
                            <VcsRunRef link={vcs.commit}>
                              <code>{vcs.commit.label}</code>
                            </VcsRunRef>
                          </span>
                        )}
                        {duration && (
                          <span>
                            <FieldTimeOutlined aria-label="duration" /> {duration}
                          </span>
                        )}
                      </p>
                    </div>
                    <div className="run-row-status">
                      {item.prCommentError && (
                        <Tooltip title={item.prCommentError}>
                          <WarningOutlined className="run-row-warning" aria-label="Pull request comment failed" />
                        </Tooltip>
                      )}
                      {canApprove && item.status === JobStatus.WaitingApproval && (
                        <ApproveButton
                          held={heldBack(policyByRun?.[String(item.id)])}
                          reading={policyState === "loading"}
                          onApprove={() => approve(item)}
                        />
                      )}
                      {policyByRun?.[String(item.id)] && <RunPolicyTag result={policyByRun[String(item.id)]} />}
                      <WorkspaceStatusTag status={item.status} />
                    </div>
                  </li>
                );
              })}
            </ul>
          )}
          {sortedJobs.length > PAGE_SIZE && (
            <Pagination
              className="run-list-pagination"
              current={currentPage}
              pageSize={PAGE_SIZE}
              total={sortedJobs.length}
              onChange={setCurrentPage}
              showSizeChanger={false}
            />
          )}
        </>
      )}
    </section>
  );
}
