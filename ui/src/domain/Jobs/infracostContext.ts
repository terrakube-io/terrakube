import { InfracostContext, JobStep } from "../types";

export function extractInfracostFromContext(
  data: Record<string, unknown> | undefined | null,
  steps?: JobStep[]
): InfracostContext | undefined {
  if (!data || typeof data !== "object") {
    return undefined;
  }
  if (steps && steps.length > 0) {
    const sorted = [...steps].sort((a, b) => (b.stepNumber ?? 0) - (a.stepNumber ?? 0));
    for (const step of sorted) {
      if (!step?.id) continue;
      const candidate = data[`infracost/${step.id}`];
      if (candidate && typeof candidate === "object") {
        return candidate as InfracostContext;
      }
    }
  }
  let matchedPrefixed: InfracostContext | undefined;
  for (const [key, value] of Object.entries(data)) {
    if (key.startsWith("infracost/") && value && typeof value === "object") {
      matchedPrefixed = value as InfracostContext;
    }
  }
  if (matchedPrefixed) {
    return matchedPrefixed;
  }
  const legacy = data.infracost;
  return legacy && typeof legacy === "object" ? (legacy as InfracostContext) : undefined;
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
