import { apiPost } from "@/modules/api/apiWrapper";
import projectService, { chipFilter } from "../projectService";

jest.mock("@/modules/api/apiWrapper", () => ({ apiPost: jest.fn() }));
jest.mock("@/config/axiosConfig", () => ({ __esModule: true, default: {} }));

const post = apiPost as jest.Mock;
const sent = () => post.mock.calls[0][1] as { query: string; variables: Record<string, unknown> };

describe("chipFilter", () => {
  it("escapes a team name instead of dropping its quote, so the team still matches itself", () => {
    expect(chipFilter("mine", ["O'Reilly Ops", 'say "hi"'])).toBe(
      `projectAccess.name=in=("O'Reilly Ops","say \\"hi\\"")`
    );
  });

  it("matches nothing, not everything, for My projects without any team", () => {
    expect(chipFilter("mine", [])).toBe("workspaceCount<0");
  });

  it("has a filter for each of the other chips and none for All", () => {
    expect(chipFilter("attention")).toBe("attentionCount=gt=0");
    expect(chipFilter("empty")).toBe("workspaceCount==0");
    // A project that never ran has no last run: it counts as well, and an empty project does not.
    expect(chipFilter("stale")).toMatch(
      /^\(lastRunAt=lt=\d{4}-\d{2}-\d{2}T[^,]*,lastRunAt=isnull=true\);workspaceCount=gt=0$/
    );
    expect(chipFilter("all")).toBeUndefined();
  });
});

describe("getProjectIndexCounts", () => {
  beforeEach(() => jest.clearAllMocks());

  it("sends the filters as variables and reads each total from its alias", async () => {
    post.mockResolvedValue({
      isError: false,
      responseCode: 200,
      data: {
        organization: {
          edges: [
            {
              node: {
                all: { pageInfo: { totalRecords: 50 } },
                attention: { pageInfo: { totalRecords: 3 } },
                mine: { pageInfo: { totalRecords: 2 } },
                empty: { pageInfo: { totalRecords: 1 } },
                stale: { pageInfo: { totalRecords: 4 } },
              },
            },
          ],
        },
      },
    });

    const result = await projectService.getProjectIndexCounts("org", ["O'Reilly Ops"]);

    expect(result.data).toEqual({ all: 50, attention: 3, mine: 2, empty: 1, stale: 4 });
    expect(sent().query).not.toContain("O'Reilly");
    expect(sent().variables.mine).toBe(`projectAccess.name=in=("O'Reilly Ops")`);
    expect(sent().variables.attention).toBe("attentionCount=gt=0");
  });

  it("asks nothing about My projects when the person is in no team", async () => {
    post.mockResolvedValue({ isError: false, responseCode: 200, data: { organization: { edges: [{ node: {} }] } } });

    const result = await projectService.getProjectIndexCounts("org", []);

    expect(sent().query).not.toContain("mine: projectSummary");
    expect(result.data?.mine).toBe(0);
  });
});

describe("getUnassignedSummary", () => {
  beforeEach(() => jest.clearAllMocks());

  it("counts a workspace with no status as never run and reads the last run from one that ran", async () => {
    post.mockResolvedValue({
      isError: false,
      responseCode: 200,
      data: {
        organization: {
          edges: [
            {
              node: {
                total: { pageInfo: { totalRecords: 9 } },
                never: { pageInfo: { totalRecords: 4 } },
                latest: { edges: [{ node: { lastJobDate: "2026-11-01T10:00:00Z" } }] },
              },
            },
          ],
        },
      },
    });

    const result = await projectService.getUnassignedSummary("org");

    expect(sent().query).toContain("lastJobStatus=isnull=true");
    expect(sent().query).toContain("lastJobDate=isnull=false");
    expect(result.data).toMatchObject({ id: "unassigned", workspaceCount: 9, neverRunCount: 4 });
    expect(result.data?.lastRunAt).toBe("2026-11-01T10:00:00Z");
  });
});

describe("listAttentionWorkspaces", () => {
  beforeEach(() => jest.clearAllMocks());

  it("quotes the project id", async () => {
    post.mockResolvedValue({ isError: false, responseCode: 200, data: { organization: { edges: [{ node: {} }] } } });

    await projectService.listAttentionWorkspaces("org", 'p"1');

    expect(sent().variables.filter).toContain(`project.id=="p\\"1"`);
  });
});

describe("getDelivery", () => {
  beforeEach(() => jest.clearAllMocks());

  const jobsResponse = (count: number) => ({
    isError: false,
    responseCode: 200,
    data: {
      organization: {
        edges: [
          {
            node: {
              job: {
                edges: Array.from({ length: count }, () => ({
                  node: {
                    status: "completed",
                    // Inside the window, whenever the test runs: the runs are split by their date.
                    createdDate: new Date(Date.now() - 24 * 60 * 60 * 1000).toISOString(),
                    updatedDate: new Date(Date.now() - 24 * 60 * 60 * 1000 + 5 * 60 * 1000).toISOString(),
                  },
                })),
              },
            },
          },
        ],
      },
    },
  });

  it("marks the count as cut short when Elide returned its limit of rows, and not before", async () => {
    post.mockResolvedValue(jobsResponse(500));
    const capped = await projectService.getDelivery("org", "p1");
    expect(capped.data).toMatchObject({ runs: 500, partial: true });

    // Near the limit counts as cut: rows the caller may not read are left out after the limit was applied.
    post.mockResolvedValue(jobsResponse(450));
    const nearly = await projectService.getDelivery("org", "p1");
    expect(nearly.data).toMatchObject({ runs: 450, partial: true });

    post.mockResolvedValue(jobsResponse(449));
    const exact = await projectService.getDelivery("org", "p1");
    expect(exact.data).toMatchObject({ runs: 449, partial: false });
  });

  it("quotes the project id", async () => {
    post.mockResolvedValue(jobsResponse(0));

    await projectService.getDelivery("org", 'p"1');

    expect(post.mock.calls[0][1].variables.filter).toContain(`workspace.project.id=="p\\"1"`);
  });
});
