import { InfracostContext, JobStep } from "../types";

function isRecord(value: unknown): value is Record<string, unknown> {
  return Boolean(value) && typeof value === "object" && !Array.isArray(value);
}

function looksLikeInfracostPayload(value: Record<string, unknown>): boolean {
  return (
    "status" in value ||
    "totalMonthlyCost" in value ||
    "pastTotalMonthlyCost" in value ||
    "diffTotalMonthlyCost" in value ||
    "errorMessage" in value ||
    "projects" in value ||
    "version" in value
  );
}

function collectCandidates(
  container: Record<string, unknown> | undefined,
  flatData: Record<string, unknown>,
  flatPrefix: string,
  requirePayloadShapeForContainer: boolean
): Array<{ key: string; value: InfracostContext }> {
  const candidates: Array<{ key: string; value: InfracostContext }> = [];
  if (container && (!requirePayloadShapeForContainer || !looksLikeInfracostPayload(container))) {
    for (const [key, value] of Object.entries(container)) {
      if (isRecord(value) && (!requirePayloadShapeForContainer || looksLikeInfracostPayload(value))) {
        candidates.push({ key, value: value as InfracostContext });
      }
    }
  }
  for (const [key, value] of Object.entries(flatData)) {
    if (key.startsWith(flatPrefix) && isRecord(value)) {
      candidates.push({ key: key.slice(flatPrefix.length), value: value as InfracostContext });
    }
  }
  return candidates;
}

function pickLatestCandidate(
  candidates: Array<{ key: string; value: InfracostContext }>
): InfracostContext | undefined {
  if (candidates.length === 0) return undefined;
  const sorted = [...candidates].sort((a, b) => {
    const aParsed = a.value.timeGenerated ? Date.parse(a.value.timeGenerated) : Number.NEGATIVE_INFINITY;
    const bParsed = b.value.timeGenerated ? Date.parse(b.value.timeGenerated) : Number.NEGATIVE_INFINITY;
    const aTime = Number.isNaN(aParsed) ? Number.NEGATIVE_INFINITY : aParsed;
    const bTime = Number.isNaN(bParsed) ? Number.NEGATIVE_INFINITY : bParsed;
    if (bTime !== aTime) return bTime - aTime;
    if (a.key === b.key) return 0;
    return b.key > a.key ? 1 : -1;
  });
  return sorted[0]?.value;
}

export function extractInfracostFromContext(
  data: Record<string, unknown> | undefined | null,
  steps?: JobStep[]
): InfracostContext | undefined {
  if (!isRecord(data)) {
    return undefined;
  }
  const stepsContainer = isRecord(data.infracostSteps) ? data.infracostSteps : undefined;
  const legacyContainer = isRecord(data.infracost) ? data.infracost : undefined;

  if (steps && steps.length > 0) {
    const sorted = [...steps].sort((a, b) => (b.stepNumber ?? 0) - (a.stepNumber ?? 0));
    // Pass 1: executor-owned nested data.infracostSteps[step.id] across all steps first (ignore flat "infracostSteps/<id>").
    for (const step of sorted) {
      if (!step?.id) continue;
      const nestedStepCandidate = stepsContainer?.[step.id];
      if (isRecord(nestedStepCandidate)) {
        return nestedStepCandidate as InfracostContext;
      }
    }
    // Pass 2: legacy template-writable data.infracost[step.id] or flat "infracost/<stepId>".
    for (const step of sorted) {
      if (!step?.id) continue;
      const nestedLegacyCandidate = legacyContainer?.[step.id];
      if (isRecord(nestedLegacyCandidate)) {
        return nestedLegacyCandidate as InfracostContext;
      }
      const flatLegacyCandidate = data[`infracost/${step.id}`];
      if (isRecord(flatLegacyCandidate)) {
        return flatLegacyCandidate as InfracostContext;
      }
    }
  }

  if (stepsContainer) {
    if (looksLikeInfracostPayload(stepsContainer)) {
      return stepsContainer as InfracostContext;
    }
    const nestedStepWinner = pickLatestCandidate(
      Object.entries(stepsContainer)
        .filter(([, value]) => isRecord(value) && looksLikeInfracostPayload(value))
        .map(([key, value]) => ({ key, value: value as InfracostContext }))
    );
    if (nestedStepWinner) {
      return nestedStepWinner;
    }
  }

  const legacyStepWinner = pickLatestCandidate(collectCandidates(legacyContainer, data, "infracost/", true));
  if (legacyStepWinner) {
    return legacyStepWinner;
  }

  if (legacyContainer && looksLikeInfracostPayload(legacyContainer)) {
    return legacyContainer as InfracostContext;
  }
  return undefined;
}

export function infracostFingerprint(ctx: InfracostContext | undefined): string {
  if (!ctx) return "";
  return [
    ctx.status ?? "",
    ctx.timeGenerated ?? "",
    ctx.currency ?? "",
    String(ctx.totalMonthlyCost ?? ""),
    String(ctx.pastTotalMonthlyCost ?? ""),
    String(ctx.diffTotalMonthlyCost ?? ""),
    ctx.shareUrl ?? "",
    ctx.errorMessage ?? "",
    String(Boolean(ctx.truncated)),
    String(ctx.summary?.totalDetectedResources ?? ""),
    String(ctx.summary?.totalSupportedResources ?? ""),
    String(ctx.summary?.totalUnsupportedResources ?? ""),
    String(ctx.summary?.totalNoPriceResources ?? ""),
    String(ctx.projects?.length ?? 0),
  ].join("|");
}
