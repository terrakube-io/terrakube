# Typed JSON:API reads

Builds Elide JSON:API GETs from the generated resource types, so a wrong field or relationship is a compile error
rather than a blank page, and the response comes back as plain typed rows.

## Using it

Pages import `fields` from `@/domain/generated/apiPaths`, plus `ids`, `Row`, `buildQuery` and `toQueryString`
(`fieldSelection`), `parseApiDocument` (`parseDocument`) and `flattenList` / `flattenItem` (`flattenDocument`).

```ts
const WORKSPACE = fields.workspace("name", "locked", { vcs: ["vcsType"], organization: ids });

// include=vcs&fields[vcs]=vcsType&fields[workspace]=locked,name,organization,vcs
const query = toQueryString(buildQuery("workspace", WORKSPACE.selection));
const { data } = await axiosInstance.get<unknown>(`workspace?${query}`);

// workspace rows: { id, name, locked, vcs: { id, vcsType } | null, organization: { id } | null }[]
const rows = flattenList("workspace", WORKSPACE.selection, parseApiDocument(data));
```

- `fields.<type>(...)` accepts any attribute, including optional and computed fields. Filter paths accept only
  IDs and unrestricted persisted scalar attributes.
- For relationships, pass a nested selection or a fragment from `fields`. Selecting a relationship includes it;
  `ids` asks for its linkage only, and `undefined`
  (`{ vcs: show ? ["name"] : undefined }`) leaves it out, which makes it optional on the row. A type whose selection
  ends up empty is sent as an empty `fields[type]=`, and Elide answers with ids only: `{ vcs: [] }` reads whether
  each row has a VCS, and leaving out every entry of the primary type yields `{ id }` rows.
- `Row<typeof WORKSPACE>` names a fragment's row type for props and helpers.

## How a read flows

1. `fields.…` binds a selection to its type (`apiPaths.ts`, built on `fragmentBuilder` in `fieldSelection.ts`).
2. `buildQuery` turns the selection into `include` and one `fields[type]` per type, and `toQueryString` writes them
   (`fieldSelection.ts`).
3. The caller sends the GET; `parseApiDocument` (`parseDocument.ts`) rejects a body that isn't a JSON:API document.
4. `flattenList` / `flattenItem` (`flattenDocument.ts`) join `included` along the selection and lift attributes, so
   the runtime row matches the compile-time `Row` type.

## Resource schema

Run `yarn api-types:generate` from `ui/` after changing the API export. It reads `resource-model.json` once and
writes both generated modules. `yarn api-types:paths` regenerates only the paths, from the same JSON.

- `API_SCHEMA` holds roots and relationships. Following an include does not need the field builders.
- `API_FIELDS` declares each field once. `bind` supplies the identifier and persisted scalars to a callback that
  receives the wire name, domain and flags. Computed fields, collections, unknown values and optional fields
  live in `selectOnly`. Optional fields can be read-restricted and may not be used in filters.
- `ApiAttributes` derives the response types from both sets, excluding the top-level identifier. Optional means
  the key may be absent; nullable means its value may be null. A numeric identifier still travels as a string.

## Files

| File                 | Callers use                                                          | The rest exists for                                                   |
| -------------------- | -------------------------------------------------------------------- | --------------------------------------------------------------------- |
| `fieldSelection.ts`  | `ids`, `Row`, `Fragment`, `Selection`, `buildQuery`, `toQueryString` | walking selections; `fragmentBuilder`, `Fields` are for `apiPaths.ts` |
| `flattenDocument.ts` | `ApiDocument`, `flattenList`, `flattenItem`                          | turning responses into rows                                           |
| `parseDocument.ts`   | `parseApiDocument`                                                   | checking response bodies                                              |
| `schemaTypes.ts`     | (types only)                                                         | reading names, targets and cardinality off `API_SCHEMA`               |

## Rules it encodes

- **Included to-ones are `T | null`**, even over a NOT NULL column: Elide leaves out a related resource the reader
  can't read.
- **One field list per type per request.** Two places in a selection that ask one type for different fields make
  `buildQuery` throw, since JSON:API has a single `fields[type]`; so does naming one relationship twice with different
  selections. Field lists are sets: repeats and order don't matter, and the URL sorts them, so the same fields in
  another order send the same URL.

## Known gaps

- **Fragments refuse string interpolation**: a fragment in a template literal would send `[object Object]`.
