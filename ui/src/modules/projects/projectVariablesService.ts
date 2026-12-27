import { ApiResponse } from "@/modules/api/types";
import quoteRsql from "@/modules/workspaces/utils/quoteRsql";
import { CollectionEntry, VariableEntry } from "./effectiveVariables";
import {
  ProjectQueryError,
  Connection,
  nestedPages,
  organizationPages,
  organizationQuery,
  page,
  requiredParent,
} from "./projectQuery";

export type WorkspaceVariableData = {
  projectId?: string;
  variables: VariableEntry[];
  globals: VariableEntry[];
  collections: CollectionEntry[];
};

type Reference = { id: string; scope: CollectionEntry["scope"] };
type Variables = { plain: Connection<VariableEntry>; hidden: Connection<VariableEntry> };
type Collection = Variables & Pick<CollectionEntry, "id" | "name" | "priority"> & { reference: Connection<Reference> };
type Workspace = Variables & { project: { edges: { node: { id: string } }[] } };

const plainFields = "id key value category sensitive hcl";
const hiddenFields = "id key category sensitive hcl";

// Asking for a sensitive value fails the entire query. Keep the two projections separate on every page.
function split(name: string) {
  return `plain: ${page(name, plainFields, "sensitive==false")}
    hidden: ${page(name, hiddenFields, "sensitive==true")}`;
}

async function variables(
  orgId: string,
  parent: "organization" | "workspace" | "collection",
  id: string,
  name: string,
  first: Variables
) {
  const [plain, hidden] = await Promise.all([
    nestedPages(orgId, parent, id, name, plainFields, "sensitive==false", first.plain),
    nestedPages(orgId, parent, id, name, hiddenFields, "sensitive==true", first.hidden),
  ]);
  return [...plain, ...hidden.map((row) => ({ ...row, value: null }))];
}

async function applicableCollections(orgId: string, workspaceId: string, projectId?: string) {
  const targets = [`workspace.id==${quoteRsql(workspaceId)}`, "scope=='ORGANIZATION'"];
  if (projectId) targets.push(`project.id==${quoteRsql(projectId)}`);
  const filter = targets.map((target) => `reference.${target}`).join(",");
  const references = targets.join(",");
  const fields = `id name priority ${split("item")} ${page("reference", "id scope", references)}`;
  const collections = await organizationPages<Collection>(orgId, "collection", fields, filter);
  const result: CollectionEntry[] = [];
  for (const collection of collections) {
    const { id, name, priority, reference } = collection;
    const links = await nestedPages(orgId, "collection", id, "reference", "id scope", references, reference);
    const scopes = new Set(links.map((link) => link.scope));
    const scope = (["WORKSPACE", "PROJECT", "ORGANIZATION"] as const).find((candidate) => scopes.has(candidate));
    if (!scope) throw new Error("Missing collection scope");
    const items = await variables(orgId, "collection", id, "item", collection);
    result.push({ id, name, priority, scope, items });
  }
  return result;
}

export async function getWorkspaceVariableData(
  organizationId: string,
  workspaceId: string
): Promise<ApiResponse<WorkspaceVariableData>> {
  try {
    // Resolve the actual assignment, which can change after selecting the workspace.
    const org = await organizationQuery<Variables & { workspace: Connection<Workspace> }>(
      organizationId,
      `
      ${split("globalvar")}
      workspace(ids: [${JSON.stringify(workspaceId)}]) { edges { node {
        project { edges { node { id } } }
        ${split("variable")}
      } } }`
    );
    const workspace = requiredParent(org.workspace, "workspace");
    const projectId = workspace.project.edges[0]?.node.id;
    const [local, globals, collections] = await Promise.all([
      variables(organizationId, "workspace", workspaceId, "variable", workspace),
      variables(organizationId, "organization", organizationId, "globalvar", org),
      applicableCollections(organizationId, workspaceId, projectId),
    ]);
    return { isError: false, responseCode: 200, data: { projectId, variables: local, globals, collections } };
  } catch (error) {
    if (error instanceof ProjectQueryError)
      return { isError: true, responseCode: error.responseCode, error: error.detail };
    return { isError: true, responseCode: 0, error };
  }
}
