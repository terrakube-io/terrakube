import { isAxiosError, type AxiosInstance, type AxiosRequestConfig } from "axios";
import type { ModuleModel, ModuleVersionAttributes, VcsType } from "../types";

type ModuleResponse = {
  data: ModuleModel & { relationships?: { share?: unknown } };
  included?: (
    | { type: "vcs"; attributes: { vcsType: VcsType } }
    | { type: "module_version"; id: string; attributes: ModuleVersionAttributes }
  )[];
};

export type ModuleDocument = ModuleResponse & {
  features: { sync: "revision" | "queue" | false; preview: boolean; share: boolean };
};

const has = (record: object, key: string) => Object.prototype.hasOwnProperty.call(record, key);

// Only a rejected projection needs compatibility handling. In a full read, an
// empty relationship or a null attribute still identifies a supported feature.
function fallbackFeatures({ data, included }: ModuleResponse): ModuleDocument["features"] {
  const refreshKeys = ["lastRefresh", "lastRefreshError", "nextRefresh", "lastTagDetectedAt"];
  return {
    sync: has(data.attributes, "refreshRevision")
      ? "revision"
      : refreshKeys.some((key) => has(data.attributes, key)) && "queue",
    preview: Boolean(
      included?.some(
        (row) =>
          row.type === "module_version" &&
          row.attributes &&
          (has(row.attributes, "previewBranch") || has(row.attributes, "previewSha256"))
      )
    ),
    share: has(data.relationships ?? {}, "share"),
  };
}

// The include loads every visible version, even beyond the collection page limit.
// Omit the duplicate relationship IDs in both directions and the unused VCS fields.
const fields = {
  "fields[module]":
    "name,description,provider,source,tagPrefix,folder,downloadQuantity,registryPath,latestVersion,createdDate,updatedDate,lastRefresh,lastRefreshError,refreshRevision",
  "fields[module_version]": "version,commit,gitTag,status,deprecationMessage,previewBranch,previewSha256",
  "fields[vcs]": "vcsType",
};

export function unsupportedModuleFields(error: unknown): string[] {
  if (!isAxiosError<{ errors?: { detail?: string }[] }>(error)) return [];
  if (error.config?.method !== "get" || error.response?.status !== 400) return [];
  const detail = error.response.data?.errors?.[0]?.detail;
  if (typeof detail !== "string") return [];
  const match = /^Invalid value: (?:module|module_version) does not contain the fields: \[([^\]]+)\]$/.exec(detail);
  return match ? match[1].split(", ") : [];
}

export async function readModuleDocument(
  client: AxiosInstance,
  path: string,
  config: AxiosRequestConfig,
  purpose: "load" | "refresh"
): Promise<ModuleDocument> {
  const url = `${path}?include=vcs,version`;
  try {
    const { data } = await client.get<ModuleResponse>(url, { ...config, params: fields });
    return { ...data, features: { sync: "revision", preview: true, share: true } };
  } catch (error) {
    const missing = unsupportedModuleFields(error);
    // Older APIs can still display a module. Only a revision can confirm that a queued check completed.
    if (config.signal?.aborted || !missing.length || (purpose === "refresh" && missing.includes("refreshRevision"))) {
      throw error;
    }
    const { data } = await client.get<ModuleResponse>(url, config);
    return { ...data, features: fallbackFeatures(data) };
  }
}
