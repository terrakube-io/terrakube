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

export function extractInfracostFromContext(
  data: Record<string, unknown> | undefined | null,
  steps?: JobStep[]
): InfracostContext | undefined {
  if (!isRecord(data)) {
    return undefined;
  }
  const container = isRecord(data.infracost) ? data.infracost : undefined;

  if (steps && steps.length > 0) {
    const sorted = [...steps].sort((a, b) => (b.stepNumber ?? 0) - (a.stepNumber ?? 0));
    for (const step of sorted) {
      if (!step?.id) continue;
      // ContextPatchApplier writes "infracost/<stepId>" nested under data.infracost[step.id].
      const nestedCandidate = container?.[step.id];
      if (isRecord(nestedCandidate)) {
        return nestedCandidate as InfracostContext;
      }
      const flatCandidate = data[`infracost/${step.id}`];
      if (isRecord(flatCandidate)) {
        return flatCandidate as InfracostContext;
      }
    }
  }
  let matchedPrefixed: InfracostContext | undefined;
  for (const [key, value] of Object.entries(data)) {
    if (key.startsWith("infracost/") && isRecord(value)) {
      matchedPrefixed = value as InfracostContext;
    }
  }
  if (matchedPrefixed) {
    return matchedPrefixed;
  }
  if (container) {
    if (!looksLikeInfracostPayload(container)) {
      let nestedMatched: InfracostContext | undefined;
      for (const value of Object.values(container)) {
        if (isRecord(value) && looksLikeInfracostPayload(value)) {
          nestedMatched = value as InfracostContext;
        }
      }
      if (nestedMatched) {
        return nestedMatched;
      }
    }
    return container as InfracostContext;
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
