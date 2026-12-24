import { apiPost } from "@/modules/api/apiWrapper";
import projectService from "../projectService";

jest.mock("@/modules/api/apiWrapper", () => ({ apiPost: jest.fn() }));
jest.mock("@/config/axiosConfig", () => ({ __esModule: true, default: {} }));

const post = apiPost as jest.Mock;
const edges = (...nodes: unknown[]) => ({ edges: nodes.map((node) => ({ node })) });
const reply = (...nodes: unknown[]) => ({
  isError: false,
  responseCode: 200,
  data: { organization: edges({ collection: edges(...nodes) }) },
});

describe("listCollectionsForProject", () => {
  beforeEach(() => {
    post.mockReset();
  });

  it("keeps all picker options and counts only IDs for attached collections across pages", async () => {
    post
      .mockResolvedValueOnce(
        reply({ id: "c1", name: "Shared", priority: 3 }, { id: "c2", name: "Available", priority: 1 })
      )
      .mockResolvedValueOnce(
        reply({
          id: "c1",
          reference: edges({ id: "r1" }),
          item: edges(...Array.from({ length: 500 }, (_, i) => ({ id: String(i) }))),
        })
      )
      .mockResolvedValueOnce(reply({ item: edges({ id: "last" }) }));
    const result = await projectService.listCollectionsForProject("org", 'p"1');
    const queries = post.mock.calls.map((call) => call[1].query);
    expect(queries[0]).not.toContain("item(");
    expect(queries[1]).toContain("reference.scope=='PROJECT';reference.project.id==");
    expect(queries[1]).toContain(JSON.stringify(`scope=='PROJECT';project.id=="p\\"1"`));
    expect(queries[2]).toContain("id=gt=");
    expect(queries.join(" ")).not.toMatch(/totalRecords|value/);
    expect(result.data).toEqual([
      { id: "c1", name: "Shared", priority: 3, variableCount: 501, referenceId: "r1" },
      { id: "c2", name: "Available", priority: 1, variableCount: 0 },
    ]);
  });
  it("does not report an empty attached list if item counts fail", async () => {
    post.mockResolvedValueOnce(reply({ id: "c1" })).mockResolvedValueOnce({ isError: true, responseCode: 403 });
    expect(await projectService.listCollectionsForProject("org", "p")).toMatchObject({
      isError: true,
      responseCode: 403,
    });
  });
});
