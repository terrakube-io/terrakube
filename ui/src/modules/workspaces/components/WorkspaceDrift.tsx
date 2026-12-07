import { Button, Card, Space, Tag, Typography, message } from "antd";
import { SwapOutlined } from "@ant-design/icons";
import { StatusBadge } from "@/components/display/OverviewCards/OverviewCards";
import { useEffect, useState } from "react";
import { Link, useNavigate } from "react-router-dom";
import { Workspace } from "@/domain/types";
import { shortAgo } from "@/modules/projects/projectHealth";
import { formatDateTime } from "@/modules/utils/dates";
import { DriftCheck, formatDriftCounts, listDriftChecks, triggerDriftCheck } from "../driftService";
import PlanSummaryText from "./PlanSummaryText";
import "./WorkspaceDrift.css";

const HISTORY = 6;

/** What the last drift check found, and the checks before it. Nothing for a workspace that was never checked or opted in. */
export default function WorkspaceDrift({ orgId, workspace }: { orgId: string; workspace: Workspace }) {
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
    locked,
  } = workspace.attributes;
  const [checks, setChecks] = useState<DriftCheck[] | null>(null);
  const [showHistory, setShowHistory] = useState(false);
  const [checking, setChecking] = useState(false);
  const navigate = useNavigate();

  useEffect(() => {
    if (!driftStatus) return;
    let alive = true;
    // Reloaded when a new check finished, which is when the last-checked time moves.
    listDriftChecks(orgId, workspace.id, HISTORY)
      .then((response) => alive && setChecks(response.isError ? [] : (response.data ?? [])))
      .catch(() => alive && setChecks([]));
    return () => {
      alive = false;
    };
  }, [orgId, workspace.id, driftStatus, driftLastChecked]);

  if (!driftStatus && !driftDetectionEnabled && !driftAutoPaused) return null;
  const drifted = driftStatus === "drifted";
  const latest = checks?.[0];
  const countsSummary = formatDriftCounts(
    driftAdd ?? latest?.add ?? null,
    driftChange ?? latest?.change ?? null,
    driftDestroy ?? latest?.destroy ?? null
  );
  const resources =
    latest && latest.add !== null
      ? (latest.add ?? 0) + (latest.change ?? 0) + (latest.destroy ?? 0)
      : driftAdd != null && driftChange != null && driftDestroy != null
        ? driftAdd + driftChange + driftDestroy
        : null;

  const handleCheckNow = async () => {
    setChecking(true);
    try {
      const result = await triggerDriftCheck(orgId, workspace.id);
      message.success("Drift check queued");
      if (result?.jobId) {
        navigate(`/organizations/${orgId}/workspaces/${workspace.id}/runs/${result.jobId}`);
      }
    } catch (err: any) {
      message.error(err?.response?.data?.message || err?.message || "Failed to start drift check");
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
            <Tag color="error">Auto-paused</Tag>
          ) : !driftStatus ? (
            <Tag color="blue">Drift enabled</Tag>
          ) : drifted ? (
            <Tag color="warning">Drifted</Tag>
          ) : (
            <Tag color="success">No drift</Tag>
          )}
          <span>
            {driftAutoPaused ? (
              <>
                Paused after {driftConsecutiveFailures ?? 0} consecutive failed checks.{" "}
                <Link to={`/organizations/${orgId}/workspaces/${workspace.id}/settings/drift`}>Review settings</Link>
              </>
            ) : !driftStatus ? (
              <>Scheduled drift detection is enabled; no checks have completed yet.</>
            ) : drifted ? (
              <>
                First seen{" "}
                <time dateTime={driftFirstSeen ?? undefined} title={formatDateTime(driftFirstSeen)}>
                  {shortAgo(driftFirstSeen)}
                </time>
                {resources !== null && `, ${resources} resource${resources === 1 ? "" : "s"} differ`}
                {countsSummary ? ` (${countsSummary})` : ""}.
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
          <Space size="small">
            {driftJobId != null && (
              <Link to={`/organizations/${orgId}/workspaces/${workspace.id}/runs/${driftJobId}`}>View plan</Link>
            )}
            <Link to={`/organizations/${orgId}/workspaces/${workspace.id}/settings/drift`}>Drift settings</Link>
            {executionMode !== "local" && !locked && (
              <Button type="link" size="small" loading={checking} onClick={handleCheckNow}>
                Check now
              </Button>
            )}
          </Space>
        </div>
        {checks && checks.length > 1 && (
          <div className="workspace-drift-bar">
            <div
              className="workspace-drift-blocks"
              role="img"
              aria-label={`Last ${checks.length} drift checks, ${checks.filter((check) => check.result === "drift").length} found drift`}
            >
              {/* Oldest first, so the newest check is the one on the right. */}
              {[...checks].reverse().map((check) => (
                <span
                  key={check.id}
                  className={`workspace-drift-block workspace-drift-block-${check.result}`}
                  title={`${formatDateTime(check.createdDate)}: ${check.result}`}
                />
              ))}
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
                    <Link to={`/organizations/${orgId}/workspaces/${workspace.id}/runs/${check.id}`}>Plan</Link>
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
