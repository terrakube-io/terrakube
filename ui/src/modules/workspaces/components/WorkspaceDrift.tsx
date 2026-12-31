import { Button, Card, Tag, Tooltip, Typography, message } from "antd";
import { SwapOutlined } from "@ant-design/icons";
import { StatusBadge } from "@/components/display/OverviewCards/OverviewCards";
import { useEffect, useState } from "react";
import type { RunLink } from "@/modules/navigation/workspaceAddress";
import { Link } from "react-router-dom";
import { useTabNavigate } from "@/modules/workspaces/tabs/WorkspaceTabContext";
import { Workspace } from "@/domain/types";
import { shortAgo } from "@/modules/projects/projectHealth";
import { formatDateTime } from "@/modules/utils/dates";
import {
  DriftCheck,
  formatDriftCounts,
  formatDriftCountsAccessible,
  getDriftErrorMessage,
  listDriftChecks,
  triggerDriftCheck,
} from "../driftService";
import DriftTag, { DriftPausedTag } from "./DriftTag";
import PlanSummaryText from "./PlanSummaryText";
import "./WorkspaceDrift.css";

const HISTORY = 6;

/** What the last drift check found, and the checks before it. Nothing for a workspace that was never checked or opted in. */
export default function WorkspaceDrift({
  orgId,
  workspace,
  runLink,
  canCheckDrift = false,
}: {
  orgId: string;
  workspace: Workspace;
  runLink: RunLink;
  canCheckDrift?: boolean;
}) {
  const {
    driftStatus,
    driftFirstSeen,
    driftLastChecked,
    driftJobId,
    driftAdd,
    driftChange,
    driftDestroy,
    driftDetectionEnabled,
    driftAutoPaused,
    driftConsecutiveFailures,
    executionMode,
    effectiveExecutionMode,
    locked,
  } = workspace.attributes;
  const isLocalMode = (effectiveExecutionMode ?? executionMode) === "local";
  const [checks, setChecks] = useState<DriftCheck[] | null>(null);
  const [showHistory, setShowHistory] = useState(false);
  const [checking, setChecking] = useState(false);
  const navigate = useTabNavigate();

  useEffect(() => {
    setChecks(null);
    if (!driftStatus && !driftAutoPaused && !driftConsecutiveFailures) return;
    let alive = true;
    // Reloaded when a new check finished, which is when the last-checked time moves.
    listDriftChecks(orgId, workspace.id, HISTORY)
      .then((response) => alive && setChecks(response.isError ? [] : (response.data ?? [])))
      .catch(() => alive && setChecks([]));
    return () => {
      alive = false;
    };
  }, [orgId, workspace.id, driftStatus, driftLastChecked, driftAutoPaused, driftConsecutiveFailures]);

  if (!driftStatus && !driftDetectionEnabled && !driftAutoPaused) return null;
  const drifted = driftStatus === "drifted";
  const latest = checks?.find((check) => check.result !== "failed");
  const effectiveAdd = driftAdd ?? latest?.add ?? null;
  const effectiveChange = driftChange ?? latest?.change ?? null;
  const effectiveDestroy = driftDestroy ?? latest?.destroy ?? null;
  const countsSummary = formatDriftCounts(effectiveAdd, effectiveChange, effectiveDestroy);
  const countsAccessible = formatDriftCountsAccessible(effectiveAdd, effectiveChange, effectiveDestroy);
  const resources =
    effectiveAdd != null && effectiveChange != null && effectiveDestroy != null
      ? effectiveAdd + effectiveChange + effectiveDestroy
      : null;

  const handleCheckNow = async () => {
    setChecking(true);
    try {
      const result = await triggerDriftCheck(orgId, workspace.id);
      message.success("Drift check queued");
      if (result?.jobId) {
        navigate(`/organizations/${orgId}/workspaces/${workspace.id}/runs/${result.jobId}`);
      }
    } catch (err) {
      message.error(getDriftErrorMessage(err, "Failed to start drift check"));
    } finally {
      setChecking(false);
    }
  };

  return (
    <Card
      className={`overview-card overview-state workspace-drift${showHistory ? " overview-state-wide" : ""}`}
      role="region"
      aria-label="Drift"
    >
      <StatusBadge tone={driftAutoPaused ? "error" : drifted ? "warning" : "success"}>
        <SwapOutlined />
      </StatusBadge>
      <div className="overview-state-text">
        <div className="workspace-drift-line">
          {driftAutoPaused ? (
            <DriftPausedTag />
          ) : !driftStatus ? (
            <Tag color="blue">Drift enabled</Tag>
          ) : drifted ? (
            <DriftTag driftStatus={driftStatus} showCounts={false} />
          ) : (
            <Tag color="success">No drift</Tag>
          )}
          <span>
            {driftAutoPaused ? (
              <>Paused after {driftConsecutiveFailures ?? 0} consecutive failed checks.</>
            ) : !driftStatus ? (
              <>Scheduled drift detection is enabled; no checks have completed yet.</>
            ) : drifted ? (
              <>
                First seen{" "}
                <time dateTime={driftFirstSeen ?? undefined} title={formatDateTime(driftFirstSeen)}>
                  {shortAgo(driftFirstSeen)}
                </time>
                {resources !== null && `, ${resources} resource${resources === 1 ? "" : "s"} differ`}
                {countsSummary && (
                  <>
                    {" "}
                    (
                    <Tooltip title={countsAccessible ?? undefined}>
                      <button
                        type="button"
                        aria-label={countsAccessible ?? undefined}
                        style={{
                          background: "none",
                          border: 0,
                          padding: 0,
                          font: "inherit",
                          color: "inherit",
                          cursor: "help",
                        }}
                      >
                        {countsSummary}
                      </button>
                    </Tooltip>
                    )
                  </>
                )}
                .
              </>
            ) : (
              <>
                Checked{" "}
                <time dateTime={driftLastChecked ?? undefined} title={formatDateTime(driftLastChecked)}>
                  {shortAgo(driftLastChecked)}
                </time>
                .
              </>
            )}
          </span>
        </div>
        <div className="workspace-drift-actions">
          {driftJobId != null && <Link {...runLink(String(driftJobId))}>View plan</Link>}
          <Link to={`/organizations/${orgId}/workspaces/${workspace.id}/settings/drift`}>Drift settings</Link>
          {canCheckDrift && !isLocalMode && !locked && (
            <Button type="link" size="small" loading={checking} onClick={handleCheckNow}>
              Check now
            </Button>
          )}
        </div>
        {checks && checks.length > 1 && (
          <div className="workspace-drift-bar">
            <div className="workspace-drift-bar-group">
              <Typography.Text type="secondary" className="workspace-drift-bar-label">
                Recent checks
              </Typography.Text>
              <div
                className="workspace-drift-blocks"
                role="group"
                aria-label={`Last ${checks.length} drift checks, ${checks.filter((check) => check.result === "drift").length} found drift`}
              >
                {/* Oldest first, so the newest check is the one on the right. */}
                {[...checks].reverse().map((check) => {
                  const summary = `${formatDateTime(check.createdDate)}: ${check.result}`;
                  return (
                    <Tooltip key={check.id} title={summary}>
                      <Link
                        to={`/organizations/${orgId}/workspaces/${workspace.id}/runs/${check.id}`}
                        aria-label={summary}
                        className={`workspace-drift-block workspace-drift-block-${check.result}`}
                      />
                    </Tooltip>
                  );
                })}
              </div>
            </div>
            <Button
              type="link"
              size="small"
              aria-expanded={showHistory}
              aria-controls="workspace-drift-history"
              onClick={() => setShowHistory((open) => !open)}
            >
              {showHistory ? "Hide checks" : "Show checks"}
            </Button>
          </div>
        )}
        {checks && checks.length > 1 && showHistory && (
          <table id="workspace-drift-history" className="workspace-drift-history">
            <caption className="workspace-drift-caption">Drift checks</caption>
            <thead>
              <tr>
                <th scope="col">Checked</th>
                <th scope="col">Result</th>
                <th scope="col">Changes</th>
                <th scope="col">
                  <span className="workspace-drift-hidden">Plan</span>
                </th>
              </tr>
            </thead>
            <tbody>
              {checks.map((check) => (
                <tr key={check.id}>
                  <td>{formatDateTime(check.createdDate)}</td>
                  <td>{check.result === "drift" ? "Drift" : check.result === "failed" ? "Failed" : "Clean"}</td>
                  <td>
                    {check.result === "clean" || check.result === "failed" ? (
                      <Typography.Text type="secondary">-</Typography.Text>
                    ) : (
                      <PlanSummaryText add={check.add} change={check.change} destroy={check.destroy} />
                    )}
                  </td>
                  <td>
                    <Link {...runLink(check.id)}>Plan</Link>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </div>
    </Card>
  );
}
