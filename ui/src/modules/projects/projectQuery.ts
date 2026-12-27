import { apiPost } from "@/modules/api/apiWrapper";
import quoteRsql from "@/modules/workspaces/utils/quoteRsql";

export type Connection<T> = { edges: { node: T }[] };
type Id = { id: string };

// Elide rejects first/after and totalRecords for resources with in-memory read checks.
// Use its implicit page size and seek past the last ID, preserving any OR filter.
// Keep these aligned with the effective Elide settings checked by ProjectPaginationTests.
const PAGE_SIZE = 500;
export const PROJECT_TAG_PAGE_SIZE = 10000;
export function page(field: string, fields: string, filter?: string, after?: string) {
  const cursor = after && `id=gt=${quoteRsql(after)}`;
  const where = filter && cursor ? `(${filter});${cursor}` : filter || cursor;
  const predicate = where ? `filter: ${JSON.stringify(where)}, ` : "";
  return `${field}(${predicate}sort: "id") { edges { node { ${fields} } } }`;
}

export class ProjectQueryError extends Error {
  constructor(
    readonly responseCode: number,
    readonly detail: unknown
  ) {
    super("Project query failed");
  }
}

export function requiredParent<T>(connection: Connection<T> | undefined, resource: string): T {
  const node = connection?.edges?.[0]?.node;
  if (!node) throw new ProjectQueryError(404, new Error(`The ${resource} is missing or no longer accessible.`));
  return node;
}

export async function organizationQuery<T>(orgId: string, fields: string): Promise<T> {
  const query = `query ($orgId: String!) {
    organization(ids: [$orgId]) { edges { node { ${fields} } } }
  }`;
  const result = await apiPost<unknown, { organization: Connection<T> }>(
    "/graphql/api/v1",
    { query, variables: { orgId } },
    { dataWrapped: true, contentType: "application/json" }
  );
  const org = result.data?.organization?.edges?.[0]?.node;
  if (result.isError) throw new ProjectQueryError(result.responseCode, result.error);
  if (!org) throw new Error("Could not load project data");
  return org;
}

export async function readPages<T extends Id>(
  load: (after?: string) => Promise<Connection<T>>,
  first?: Connection<T>,
  pageSize = PAGE_SIZE
): Promise<T[]> {
  const rows = new Map<string, T>();
  let result = first ?? (await load());
  for (;;) {
    if (!result?.edges) throw new Error("Missing project query results");
    for (const { node } of result.edges) {
      if (!node.id || rows.has(node.id)) throw new Error("Invalid or repeated project result");
      rows.set(node.id, node);
    }
    if (result.edges.length < pageSize) return [...rows.values()];
    result = await load(result.edges[result.edges.length - 1].node.id);
  }
}

export function organizationPages<T extends Id>(orgId: string, field: string, fields: string, filter?: string) {
  return readPages<T>(async (after) => {
    const org = await organizationQuery<Record<string, Connection<T>>>(orgId, page(field, fields, filter, after));
    return org[field];
  });
}

// Only load another page for the particular parent and relationship that filled its page.
export function nestedPages<T extends Id>(
  orgId: string,
  parent: "organization" | "workspace" | "collection" | "policySet",
  parentId: string,
  field: string,
  fields: string,
  filter: string | undefined,
  first: Connection<T>
) {
  if (!first) throw new Error("Missing nested results");
  return readPages<T>(async (after) => {
    const child = page(field, fields, filter, after);
    if (parent === "organization") return (await organizationQuery<Record<string, Connection<T>>>(orgId, child))[field];
    const selection = `${parent}(ids: [${JSON.stringify(parentId)}]) { edges { node { ${child} } } }`;
    type Parent = Record<string, Connection<T>>;
    const org = await organizationQuery<Record<string, Connection<Parent>>>(orgId, selection);
    return requiredParent(org[parent], parent)[field];
  }, first);
}
