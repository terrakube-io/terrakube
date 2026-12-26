import { Alert, Button, Card, Skeleton, Space, Tag, Tooltip, Typography } from "antd";
import { ClockCircleOutlined, CloseCircleOutlined, SafetyOutlined, SwapOutlined } from "@ant-design/icons";
import { ReactNode, useCallback, useEffect, useRef, useState } from "react";
import { Link, useParams } from "react-router-dom";
import { EmptyState } from "@/components/feedback/EmptyState";
import { LinkButton } from "@/components/navigation/LinkButton";
import AccessChip from "@/components/display/AccessChip/AccessChip";
import PageWrapper from "@/components/layout/PageWrapper/PageWrapper";
import { organizationCapabilities } from "@/modules/permissions/accessModel";
import { useOrgPermissions } from "@/modules/permissions/useOrgPermissions";
import WorkspaceStatusTag from "@/components/display/WorkspaceStatusTag/WorkspaceStatusTag";
import { usePolling } from "@/hooks";
import { useOrganizationName } from "@/hooks/useOrganizationName";
import { confirmApprove } from "@/modules/inbox/confirmApprove";
import { InboxData, InboxItem } from "@/modules/inbox/inboxModel";
import { loadInbox } from "@/modules/inbox/inboxService";
import { ProjectHealthBar } from "@/modules/projects/ProjectHealthBar";
import { attentionBadge, shortAgo } from "@/modules/projects/projectHealth";
import projectService from "@/modules/projects/projectService";
import { ProjectSummaryModel } from "@/domain/types";
import { inboxOrigin, rememberWorkspaceOrigin } from "@/modules/workspaces/workspaceOrigin";
import { formatDriftCounts, formatDriftCountsAccessible } from "@/modules/workspaces/driftService";
import DriftTag from "@/modules/workspaces/components/DriftTag";
import { Action, ActionCard, HealthRing, StatusBadge, Tone } from "@/components/display/OverviewCards/OverviewCards";
import { OrgOverview, complianceRate, loadOrgOverview } from "./orgOverviewService";
import "@/modules/projects/Projects.css";

const POLL_MS = 30000;
const NEEDS_YOU_ROWS = 5;
const PROJECT_ROWS = 5;
const WORST_FIRST = "-attentionCount,+name";

/** How the organization is doing, and what needs a person, before the lists of workspaces and projects. */
export default function OrgOverviewPage() {
  const { id: orgId = "" } = useParams();
  const { permissions } = useOrgPermissions(orgId);
  const name = useOrganizationName(orgId) ?? "";
  const [overview, setOverview] = useState<OrgOverview | null>(null);
  const [inbox, setInbox] = useState<InboxData | null>(null);
  const [projects, setProjects] = useState<ProjectSummaryModel[] | null>(null);
  const [error, setError] = useState(false);
  // A failed project request is not "No projects yet.", which would say something false about the organization.
  const [projectsFailed, setProjectsFailed] = useState(false);
  // Each load takes a number, and only the newest one may show its answer: a slow one for the organization the person
  // has left, or one overtaken by the next poll, must not overwrite what is on screen.
  const latest = useRef(0);
  // The name only labels the items; a load that waited for it would fetch everything twice on the first visit.
  const nameRef = useRef(name);
  nameRef.current = name;

  const load = useCallback(async () => {
    const mine = ++latest.current;
    try {
      const [nextOverview, nextInbox, nextProjects] = await Promise.all([
        loadOrgOverview(orgId),
        loadInbox([{ id: orgId, name: nameRef.current }]),
        projectService.listProjectSummaries(orgId, { sort: WORST_FIRST, page: 1, pageSize: PROJECT_ROWS, chip: "all" }),
      ]);
      if (mine !== latest.current) return;
      setOverview(nextOverview);
      setInbox(nextInbox);
      setProjects(nextProjects.isError ? [] : (nextProjects.data?.items ?? []));
      setProjectsFailed(nextProjects.isError);
      setError(false);
    } catch {
      if (mine === latest.current) setError(true);
    }
  }, [orgId]);

  useEffect(() => {
    // Another organization starts from nothing: if its load fails, the page must say so and not keep showing the
    // numbers of the one that was left.
    setOverview(null);
    setInbox(null);
    setProjects(null);
    setProjectsFailed(false);
    setError(false);
    load();
    return () => {
      latest.current += 1;
    };
  }, [load]);

  usePolling(load, { interval: POLL_MS, immediate: false });

  const base = `/organizations/${orgId}`;
  const counts = inbox?.counts;
  const rate = overview ? complianceRate(overview.counts) : null;
  const needsYou: InboxItem[] = inbox ? inbox.items.slice(0, NEEDS_YOU_ROWS) : [];
  const loading = !error && (!overview || !inbox || !projects);
  const hiddenProjects = overview && projects ? Math.max(0, overview.counts.projects - projects.length) : 0;

  const KIND_BADGE: Record<InboxItem["kind"], { icon: ReactNode; tone: Tone; text: string }> = {
    waiting: { icon: <ClockCircleOutlined />, tone: "warning", text: "Waiting for approval" },
    failed: { icon: <CloseCircleOutlined />, tone: "error", text: "Failed" },
    drifted: { icon: <SwapOutlined />, tone: "warning", text: "Drifted" },
    policy: { icon: <SafetyOutlined />, tone: "error", text: "Policy violation" },
  };

  const actionCards: Action[] = counts
    ? [
        {
          key: "failed",
          icon: <CloseCircleOutlined />,
          tone: "error",
          count: counts.failed,
          label: "Failed runs",
          cta: "Review",
          to: `/inbox?org=${orgId}&kind=failed`,
        },
        {
          key: "waiting",
          icon: <ClockCircleOutlined />,
          tone: "warning",
          count: counts.waiting,
          label: "Waiting approval",
          cta: "Approve",
          to: `/inbox?org=${orgId}&kind=waiting`,
        },
        {
          key: "drifted",
          icon: <SwapOutlined />,
          tone: "warning",
          count: counts.drifted,
          label: "Drifted",
          cta: "View plans",
          to: `/inbox?org=${orgId}&kind=drifted`,
        },
      ]
    : [];

  return (
    <PageWrapper
      width="full"
      title={name || "Overview"}
      subTitle={
        overview ? `${overview.counts.workspaces} workspaces in ${overview.counts.projects} projects` : undefined
      }
      loading={false}
      loadingText="Loading..."
      breadcrumbs={[{ label: "Overview", path: `${base}/overview` }]}
      actions={
        <Space>
          <AccessChip
            scope="organization"
            level={permissions.accessLevel}
            teams={permissions.grantedThrough ?? []}
            items={organizationCapabilities(permissions)}
          />
          <LinkButton to={`${base}/workspaces/import`}>Import</LinkButton>
          <LinkButton type="primary" to={`${base}/workspaces/create`}>
            New workspace
          </LinkButton>
        </Space>
      }
    >
      {error && !overview && (
        <Alert
          type="error"
          showIcon
          message="Could not load the overview."
          action={
            <Button size="small" onClick={load}>
              Retry
            </Button>
          }
        />
      )}
      {loading && <Skeleton active paragraph={{ rows: 8 }} />}
      {overview && inbox && counts && projects && (
        <>
          <div className="overview-top">
            <HealthRing
              title="Workspace health"
              total={overview.counts.workspaces}
              status={overview.counts.status}
              note={rate !== null ? `${rate}% compliant` : undefined}
            />
            <div className="overview-actions">
              {actionCards.map((action) => (
                <ActionCard key={action.key} action={action} />
              ))}
            </div>
          </div>

          <div className="overview-columns">
            <Card className="overview-card" role="region" aria-label="Needs you">
              <div className="overview-card-head">
                <h3 className="overview-card-title">Needs you</h3>
                <Link to={`/inbox?org=${orgId}`}>Open inbox</Link>
              </div>
              {inbox.failedOrganizations.length > 0 ? (
                <Alert type="warning" showIcon message="What needs you could not be read." />
              ) : needsYou.length === 0 ? (
                <EmptyState description="Nothing needs you." />
              ) : (
                <ul className="overview-list">
                  {needsYou.map((item) => {
                    const badge = KIND_BADGE[item.kind];
                    const countsText =
                      item.kind === "drifted"
                        ? formatDriftCounts(item.driftAdd, item.driftChange, item.driftDestroy)
                        : null;
                    const countsAccessible =
                      item.kind === "drifted"
                        ? formatDriftCountsAccessible(item.driftAdd, item.driftChange, item.driftDestroy)
                        : null;
                    return (
                      <li key={item.key} className="overview-row">
                        <StatusBadge tone={badge.tone}>{badge.icon}</StatusBadge>
                        <span className="overview-row-main">
                          <Link
                            to={`${base}/workspaces/${item.workspaceId}`}
                            onClick={() => rememberWorkspaceOrigin(item.workspaceId, inboxOrigin())}
                          >
                            <strong>{item.name}</strong>
                          </Link>
                          <Typography.Text type="secondary" className="overview-row-sub">
                            {item.projectName ? `${item.projectName} · ` : ""}
                            {badge.text}
                            {countsText && (
                              <>
                                {" "}
                                (
                                <Tooltip title={countsAccessible ?? undefined}>
                                  <button
                                    type="button"
                                    style={{
                                      background: "none",
                                      border: 0,
                                      padding: 0,
                                      color: "inherit",
                                      font: "inherit",
                                      cursor: "help",
                                    }}
                                    aria-label={countsAccessible ?? undefined}
                                  >
                                    {countsText}
                                  </button>
                                </Tooltip>
                                )
                              </>
                            )}{" "}
                            · {shortAgo(item.at)}
                          </Typography.Text>
                        </span>
                        {item.kind === "waiting" ? (
                          <Button size="small" type="primary" onClick={() => confirmApprove(item, load)}>
                            Approve
                          </Button>
                        ) : (
                          <Link
                            to={`${base}/workspaces/${item.workspaceId}/runs${item.runId ? `/${item.runId}` : ""}`}
                            onClick={() => rememberWorkspaceOrigin(item.workspaceId, inboxOrigin())}
                            aria-label={
                              item.kind === "drifted"
                                ? `View drift plan for ${item.name}`
                                : `Open runs for ${item.name}`
                            }
                          >
                            {item.kind === "drifted" ? "View plan" : "Open"}
                          </Link>
                        )}
                      </li>
                    );
                  })}
                </ul>
              )}
            </Card>

            <Card className="overview-card" role="region" aria-label="Recent runs">
              <div className="overview-card-head">
                <h3 className="overview-card-title">Recent runs</h3>
              </div>
              {overview.recent.length === 0 ? (
                <EmptyState description="No runs yet." />
              ) : (
                <ul className="overview-list">
                  {overview.recent.map((run) => (
                    <li key={run.workspaceId} className="overview-row">
                      <span className="overview-row-main">
                        <Link to={`${base}/workspaces/${run.workspaceId}/runs`}>
                          <strong>{run.name}</strong>
                        </Link>
                        <Typography.Text type="secondary" className="overview-row-sub">
                          {run.projectName ? `${run.projectName} · ` : ""}
                          {shortAgo(run.at)}
                        </Typography.Text>
                      </span>
                      <Space size={4}>
                        <WorkspaceStatusTag status={run.status} />
                        {run.driftStatus === "drifted" && (
                          <DriftTag
                            driftStatus={run.driftStatus}
                            driftAdd={run.driftAdd}
                            driftChange={run.driftChange}
                            driftDestroy={run.driftDestroy}
                          />
                        )}
                      </Space>
                    </li>
                  ))}
                </ul>
              )}
            </Card>
          </div>

          <Card className="overview-card" role="region" aria-label="Projects">
            <div className="overview-card-head">
              <h3 className="overview-card-title">
                Projects
                {hiddenProjects > 0 && (
                  <Typography.Text type="secondary" className="overview-card-subtitle">
                    {" "}
                    {projects.length} of {overview.counts.projects}, the ones that need attention most
                  </Typography.Text>
                )}
              </h3>
              <Link to={`${base}/projects`}>
                {overview.counts.projects > projects.length
                  ? `All ${overview.counts.projects} projects`
                  : "All projects"}
              </Link>
            </div>
            {projectsFailed ? (
              <Alert type="warning" showIcon message="The projects could not be read." />
            ) : projects.length === 0 ? (
              <EmptyState description="No projects yet." />
            ) : (
              <div className="overview-projects">
                {projects.map((project) => {
                  const badge = attentionBadge(project);
                  return (
                    <div key={project.id} className="overview-project">
                      <div className="overview-project-head">
                        <Link to={`${base}/projects/${project.id}`}>
                          <strong>{project.name}</strong>
                        </Link>
                        {badge ? (
                          <Tag color={badge.tone === "danger" ? "error" : "warning"}>{badge.text}</Tag>
                        ) : project.workspaceCount > 0 ? (
                          <Tag color="success">Healthy</Tag>
                        ) : null}
                      </div>
                      <ProjectHealthBar summary={project} />
                      {(project.workspaceCount > 0 || project.ownerTeam) && (
                        <Typography.Text type="secondary" className="overview-row-sub">
                          {[
                            project.workspaceCount > 0
                              ? `${project.workspaceCount} workspace${project.workspaceCount === 1 ? "" : "s"}`
                              : null,
                            project.ownerTeam ? `Owner ${project.ownerTeam}` : null,
                          ]
                            .filter(Boolean)
                            .join(" · ")}
                        </Typography.Text>
                      )}
                    </div>
                  );
                })}
                {hiddenProjects > 0 && (
                  <Link to={`${base}/projects`} className="overview-project overview-project-more">
                    <strong>+{hiddenProjects} more</strong>
                    <span>project{hiddenProjects === 1 ? "" : "s"}, listed by what needs attention &rarr;</span>
                  </Link>
                )}
              </div>
            )}
          </Card>
        </>
      )}
    </PageWrapper>
  );
}
