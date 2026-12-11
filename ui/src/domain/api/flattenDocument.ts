import { API_SCHEMA, type ApiTypeName } from "../generated/apiResources";
import {
  ids,
  nestedSelection,
  relationshipEntries,
  type Fragment,
  type LooseSelection,
  type Row,
  type Selection,
} from "./fieldSelection";

/** One JSON:API resource as the reader needs it: the read already knows a primary resource's type. */
type Resource = {
  type?: string;
  id: string;
  attributes?: Record<string, unknown>;
  relationships?: Record<string, { data?: Linkage }>;
};

/** An included resource, found by its type and id. */
type IncludedResource = Resource & { type: string };

/** One resource identifier; its type is checked when present, but the reader needs only the id. */
type Identifier = { type?: string; id: string };

/** The resource identifiers a relationship's linkage carries. */
type Linkage = Identifier | Identifier[] | null;

/** A JSON:API document: one resource, a list of them, or nothing, plus the resources its linkage points at. */
export type ApiDocument = { data: Resource | Resource[] | null; included?: IncludedResource[] };

/** The relationship's linkage, after checking it has the cardinality and target type the schema gives it. */
const checkedLinkage = (
  data: Linkage | undefined,
  where: string,
  relationship: { type: ApiTypeName; many: boolean }
): Linkage | undefined => {
  if (data !== undefined && data !== null && Array.isArray(data) !== relationship.many) {
    const [expected, got] = relationship.many ? ["a list", "one resource"] : ["one resource", "a list"];
    throw new Error(`Expected ${expected} as ${where} linkage, got ${got}`);
  }
  const links = Array.isArray(data) ? data : [data];
  links.forEach((link) => {
    if (link?.type !== undefined && link.type !== relationship.type) {
      throw new Error(`Expected ${relationship.type} as ${where} linkage, got ${link.type}`);
    }
  });
  return data;
};

const flattenResource = (
  resource: Resource,
  type: ApiTypeName,
  selection: LooseSelection,
  included: Map<string, Resource>
): Record<string, unknown> => {
  const row: Record<string, unknown> = { id: resource.id };
  const relationships: Readonly<Record<string, { type: ApiTypeName; many: boolean }>> = API_SCHEMA[type].relationships;
  selection.forEach((entry) => {
    if (typeof entry === "string") {
      // Only read-restricted attributes can be missing: Elide serialises readable ones even when null.
      const value = resource.attributes?.[entry];
      if (value !== undefined) {
        row[entry] = value;
      }
      return;
    }
    relationshipEntries(entry).forEach(([name, value]) => {
      const many = relationships[name].many;
      const data = checkedLinkage(resource.relationships?.[name]?.data, `${type}.${name}`, relationships[name]);
      if (value === ids) {
        if (Array.isArray(data)) {
          row[name] = data.map((link) => ({ id: link.id }));
        } else if (data) {
          row[name] = { id: data.id };
        } else {
          row[name] = many ? [] : null;
        }
        return;
      }
      const nested = nestedSelection(value);
      const target = relationships[name].type;
      if (Array.isArray(data)) {
        row[name] = data.flatMap((link) => {
          const related = included.get(`${target}:${link.id}`);
          return related ? [flattenResource(related, target, nested, included)] : [];
        });
      } else if (data) {
        const related = included.get(`${target}:${data.id}`);
        row[name] = related ? flattenResource(related, target, nested, included) : null;
      } else {
        // Elide omits what the caller cannot read, so missing linkage is normal, not an error.
        row[name] = many ? [] : null;
      }
    });
  });
  return row;
};

/** The primary resources, after checking that each one naming a type names the type the read asked for. */
const checkedPrimary = (resources: Resource[], type: ApiTypeName): Resource[] => {
  resources.forEach((resource) => {
    if (resource.type !== undefined && resource.type !== type) {
      throw new Error(`Expected ${type} as primary data, got ${resource.type}`);
    }
  });
  return resources;
};

// JSON:API sends each resource once, so a related resource that is also primary may appear only in `data`.
const indexResources = (
  primary: Resource[],
  type: ApiTypeName,
  included: IncludedResource[] = []
): Map<string, Resource> =>
  new Map([
    ...primary.map((resource): [string, Resource] => [`${type}:${resource.id}`, resource]),
    ...included.map((resource): [string, Resource] => [`${resource.type}:${resource.id}`, resource]),
  ]);

// The row type is computed from the schema at compile time; flattenResource builds the same shape at runtime.
const toRow = <N extends ApiTypeName, const S extends Selection<N>>(
  resource: Resource,
  type: N,
  selection: S,
  included: Map<string, Resource>
): Row<Fragment<N, S>> => flattenResource(resource, type, selection, included) as Row<Fragment<N, S>>;

/**
 * Flattens a list document into rows shaped by the selection: attributes lifted, JSON:API `type` dropped,
 * relationships joined from `included` and `data` along the selection. Anything but a list is a broken response for a
 * list read, as is a primary resource of another type.
 */
export const flattenList = <N extends ApiTypeName, const S extends Selection<N>>(
  type: N,
  selection: S,
  document: ApiDocument
): Row<Fragment<N, S>>[] => {
  const { data } = document;
  if (!Array.isArray(data)) {
    throw new Error(`Expected a list of ${type}, got ${data === null ? "null" : "one resource"}`);
  }
  const primary = checkedPrimary(data, type);
  const resources = indexResources(primary, type, document.included);
  return primary.map((resource) => toRow(resource, type, selection, resources));
};

/** Flattens a single-resource document as {@link flattenList} does a list; `data: null` yields null. */
export const flattenItem = <N extends ApiTypeName, const S extends Selection<N>>(
  type: N,
  selection: S,
  document: ApiDocument
): Row<Fragment<N, S>> | null => {
  const { data } = document;
  if (Array.isArray(data)) {
    throw new Error(`Expected one ${type}, got a list`);
  }
  if (data === null) {
    return null;
  }
  const primary = checkedPrimary([data], type);
  return toRow(data, type, selection, indexResources(primary, type, document.included));
};
