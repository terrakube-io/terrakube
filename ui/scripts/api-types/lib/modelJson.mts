// The exported model's JSON shape, mirroring the Java records in api/src/test/java/io/terrakube/api/schema/.
// Nulls and false computed flags are omitted from the export.
import type { AttributeModel, NumberFormat, RelationshipModel, ResourceModel, TypeModel } from "./resourceModel.mts";

/** One wire date format, in language-neutral terms a parser can pick a decoder from. */
export type DateFormatJson = {
  standard: string;
  precision: string;
  offset: string;
  example: string;
  description: string;
};

type IdentifierTypeJson = { kind: "string"; format?: "uuid" } | { kind: "number"; format?: NumberFormat };

/** One attribute's value type; `kind` first so a consumer can switch before reading anything else. */
export type TypeDescriptorJson =
  | IdentifierTypeJson
  | { kind: "boolean" }
  | { kind: "unknown" }
  | { kind: "enum"; name?: string; values: string[] } // name absent → an inline union of the values
  | { kind: "array"; items: TypeDescriptorJson }
  | { kind: "map"; values: TypeDescriptorJson }
  | { kind: "datetime"; format: string };

/** The whole exported model: date formats by id, the resource types, and anything the exporter could not resolve. */
export type ModelJson = {
  formats: Record<string, DateFormatJson>;
  types: {
    name: string;
    root: boolean;
    idType: IdentifierTypeJson;
    attributes: { name: string; type: TypeDescriptorJson; nullable: boolean; optional: boolean; computed?: boolean }[];
    relationships: { name: string; target?: string; many: boolean; required: boolean }[];
  }[];
  problems?: string[];
};

/** The TypeScript type one descriptor's values carry; "unknown" when the export could not type them. */
export const tsTypeOf = (descriptor: TypeDescriptorJson, path = "type"): string => {
  switch (descriptor.kind) {
    case "string":
    case "number":
      readScalarFormat(path, descriptor);
      return descriptor.kind;
    case "datetime":
      return "string";
    case "boolean":
    case "unknown":
      return descriptor.kind;
    case "enum":
      return descriptor.values.length === 0
        ? "never"
        : descriptor.values.map((value) => JSON.stringify(value)).join(" | ");
    case "array": {
      const items = tsTypeOf(descriptor.items, `${path}.items`);
      return descriptor.items.kind === "enum" && descriptor.items.values.length > 1 ? `(${items})[]` : `${items}[]`;
    }
    case "map":
      return `Record<string, ${tsTypeOf(descriptor.values, `${path}.values`)}>`;
    default: {
      // the JSON is parsed unchecked, so a kind newer than this reader still reaches here at runtime
      const unhandled: never = descriptor;
      const { kind }: { kind: unknown } = unhandled;
      throw new Error(`unsupported type descriptor kind: ${String(kind)}`);
    }
  }
};

// Every name becomes a key in a generated object literal, where `__proto__` sets the prototype instead of adding the entry.
const checkName = (name: string, label: string): void => {
  if (name === "__proto__") {
    throw new Error(`${label} cannot be a generated object key`);
  }
};

const checkNames = (json: ModelJson): void => {
  json.types.forEach((type) => {
    checkName(type.name, `Type ${JSON.stringify(type.name)}`);
    type.attributes.forEach(({ name }) => checkName(name, `Attribute ${type.name}.${name}`));
    type.relationships.forEach(({ name }) => checkName(name, `Relationship ${type.name}.${name}`));
  });
};

const readScalarFormat = (path: string, descriptor: IdentifierTypeJson): AttributeModel["format"] => {
  const { kind, format } = descriptor ?? {};
  if (kind === "string" && (format === undefined || format === "uuid")) {
    return format;
  }

  if (kind === "number" && (format === undefined || format === "int32" || format === "int64" || format === "decimal")) {
    return format;
  }

  throw new Error(`Unsupported ${path}: ${JSON.stringify(descriptor)}`);
};

/**
 * Reads the exported JSON into the emitter's model, preserving the export's order and flags untouched. Throws on an
 * unsupported identifier, scalar format, computed flag or `__proto__` type, attribute or relationship name.
 */
export const readModel = (json: ModelJson): ResourceModel => {
  checkNames(json);
  return {
    types: json.types.map((resource): TypeModel => ({
      ...resource,
      idType: readScalarFormat(`${resource.name}.idType`, resource.idType) ?? resource.idType.kind,
      attributes: resource.attributes.map(({ name, type, nullable, optional, computed }): AttributeModel => {
        const path = `${resource.name}.${name}`;
        if (computed !== undefined && typeof computed !== "boolean") {
          throw new Error(`Unsupported ${path}.computed: ${JSON.stringify(computed)}`);
        }

        return {
          name,
          format: type.kind === "string" || type.kind === "number" ? type.format : undefined,
          computed,
          tsType: tsTypeOf(type, `${path}.type`),
          nullable,
          optional,
          ...(type.kind === "enum" && type.name ? { enumName: type.name, enumValues: type.values } : {}),
        };
      }),
      relationships: resource.relationships.map(({ name, target, many, required }): RelationshipModel => ({
        name,
        target,
        many,
        required,
      })),
    })),
  };
};
