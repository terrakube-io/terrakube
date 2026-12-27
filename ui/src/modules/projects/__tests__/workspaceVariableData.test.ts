import { apiPost } from "@/modules/api/apiWrapper";
import projectService from "../projectService";

jest.mock("@/modules/api/apiWrapper", () => ({ apiPost: jest.fn() }));

const post = apiPost as jest.Mock;

const edges = (...nodes: unknown[]) => ({ edges: nodes.map((node) => ({ node })) });
const entry = (key: string, extra = {}) => ({ id: key, key, category: "ENV", sensitive: false, hcl: false, ...extra });

const answer = (node: unknown) => ({ isError: false, data: { organization: edges(node) } });
const workspace = (project = edges({ id: "p1" })) => ({
  plain: edges(entry("TF_VAR_env", { value: "prod" })),
  hidden: edges(),
  workspace: edges({
    project,
    plain: edges(entry("AWS_REGION", { value: "eu-west-1" })),
    hidden: edges(entry("TOKEN", { sensitive: true })),
  }),
});
const collection = {
  id: "c1",
  name: "payments-common",
  priority: 10,
  plain: edges(entry("LOG_LEVEL", { value: "info" })),
  hidden: edges(entry("DB_PASSWORD", { sensitive: true })),
  reference: edges({ id: "r1", scope: "ORGANIZATION" }, { id: "r2", scope: "PROJECT" }),
};

describe("getWorkspaceVariableData", () => {
  beforeEach(() => {
    post.mockReset();
    post.mockImplementation((_, { query }) =>
      answer(query.includes("workspace(ids:") ? workspace() : { collection: edges(collection) })
    );
  });

  it("filters parents and references by the current assignment and never selects sensitive values", async () => {
    await projectService.getWorkspaceVariableData("org", "ws-1");
    const query = post.mock.calls.map((call) => call[1].query).join(" ");
    for (const name of ["globalvar", "item", "variable"]) {
      expect(query).toContain(
        `hidden: ${name}(filter: "sensitive==true", sort: "id") { edges { node { id key category sensitive hcl } } }`
      );
      expect(query).toContain(`plain: ${name}(filter: "sensitive==false"`);
    }
    const fields = post.mock.calls[1][1].query;
    const targets = ['workspace.id=="ws-1"', "scope=='ORGANIZATION'", 'project.id=="p1"'];
    expect(fields).toContain("collection(filter: " + JSON.stringify(targets.map((t) => "reference." + t).join(",")));
    expect(fields).toContain("reference(filter: " + JSON.stringify(targets.join(",")));
  });

  it("omits the project filter when unassigned", async () => {
    post.mockResolvedValueOnce(answer(workspace(edges())));
    await projectService.getWorkspaceVariableData("org", "ws");
    expect(post.mock.calls[1][1].query).not.toContain("project.id");
  });

  it("continues hidden items on their own collection without asking for values", async () => {
    const hidden = edges(...Array.from({ length: 500 }, (_, i) => entry("secret" + i, { sensitive: true })));
    post
      .mockResolvedValueOnce(answer(workspace()))
      .mockResolvedValueOnce(answer({ collection: edges({ ...collection, hidden }) }))
      .mockResolvedValueOnce(answer({ collection: edges({ item: edges(entry("last", { sensitive: true })) }) }));
    const result = await projectService.getWorkspaceVariableData("org", "ws");
    expect(result.data?.collections[0].items).toHaveLength(502);
    const query = post.mock.calls[2][1].query;
    expect(query).toContain('collection(ids: ["c1"])');
    expect(query).toContain("id=gt=");
    expect(query).toContain("secret499");
    expect(query).not.toContain("value");
  });

  it("discards partial data when a later global page fails", async () => {
    const plain = edges(...Array.from({ length: 500 }, (_, i) => entry("g" + i)));
    post.mockResolvedValueOnce(answer({ ...workspace(), plain })).mockResolvedValue({ isError: true });
    const result = await projectService.getWorkspaceVariableData("org", "ws");
    expect(result.isError).toBe(true);
    expect(result.data).toBeUndefined();
    expect(post.mock.calls[1][1].query).toContain("g499");
  });

  it("merges plain and hidden rows, with the sensitive ones carrying no value", async () => {
    const response = await projectService.getWorkspaceVariableData("org", "ws-1");

    expect(response.data?.variables.map((item) => item.key).sort()).toEqual(["AWS_REGION", "TOKEN"]);
    expect(response.data?.variables.find((item) => item.key === "TOKEN")).toMatchObject({
      sensitive: true,
      value: null,
    });
    expect(response.data?.globals).toHaveLength(1);
  });

  it("keeps only the collections that apply to this workspace, at the narrowest scope that matches", async () => {
    const response = await projectService.getWorkspaceVariableData("org", "ws-1");

    expect(response.data?.projectId).toBe("p1");
    expect(response.data?.collections).toHaveLength(1);
    expect(response.data?.collections[0]).toMatchObject({ id: "c1", scope: "PROJECT", priority: 10 });
    expect(response.data?.collections[0].items.map((item) => item.key).sort()).toEqual(["DB_PASSWORD", "LOG_LEVEL"]);
  });

  it("reports an unavailable workspace without returning partial variables", async () => {
    post.mockResolvedValueOnce(answer({ ...workspace(), workspace: edges() }));
    const result = await projectService.getWorkspaceVariableData("org", "gone");
    expect(result).toMatchObject({ isError: true, responseCode: 404 });
    expect(result.error).toEqual(new Error("The workspace is missing or no longer accessible."));
  });

  it("reports a failed request instead of an empty workspace", async () => {
    post.mockResolvedValue({ isError: true, error: { message: "boom" } });

    const response = await projectService.getWorkspaceVariableData("org", "ws-1");

    expect(response.isError).toBe(true);
  });
});
