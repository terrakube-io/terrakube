// The API's exported resource model, with scalar identifiers and recursive attribute descriptors.

export type NumberFormat = "int32" | "int64" | "decimal";

export type IdentifierTypeJson = { kind: "string"; format?: "uuid" } | { kind: "number"; format?: NumberFormat };

/** The wire type of one attribute or a value nested inside an array or map. */
export type TypeDescriptorJson =
  | IdentifierTypeJson
  | { kind: "boolean" }
  | { kind: "unknown" }
  | { kind: "enum"; name?: string; values: string[] }
  | { kind: "array"; items: TypeDescriptorJson }
  | { kind: "map"; values: TypeDescriptorJson }
  | { kind: "datetime"; format: string };

/** One JSON:API attribute, preserving its type and flags from the export. */
export type AttributeModel = {
  name: string;
  type: TypeDescriptorJson;
  computed?: boolean;
  nullable: boolean;
  optional: boolean;
};

/** One JSON:API relationship: its target type plus its cardinality and requiredness. */
export type RelationshipModel = {
  name: string;
  target?: string; // absent when the export names none
  many: boolean;
  required: boolean;
};

/** One JSON:API resource type with its attributes and relationships in the export's order. */
export type TypeModel = {
  name: string;
  root: boolean;
  idType: "string" | "uuid" | "number" | NumberFormat;
  attributes: AttributeModel[];
  relationships: RelationshipModel[];
};

/** The whole resource surface, types in the export's order (sorted by name). */
export type ResourceModel = { types: TypeModel[] };
