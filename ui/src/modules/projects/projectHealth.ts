import dayjs, { type Dayjs } from "dayjs";
import { ProjectSummaryModel } from "@/domain/types";

export type HealthKey = "completed" | "failed" | "running" | "queued" | "waiting" | "never" | "noStatus";

export type HealthSegment = { key: HealthKey; label: string; count: number };

// Same order as the legend in the design: the colours are always paired with a label, and queued is hatched.
export function healthSegments(summary: ProjectSummaryModel): HealthSegment[] {
  return [
    { key: "completed", label: "Completed", count: summary.completedCount },
    { key: "failed", label: "Failed", count: summary.failedCount },
    { key: "running", label: "Running", count: summary.runningCount },
    { key: "queued", label: "Queued", count: summary.queuedCount },
    { key: "waiting", label: "Waiting approval", count: summary.waitingApprovalCount },
    // A CLI workspace on local execution is never run by Terrakube, so it is not "waiting to be run" like the rest.
    { key: "never", label: "Never executed", count: Math.max(0, summary.neverRunCount - summary.noRunStatusCount) },
    { key: "noStatus", label: "No run status", count: summary.noRunStatusCount },
  ];
}

export type AttentionBadge = { tone: "danger" | "warning"; text: string } | null;

// Red when a run failed or a hard violation blocks runs. A run that waits for a person is a task, not a failure, so it
// is amber, like a soft policy problem. Nothing when all is well.
export function attentionBadge(summary: ProjectSummaryModel): AttentionBadge {
  const runIssues = summary.failedCount + summary.waitingApprovalCount;
  if (runIssues > 0) {
    // Same rule as the table's Attention column: a failed run or a hard violation is red.
    const tone = summary.failedCount > 0 || summary.hardViolationCount > 0 ? "danger" : "warning";
    return { tone, text: `${summary.attentionCount} ${summary.attentionCount === 1 ? "needs" : "need"} attention` };
  }
  // Hard violations block runs, so they are red here as in the Policy column.
  if (summary.nonCompliantCount > 0)
    return {
      tone: summary.hardViolationCount > 0 ? "danger" : "warning",
      text: `${summary.nonCompliantCount} non-compliant`,
    };
  if ((summary.driftedCount ?? 0) > 0) {
    return { tone: "warning", text: `${summary.driftedCount} drifted` };
  }
  return null;
}

// The count in the table's Attention column. It is red when a run failed, amber when something else needs a person,
// grey for none, whatever the size of the project: 2 of 300 is not worse than 1 of 1.
export function attentionTone(
  summary: Pick<ProjectSummaryModel, "attentionCount" | "failedCount"> & { hardViolationCount?: number }
): "danger" | "warning" | "neutral" {
  if (summary.attentionCount <= 0) return "neutral";
  return summary.failedCount > 0 || (summary.hardViolationCount ?? 0) > 0 ? "danger" : "warning";
}

const violations = (count: number) => (count === 1 ? "violation" : "violations");

/** What "hard" and "soft" mean, for the tooltip of the Policy column. */
export const POLICY_HINT =
  "Hard violations block the run. Soft violations can be overridden by someone allowed to. A workspace that was never evaluated has none yet.";

export type PolicyRollup = { tone: "danger" | "warning" | "success" | "neutral"; text: string };

// A hard mandatory violation outranks a soft one. Older evaluations have no split, so those fall back to the
// plain non-compliant count.
export function policyRollup(summary: ProjectSummaryModel): PolicyRollup {
  const split = summary.hardViolationCount + summary.softViolationCount;
  // Workspaces that were non-compliant before the split existed have no hard or soft count. They may well have hard
  // violations, so when there are more non-compliant workspaces than the split explains, show them all as danger.
  if (summary.nonCompliantCount > split) return { tone: "danger", text: `${summary.nonCompliantCount} non-compliant` };
  if (summary.hardViolationCount > 0)
    return { tone: "danger", text: `${summary.hardViolationCount} hard ${violations(summary.hardViolationCount)}` };
  if (summary.softViolationCount > 0)
    return { tone: "warning", text: `${summary.softViolationCount} soft ${violations(summary.softViolationCount)}` };
  if (summary.compliantCount + summary.exemptedCount > 0) return { tone: "success", text: "Compliant" };
  return { tone: "neutral", text: "Not evaluated" };
}

// "just now", "4m ago", "3h ago", "2d ago": compact enough for a card footer or a table cell.
export function shortAgo(iso?: string | null, now: Dayjs = dayjs()): string {
  const duration = shortDuration(iso, now);
  if (duration === null) return "-";
  return duration === "now" ? "just now" : `${duration} ago`;
}

// "6m", "3h", "2d": how long since a moment, or null without one.
export function shortDuration(iso?: string | null, now: Dayjs = dayjs()): string | null {
  if (!iso) return null;
  const then = dayjs(iso);
  if (!then.isValid()) return null;
  const seconds = Math.max(0, Math.round(now.diff(then, "second", true)));
  if (seconds < 60) return "now";
  const minutes = Math.floor(seconds / 60);
  if (minutes < 60) return `${minutes}m`;
  const hours = Math.floor(minutes / 60);
  if (hours < 24) return `${hours}h`;
  return `${Math.floor(hours / 24)}d`;
}

export type ProjectChip = "all" | "attention" | "mine" | "empty" | "stale";

// Cards for a small catalogue and a table for a large one, as in the design. A saved choice always wins.
export const CARDS_UNTIL = 24;

export function defaultView(total: number): "cards" | "table" {
  return total <= CARDS_UNTIL ? "cards" : "table";
}
