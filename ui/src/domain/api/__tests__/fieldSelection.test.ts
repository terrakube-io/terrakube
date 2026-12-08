import { fields } from "../../generated/apiPaths";
import { buildQuery, encodeText, ids, relationshipEntries, Row, Selection, toQueryString } from "../fieldSelection";

describe("buildQuery and toQueryString", () => {
  it("builds the airbyte workspace query", () => {
    const fragment = fields.workspace("name", "branch", {
      vcs: ["vcsType"],
      job: ["status", "createdDate"],
      organization: fields.organization("name"),
    });

    expect(toQueryString(buildQuery("workspace", fragment.selection))).toBe(
      "include=job,organization,vcs&fields[job]=createdDate,status&fields[organization]=name&fields[vcs]=vcsType" +
        "&fields[workspace]=branch,job,name,organization,vcs"
    );
  });

  it("nests include paths under their parent", () => {
    const { selection } = fields.job("status", { step: ["status"], workspace: ["name", { vcs: ["name"] }] });

    expect(toQueryString(buildQuery("job", selection))).toBe(
      "include=step,workspace,workspace.vcs&fields[job]=status,step,workspace&fields[step]=status" +
        "&fields[vcs]=name&fields[workspace]=name,vcs"
    );
  });

  it("returns include paths and per-type field lists", () => {
    const { selection } = fields.job("status", { workspace: ["name"] });

    expect(buildQuery("job", selection)).toEqual({
      include: ["workspace"],
      fields: new Map([
        ["job", ["status", "workspace"]],
        ["workspace", ["name"]],
      ]),
      related: new Map([["workspace", ["workspace"]]]),
    });
  });

  it("records every relationship path by target type, linkage included", () => {
    const { selection } = fields.workspace({ organization: [{ workspace: ids }], project: [{ organization: ids }] });

    expect(buildQuery("workspace", selection).related).toEqual(
      new Map([
        ["organization", ["organization", "project.organization"]],
        ["workspace", ["organization.workspace"]],
        ["project", ["project"]],
      ])
    );
  });

  it("sends each field and include path once", () => {
    const { selection } = fields.workspace("name", "name", { vcs: ["name"] }, { vcs: ["name"] });

    expect(toQueryString(buildQuery("workspace", selection))).toBe(
      "include=vcs&fields[vcs]=name&fields[workspace]=name,vcs"
    );
  });

  it("treats repeated fields as the same selection", () => {
    const shared = ["name", "description"] as const;
    const { selection } = fields.workspace({
      organization: ["name", ...shared],
      project: [{ organization: ["description", "name"] }],
    });

    expect(() => buildQuery("workspace", selection)).not.toThrow();
  });

  it("sends the same URL for the same fields in any order", () => {
    const a = fields.workspace("name", "locked", { vcs: ["name", "vcsType"], organization: ["name"] });
    const b = fields.workspace({ organization: ["name"] }, { vcs: ["vcsType", "name"] }, "locked", "name");

    expect(toQueryString(buildQuery("workspace", b.selection))).toBe(
      toQueryString(buildQuery("workspace", a.selection))
    );
  });

  it("ids adds linkage without include", () => {
    const { selection } = fields.workspace("name", { vcs: ids, organization: ["name"] });

    expect(toQueryString(buildQuery("workspace", selection))).toBe(
      "include=organization&fields[organization]=name&fields[workspace]=name,organization,vcs"
    );
  });

  it("is just the fieldset when nothing is included", () => {
    expect(toQueryString(buildQuery("workspace", fields.workspace("name").selection))).toBe("fields[workspace]=name");
  });

  it("sends an empty selection as an empty fieldset, which asks for ids only", () => {
    const { selection } = fields.workspace("name", { vcs: [] });

    expect(toQueryString(buildQuery("workspace", selection))).toBe(
      "include=vcs&fields[vcs]=&fields[workspace]=name,vcs"
    );
  });

  it("rejects a selection of another type at compile time", () => {
    const { selection } = fields.workspace("name", "branch", { vcs: ["vcsType"] });

    // @ts-expect-error a workspace selection is not a job one
    expect(() => buildQuery("job", selection)).toThrow(TypeError);
  });

  it("filters the primary type, encoding the expression", () => {
    const q = buildQuery("workspace", fields.workspace("name", { vcs: ["name"] }).selection);

    expect(toQueryString(q, ["ssh.id==abc;name==*a b*"])).toBe(
      "include=vcs&fields[vcs]=name&fields[workspace]=name,vcs&filter[workspace]=ssh.id%3D%3Dabc%3Bname%3D%3D*a%20b*"
    );
  });

  it("encodes a filter holding a lone surrogate instead of throwing", () => {
    const q = buildQuery("workspace", fields.workspace("name").selection);

    expect(toQueryString(q, ["name=='\uD800'"])).toBe(
      "fields[workspace]=name&filter[workspace]=" + encodeURIComponent("name=='\uFFFD'")
    );
  });

  it("ands filters in sorted order, once each, grouping each so an or keeps its precedence", () => {
    const q = buildQuery("workspace", fields.workspace("name").selection);

    expect(toQueryString(q, ["name=='b'", "locked=='false'", "name=='b'"])).toBe(
      toQueryString(q, ["locked=='false'", "name=='b'"])
    );
    expect(toQueryString(q, ["name=='b'", "locked=='false'"])).toBe(
      "fields[workspace]=name&filter[workspace]=" + encodeURIComponent("(locked=='false');(name=='b')")
    );
    expect(toQueryString(q, ["name=='a',name=='b'", "locked=='false'"])).toBe(
      "fields[workspace]=name&filter[workspace]=" + encodeURIComponent("(locked=='false');(name=='a',name=='b')")
    );
  });

  it("same selection on two paths emits one fieldset", () => {
    const { selection } = fields.workspace({
      organization: ["name"],
      project: ["name", { organization: ["name"] }],
    });

    expect(toQueryString(buildQuery("workspace", selection))).toBe(
      "include=organization,project,project.organization&fields[organization]=name" +
        "&fields[project]=name,organization&fields[workspace]=organization,project"
    );
  });

  it("treats the same fields in another order as the same selection", () => {
    const { selection } = fields.workspace({
      organization: ["name", "description"],
      project: [{ organization: ["description", "name"] }],
    });

    expect(toQueryString(buildQuery("workspace", selection))).toBe(
      "include=organization,project,project.organization&fields[organization]=description,name" +
        "&fields[project]=organization&fields[workspace]=organization,project"
    );
  });

  it("leaves out a relationship whose selection is undefined", () => {
    const withVcs = (show: boolean) => fields.workspace("name", { vcs: show ? ["vcsType"] : undefined });

    expect(toQueryString(buildQuery("workspace", withVcs(false).selection))).toBe("fields[workspace]=name");
    expect(toQueryString(buildQuery("workspace", withVcs(true).selection))).toBe(
      "include=vcs&fields[vcs]=vcsType&fields[workspace]=name,vcs"
    );
  });

  it("throws when one level names a relationship twice with different selections", () => {
    const nestedThenIds = fields.workspace("name", { organization: ["name"] }, { organization: ids });
    const idsThenNested = fields.workspace("name", { organization: ids }, { organization: ["name"] });
    const deeper = fields.workspace({ project: [{ organization: ids }] }, { project: [{ organization: ["name"] }] });

    expect(() => buildQuery("workspace", nestedThenIds.selection)).toThrow(
      new Error("Conflicting selections for workspace.organization: [name] vs #ids")
    );
    expect(() => buildQuery("workspace", idsThenNested.selection)).toThrow(
      new Error("Conflicting selections for workspace.organization: #ids vs [name]")
    );
    expect(() => buildQuery("workspace", deeper.selection)).toThrow("Conflicting selections for workspace.project");
  });

  it("records a relationship named twice alike once", () => {
    const { selection } = fields.workspace(
      { organization: ["name", "name"] },
      { organization: fields.organization("name") },
      { vcs: ids },
      { vcs: ids }
    );

    expect(buildQuery("workspace", selection)).toEqual({
      include: ["organization"],
      fields: new Map([
        ["workspace", ["organization", "vcs"]],
        ["organization", ["name"]],
      ]),
      related: new Map([
        ["organization", ["organization"]],
        ["vcs", ["vcs"]],
      ]),
    });
  });

  it("throws on conflicting selections for one type", () => {
    const { selection } = fields.workspace({
      organization: ["name"],
      project: ["name", { organization: ["name", "icon"] }],
    });

    expect(() => buildQuery("workspace", selection)).toThrow(
      new Error("Conflicting selections for organization: name vs icon,name")
    );
  });
});

describe("encodeText", () => {
  it("replaces a lone high surrogate", () => {
    expect(encodeText("a\uD83Db")).toBe(encodeURIComponent("a\uFFFDb"));
    expect(encodeText("a\uD83D")).toBe(encodeURIComponent("a\uFFFD"));
  });

  it("replaces a lone low surrogate", () => {
    expect(encodeText("\uDE00a")).toBe(encodeURIComponent("\uFFFDa"));
    expect(encodeText("a\uDE00\uDE00")).toBe(encodeURIComponent("a\uFFFD\uFFFD"));
  });

  it("keeps a valid pair intact", () => {
    expect(encodeText("a\uD83D\uDE00 b")).toBe("a%F0%9F%98%80%20b");
    expect(encodeText("\uDE00\uD83D\uDE00\uD83D")).toBe(encodeURIComponent("\uFFFD\uD83D\uDE00\uFFFD"));
  });
});

describe("relationshipEntries", () => {
  it("rejects a sparse nested selection, whose holes are not fields", () => {
    // eslint-disable-next-line no-sparse-arrays
    expect(() => relationshipEntries({ vcs: ["name", , "vcsType"] })).toThrow("Invalid selection for relationship vcs");
    expect(() => relationshipEntries({ vcs: new Array(1) })).toThrow("Invalid selection for relationship vcs");
  });

  it("rejects a sparse selection inside a fragment-shaped value", () => {
    // eslint-disable-next-line no-sparse-arrays
    const value = { type: "vcs", selection: [, "name"] };

    expect(() => relationshipEntries({ vcs: value })).toThrow("Invalid selection for relationship vcs");
  });
});

describe("fragments", () => {
  it("refuses to be put into a URL", () => {
    const fragment = fields.organization("name");

    expect(() => `organization/abc?${fragment}`).toThrow("toQueryString");
    expect(() => String(fragment)).toThrow("toQueryString");
    expect(() => fragment.toString()).toThrow("toQueryString");
  });

  it("rejects names the schema does not have", () => {
    // @ts-expect-error not a workspace attribute
    fields.workspace("address");
    // @ts-expect-error step is a job relationship, not a workspace one
    fields.workspace({ step: ["status"] });
    // @ts-expect-error the nested selection is checked against vcs, which has no branch
    fields.workspace({ vcs: ["branch"] });
    // @ts-expect-error a fragment of the wrong type
    fields.workspace({ vcs: fields.organization("name") });
    // @ts-expect-error a fragment comes only from fields
    const handMade: Selection<"workspace"> = [{ organization: { type: "organization", selection: ["name"] } }];
    expect(handMade).toBeDefined();
  });
});

describe("Row", () => {
  const workspace = fields.workspace("name", {
    organization: ["name"],
    vcs: fields.vcs("vcsType"),
    job: ["status"],
    project: ids,
    access: ids,
  });
  type WorkspaceRow = Row<typeof workspace>;

  const row: WorkspaceRow = {
    id: "ws-1",
    name: "airbyte",
    organization: { id: "org-1", name: "opendoor" },
    vcs: { id: "vcs-1", vcsType: "GITHUB" },
    job: [{ id: "1", status: "completed" }],
    project: null,
    access: [{ id: "a-1" }],
  };

  it("types selected attributes, nested rows and linkage", () => {
    expect(toQueryString(buildQuery("workspace", workspace.selection))).toBe(
      "include=job,organization,vcs&fields[job]=status&fields[organization]=name&fields[vcs]=vcsType" +
        "&fields[workspace]=access,job,name,organization,project,vcs"
    );
    // @ts-expect-error branch was not selected
    expect(row.branch).toBeUndefined();
    // @ts-expect-error JSON:API type never reaches a row
    expect(row.type).toBeUndefined();
    // @ts-expect-error organization's name is the only field selected
    expect(row.organization?.description).toBeUndefined();
  });

  it("makes every to-one relationship nullable, required or not", () => {
    // @ts-expect-error a required organization can still be withheld by its read permission
    const organizationName: string = row.organization.name;
    // @ts-expect-error vcs is an optional to-one, so it may be null
    const vcsType: string = row.vcs.vcsType;
    const projectId: string | undefined = row.project?.id;
    const accessIds: string[] = row.access.map(({ id }) => id);

    expect([organizationName, vcsType, projectId, accessIds]).toEqual(["opendoor", "GITHUB", undefined, ["a-1"]]);
  });

  it("accepts a withheld required to-one", () => {
    const row: WorkspaceRow = {
      id: "ws",
      name: "n",
      organization: null,
      vcs: null,
      job: [],
      project: null,
      access: [],
    };
    expect(row).toBeDefined();
  });
});
