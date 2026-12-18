import type { ApiDocument } from "./flattenDocument";
import { isArrayOf, isRecord } from "@/modules/utils/typeGuards";

type Resource = Exclude<ApiDocument["data"], null | unknown[]>;

type IncludedResource = NonNullable<ApiDocument["included"]>[number];

const isIdentifier = (value: unknown): value is { type?: string; id: string } =>
  isRecord(value) && typeof value.id === "string" && (value.type === undefined || typeof value.type === "string");

const isRelationship = (value: unknown): boolean => {
  if (!isRecord(value)) {
    return false;
  }
  const { data } = value;
  if (data === undefined || data === null) {
    return true;
  }
  return Array.isArray(data) ? isArrayOf(data, isIdentifier) : isIdentifier(data);
};

const isResource = (value: unknown): value is Resource =>
  isRecord(value) &&
  (value.type === undefined || typeof value.type === "string") &&
  typeof value.id === "string" &&
  (value.attributes === undefined || isRecord(value.attributes)) &&
  (value.relationships === undefined ||
    (isRecord(value.relationships) && Object.values(value.relationships).every(isRelationship)));

// Included resources are looked up by type and id, so only they must name their type.
const isIncludedResource = (value: unknown): value is IncludedResource =>
  isResource(value) && typeof value.type === "string";

/** Narrows a response body to a JSON:API document whose resources carry the shape the flattener reads. */
const isApiDocument = (value: unknown): value is ApiDocument => {
  if (!isRecord(value)) {
    return false;
  }
  const { data, included } = value;
  const dataValid = data === null || (Array.isArray(data) ? isArrayOf(data, isResource) : isResource(data));
  return dataValid && (included === undefined || isArrayOf(included, isIncludedResource));
};

/** Returns the body as a JSON:API document, or throws when the server sent something else. */
export const parseApiDocument = (value: unknown): ApiDocument => {
  if (!isApiDocument(value)) {
    throw new Error("Expected a JSON:API document in the response");
  }
  return value;
};
