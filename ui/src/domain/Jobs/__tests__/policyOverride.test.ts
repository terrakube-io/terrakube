import { axiosGraphQL } from "@/config/axiosConfig";
import { PolicyEvaluationContext } from "../../types";
import { hasUnresolvedPolicyBlock, isContextEvaluationOverridden, listRunPolicyEvaluations } from "../policyOverride";

jest.mock("@/config/axiosConfig", () => ({
  axiosGraphQL: { post: jest.fn() },
}));

const post = axiosGraphQL.post as unknown as jest.Mock;

const evaluation = (overrides: Record<string, unknown> = {}) => ({
  id: "eval-1",
  stepId: "step-plan",
  status: "FAILED",
  hardMandatoryViolations: 0,
  softMandatoryViolations: 1,
  overridden: false,
  ...overrides,
});

describe("isContextEvaluationOverridden", () => {
  const context: PolicyEvaluationContext = { stepId: "step-plan", softMandatoryViolations: 1 };

  it("is false without evaluations or when the stored soft violation has no override yet", () => {
    expect(isContextEvaluationOverridden(undefined, context)).toBe(false);
    expect(isContextEvaluationOverridden([], context)).toBe(false);
    expect(isContextEvaluationOverridden([evaluation()], context)).toBe(false);
  });

  it("is true when the soft-mandatory evaluation of the step the context names was overridden", () => {
    expect(isContextEvaluationOverridden([evaluation({ overridden: true })], context)).toBe(true);
  });

  it("does not let an override on another plan step clear this step's gate", () => {
    const otherStep = evaluation({ stepId: "step-plan-2", overridden: true });
    expect(isContextEvaluationOverridden([otherStep], context)).toBe(false);
  });

  it("matches the run as a whole when the context does not name its step", () => {
    expect(
      isContextEvaluationOverridden([evaluation({ stepId: undefined, overridden: true })], {
        softMandatoryViolations: 1,
      })
    ).toBe(true);
  });

  it("is false when nothing soft-mandatory was evaluated", () => {
    expect(isContextEvaluationOverridden([evaluation({ softMandatoryViolations: 0, overridden: true })], context)).toBe(
      false
    );
  });
});

describe("hasUnresolvedPolicyBlock", () => {
  it("is unknown (null) when there are no stored evaluations to judge by", () => {
    expect(hasUnresolvedPolicyBlock(undefined)).toBeNull();
    expect(hasUnresolvedPolicyBlock([])).toBeNull();
  });

  it("still blocks a soft-mandatory violation that has not been overridden", () => {
    expect(hasUnresolvedPolicyBlock([evaluation()])).toBe(true);
  });

  it("stops blocking once every soft-mandatory violation was overridden", () => {
    expect(hasUnresolvedPolicyBlock([evaluation({ overridden: true })])).toBe(false);
  });

  it("keeps blocking when a hard-mandatory violation exists, overridden or not", () => {
    expect(hasUnresolvedPolicyBlock([evaluation({ hardMandatoryViolations: 1, overridden: true })])).toBe(true);
  });

  it("blocks a FAILED evaluation with zero hard and soft violations (engine did not run)", () => {
    expect(hasUnresolvedPolicyBlock([evaluation({ softMandatoryViolations: 0 })])).toBe(true);
  });

  it("does not block a PASSED evaluation with zero violations", () => {
    expect(hasUnresolvedPolicyBlock([evaluation({ status: "PASSED", softMandatoryViolations: 0 })])).toBe(false);
  });
});

describe("listRunPolicyEvaluations", () => {
  beforeEach(() => jest.clearAllMocks());

  it("reads the stored evaluations of the run with their step and override", async () => {
    post.mockResolvedValue({
      data: {
        data: {
          organization: {
            edges: [
              {
                node: {
                  job: {
                    edges: [
                      {
                        node: {
                          id: "7",
                          policyEvaluation: {
                            edges: [
                              {
                                node: {
                                  id: "eval-1",
                                  status: "FAILED",
                                  hardMandatoryViolations: 0,
                                  softMandatoryViolations: 1,
                                  step: { edges: [{ node: { id: "step-plan" } }] },
                                  override: { edges: [{ node: { id: "override-1" } }] },
                                },
                              },
                              {
                                node: {
                                  id: "eval-2",
                                  status: "PASSED",
                                  hardMandatoryViolations: 0,
                                  softMandatoryViolations: 0,
                                  step: { edges: [{ node: { id: "step-plan-2" } }] },
                                  override: { edges: [] },
                                },
                              },
                            ],
                          },
                        },
                      },
                    ],
                  },
                },
              },
            ],
          },
        },
      },
    });

    const result = await listRunPolicyEvaluations("org-1", "7");

    const [url, body] = post.mock.calls[0];
    expect(url).toBe("");
    expect(body.variables).toEqual({ orgId: "org-1", filter: 'id=="7"' });
    expect(body.query).toContain("policyEvaluation");
    expect(body.query).toContain("override");
    expect(body.query).toContain("step");
    expect(result).toEqual([
      {
        id: "eval-1",
        stepId: "step-plan",
        status: "FAILED",
        hardMandatoryViolations: 0,
        softMandatoryViolations: 1,
        overridden: true,
      },
      {
        id: "eval-2",
        stepId: "step-plan-2",
        status: "PASSED",
        hardMandatoryViolations: 0,
        softMandatoryViolations: 0,
        overridden: false,
      },
    ]);
  });

  it("is null (unknown) when the request fails or the API reports an error", async () => {
    post.mockRejectedValueOnce(new Error("down"));
    expect(await listRunPolicyEvaluations("org-1", "7")).toBeNull();

    post.mockResolvedValueOnce({ data: { errors: [{ message: "forbidden" }] } });
    expect(await listRunPolicyEvaluations("org-1", "7")).toBeNull();
  });

  it("is null when there is no organization id or job id to read", async () => {
    expect(await listRunPolicyEvaluations("", "7")).toBeNull();
    expect(await listRunPolicyEvaluations("org-1", "")).toBeNull();
    expect(post).not.toHaveBeenCalled();
  });
});
