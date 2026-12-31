import { isAxiosError, type AxiosInstance, type AxiosRequestConfig } from "axios";
import type { ModuleModel, ModuleVersionAttributes, VcsType } from "../types";

export type ModuleDocument = {
  data: ModuleModel;
  included?: (
    | { type: "vcs"; attributes: { vcsType: VcsType } }
    | { type: "module_version"; id: string; attributes: ModuleVersionAttributes }
  )[];
};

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
) {
  const url = `${path}?include=vcs,version`;
  try {
    return await client.get<ModuleDocument>(url, { ...config, params: fields });
  } catch (error) {
    const missing = unsupportedModuleFields(error);
    // Older APIs can still display a module. Only a revision can confirm that a queued check completed.
    if (config.signal?.aborted || !missing.length || (purpose === "refresh" && missing.includes("refreshRevision"))) {
      throw error;
    }
    return client.get<ModuleDocument>(url, config);
  }
}
