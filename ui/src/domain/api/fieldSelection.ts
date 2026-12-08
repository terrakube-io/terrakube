import { API_SCHEMA, type ApiAttributes, type ApiTypeName } from "../generated/apiResources";
import { isArrayOf, isRecord } from "@/modules/utils/typeGuards";
import type { AttributeName, IsMany, RelationshipName, TargetOf } from "./schemaTypes";

/** Selects a relationship's linkage (`{ id }`) without including the related resource. */
export const ids: unique symbol = Symbol("ids");

/** What a selection may ask of one relationship. */
type RelationshipSelection<N extends ApiTypeName, R extends RelationshipName<N>> =
  Selection<TargetOf<N, R>> | Fragment<TargetOf<N, R>> | typeof ids;

/** The relationships a selection asks for, keyed by name. */
type RelationshipSelections<N extends ApiTypeName> = {
  readonly [R in RelationshipName<N>]?: RelationshipSelection<N, R>;
};

/** The attributes and relationships of a type a read asks for, relationships nesting their own selections. */
export type Selection<N extends ApiTypeName> = readonly (AttributeName<N> | RelationshipSelections<N>)[];

/** The arguments a read's selection is written as: at least one field, since an empty fieldset asks for nothing. */
export type SelectionArguments<N extends ApiTypeName> = readonly [Selection<N>[number], ...Selection<N>[number][]];

/** Marks a fragment, so a fragment passed to `select` is told apart from a selection's entries. */
const FRAGMENT: unique symbol = Symbol("fragment");

/** A selection bound to its type; only {@link fields} makes one and only {@link toQueryString} puts it in a URL. */
export type Fragment<N extends ApiTypeName, S extends Selection<N> = Selection<N>> = {
  readonly type: N;
  readonly selection: S;
  readonly [FRAGMENT]: true;
};

/** Makes fragments of one type from a selection. */
type FragmentBuilder<N extends ApiTypeName> = <const S extends SelectionArguments<N>>(
  ...selection: S
) => Fragment<N, S>;

/** The relationship entries of a selection. */
type RelationshipEntry<S extends readonly unknown[]> = Exclude<S[number], string>;

/** The relationships a selection names, across all of its entries. */
type SelectedRelationshipName<N extends ApiTypeName, S extends readonly unknown[]> = Extract<
  RelationshipEntry<S> extends infer E ? (E extends unknown ? keyof E : never) : never,
  RelationshipName<N>
>;

/** What a selection asks of relationship `R`. */
type SelectionOf<S extends readonly unknown[], R extends string> =
  RelationshipEntry<S> extends infer E ? (E extends { readonly [K in R]: infer V } ? V : never) : never;

/** One related resource as a selection yields it: bare linkage for `ids`, otherwise a nested row. */
type RelatedRow<N extends ApiTypeName, V> = V extends typeof ids
  ? { id: string }
  : V extends { readonly selection: infer S extends readonly unknown[] }
    ? RowOf<N, S>
    : V extends readonly unknown[]
      ? RowOf<N, V>
      : never;

/** By cardinality; to-ones stay nullable even when required: Elide withholds targets the reader can't read. */
type Related<N extends ApiTypeName, R extends RelationshipName<N>, T> = IsMany<N, R> extends true ? T[] : T | null;

/** Flattens an intersection so editors show one object. */
type Flat<T> = { [K in keyof T]: T[K] };

/** The selected relationships of `S`, either always asked for or (`Optional`) possibly `undefined`. */
type SelectedRelationships<N extends ApiTypeName, S extends readonly unknown[], Optional extends boolean> = {
  [
    R in SelectedRelationshipName<N, S> as (undefined extends SelectionOf<S, R> ? true : false) extends Optional
      ? R
      : never
  ]: Related<N, R, RelatedRow<TargetOf<N, R>, SelectionOf<S, R>>>;
};

/** The row a selection of type `N` yields; a relationship selected as `undefined` is left out. */
type RowOf<N extends ApiTypeName, S extends readonly unknown[]> = Flat<
  { id: string } & Pick<ApiAttributes[N], Extract<S[number], keyof ApiAttributes[N]>> &
    SelectedRelationships<N, S, false> &
    Partial<SelectedRelationships<N, S, true>>
>;

/** The flat object one resource of a fragment's read resolves to. JSON:API's `type` never appears. */
export type Row<F> = F extends Fragment<infer N, infer S> ? RowOf<N, S> : never;

/** The fragment builders for every type the API serves, e.g. `fields.workspace("name", { vcs: ["vcsType"] })`; the type of the generated `fields`. */
export type Fields = { readonly [N in ApiTypeName]: FragmentBuilder<N> };

// A fragment dropped straight into a template literal would otherwise send "[object Object]".
const refuseInterpolation = () => {
  throw new Error("A fragment becomes part of a URL only through toQueryString");
};

/** A selection as the runtime walks it; the public types have already checked it against the schema. */
export type LooseSelection = readonly (string | object)[];

/** A fragment as the runtime walks it. */
type LooseFragment = { readonly type: string; readonly selection: LooseSelection };

/** Binds a selection to its type. */
export const fragment = <N extends ApiTypeName, const S extends Selection<N>>(type: N, selection: S): Fragment<N, S> =>
  Object.defineProperties(
    { type, selection, [FRAGMENT]: true as const },
    { toString: { value: refuseInterpolation }, [Symbol.toPrimitive]: { value: refuseInterpolation } }
  );

/** Whether a value is a fragment rather than one entry of a selection. */
export const isFragment = (value: unknown): boolean => isRecord(value) && FRAGMENT in value;

/** The fragment builder of one type. Called by the generated `apiPaths.ts`. */
export const fragmentBuilder =
  <N extends ApiTypeName>(type: N): FragmentBuilder<N> =>
  <const S extends SelectionArguments<N>>(...selection: S) =>
    fragment(type, selection);

/** The include paths and per-type field lists a selection asks for, and every relationship path it reaches, by target type. */
export type QueryParts = { include: string[]; fields: Map<string, string[]>; related: Map<string, string[]> };

/** What a selection asks of one relationship, as the runtime walks it. */
type LooseRelationshipValue = LooseSelection | LooseFragment | typeof ids;

const isLooseSelection = (value: unknown): value is LooseSelection =>
  isArrayOf(value, (entry): entry is string | object => typeof entry === "string" || isRecord(entry));

const isLooseFragment = (value: unknown): value is LooseFragment =>
  isRecord(value) && typeof value.type === "string" && isLooseSelection(value.selection);

/**
 * The relationships one selection entry names, with what each asks for; `undefined` leaves one out, so a selection
 * can ask for it conditionally. The public types only let valid entries through, so anything else is a bug and throws.
 */
export const relationshipEntries = (entry: object): [string, LooseRelationshipValue][] =>
  Object.entries(entry).flatMap(([name, value]: [string, unknown]): [string, LooseRelationshipValue][] => {
    if (value === undefined) {
      return [];
    }
    if (value === ids || isLooseFragment(value) || isLooseSelection(value)) {
      return [[name, value]];
    }
    throw new Error(`Invalid selection for relationship ${name}`);
  });

/** Unwraps a fragment a caller handed in where the schema expects a bare selection. */
export const nestedSelection = (value: LooseSelection | LooseFragment): LooseSelection =>
  isLooseFragment(value) ? value.selection : value;

// Elide reads `fields[type]` as a set and `;` as and; one canonical form makes equal sets compare, and key the cache, alike.
const canonical = (list: readonly string[]): string[] => [...new Set(list)].sort();

const sameFields = (a: readonly string[], b: readonly string[]): boolean => a.join(",") === b.join(",");

// Sorted and deduplicated so that selections the flattener reads alike compare equal.
const canonicalValue = (value: LooseRelationshipValue): string => {
  if (value === ids) {
    return "#ids";
  }
  const entries = nestedSelection(value).flatMap((entry) =>
    typeof entry === "string"
      ? [entry]
      : relationshipEntries(entry).map(([name, nested]) => `${name}:${canonicalValue(nested)}`)
  );
  return `[${canonical(entries).join(",")}]`;
};

// The flattener reads one entry per relationship, so two that would yield different rows can't share a URL.
const uniqueRelationships = (
  type: string,
  related: [string, LooseRelationshipValue][]
): [string, LooseRelationshipValue][] => {
  const seen = new Map<string, string>();
  return related.filter(([name, value]) => {
    const form = canonicalValue(value);
    const previous = seen.get(name);
    if (previous === undefined) {
      seen.set(name, form);
      return true;
    }
    if (previous !== form) {
      throw new Error(`Conflicting selections for ${type}.${name}: ${previous} vs ${form}`);
    }
    return false;
  });
};

/**
 * Turns a selection into include paths and one field list per type (its attributes and the relationships it names,
 * deduplicated and sorted). Throws when two paths ask one type for different fields, since a request carries one
 * `fields[type]` per type, and when one level names a relationship twice with selections that would flatten differently.
 */
export const buildQuery = <N extends ApiTypeName>(type: N, selection: Selection<N>): QueryParts => {
  const query: QueryParts = { include: [], fields: new Map(), related: new Map() };
  const visit = (current: ApiTypeName, currentSelection: LooseSelection, path: string) => {
    const attributes = currentSelection.filter((entry): entry is string => typeof entry === "string");
    const related = uniqueRelationships(
      current,
      currentSelection.flatMap((entry) => (typeof entry === "string" ? [] : relationshipEntries(entry)))
    );
    const list = canonical([...attributes, ...related.map(([name]) => name)]);
    const existing = query.fields.get(current);
    if (existing === undefined) {
      query.fields.set(current, list);
    } else if (!sameFields(existing, list)) {
      throw new Error(`Conflicting selections for ${current}: ${existing.join(",")} vs ${list.join(",")}`);
    }
    related.forEach(([name, value]) => {
      const relationships: Readonly<Record<string, { type: ApiTypeName }>> = API_SCHEMA[current].relationships;
      const target = relationships[name].type;
      const nestedPath = path ? `${path}.${name}` : name;
      query.related.set(target, [...(query.related.get(target) ?? []), nestedPath]);
      if (value === ids) {
        return;
      }
      query.include.push(nestedPath);
      visit(target, nestedSelection(value), nestedPath);
    });
  };
  visit(type, selection, "");
  return query;
};

// Without the u flag the pattern walks UTF-16 code units, so it sees each half of a pair.
const LONE_SURROGATE = /[\uD800-\uDBFF](?![\uDC00-\uDFFF])|(?<![\uD800-\uDBFF])[\uDC00-\uDFFF]/g;

/** `encodeURIComponent` that never throws: lone surrogates, which it rejects, become U+FFFD first. */
export const encodeText = (text: string): string => encodeURIComponent(text.replace(LONE_SURROGATE, "\uFFFD"));

// RSQL binds `;` tighter than `,`, so an or-expression joined bare would keep only its last term in the and.
const filterExpression = (filters: readonly string[]): string => {
  const unique = canonical(filters);
  if (unique.length === 1) {
    return unique[0];
  }
  return unique.map((filter) => `(${filter})`).join(";");
};

/**
 * The query string for {@link buildQuery}'s result: `include`, each type's `fields`, then `filter`, the RSQL
 * expressions on the primary type, each parenthesised and joined by `;` (and), encoded. Everything is sorted, so the
 * same fields or filters in any order send the same URL and share one cache entry.
 */
export const toQueryString = (q: ReturnType<typeof buildQuery>, filters: readonly string[] = []): string => {
  const [primary] = q.fields.keys();
  const types = [...q.fields].sort(([a], [b]) => (a < b ? -1 : Number(a > b)));
  return [
    ...(q.include.length > 0 ? [`include=${canonical(q.include).join(",")}`] : []),
    ...types.map(([type, list]) => `fields[${type}]=${list.join(",")}`),
    ...(filters.length > 0 ? [`filter[${primary}]=${encodeText(filterExpression(filters))}`] : []),
  ].join("&");
};
