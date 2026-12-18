import { flattenItem, flattenList } from "../flattenDocument";
import { fields } from "../../generated/apiPaths";
import { ids, type Row } from "../fieldSelection";

type Identifier = { type?: string; id: string };

const resource = (
  type: string,
  id: string,
  attributes: Record<string, unknown> = {},
  relationships: Record<string, { data?: Identifier | Identifier[] | null }> = {}
) => ({ type, id, attributes, relationships });

// Mutual assignability lets `any` and `never` through; this only holds for identical types.
type Equal<A, B> = (<T>() => T extends A ? 1 : 2) extends <T>() => T extends B ? 1 : 2 ? true : false;

describe("flattenItem and flattenList", () => {
  it("lifts attributes and drops the JSON:API type, keeping an attribute named type", () => {
    const document = {
      data: resource("action", "a1", { name: "plan", type: "apply", active: true }),
    };

    expect(flattenItem("action", fields.action("name", "type").selection, document)).toStrictEqual({
      id: "a1",
      name: "plan",
      type: "apply",
    });
  });

  it("joins nested includes along the selection", () => {
    const document = {
      data: resource("workspace", "w1", { name: "infra" }, { vcs: { data: { id: "v1" } } }),
      included: [resource("vcs", "v1", { vcsType: "GITHUB" })],
    };

    expect(flattenItem("workspace", fields.workspace("name", { vcs: ["vcsType"] }).selection, document)).toStrictEqual({
      id: "w1",
      name: "infra",
      vcs: { id: "v1", vcsType: "GITHUB" },
    });
  });

  it("flattens every resource of a list document", () => {
    const document = {
      data: [resource("action", "a1", { name: "plan" }), resource("action", "a2", { name: "apply" })],
    };

    expect(flattenList("action", fields.action("name").selection, document)).toStrictEqual([
      { id: "a1", name: "plan" },
      { id: "a2", name: "apply" },
    ]);
  });

  it("leaves a relationship whose selection is undefined absent, and types it optional", () => {
    const document = { data: resource("workspace", "w1", { name: "infra" }) };
    const withVcs = (show: boolean) => fields.workspace("name", { vcs: show ? ["vcsType"] : undefined });
    const fragment = withVcs(false);
    const row: Row<typeof fragment> = { id: "w1", name: "infra" };

    expect(flattenItem("workspace", fragment.selection, document)).toStrictEqual(row);
  });

  it("flattens to-one linkage data null to null", () => {
    const document = {
      data: resource("workspace", "w1", { name: "infra" }, { vcs: { data: null } }),
    };

    expect(flattenItem("workspace", fields.workspace("name", { vcs: ["name"] }).selection, document)).toStrictEqual({
      id: "w1",
      name: "infra",
      vcs: null,
    });
  });

  it("flattens linkage to a resource missing from included to null for to-one", () => {
    const document = {
      data: resource("workspace", "w1", { name: "infra" }, { vcs: { data: { id: "v9" } } }),
      included: [],
    };

    expect(flattenItem("workspace", fields.workspace("name", { vcs: ["name"] }).selection, document)).toStrictEqual({
      id: "w1",
      name: "infra",
      vcs: null,
    });
  });

  it("omits to-many entries whose resource is missing from included", () => {
    const document = {
      data: resource("organization", "o1", { name: "acme" }, { workspace: { data: [{ id: "w1" }, { id: "w9" }] } }),
      included: [resource("workspace", "w1", { name: "infra" })],
    };

    expect(
      flattenItem("organization", fields.organization("name", { workspace: ["name"] }).selection, document)
    ).toStrictEqual({
      id: "o1",
      name: "acme",
      workspace: [{ id: "w1", name: "infra" }],
    });
  });

  it("keeps a to-many property as [] when every referenced resource is missing from included", () => {
    const document = {
      data: resource("organization", "o1", { name: "acme" }, { workspace: { data: [{ id: "w9" }] } }),
      included: [],
    };

    expect(
      flattenItem("organization", fields.organization("name", { workspace: ["name"] }).selection, document)
    ).toStrictEqual({
      id: "o1",
      name: "acme",
      workspace: [],
    });
  });

  it("defaults a to-many to [] and nulls a to-one when the document has no linkage at all", () => {
    const document = {
      data: resource("workspace", "w1", { name: "infra" }),
    };

    expect(
      flattenItem("workspace", fields.workspace("name", { vcs: ["name"], job: ["status"] }).selection, document)
    ).toStrictEqual({
      id: "w1",
      name: "infra",
      vcs: null,
      job: [],
    });
    expect(flattenItem("workspace", fields.workspace({ vcs: ids, job: ids }).selection, document)).toStrictEqual({
      id: "w1",
      vcs: null,
      job: [],
    });
  });

  it("returns [] for data [], null for data null, and flattens without an included key", () => {
    const selection = fields.workspace("name").selection;

    expect(flattenList("workspace", selection, { data: [] })).toStrictEqual([]);
    expect(flattenItem("workspace", selection, { data: null })).toBeNull();
    expect(flattenItem("workspace", selection, { data: resource("workspace", "w1", { name: "infra" }) })).toStrictEqual(
      {
        id: "w1",
        name: "infra",
      }
    );
  });

  it("ids relationships flatten to bare { id }", () => {
    const document = {
      data: resource(
        "workspace",
        "w1",
        {},
        { vcs: { data: { id: "v1" } }, job: { data: [{ id: "j1" }, { id: "j2" }] } }
      ),
    };

    expect(flattenItem("workspace", fields.workspace({ vcs: ids, job: ids }).selection, document)).toStrictEqual({
      id: "w1",
      vcs: { id: "v1" },
      job: [{ id: "j1" }, { id: "j2" }],
    });
  });

  it("does not copy attributes the selection did not ask for", () => {
    const document = {
      data: resource("workspace", "w1", { name: "infra", description: "secret", locked: true }),
    };

    expect(flattenItem("workspace", fields.workspace("name").selection, document)).toStrictEqual({
      id: "w1",
      name: "infra",
    });
  });

  it("leaves a read-restricted attribute the document omits absent, not null", () => {
    const document = {
      data: resource("variable", "v1", { key: "tfvars" }),
    };

    expect(flattenItem("variable", fields.variable("key", "value").selection, document)).toStrictEqual({
      id: "v1",
      key: "tfvars",
    });
  });

  it("types an item read as one row or null and a list read as rows", () => {
    const selection = fields.workspace("name").selection;
    const item = flattenItem("workspace", selection, { data: resource("workspace", "w1", { name: "infra" }) });
    const list = flattenList("workspace", selection, { data: [resource("workspace", "w1", { name: "infra" })] });
    const itemIsOneRow: Equal<typeof item, { id: string; name: string } | null> = true;
    const listIsRows: Equal<typeof list, { id: string; name: string }[]> = true;
    // @ts-expect-error a row read as any is not the selected row
    const anyIsNotARow: Equal<any, { id: string; name: string } | null> = true;
    // @ts-expect-error a row read as never is not the selected row
    const neverIsNotARow: Equal<never[], { id: string; name: string }[]> = true;

    expect([itemIsOneRow, listIsRows, anyIsNotARow, neverIsNotARow]).toEqual([true, true, true, true]);
    expect(item).toStrictEqual({ id: "w1", name: "infra" });
    expect(list).toHaveLength(1);
  });

  it.each([
    ["a to-one", { vcs: { data: [{ id: "v1" }] } }, "Expected one resource as workspace.vcs linkage, got a list"],
    ["a to-many", { job: { data: { id: "j1" } } }, "Expected a list as workspace.job linkage, got one resource"],
  ])("throws when %s relationship's linkage has the other cardinality", (_, relationships, message) => {
    const document = { data: resource("workspace", "w1", {}, relationships) };

    expect(() =>
      flattenItem("workspace", fields.workspace({ vcs: ["name"], job: ["status"] }).selection, document)
    ).toThrow(new Error(message));
    expect(() => flattenItem("workspace", fields.workspace({ vcs: ids, job: ids }).selection, document)).toThrow(
      new Error(message)
    );
  });

  it.each([
    ["a to-one", { vcs: { data: { type: "ssh", id: "v1" } } }, "Expected vcs as workspace.vcs linkage, got ssh"],
    [
      "a to-many",
      {
        job: {
          data: [
            { type: "job", id: "j1" },
            { type: "step", id: "j2" },
          ],
        },
      },
      "Expected job as workspace.job linkage, got step",
    ],
  ])("throws when %s relationship's linkage names another type", (_, relationships, message) => {
    const document = { data: resource("workspace", "w1", {}, relationships) };

    expect(() => flattenItem("workspace", fields.workspace({ vcs: ids, job: ids }).selection, document)).toThrow(
      new Error(message)
    );
  });

  it("accepts linkage that names the schema's target type", () => {
    const document = {
      data: resource(
        "workspace",
        "w1",
        {},
        {
          vcs: { data: { type: "vcs", id: "v1" } },
          job: { data: [{ type: "job", id: "j1" }] },
        }
      ),
      included: [resource("vcs", "v1", { name: "gh" })],
    };

    expect(flattenItem("workspace", fields.workspace({ vcs: ["name"], job: ids }).selection, document)).toStrictEqual({
      id: "w1",
      vcs: { id: "v1", name: "gh" },
      job: [{ id: "j1" }],
    });
  });

  it("joins a related resource that the document carries only as primary data", () => {
    const organization = { organization: { data: { id: "o1" } } };
    const document = {
      data: [
        resource("workspace", "w1", { name: "a" }, organization),
        resource("workspace", "w2", { name: "b" }, organization),
      ],
      included: [
        resource("organization", "o1", { name: "acme" }, { workspace: { data: [{ id: "w1" }, { id: "w2" }] } }),
      ],
    };
    const { selection } = fields.workspace("name", {
      organization: ["name", { workspace: ["name", { organization: ids }] }],
    });
    const siblings = [
      { id: "w1", name: "a", organization: { id: "o1" } },
      { id: "w2", name: "b", organization: { id: "o1" } },
    ];

    expect(flattenList("workspace", selection, document)).toStrictEqual([
      { id: "w1", name: "a", organization: { id: "o1", name: "acme", workspace: siblings } },
      { id: "w2", name: "b", organization: { id: "o1", name: "acme", workspace: siblings } },
    ]);
  });

  it("throws when primary data names another type", () => {
    const selection = fields.workspace("name").selection;

    expect(() => flattenItem("workspace", selection, { data: resource("job", "j1") })).toThrow(
      new Error("Expected workspace as primary data, got job")
    );
    expect(() =>
      flattenList("workspace", selection, { data: [resource("workspace", "w1"), resource("job", "j1")] })
    ).toThrow(new Error("Expected workspace as primary data, got job"));
  });
});
