import { axiosGraphQL } from "@/config/axiosConfig";
import quoteRsql from "@/modules/workspaces/utils/quoteRsql";
import { PolicyEvaluationContext } from "../types";

/** A policy evaluation the API stored for a run, with the override recorded on it. */
export type StoredPolicyEvaluation = {
  id: string;
  stepId?: string;
  status?: string;
  hardMandatoryViolations: number;
  softMandatoryViolations: number;
  overridden: boolean;
};

/**
 * True when the policy evaluation the run context shows was overridden. The context document is
 * written once by the policy step and never learns about an override, so a run that was overridden
 * at its policy gate keeps reporting its soft-mandatory violations there - at every later approval
 * gate too (e.g. a TCL `type: "approval"` step after the plan). Only the stored evaluation tells
 * the two apart. An evaluation belongs to the step that produced it: when the context names its
 * step, only that step's overridden soft-mandatory evaluation counts, so a new plan's evaluation is
 * never mistaken for the one that was already overridden.
 */
export function isContextEvaluationOverridden(
  evaluations: StoredPolicyEvaluation[] | null | undefined,
  context?: PolicyEvaluationContext
): boolean {
  if (!context || !evaluations || evaluations.length === 0) return false;
  const soft = evaluations.filter((evaluation) => evaluation.softMandatoryViolations > 0);
  if (soft.length === 0) return false;
  // Contexts from before the step was named cannot be matched by step, only by the run as a whole.
  const matching = context.stepId ? soft.filter((evaluation) => evaluation.stepId === context.stepId) : soft;
  if (matching.length === 0) return false;
  return matching.every((evaluation) => evaluation.overridden);
}

/**
 * Whether the stored evaluations still block approving the run, by the same rule the API applies when
 * a run is approved: a hard-mandatory violation never can be approved, a soft-mandatory one only
 * once it has been overridden. Returns null when there is nothing stored to judge by (or the read
 * failed), so the caller keeps deciding from the run context alone instead of assuming "no
 * violations".
 */
export function hasUnresolvedPolicyBlock(evaluations: StoredPolicyEvaluation[] | null | undefined): boolean | null {
  if (!evaluations || evaluations.length === 0) return null;
  return evaluations.some(
    (evaluation) =>
      evaluation.hardMandatoryViolations > 0 ||
      (evaluation.softMandatoryViolations > 0 && !evaluation.overridden) ||
      // An evaluation whose engine failed to run (FAILED with zero hard and soft violations) still
      // blocks approval: the API refuses it even though the counts alone look clean.
      (evaluation.status === "FAILED" &&
        evaluation.hardMandatoryViolations === 0 &&
        evaluation.softMandatoryViolations === 0)
  );
}

type EvaluationNode = {
  id?: string;
  status?: string;
  hardMandatoryViolations?: number;
  softMandatoryViolations?: number;
  step?: { edges?: { node?: { id?: string } }[] };
  override?: { edges?: { node?: { id?: string } }[] };
};

const relatedId = (relation?: { edges?: { node?: { id?: string } }[] }): string | undefined =>
  relation?.edges?.find((edge) => edge?.node?.id)?.node?.id;

function toStoredEvaluation(node?: EvaluationNode | null): StoredPolicyEvaluation | null {
  if (!node?.id) return null;
  return {
    id: String(node.id),
    stepId: relatedId(node.step),
    status: node.status,
    hardMandatoryViolations: Number(node.hardMandatoryViolations ?? 0) || 0,
    softMandatoryViolations: Number(node.softMandatoryViolations ?? 0) || 0,
    overridden: Boolean(relatedId(node.override)),
  };
}

/**
 * The policy evaluations the API stored for a run, with their override. Returns null when they could
 * not be read, which callers must treat as unknown - never as "no violations".
 */
export async function listRunPolicyEvaluations(
  organizationId: string,
  jobId: string,
  signal?: AbortSignal
): Promise<StoredPolicyEvaluation[] | null> {
  if (!organizationId || !jobId) return null;
  try {
    const response = await axiosGraphQL.post(
      "",
      {
        query: `query ($orgId: String!, $filter: String) {
          organization(ids: [$orgId]) { edges { node {
            job(filter: $filter) { edges { node {
              id
              policyEvaluation { edges { node {
                id
                status
                hardMandatoryViolations
                softMandatoryViolations
                step { edges { node { id } } }
                override { edges { node { id } } }
              } } }
            } } }
          } } }
        }`,
        variables: { orgId: organizationId, filter: `id==${quoteRsql(jobId)}` },
      },
      { headers: { "Content-Type": "application/json" }, signal }
    );
    if (response?.data?.errors?.length) return null;
    const jobEdges = response?.data?.data?.organization?.edges?.[0]?.node?.job?.edges;
    if (!Array.isArray(jobEdges)) return null;
    const evaluations: StoredPolicyEvaluation[] = [];
    for (const jobEdge of jobEdges) {
      const evaluationEdges = jobEdge?.node?.policyEvaluation?.edges;
      if (!Array.isArray(evaluationEdges)) continue;
      for (const evaluationEdge of evaluationEdges) {
        const evaluation = toStoredEvaluation(evaluationEdge?.node);
        if (evaluation) evaluations.push(evaluation);
      }
    }
    return evaluations;
  } catch {
    return null;
  }
}
