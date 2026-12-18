import { apiPost } from "@/modules/api/apiWrapper";
import {
  buildProjectSummaryFilter,
  getDelivery,
  getProjectIndexCounts,
  getUnassignedSummary,
  listAttentionWorkspaces,
  listProjectSummaries,
} from "../projectSummaryService";

jest.mock("@/modules/api/apiWrapper", () => ({ apiPost: jest.fn() }));

const post = apiPost as jest.Mock;

describe("getProjectIndexCounts", () => {
  beforeEach(() => {
    jest.resetAllMocks();
    post.mockResolvedValue({
      isError: false,
      responseCode: 200,
      data: {
        organization: {
          edges: [
            {
              node: {
                all: { pageInfo: { totalRecords: 60 } },
                attention: { pageInfo: { totalRecords: 55 } },
                mine: { pageInfo: { totalRecords: 3 } },
                empty: { pageInfo: { totalRecords: 1 } },
                stale: { pageInfo: { totalRecords: 0 } },
              },
            },
          ],
        },
      },
    });
  });

  it("reads every chip count in one request", async () => {
    const result = await getProjectIndexCounts("org-1", ["payments-devs"]);

    expect(post).toHaveBeenCalledTimes(1);
    expect(result.data).toEqual({ all: 60, attention: 55, mine: 3, empty: 1, stale: 0 });
  });

  it("sends the filters as variables, so a group name can never change the query text", async () => {
    await getProjectIndexCounts("org-1", ['evil" ) { id } #', "payments-devs"]);

    const { query, variables } = post.mock.calls[0][1];
    expect(query).not.toContain("evil");
    expect(query).toContain("filter: $mine");
    expect(variables.mine).toBe('projectAccess.name=in=("evil\\" ) { id } #","payments-devs")');
    expect(variables.attention).toBe("attentionCount=gt=0");
    expect(variables.orgId).toBe("org-1");
  });

  it("leaves out the My projects count for a person in no team", async () => {
    await getProjectIndexCounts("org-1", []);

    const { query, variables } = post.mock.calls[0][1];
    expect(query).not.toContain("mine:");
    expect(variables).not.toHaveProperty("mine");
  });
});

describe("buildProjectSummaryFilter", () => {
  it("quotes the search so characters that would change the meaning of the filter are just text", () => {
    expect(buildProjectSummaryFilter({ search: 'pay*"ments;(x)' })).toBe(
      '(name=ini="*pay \\"ments;(x)*",description=ini="*pay \\"ments;(x)*")'
    );
  });
});

describe("listProjectSummaries sort", () => {
  it("sorts by hasRun first when the list is sorted by the last run, so a project that never ran is last", async () => {
    post.mockResolvedValue({ isError: false, responseCode: 200, data: { organization: { edges: [] } } });

    await listProjectSummaries("org-1", { sort: "-lastRunAt,+name", page: 1, pageSize: 24 });
    expect(post.mock.calls[post.mock.calls.length - 1][1].variables.sort).toBe("-hasRun,-lastRunAt,+name");

    await listProjectSummaries("org-1", { sort: "+lastRunAt,+name", page: 1, pageSize: 24 });
    expect(post.mock.calls[post.mock.calls.length - 1][1].variables.sort).toBe("-hasRun,+lastRunAt,+name");
  });

  it("leaves any other sort as it is", async () => {
    post.mockResolvedValue({ isError: false, responseCode: 200, data: { organization: { edges: [] } } });

    await listProjectSummaries("org-1", { sort: "-attentionCount,+name", page: 1, pageSize: 24 });

    expect(post.mock.calls[post.mock.calls.length - 1][1].variables.sort).toBe("-attentionCount,+name");
  });
});

describe("getDelivery", () => {
  const day = 24 * 60 * 60 * 1000;
  const job = (daysAgo: number, status = "completed") => ({
    node: {
      status,
      createdDate: new Date(Date.now() - daysAgo * day).toISOString(),
      updatedDate: new Date(Date.now() - daysAgo * day + 60_000).toISOString(),
      approvedAt: null,
    },
  });
  const respond = (edges: unknown[]) =>
    post.mockResolvedValue({
      isError: false,
      responseCode: 200,
      data: { organization: { edges: [{ node: { job: { edges } } }] } },
    });

  beforeEach(() => jest.resetAllMocks());

  it("reads two windows at once and splits the runs between this one and the one before", async () => {
    respond([job(2), job(10), job(40, "failed"), job(50)]);

    const result = await getDelivery("org", "p1", 30);

    expect(result.data!.runs).toBe(2);
    expect(result.data!.previous?.runs).toBe(2);
    expect(result.data!.previous?.succeededPercent).toBe(50);
    const since = new Date(post.mock.calls[0][1].variables.filter.split("=ge=")[1]).getTime();
    expect(Date.now() - since).toBeGreaterThan(59 * day);
  });

  it("does not count a run without a usable start in the earlier window", async () => {
    const broken = (createdDate: string | null) => ({ node: { ...job(0).node, createdDate } });
    respond([job(2), job(40), broken(null), broken("not a date"), job(80)]);

    const result = await getDelivery("org", "p1", 30);

    expect(result.data!.runs).toBe(1);
    expect(result.data!.previous?.runs).toBe(1);
  });

  it("gives no baseline when the read came back full, because the earlier window was cut short first", async () => {
    respond(Array.from({ length: 500 }, (_, index) => job(index / 20)));

    const result = await getDelivery("org", "p1", 30);

    expect(result.data!.previous).toBeNull();
  });

  it("gives no baseline when the read came back nearly full, since rows the caller may not read are left out of it", async () => {
    // 460 of 500: a read cut at the limit with some rows hidden looks like this.
    respond([
      ...Array.from({ length: 400 }, (_, index) => job(index / 20)),
      ...Array.from({ length: 60 }, () => job(40)),
    ]);

    expect((await getDelivery("org", "p1", 30)).data!.previous).toBeNull();
  });

  it("gives a baseline when the read was well below the limit, with runs in both windows", async () => {
    respond([
      ...Array.from({ length: 300 }, (_, index) => job(index / 20)),
      ...Array.from({ length: 100 }, () => job(40)),
    ]);

    const result = await getDelivery("org", "p1", 30);

    expect(result.data!.runs).toBe(300);
    expect(result.data!.previous?.runs).toBe(100);
  });

  it("gives a baseline of no runs when the window before had none, so that 40 against 0 shows", async () => {
    respond([job(2)]);

    expect((await getDelivery("org", "p1", 30)).data!.previous?.runs).toBe(0);
  });
});

describe("drift attention queries", () => {
  beforeEach(() => jest.resetAllMocks());

  it("includes driftStatus=='drifted' in Unassigned attention and drifted counts", async () => {
    post.mockResolvedValue({
      isError: false,
      responseCode: 200,
      data: {
        organization: {
          edges: [
            {
              node: {
                attention: { pageInfo: { totalRecords: 2 } },
                drifted: { pageInfo: { totalRecords: 1 } },
              },
            },
          ],
        },
      },
    });

    const res = await getUnassignedSummary("org-1");

    expect(res.data?.attentionCount).toBe(2);
    expect(res.data?.driftedCount).toBe(1);
    const { query } = post.mock.calls[0][1];
    expect(query).toContain("driftStatus=='drifted'");
    expect(query).toContain(
      "(lastJobStatus=in=('failed','waitingApproval'),policyComplianceStatus=='NON_COMPLIANT',driftStatus=='drifted')"
    );
  });

  it("includes driftStatus=='drifted' when listing attention workspaces", async () => {
    post.mockResolvedValue({ isError: false, responseCode: 200, data: { organization: { edges: [] } } });

    await listAttentionWorkspaces("org-1", "proj-1");

    expect(post.mock.calls[0][1].variables.filter).toBe(
      "project.id==\"proj-1\";(lastJobStatus=in=('failed','waitingApproval'),policyComplianceStatus=='NON_COMPLIANT',driftStatus=='drifted')"
    );
  });
});
