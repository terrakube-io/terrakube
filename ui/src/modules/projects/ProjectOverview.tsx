import MoveExistingModal from "./MoveExistingModal";
import { NEVER_RUN_LABEL } from "@/modules/utils/dates";
import { Alert, Button, Card, Skeleton, Tooltip, Typography } from "antd";
import { projectOrigin, rememberWorkspaceOrigin } from "@/modules/workspaces/workspaceOrigin";
import { useEffect, useState } from "react";
import { ClockCircleOutlined, CloseCircleOutlined, SafetyOutlined, SwapOutlined } from "@ant-design/icons";
import { Action, ActionCard, HealthRing, StatusBadge, Tone } from "@/components/display/OverviewCards/OverviewCards";
import { RingSegment } from "@/components/display/OverviewCards/overviewModel";
import { badgeForStatusTone } from "@/components/display/OverviewCards/statusBadge";
import { Link, useNavigate } from "react-router-dom";
import { EmptyState } from "@/components/feedback/EmptyState";
import { ProjectSummaryModel } from "@/domain/types";
import projectService, { ProjectWorkspaceBrief } from "./projectService";
import { HealthKey, shortAgo, shortDuration } from "./projectHealth";
import { describeWorkspace } from "./projectStatus";
import DisabledReason from "./DisabledReason";
import { SourceMix } from "./SourceMix";
import { attentionFilter, attentionLinkLabel, projectWorkspacesLink, statusForHealth } from "./projectLinks";
import { formatDriftCounts, formatDriftCountsAccessible } from "@/modules/workspaces/driftService";
import ProjectDelivery from "./ProjectDelivery";

type Props = {
  orgid: string;
  /** Known from the address, so the parts that do not need the counts can still be drawn when the counts fail. */
  projectId?: string;
  summary: ProjectSummaryModel | null;
  loading: boolean;
  /** Set when the counts could not be loaded, so they are never drawn as 0. */
  failed?: boolean;
  onRetry?: () => void;
  /** Whether this person may create workspaces in the project, and move existing ones into it. */
  canCreateWorkspace?: boolean;
  canMoveWorkspaces?: boolean;
};

// Which part of the health bar a state of the ring is. Running and queued workspaces are one wedge and have no list.
const RING_TO_HEALTH: Partial<Record<RingSegment["key"], HealthKey>> = {
  completed: "completed",
  failed: "failed",
  waiting: "waiting",
  never: "never",
};

function StatusLine({
  orgid,
  projectId,
  workspace,
  opens = "workspace",
}: {
  orgid: string;
  projectId: string;
  workspace: ProjectWorkspaceBrief;
  /** A workspace that needs attention opens on its runs, which is where a failure or a pending approval is read. */
  opens?: "workspace" | "runs";
}) {
  const isDriftedOnly =
    workspace.driftStatus === "drifted" &&
    workspace.lastJobStatus !== "failed" &&
    workspace.lastJobStatus !== "waitingApproval" &&
    workspace.policyComplianceStatus !== "NON_COMPLIANT";
  const { label: baseLabel, tone } = describeWorkspace(workspace.lastJobStatus, workspace.policyComplianceStatus);
  const driftSummary =
    workspace.driftStatus === "drifted"
      ? formatDriftCounts(workspace.driftAdd, workspace.driftChange, workspace.driftDestroy)
      : null;
  const driftAccessible =
    workspace.driftStatus === "drifted"
      ? formatDriftCountsAccessible(workspace.driftAdd, workspace.driftChange, workspace.driftDestroy)
      : null;
  const label = isDriftedOnly ? `Drifted${driftSummary ? ` (${driftSummary})` : ""}` : baseLabel;
  // A policy violation is the one amber state that is not a clock: nothing is waiting, a rule is broken.
  const badge = isDriftedOnly
    ? { tone: "warning" as Tone, icon: <SwapOutlined /> }
    : label === "Non-compliant"
      ? { tone: "warning" as Tone, icon: <SafetyOutlined /> }
      : badgeForStatusTone(tone);
  const remember = () => rememberWorkspaceOrigin(workspace.id, projectOrigin(orgid, projectId));
  const targetUrl =
    isDriftedOnly && workspace.driftJobId != null
      ? `/organizations/${orgid}/workspaces/${workspace.id}/runs/${workspace.driftJobId}`
      : `/organizations/${orgid}/workspaces/${workspace.id}/runs`;
  return (
    <li className="overview-row">
      <StatusBadge tone={badge.tone}>{badge.icon}</StatusBadge>
      <span className="overview-row-main">
        <Link
          to={`/organizations/${orgid}/workspaces/${workspace.id}${opens === "runs" ? "/runs" : ""}`}
          onClick={remember}
        >
          <strong>{workspace.name}</strong>
        </Link>
        <Tooltip title={workspace.lastJobDate ? new Date(workspace.lastJobDate).toLocaleString() : "No runs yet"}>
          <Typography.Text type="secondary" className="overview-row-sub">
            {isDriftedOnly ? "Drifted" : baseLabel}
            {driftSummary && (
              <>
                {" "}
                (
                <Tooltip title={driftAccessible ?? undefined}>
                  <span title={driftAccessible ?? undefined}>{driftSummary}</span>
                </Tooltip>
                )
              </>
            )}
            {workspace.lastJobDate ? ` · ${shortAgo(workspace.lastJobDate)}` : ""}
            {workspace.lastJobDate && (
              <span className="project-sr-only"> ({new Date(workspace.lastJobDate).toLocaleString()})</span>
            )}
          </Typography.Text>
        </Tooltip>
      </span>
      {/* The status leads to the runs, which is where a failure, pending approval, or drift plan is read. */}
      <Link
        to={targetUrl}
        onClick={remember}
        aria-label={
          isDriftedOnly && workspace.driftJobId != null
            ? `View drift plan for ${workspace.name}`
            : `${label}, open the runs of ${workspace.name}`
        }
      >
        {isDriftedOnly && workspace.driftJobId != null ? "View plan" : "Open"}
      </Link>
    </li>
  );
}

/** Where the project's teams are. Needs no counts. */
function ProjectDetailsCard({ orgid, projectId, teamCount }: { orgid: string; projectId: string; teamCount?: number }) {
  return (
    <Card className="overview-card" role="region" aria-label="Details">
      <h3 className="overview-card-title">Details</h3>
      <dl className="project-overview-details">
        <div>
          <dt>Teams</dt>
          <dd>
            <Link to={`/organizations/${orgid}/projects/${projectId}/teams`}>
              {teamCount === undefined ? "Manage access" : `${teamCount} with access`}
            </Link>
          </dd>
        </div>
      </dl>
    </Card>
  );
}

export default function ProjectOverview({
  orgid,
  projectId: knownProjectId,
  summary,
  loading,
  failed = false,
  onRetry,
  canCreateWorkspace = false,
  canMoveWorkspaces = false,
}: Props) {
  const [attention, setAttention] = useState<ProjectWorkspaceBrief[]>([]);
  const [recent, setRecent] = useState<ProjectWorkspaceBrief[]>([]);
  // A list that is still loading, or could not be loaded, is never drawn as an empty one.
  const [attentionState, setAttentionState] = useState<"loading" | "ready" | "failed">("ready");
  const [recentState, setRecentState] = useState<"loading" | "ready" | "failed">("loading");
  const navigate = useNavigate();
  const [addOpen, setAddOpen] = useState(false);
  // A workspace in Needs attention is not listed again under Recent activity, so that card waits for the other one.
  const recentOnly = recent.filter((workspace) => !attention.some((each) => each.id === workspace.id));
  const projectId = summary?.id;
  const attentionCount = summary?.attentionCount ?? 0;
  const workspaceCount = summary?.workspaceCount ?? 0;

  useEffect(() => {
    if (!projectId) return;
    let current = true;
    setRecentState("loading");
    projectService.listRecentWorkspaces(orgid, projectId).then((response) => {
      if (!current) return;
      setRecent(response.isError ? [] : (response.data ?? []));
      setRecentState(response.isError ? "failed" : "ready");
    });
    return () => {
      current = false;
    };
  }, [orgid, projectId, workspaceCount]);

  useEffect(() => {
    if (!projectId || attentionCount === 0) {
      setAttention([]);
      setAttentionState("ready");
      return;
    }
    let current = true;
    setAttentionState("loading");
    projectService.listAttentionWorkspaces(orgid, projectId).then((response) => {
      if (!current) return;
      setAttention(response.isError ? [] : (response.data ?? []));
      setAttentionState(response.isError ? "failed" : "ready");
    });
    return () => {
      current = false;
    };
  }, [orgid, projectId, attentionCount]);

  if (failed) {
    const id = knownProjectId ?? summary?.id;
    return (
      <div className="project-overview">
        <Alert
          type="warning"
          showIcon
          title="The health counts of this project could not be loaded."
          description="The failed, waiting and non-compliant numbers are missing, not zero. Workspaces, Teams and Settings still work."
          action={
            onRetry && (
              <Button size="small" onClick={onRetry}>
                Retry
              </Button>
            )
          }
        />
        {id && (
          <div className="overview-columns">
            <ProjectDelivery orgid={orgid} projectId={id} />
            <ProjectDetailsCard orgid={orgid} projectId={id} />
          </div>
        )}
      </div>
    );
  }
  if (loading && !summary) return <Skeleton active paragraph={{ rows: 6 }} />;
  if (!summary) return <Alert type="warning" showIcon title="Project summary is not available" />;

  const wait = shortDuration(summary.queuedSince);
  const queuedLabel =
    summary.queuedJobCount > 0 && wait && wait !== "now" ? `queued now (longest wait ${wait})` : "queued now";

  const actions: Action[] = [
    {
      key: "failed",
      icon: <CloseCircleOutlined />,
      tone: "error",
      count: summary.failedCount,
      label: "Failed runs",
      cta: "Review",
      to: projectWorkspacesLink(orgid, summary.id, { status: "failed" }),
    },
    {
      key: "waiting",
      icon: <ClockCircleOutlined />,
      tone: "warning",
      count: summary.waitingApprovalCount,
      label: "Waiting approval",
      cta: "Open approvals",
      to: projectWorkspacesLink(orgid, summary.id, { status: "waitingApproval" }),
    },
    {
      key: "policy",
      icon: <SafetyOutlined />,
      tone: "accent",
      count: summary.nonCompliantCount,
      label: "Policy violations",
      cta: "View",
      to: projectWorkspacesLink(orgid, summary.id, { policy: "NON_COMPLIANT" }),
    },
    {
      key: "drifted",
      icon: <SwapOutlined />,
      tone: "warning",
      count: summary.driftedCount ?? 0,
      label: "Drifted",
      cta: "View",
      to: projectWorkspacesLink(orgid, summary.id, { drift: "drifted" }),
    },
  ];

  // A project with no workspaces has nothing to count, rank or measure: say so once and offer the way forward.
  const emptyProject = summary.workspaceCount === 0;

  return (
    <div className="project-overview">
      {emptyProject && (
        <Card size="small">
          <EmptyState description="No workspaces in this project yet.">
            <DisabledReason
              disabled={!canCreateWorkspace}
              reason="Creating a workspace needs the Manage Workspaces permission."
            >
              <Button
                type="primary"
                disabled={!canCreateWorkspace}
                onClick={() => navigate(`/organizations/${orgid}/workspaces/create?projectId=${summary.id}`)}
              >
                New workspace
              </Button>
            </DisabledReason>
            <DisabledReason
              disabled={!canMoveWorkspaces}
              reason="Moving workspaces into a project needs the Manage Workspaces permission or the Admin role on the project."
            >
              <Button disabled={!canMoveWorkspaces} onClick={() => setAddOpen(true)}>
                Add unassigned
              </Button>
            </DisabledReason>
          </EmptyState>
        </Card>
      )}
      {emptyProject ? (
        <ProjectDetailsCard orgid={orgid} projectId={summary.id} teamCount={summary.teamCount} />
      ) : (
        <>
          <div className="overview-top">
            <HealthRing
              title="Project health"
              total={summary.workspaceCount}
              status={{
                completed: summary.completedCount,
                failed: summary.failedCount,
                waiting: summary.waitingApprovalCount,
                running: summary.runningCount + summary.queuedCount,
                never: Math.max(0, summary.neverRunCount - summary.noRunStatusCount),
                noStatus: summary.noRunStatusCount,
              }}
              hrefFor={(key) => {
                const health = RING_TO_HEALTH[key];
                // A part that is several statuses (completed with noChanges) has no list that shows its number.
                const status = health ? statusForHealth(health) : null;
                return status ? projectWorkspacesLink(orgid, summary.id, { status }) : undefined;
              }}
              footer={
                summary.workspaceCount > 0 ? (
                  <SourceMix vcs={summary.vcsDrivenCount} cli={summary.cliDrivenCount} locked={summary.lockedCount} />
                ) : undefined
              }
              note={
                <>
                  <Link to={projectWorkspacesLink(orgid, summary.id)}>
                    {summary.workspaceCount} workspace{summary.workspaceCount === 1 ? "" : "s"}
                  </Link>
                  {summary.queuedJobCount > 0 && (
                    <>
                      {" · "}
                      <Link to={projectWorkspacesLink(orgid, summary.id, { status: "pending" })}>{queuedLabel}</Link>
                    </>
                  )}
                  {" · Last run: "}
                  {summary.lastRunAt ? (
                    <span title={new Date(summary.lastRunAt).toLocaleString()}>{shortAgo(summary.lastRunAt)}</span>
                  ) : (
                    NEVER_RUN_LABEL
                  )}
                </>
              }
            />
            {/* Only what has something in it: the ring already shows the zeros, so a card of 0 repeats it. */}
            {actions.some((action) => action.count > 0) && (
              <div className="overview-actions">
                {actions
                  .filter((action) => action.count > 0)
                  .map((action) => (
                    <ActionCard key={action.key} action={action} />
                  ))}
              </div>
            )}
          </div>

          <div className="overview-columns">
            <Card className="overview-card" role="region" aria-label="Needs attention">
              <div className="overview-card-head">
                <h3 className="overview-card-title">Needs attention</h3>
                {attention.length > 0 && (
                  <Link
                    className="project-overview-link"
                    to={projectWorkspacesLink(orgid, summary.id, attentionFilter(summary))}
                  >
                    {attentionLinkLabel(summary)}
                  </Link>
                )}
              </div>
              {attentionState === "loading" ? (
                <Skeleton active paragraph={{ rows: 2 }} title={false} />
              ) : attentionState === "failed" ? (
                <Typography.Text type="secondary">
                  {attentionCount} need attention, but the list could not be loaded.
                </Typography.Text>
              ) : attention.length === 0 ? (
                <Typography.Text type="secondary">Nothing needs attention.</Typography.Text>
              ) : (
                <ul className="overview-list">
                  {attention.map((workspace) => (
                    <StatusLine
                      key={workspace.id}
                      orgid={orgid}
                      projectId={summary.id}
                      workspace={workspace}
                      opens="runs"
                    />
                  ))}
                </ul>
              )}
            </Card>
            <Card className="overview-card" role="region" aria-label="Recent activity">
              <div className="overview-card-head">
                <h3 className="overview-card-title">Recent activity</h3>
              </div>
              {recentState === "loading" || attentionState === "loading" ? (
                <Skeleton active paragraph={{ rows: 2 }} title={false} />
              ) : recentState === "failed" ? (
                <Typography.Text type="secondary">Recent activity could not be loaded.</Typography.Text>
              ) : recentOnly.length === 0 ? (
                <Typography.Text type="secondary">
                  {recent.length === 0 ? "No runs yet." : "Everything recent is listed under Needs attention."}
                </Typography.Text>
              ) : (
                <ul className="overview-list">
                  {recentOnly.map((workspace) => (
                    <StatusLine key={workspace.id} orgid={orgid} projectId={summary.id} workspace={workspace} />
                  ))}
                </ul>
              )}
            </Card>
          </div>

          <div className="overview-columns">
            <ProjectDelivery orgid={orgid} projectId={summary.id} />
            <ProjectDetailsCard orgid={orgid} projectId={summary.id} teamCount={summary.teamCount} />
          </div>
        </>
      )}
      {summary && (
        <MoveExistingModal
          orgid={orgid}
          projectId={summary.id}
          projectName={summary.name}
          open={addOpen}
          onClose={() => setAddOpen(false)}
          onMoved={() => onRetry?.()}
        />
      )}
    </div>
  );
}
