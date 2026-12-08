import dayjs from "dayjs";
import { ProjectSummaryModel } from "@/domain/types";
import {
  attentionBadge,
  attentionTone,
  defaultView,
  healthSegments,
  policyRollup,
  shortAgo,
  shortDuration,
} from "../projectHealth";

const base: ProjectSummaryModel = {
  id: "p",
  name: "p",
  workspaceCount: 10,
  completedCount: 6,
  failedCount: 0,
  runningCount: 0,
  queuedCount: 0,
  waitingApprovalCount: 0,
  neverRunCount: 4,
  nonCompliantCount: 0,
  hardViolationCount: 0,
  softViolationCount: 0,
  compliantCount: 0,
  exemptedCount: 0,
  queuedJobCount: 0,
  lockedCount: 0,
  cliDrivenCount: 0,
  vcsDrivenCount: 0,
  noRunStatusCount: 0,
  attentionCount: 0,
  teamCount: 0,
};

describe("healthSegments", () => {
  it("keeps queued apart from running, in the order of the legend", () => {
    const segments = healthSegments({ ...base, runningCount: 2, queuedCount: 3 });

    expect(segments.map((segment) => segment.key)).toEqual([
      "completed",
      "failed",
      "running",
      "queued",
      "waiting",
      "never",
      "noStatus",
    ]);
    expect(segments.find((segment) => segment.key === "queued")?.count).toBe(3);
  });

  it("takes the workspaces that will never have a run status out of the never executed ones", () => {
    const segments = healthSegments({ ...base, neverRunCount: 4, noRunStatusCount: 3 });

    expect(segments.find((segment) => segment.key === "never")?.count).toBe(1);
    expect(segments.find((segment) => segment.key === "noStatus")?.count).toBe(3);
  });

  it("never reports a negative never executed count", () => {
    const segments = healthSegments({ ...base, neverRunCount: 1, noRunStatusCount: 2 });

    expect(segments.find((segment) => segment.key === "never")?.count).toBe(0);
  });
});

describe("attentionBadge", () => {
  it("is red when the only problem is hard violations", () => {
    expect(attentionBadge({ ...base, nonCompliantCount: 2, hardViolationCount: 1, attentionCount: 2 })).toEqual({
      tone: "danger",
      text: "2 non-compliant",
    });
    expect(attentionBadge({ ...base, nonCompliantCount: 2, softViolationCount: 2, attentionCount: 2 })?.tone).toBe(
      "warning"
    );
  });

  it("is red when a run failed, and amber when a run only waits for a person", () => {
    expect(attentionBadge({ ...base, failedCount: 1, attentionCount: 3 })).toEqual({
      tone: "danger",
      text: "3 need attention",
    });
    expect(attentionBadge({ ...base, waitingApprovalCount: 1, attentionCount: 1 })).toEqual({
      tone: "warning",
      text: "1 needs attention",
    });
  });

  it("is red when a run waits and a hard violation blocks runs, as in the table", () => {
    expect(attentionBadge({ ...base, waitingApprovalCount: 1, hardViolationCount: 1, attentionCount: 2 })?.tone).toBe(
      "danger"
    );
  });

  it("says needs for one and need for more", () => {
    expect(attentionBadge({ ...base, failedCount: 1, attentionCount: 1 })?.text).toBe("1 needs attention");
    expect(attentionBadge({ ...base, failedCount: 2, attentionCount: 2 })?.text).toBe("2 need attention");
  });

  it("is amber when the only issue is policy or drift", () => {
    expect(attentionBadge({ ...base, nonCompliantCount: 2, attentionCount: 2 })).toEqual({
      tone: "warning",
      text: "2 non-compliant",
    });
    expect(attentionBadge({ ...base, driftedCount: 2 })).toEqual({
      tone: "warning",
      text: "2 drifted",
    });
  });

  it("is amber when the only issue is drift", () => {
    expect(attentionBadge({ ...base, driftedCount: 2, attentionCount: 2 })).toEqual({
      tone: "warning",
      text: "2 drifted",
    });
  });

  it("is absent when all is well, even with locked workspaces", () => {
    expect(attentionBadge({ ...base, lockedCount: 4 })).toBeNull();
  });
});

describe("attentionTone", () => {
  it("is red only when a run failed, whatever the size of the project", () => {
    expect([
      attentionTone({ attentionCount: 0, failedCount: 0 }),
      attentionTone({ attentionCount: 1, failedCount: 0 }),
      attentionTone({ attentionCount: 9, failedCount: 0 }),
      attentionTone({ attentionCount: 2, failedCount: 1 }),
    ]).toEqual(["neutral", "warning", "warning", "danger"]);
  });
});

describe("policyRollup", () => {
  it("shows hard before soft, and falls back to non-compliant for evaluations without a split", () => {
    expect(policyRollup({ ...base, nonCompliantCount: 3, hardViolationCount: 1, softViolationCount: 2 })).toEqual({
      tone: "danger",
      text: "1 hard violation",
    });
    expect(policyRollup({ ...base, nonCompliantCount: 2, softViolationCount: 2 })).toEqual({
      tone: "warning",
      text: "2 soft violations",
    });
    expect(policyRollup({ ...base, nonCompliantCount: 2 }).text).toBe("2 non-compliant");
  });

  it("does not let one evaluated soft violation hide workspaces that were non-compliant before the split", () => {
    // Four workspaces have no hard or soft count yet and may well have hard violations; one is soft only.
    expect(policyRollup({ ...base, nonCompliantCount: 5, softViolationCount: 1 })).toEqual({
      tone: "danger",
      text: "5 non-compliant",
    });
  });

  it("reports non-compliant first, then compliant, then not evaluated", () => {
    expect(policyRollup({ ...base, nonCompliantCount: 1, compliantCount: 5 })).toEqual({
      tone: "danger",
      text: "1 non-compliant",
    });
    expect(policyRollup({ ...base, compliantCount: 5 })).toEqual({ tone: "success", text: "Compliant" });
    expect(policyRollup({ ...base, exemptedCount: 1 }).text).toBe("Compliant");
    expect(policyRollup(base)).toEqual({ tone: "neutral", text: "Not evaluated" });
  });
});

describe("relative times", () => {
  const now = dayjs("2026-11-08T12:00:00Z");

  it("uses the compact forms of the design", () => {
    expect(shortAgo("2026-11-08T11:55:30Z", now)).toBe("4m ago");
    expect(shortAgo("2026-11-08T09:00:00Z", now)).toBe("3h ago");
    expect(shortAgo("2026-11-06T12:00:00Z", now)).toBe("2d ago");
    expect(shortAgo("2026-11-08T11:59:50Z", now)).toBe("just now");
  });

  it("shows a dash when there is no time", () => {
    expect(shortAgo(undefined, now)).toBe("-");
    expect(shortDuration("not a date", now)).toBeNull();
  });
});

describe("defaultView", () => {
  it("is cards for a small catalogue and a table for a large one", () => {
    expect(defaultView(6)).toBe("cards");
    expect(defaultView(24)).toBe("cards");
    expect(defaultView(25)).toBe("table");
  });
});
