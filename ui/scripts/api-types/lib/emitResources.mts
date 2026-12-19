// The pure emitter: a refined ResourceModel and the header lines in, generated module source out. No I/O, so tests can
// assert on the prettier-free source directly.
import type { ResourceModel } from "./resourceModel.mts";

const isIdentifier = (name: string): boolean => /^[A-Za-z_$][A-Za-z0-9_$]*$/.test(name);

const propertyKey = (name: string): string => (isIdentifier(name) ? name : JSON.stringify(name));

/** Code-unit order, as Java's String.compareTo sorts the export, so output never depends on the host's locale. */
export const byCodeUnit = (a: string, b: string): number => {
  if (a < b) {
    return -1;
  }
  if (a > b) {
    return 1;
  }
  return 0;
};

const sameValues = (a: readonly string[], b: readonly string[]): boolean =>
  a.length === b.length && a.every((value, index) => value === b[index]);

const enumConst = (name: string, values: readonly string[]): string => {
  if (!isIdentifier(name)) {
    throw new Error(`enum name is not a TypeScript identifier: ${JSON.stringify(name)}`);
  }

  if (name === "API_FIELD_METADATA") {
    throw new Error(`enum name conflicts with generated export: ${name}`);
  }

  const members = values.map((value) => `  ${propertyKey(value)}: ${JSON.stringify(value)},`);
  return [
    `/** The values the API serialises for the \`${name}\` Java enum. */`,
    `export const ${name} = {`,
    ...members,
    "} as const;",
    "",
    `export type ${name} = (typeof ${name})[keyof typeof ${name}];`,
  ].join("\n");
};

/** Renders the generated module below the caller's header: enums, attributes, schema and field metadata. */
export const emitResources = (model: ResourceModel, header: readonly string[]): string => {
  const byName = [...model.types].sort((a, b) => byCodeUnit(a.name, b.name));
  const enums = new Map<string, readonly string[]>();
  const attributeEntries: string[] = [];
  const schemaEntries: string[] = [];
  const metadataEntries: string[] = [];
  for (const resource of byName) {
    const attributeLines = resource.attributes.map(
      (attribute) =>
        `    ${propertyKey(attribute.name)}${attribute.optional ? "?" : ""}: ${attribute.enumName ?? attribute.tsType}${attribute.nullable ? " | null" : ""};`
    );
    attributeEntries.push([`  ${JSON.stringify(resource.name)}: {`, ...attributeLines, "  };"].join("\n"));

    const formats = Object.fromEntries(resource.attributes.map(({ name, format }) => [name, format]));
    const computed = resource.attributes.filter((attribute) => attribute.computed).map(({ name }) => name);
    metadataEntries.push(
      `  ${propertyKey(resource.name)}: ${JSON.stringify({ idType: resource.idType, formats, computed })},`
    );

    const relationshipLines = resource.relationships.map(
      (relationship) =>
        `      ${propertyKey(relationship.name)}: { type: ${JSON.stringify(relationship.target ?? "string")}, many: ${relationship.many}, required: ${relationship.required} },`
    );
    schemaEntries.push(
      [
        `  ${JSON.stringify(resource.name)}: {`,
        `    root: ${resource.root},`,
        `    attributes: [${resource.attributes.map((attribute) => JSON.stringify(attribute.name)).join(", ")}],`,
        "    relationships: {",
        ...relationshipLines,
        "    },",
        "  },",
      ].join("\n")
    );

    for (const attribute of resource.attributes) {
      if (!attribute.enumName) {
        continue;
      }
      const values = attribute.enumValues ?? [];
      const seen = enums.get(attribute.enumName);
      if (seen === undefined) {
        enums.set(attribute.enumName, values);
      } else if (!sameValues(seen, values)) {
        throw new Error(
          `enum ${attribute.enumName} has different values on ${resource.name}.${attribute.name}: ${JSON.stringify(values)} vs ${JSON.stringify(seen)}`
        );
      }
    }
  }

  const enumDecls = [...enums.entries()]
    .sort(([a], [b]) => byCodeUnit(a, b))
    .map(([name, values]) => enumConst(name, values))
    .join("\n\n");

  return [
    ...header,
    "",
    ...(enumDecls ? [enumDecls, ""] : []),
    "/** Attribute values by JSON:API type name, for reading a resource's attributes with their real types. */",
    "export interface ApiAttributes {",
    ...attributeEntries,
    "}",
    "",
    "/** The runtime facts the query layer reads: root level, attribute names, and per-relationship target, cardinality and requiredness. */",
    "export const API_SCHEMA = {",
    ...schemaEntries,
    "} as const;",
    "",
    "/** A JSON:API resource type name the API serves. */",
    "export type ApiTypeName = keyof typeof API_SCHEMA;",
    "",
    "/** Java identifier types, UUID and number formats by attribute, and computed attribute names. */",
    "export const API_FIELD_METADATA = {",
    ...metadataEntries,
    "} as const;",
    "",
  ].join("\n");
};
