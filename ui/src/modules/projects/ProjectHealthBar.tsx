import { Tooltip } from "antd";
import { Link } from "react-router-dom";
import { ProjectSummaryModel } from "@/domain/types";
import { HealthKey, HealthSegment, healthSegments } from "./projectHealth";

type Props = {
  summary: ProjectSummaryModel;
  /** "counts" lists every status with its number under the bar, as on the project overview. */
  legend?: "none" | "labels" | "counts";
  size?: "small" | "large";
  /** Spells out the failed and waiting counts under the bar, so the numbers do not hide behind a hover. */
  caption?: boolean;
  /** When given, each status in the legend links to the workspaces with that status. */
  /** The page a part of the bar links to, or undefined for a part with no list that shows exactly its number. */
  hrefFor?: (key: HealthKey) => string | undefined;
};

function describe(segments: HealthSegment[]): string {
  return segments
    .filter((segment) => segment.count > 0)
    .map((segment) => `${segment.count} ${segment.label.toLowerCase()}`)
    .join(", ");
}

/** The key to the colours, shown once under a list of bars. */
export function HealthLegend() {
  const labels: { key: string; label: string; hint?: string }[] = [
    { key: "completed", label: "Completed" },
    { key: "failed", label: "Failed" },
    { key: "running", label: "Running" },
    { key: "queued", label: "Queued" },
    { key: "waiting", label: "Waiting approval" },
    { key: "never", label: "Never executed", hint: "no run yet" },
    { key: "noStatus", label: "No run status", hint: "its last run reported none" },
  ];
  return (
    <ul className="project-health-legend" aria-label="Health colours">
      {labels.map((item) => (
        <li key={item.key}>
          <span className={`project-health-swatch health-${item.key}`} aria-hidden />
          {item.label}
          {item.hint && <span className="project-health-legend-hint"> ({item.hint})</span>}
        </li>
      ))}
    </ul>
  );
}

/** Status roll-up of a project's workspaces. Colour is always paired with a label, and queued is hatched. */
export function ProjectHealthBar({ summary, legend = "none", size = "small", caption = false, hrefFor }: Props) {
  const segments = healthSegments(summary);
  if (summary.workspaceCount === 0) {
    return <span className="project-health-empty">No workspaces</span>;
  }
  const present = segments.filter((segment) => segment.count > 0);
  const description = describe(segments);

  return (
    <div className={`project-health project-health-${size}`}>
      <Tooltip title={description} trigger={["hover", "focus"]}>
        {/* Not a tab stop: a list of fifty would add fifty. Its label carries the counts, and the Attention links lead on. */}
        <div className="project-health-bar" role="img" aria-label={description}>
          {present.map((segment) => (
            <span
              key={segment.key}
              className={`project-health-segment health-${segment.key}`}
              style={{ flexGrow: segment.count }}
            />
          ))}
        </div>
      </Tooltip>
      {caption && (summary.failedCount > 0 || summary.waitingApprovalCount > 0) && (
        <span className="project-health-caption" aria-hidden>
          {[
            summary.failedCount > 0 && `${summary.failedCount} failed`,
            summary.waitingApprovalCount > 0 && `${summary.waitingApprovalCount} waiting`,
          ]
            .filter(Boolean)
            .join(" · ")}
        </span>
      )}
      {legend !== "none" && (
        <ul className="project-health-legend">
          {(legend === "counts" ? present : segments).map((segment) => (
            <li key={segment.key}>
              <span className={`project-health-swatch health-${segment.key}`} aria-hidden />
              {(() => {
                const text = legend === "counts" ? `${segment.count} ${segment.label.toLowerCase()}` : segment.label;
                const href = hrefFor && segment.count > 0 ? hrefFor(segment.key) : undefined;
                return href ? <Link to={href}>{text}</Link> : text;
              })()}
            </li>
          ))}
        </ul>
      )}
    </div>
  );
}
