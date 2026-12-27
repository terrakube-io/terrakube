import { apiPost } from "@/modules/api/apiWrapper";
import { getDeletePreflight } from "../projectDeleteService";
import { readPages } from "../projectQuery";

jest.mock("@/modules/api/apiWrapper", () => ({ apiPost: jest.fn() }));
jest.mock("../projectSummaryService", () => ({ getProjectSummary: async () => ({ data: { teamCount: 2 } }) }));

const post = apiPost as jest.Mock;
const edges = (...nodes: unknown[]) => ({ edges: nodes.map((node) => ({ node })) });
const ids = (n: number) => Array.from({ length: n }, (_, i) => ({ id: "id" + i }));
const answer = (org: unknown) => ({ isError: false, data: { organization: edges(org) } });
const set = { id: "set", attachments: edges({ id: "a" }), exemptions: edges({ id: "e" }) };
const collection = { id: "c", name: "payments", reference: edges({ id: "ref", scope: "PROJECT" }) };

beforeEach(() => {
  post.mockReset();
  post.mockImplementation((_, { query }) => {
    if (query.includes("policySet(")) return answer({ policySet: edges(set) });
    if (query.includes("collection(")) return answer({ collection: edges(collection) });
    return answer({ project: edges({ projectTag: edges({ id: "tag" }) }) });
  });
});

it("filters the parent and child connections and keeps IDs needed to detach", async () => {
  const result = await getDeletePreflight("org", "p1");
  expect(result).toEqual({
    failed: [],
    teamCount: 2,
    defaultTagCount: 1,
    isDefaultProject: false,
    attachments: [{ id: "a", policySetId: "set" }],
    exemptions: [{ id: "e", policySetId: "set" }],
    collections: [{ id: "c", name: "payments", referenceId: "ref" }],
  });
  const query = post.mock.calls.map((call) => call[1].query).join(" ");
  const target = 'project.id=="p1"';
  for (const [field, filter] of Object.entries({
    policySet: `attachments.${target},exemptions.${target}`,
    attachments: target,
    exemptions: target,
    collection: `reference.${target}`,
    reference: target,
  }))
    expect(query).toContain(`${field}(filter: ${JSON.stringify(filter)}`);
  expect(query).toContain("default_project_id");
});

it("continues only the overflowing policy relationship and fails closed on an unread page", async () => {
  post
    .mockResolvedValueOnce(answer({ policySet: edges({ ...set, exemptions: edges(...ids(500)) }) }))
    .mockResolvedValueOnce(answer({ collection: edges(collection) }))
    .mockResolvedValueOnce(answer({ project: edges({ projectTag: edges() }) }))
    .mockResolvedValueOnce({ isError: true });
  const result = await getDeletePreflight("org", "p1");
  expect(result.failed).toEqual(["policy sets"]);
  expect(result.exemptions).toEqual([]);
  const query = post.mock.calls[3][1].query;
  expect(query).toContain('policySet(ids: ["set"])');
  expect(query).toContain("exemptions(filter:");
  expect(query).toContain("id499");
  expect(query).not.toContain("attachments");
});

it.each([0, 499, 500, 501, 1000])("reads all %i matches including exact page boundaries", async (n) => {
  const rows = ids(n);
  const load = jest.fn(async (after?: string) => {
    const start = after ? rows.findIndex((r) => r.id === after) + 1 : 0;
    return { edges: rows.slice(start, start + 500).map((node) => ({ node })) };
  });
  expect(await readPages(load)).toEqual(rows);
  expect(load).toHaveBeenCalledTimes(Math.floor(n / 500) + 1);
});

it("rejects a repeated page", async () => {
  const load = async () => ({ edges: ids(500).map((node) => ({ node })) });
  await expect(readPages(load)).rejects.toThrow("repeated");
});

it("stops before any moves if the project disappeared", async () => {
  post
    .mockResolvedValueOnce(answer({ policySet: edges(set) }))
    .mockResolvedValueOnce(answer({ collection: edges(collection) }))
    .mockResolvedValueOnce(answer({ project: edges() }));
  expect((await getDeletePreflight("org", "p1")).failed).toEqual(["default tags"]);
});

it("does not continue a partial project tag page at 500", async () => {
  post
    .mockResolvedValueOnce(answer({ policySet: edges(set) }))
    .mockResolvedValueOnce(answer({ collection: edges(collection) }))
    .mockResolvedValueOnce(answer({ project: edges({ projectTag: edges(...ids(501)) }) }));
  expect((await getDeletePreflight("org", "p1")).defaultTagCount).toBe(501);
  expect(post).toHaveBeenCalledTimes(3);
});

it("blocks deletion on a legacy non-project scope with a project foreign key", async () => {
  post
    .mockResolvedValueOnce(answer({ policySet: edges(set) }))
    .mockResolvedValueOnce(
      answer({ collection: edges({ ...collection, reference: edges({ id: "broken", scope: "WORKSPACE" }) }) })
    );
  expect((await getDeletePreflight("org", "p1")).failed).toEqual(["variable collections"]);
});

it("flags the organization's default project so the delete never starts", async () => {
  post.mockImplementation((_, { query }) => {
    if (query.includes("policySet(")) return answer({ policySet: edges(set) });
    if (query.includes("collection(")) return answer({ collection: edges(collection) });
    return answer({ default_project_id: "P1", project: edges({ projectTag: edges({ id: "tag" }) }) });
  });
  const result = await getDeletePreflight("org", "p1");
  expect(result.isDefaultProject).toBe(true);
  expect(result.failed).toEqual([]);
});

it("does not treat a different organization default as this project", async () => {
  post.mockImplementation((_, { query }) => {
    if (query.includes("policySet(")) return answer({ policySet: edges(set) });
    if (query.includes("collection(")) return answer({ collection: edges(collection) });
    return answer({ default_project_id: "other", project: edges({ projectTag: edges({ id: "tag" }) }) });
  });
  expect((await getDeletePreflight("org", "p1")).isDefaultProject).toBe(false);
});

it("does not claim the project is not the default when the organization default could not be read", async () => {
  post
    .mockResolvedValueOnce(answer({ policySet: edges(set) }))
    .mockResolvedValueOnce(answer({ collection: edges(collection) }))
    .mockResolvedValueOnce(answer({ project: edges() }));
  const result = await getDeletePreflight("org", "p1");
  expect(result.isDefaultProject).toBe(false);
  expect(result.failed).toEqual(["default tags"]);
});
