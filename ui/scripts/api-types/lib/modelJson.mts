// The exported model's JSON shape, mirroring the Java records in api/src/test/java/io/terrakube/api/schema/.
// Nulls and false computed flags are omitted from the export.
import { isRecord, isStringArray, isUnknownArray } from "../../../src/modules/utils/typeGuards.ts";
import type {
  AttributeModel,
  IdentifierTypeJson,
  RelationshipModel,
  ResourceModel,
  TypeDescriptorJson,
  TypeModel,
} from "./resourceModel.mts";

export type { TypeDescriptorJson } from "./resourceModel.mts";

/** One wire date format, in language-neutral terms a parser can pick a decoder from. */
export type DateFormatJson = {
  standard: string;
  precision: string;
  offset: string;
  example: string;
  description: string;
};

/** The whole exported model: date formats by id, the resource types, and anything the exporter could not resolve. */
export type ModelJson = {
  formats: Record<string, DateFormatJson>;
  types: {
    name: string;
    root: boolean;
    idType: IdentifierTypeJson;
    attributes: AttributeModel[];
    relationships: RelationshipModel[];
  }[];
  problems?: string[];
};

const unsupported = (path: string, value: unknown): never => {
  throw new Error(`Unsupported ${path}: ${JSON.stringify(value)}`);
};

const readRecord = (path: string, value: unknown) => (isRecord(value) ? value : unsupported(path, value));

const readString = (path: string, value: unknown) => (typeof value === "string" ? value : unsupported(path, value));

const readBoolean = (path: string, value: unknown) => (typeof value === "boolean" ? value : unsupported(path, value));

const readArray = <T,>(path: string, value: unknown, read: (item: unknown, path: string) => T): T[] => {
  if (!isUnknownArray(value)) {
    return unsupported(path, value);
  }

  // Unlike map, Array.from also visits holes in sparse input.
  return Array.from(value, (item, index) => read(item, `${path}[${index}]`));
};

// In a generated object literal, `__proto__` sets the prototype instead of adding the entry.
const checkName = (name: string, label: string, seen?: Set<string>): void => {
  if (name === "__proto__") {
    throw new Error(`${label} cannot be a generated object key`);
  }

  if (seen?.has(name)) {
    throw new Error(`Duplicate ${label}`);
  }

  seen?.add(name);
};

const readScalar = (path: string, input: unknown): IdentifierTypeJson => {
  const { kind, format } = readRecord(path, input);
  if (kind === "string" && (format === undefined || format === "uuid")) {
    return format === undefined ? { kind } : { kind, format };
  }

  if (kind === "number" && (format === undefined || format === "int32" || format === "int64" || format === "decimal")) {
    return format === undefined ? { kind } : { kind, format };
  }

  return unsupported(path, input);
};

// Named enums must be valid as both strict-mode module bindings and TypeScript type aliases (TS2457).
const reservedBindings = new Set(
  `arguments await break case catch class const continue debugger default delete do else enum eval export extends false
   finally for function if implements import in instanceof interface let new null package private protected public return
   static super switch this throw true try typeof var void while with yield
   any bigint boolean never number object string symbol undefined unknown`.split(/\s+/)
);

const readEnum = (path: string, { name, values }: Record<string, unknown>): TypeDescriptorJson => {
  if (name !== undefined) {
    if (typeof name !== "string" || !/^[A-Za-z_$][A-Za-z0-9_$]*$/.test(name) || reservedBindings.has(name)) {
      return unsupported(`${path}.name`, name);
    }

    checkName(name, `Enum ${path}.name ${JSON.stringify(name)}`);
  }

  const seen = new Set<string>();
  const members = readArray(`${path}.values`, values, (value, memberPath) => {
    if (typeof value !== "string" || seen.has(value)) {
      return unsupported(memberPath, value);
    }

    if (name !== undefined) {
      checkName(value, `Enum ${memberPath} ${JSON.stringify(value)}`);
    }

    seen.add(value);
    return value;
  });

  return name === undefined ? { kind: "enum", values: members } : { kind: "enum", name, values: members };
};

const readDescriptor = (path: string, input: unknown): TypeDescriptorJson => {
  const descriptor = readRecord(path, input);
  const { kind } = descriptor;
  switch (kind) {
    case "string":
    case "number":
      return readScalar(path, descriptor);
    case "datetime":
      return { kind, format: readString(`${path}.format`, descriptor.format) };
    case "boolean":
    case "unknown":
      return { kind };
    case "enum":
      return readEnum(path, descriptor);
    case "array":
      return { kind, items: readDescriptor(`${path}.items`, descriptor.items) };
    case "map":
      return { kind, values: readDescriptor(`${path}.values`, descriptor.values) };
    default:
      throw new Error(`unsupported type descriptor kind: ${String(kind)} at ${path}`);
  }
};

const readType = (input: unknown, typePath: string, typeNames: Set<string>): TypeModel => {
  const resource = readRecord(typePath, input);
  const name = readString(`${typePath}.name`, resource.name);
  checkName(name, `Type ${JSON.stringify(name)}`, typeNames);
  const id = readScalar(`${name}.idType`, resource.idType);
  const fields = new Set<string>();
  const fieldName = (label: string, path: string, value: unknown): string => {
    const field = readString(`${path}.name`, value);
    checkName(field, `${label} ${name}.${field}`, fields);
    if (field === "id") {
      throw new Error(`${label} ${name}.id conflicts with the generated id key`);
    }

    return field;
  };

  return {
    name,
    root: readBoolean(`${name}.root`, resource.root),
    idType: id.format ?? id.kind,
    attributes: readArray(`${name}.attributes`, resource.attributes, (item, itemPath) => {
      const attribute = readRecord(itemPath, item);
      const field = fieldName("Attribute", itemPath, attribute.name);
      const path = `${name}.${field}`;
      return {
        name: field,
        type: readDescriptor(`${path}.type`, attribute.type),
        nullable: readBoolean(`${path}.nullable`, attribute.nullable),
        optional: readBoolean(`${path}.optional`, attribute.optional),
        computed: attribute.computed === undefined ? undefined : readBoolean(`${path}.computed`, attribute.computed),
      };
    }),
    relationships: readArray(`${name}.relationships`, resource.relationships, (item, itemPath) => {
      const relationship = readRecord(itemPath, item);
      const field = fieldName("Relationship", itemPath, relationship.name);
      const path = `${name}.${field}`;
      return {
        name: field,
        target: relationship.target === undefined ? undefined : readString(`${path}.target`, relationship.target),
        many: readBoolean(`${path}.many`, relationship.many),
        required: readBoolean(`${path}.required`, relationship.required),
      };
    }),
  };
};

/** Reads only the fields used by code generation; the export's formats table is descriptive. */
export const readModel = (input: unknown): ResourceModel & { problems: string[] } => {
  const { types, problems = [] } = readRecord("model", input);
  if (!isStringArray(problems)) {
    return unsupported("problems", problems);
  }

  const typeNames = new Set<string>();
  return { types: readArray("types", types, (item, path) => readType(item, path, typeNames)), problems };
};
