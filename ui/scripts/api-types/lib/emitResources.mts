// The pure emitter: a refined ResourceModel and the header lines in, generated module source out. No I/O, so tests can
// assert on the prettier-free source directly.
import type { TypeDescriptorJson } from "./modelJson.mts";
import type { ResourceModel, AttributeModel } from "./resourceModel.mts";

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

  if (
    [
      "API_SCHEMA",
      "API_FIELDS",
      "ApiTypeName",
      "ApiAttributes",
      "FieldBuilder",
      "ResourceAttributes",
      "literal",
      "f",
    ].includes(name)
  ) {
    throw new Error(`enum name conflicts with generated export: ${name}`);
  }

  const members = values.map((value) => `  ${propertyKey(value)}: ${JSON.stringify(value)},`);
  return [
    `/** The values the API serialises for the \`${name}\` Java enum. */`,
    `export const ${name} = literal({`,
    ...members,
    "});",
    "",
    `export type ${name} = (typeof ${name})[keyof typeof ${name}];`,
  ].join("\n");
};

type Enums = Map<string, readonly string[]>;

const domain = (type: TypeDescriptorJson, enums: Enums, path: string): string => {
  switch (type.kind) {
    case "string":
    case "number":
      return JSON.stringify(type.format ?? type.kind);
    case "boolean":
    case "unknown":
      return JSON.stringify(type.kind);
    case "datetime":
      return `{ datetime: ${JSON.stringify(type.format)} }`;
    case "array":
      return `{ array: ${domain(type.items, enums, path)} }`;
    case "map":
      return `{ map: ${domain(type.values, enums, path)} }`;
    case "enum": {
      if (!type.name) {
        return `{ enum: ${JSON.stringify(type.values)} }`;
      }
      const seen = enums.get(type.name);
      if (seen && !sameValues(seen, type.values)) {
        throw new Error(
          `enum ${type.name} has different values on ${path}: ${JSON.stringify(type.values)} vs ${JSON.stringify(seen)}`
        );
      }
      enums.set(type.name, type.values);
      return `{ enum: ${type.name} }`;
    }
  }
};

const fieldSpec = (attribute: AttributeModel, enums: Enums, path: string): string => {
  const spec = [domain(attribute.type, enums, path)];
  if (attribute.nullable) {
    spec.push('"nullable"');
  }
  if (attribute.optional) {
    spec.push('"optional"');
  }
  if (attribute.computed) {
    spec.push('"computed"');
  }
  return spec.join(", ");
};

/** Each field occurs once: persisted scalars can bind to a path; other fields only describe the response. */
export const emitResources = (model: ResourceModel, header: readonly string[], api = "../api"): string => {
  const enums: Enums = new Map();
  const schemaEntries: string[] = [];
  const attributeEntries: string[] = [];
  const fieldEntries = [...model.types]
    .sort((a, b) => byCodeUnit(a.name, b.name))
    .map((resource) => {
      const fields = [`      id: f("id", ${JSON.stringify(resource.idType)}),`];
      const selectOnly: string[] = [];
      for (const attribute of resource.attributes) {
        const { name, type } = attribute;
        const key = propertyKey(name);
        const spec = fieldSpec(attribute, enums, `${resource.name}.${name}`);
        // Optional fields may be read-restricted; Elide rejects filters on protected attributes.
        if (
          attribute.optional ||
          attribute.computed ||
          type.kind === "array" ||
          type.kind === "map" ||
          type.kind === "unknown"
        ) {
          selectOnly.push(`      ${key}: [${spec}],`);
        } else {
          fields.push(`      ${key}: f(${JSON.stringify(name)}, ${spec}),`);
        }
      }
      const relationships = resource.relationships.map(
        ({ name, target, many, required }) =>
          `      ${propertyKey(name)}: { type: ${JSON.stringify(target ?? "string")}, many: ${many}, required: ${required} },`
      );
      const name = JSON.stringify(resource.name);
      attributeEntries.push(`  ${name}: ResourceAttributes<(typeof API_FIELDS)[${name}]>;`);
      schemaEntries.push(
        [
          `  ${name}: {`,
          `    root: ${resource.root},`,
          "    relationships: {",
          ...relationships,
          "    },",
          "  },",
        ].join("\n")
      );
      return [
        `  ${name}: {`,
        "    bind: <T,>(f: FieldBuilder<T>) => ({",
        ...fields,
        "    }),",
        "    selectOnly: {",
        ...selectOnly,
        "    },",
        "  },",
      ].join("\n");
    });
  const enumDecls = [...enums.entries()]
    .sort(([a], [b]) => byCodeUnit(a, b))
    .map(([name, values]) => enumConst(name, values))
    .join("\n\n");
  return [
    ...header,
    "",
    `import type { FieldBuilder, ResourceAttributes } from "${api}/resourceSchema";`,
    "const literal = <const T,>(value: T): T => value;",
    "",
    enumDecls,
    "",
    "/** Resource roots and relationships, usable without loading the field builders. */",
    "export const API_SCHEMA = literal({",
    ...schemaEntries,
    "});",
    "",
    "/** A JSON:API resource type name the API serves. */",
    "export type ApiTypeName = keyof typeof API_SCHEMA;",
    "",
    "/** Unrestricted persisted scalars and the additional attributes a response can contain. */",
    "export const API_FIELDS = literal({",
    ...fieldEntries,
    "});",
    "",
    // Concrete entries keep TypeScript from expanding recursive wire types over every resource on a generic read.
    "/** The wire attributes of each resource, including optional and nullable fields. */",
    "export interface ApiAttributes {",
    ...attributeEntries,
    "}",
    "",
  ].join("\n");
};
