import axiosInstance, { axiosAuxiliary, axiosRegistry } from "../../config/axiosConfig";
import { apiUrl } from "../../config/apiUrls";
import {
  DocsKind,
  DocumentationUploadResult,
  ProviderDocumentationModel,
  ProviderDocumentationPageModel,
  ProviderModel,
  ProviderPublishEventModel,
  ProviderSigningKeyModel,
  ProviderVersionModel,
  ProviderImplementationModel,
  ReleaseUploadResult,
  TerraformRegistrySearchResult,
  TerraformRegistryProviderVersions,
  TerraformRegistryProviderDownload,
  TerraformRegistryProviderDetails,
} from "./types";
import { VersionStatus } from "@/components/modals/VersionStatusModal";
import { isProviderVersion } from "./versionInfo";

const JSON_API_CONTENT_TYPE = "application/vnd.api+json";

// Terrakube API functions

export const listProviders = async (orgId: string): Promise<{ data: ProviderModel[] }> => {
  const response = await axiosInstance.get(`organization/${orgId}/provider`);
  return response.data;
};

export const getProvider = async (
  orgId: string,
  providerId: string,
  options?: { background?: boolean; signal?: AbortSignal }
): Promise<{
  data: ProviderModel;
  included?: (ProviderVersionModel | ProviderImplementationModel | ProviderSigningKeyModel)[];
}> => {
  // Platforms and signing keys only with the fields the page shows: an imported platform carries a whole public key.
  // Once any fields[...] is given, Elide returns no attributes or relationships for the types it does not list,
  // so the provider and its versions list theirs too.
  // A refresh after a partially successful upload must leave the drawer's retry queue mounted.
  const client = options?.background ? axiosAuxiliary : axiosInstance;
  const response = await client.get(`organization/${orgId}/provider/${providerId}`, {
    signal: options?.signal,
    params: {
      include: "version,version.implementation,version.signingKey",
      "fields[provider]":
        "name,description,hosted,imported,registryNamespace,createdBy,createdDate,updatedBy,updatedDate,version",
      "fields[version]":
        "versionNumber,protocols,status,deprecationMessage,verified,createdBy,createdDate,updatedBy,updatedDate,implementation,signingKey,documentation",
      "fields[implementation]": "os,arch,sizeBytes,createdBy,createdDate",
      "fields[provider_signing_key]": "keyId,fingerprint,identity",
    },
  });
  return response.data;
};

export const createProvider = async (
  orgId: string,
  name: string,
  description: string,
  options?: { imported?: boolean; registryNamespace?: string; hosted?: boolean }
): Promise<{ data: ProviderModel }> => {
  const attributes: Record<string, unknown> = {
    name,
    description,
  };
  if (options?.imported !== undefined) {
    attributes.imported = options.imported;
  }
  if (options?.hosted) {
    attributes.hosted = true;
  }
  if (options?.registryNamespace) {
    attributes.registryNamespace = options.registryNamespace;
  }

  const response = await axiosInstance.post(
    `organization/${orgId}/provider`,
    {
      data: {
        type: "provider",
        attributes,
      },
    },
    {
      headers: {
        "Content-Type": JSON_API_CONTENT_TYPE,
      },
    }
  );
  return response.data;
};

export const updateVersionStatus = async (
  orgId: string,
  providerId: string,
  versionId: string,
  attributes: Required<VersionStatus>
): Promise<void> => {
  await axiosInstance.patch(
    `organization/${orgId}/provider/${providerId}/version/${versionId}`,
    { data: { type: "version", id: versionId, attributes } },
    { headers: { "Content-Type": JSON_API_CONTENT_TYPE } }
  );
};

export const updateVersionProtocols = async (
  orgId: string,
  providerId: string,
  versionId: string,
  protocols: string,
  signal?: AbortSignal
): Promise<void> => {
  await axiosAuxiliary.patch(
    `organization/${orgId}/provider/${providerId}/version/${versionId}`,
    { data: { type: "version", id: versionId, attributes: { protocols } } },
    { headers: { "Content-Type": JSON_API_CONTENT_TYPE }, signal }
  );
};

export const findVersion = async (
  orgId: string,
  providerId: string,
  versionNumber: string,
  signal?: AbortSignal
): Promise<{ id: string; protocols: string } | undefined> => {
  const response = await axiosAuxiliary.get(`organization/${orgId}/provider/${providerId}/version`, {
    signal,
    params: { "filter[version]": `versionNumber=='${versionNumber}'`, "fields[version]": "versionNumber,protocols" },
  });
  const version = (response.data.data as ProviderVersionModel[] | undefined)?.find(
    (item) => item.attributes.versionNumber === versionNumber
  );
  return version && { id: version.id, protocols: version.attributes.protocols };
};

// Deletes the version with its platforms; for a hosted provider the server also deletes its files and documentation.
export const deleteVersion = async (orgId: string, providerId: string, versionId: string): Promise<void> => {
  await axiosInstance.delete(`organization/${orgId}/provider/${providerId}/version/${versionId}`);
};

export const deleteImplementation = async (
  orgId: string,
  providerId: string,
  versionId: string,
  implementationId: string
): Promise<void> => {
  await axiosInstance.delete(
    `organization/${orgId}/provider/${providerId}/version/${versionId}/implementation/${implementationId}`
  );
};

// A hosted provider is deleted with its versions, platforms, files, and documentation in one request.
export const deleteHostedProvider = async (orgId: string, providerId: string): Promise<void> => {
  await axiosInstance.delete(`organization/${orgId}/provider/${providerId}`);
};

const publishUrl = (organizationName: string, providerName: string, version: string, rest: string) =>
  apiUrl(
    `/provider/v1/organization/${encodeURIComponent(organizationName)}/provider/${encodeURIComponent(providerName)}` +
      `/version/${encodeURIComponent(version)}/${rest}`
  );

const progressHandler =
  (onProgress?: (percent: number) => void, size?: number) =>
  ({ loaded, total = size }: { loaded: number; total?: number }) => {
    if (onProgress && total) onProgress(Math.min(100, Math.floor((loaded / total) * 100)));
  };

/** Uploads one release file. The organization name, not its id, is part of the publish URL. */
export const uploadReleaseFile = async (
  organizationName: string,
  providerName: string,
  version: string,
  file: File,
  onProgress?: (percent: number) => void,
  signal?: AbortSignal
): Promise<ReleaseUploadResult> => {
  // A busy API can return 503 for a single upload. Keep the drawer and the other file results visible.
  const response = await axiosAuxiliary.put(
    publishUrl(organizationName, providerName, version, `file/${encodeURIComponent(file.name)}`),
    file,
    {
      headers: { "Content-Type": "application/octet-stream" },
      onUploadProgress: progressHandler(onProgress, file.size),
      signal,
    }
  );
  return response.data.data;
};

// Signing keys

export const listSigningKeys = async (orgId: string): Promise<ProviderSigningKeyModel[]> => {
  const response = await axiosInstance.get(`organization/${orgId}/providerSigningKey`);
  return response.data.data ?? [];
};

export const createSigningKey = async (
  orgId: string,
  asciiArmor: string,
  description?: string
): Promise<ProviderSigningKeyModel> => {
  const response = await axiosInstance.post(
    `organization/${orgId}/providerSigningKey`,
    { data: { type: "provider_signing_key", attributes: { asciiArmor, description } } },
    { headers: { "Content-Type": JSON_API_CONTENT_TYPE } }
  );
  return response.data.data;
};

export const updateSigningKeyDescription = async (orgId: string, keyId: string, description: string) => {
  await axiosInstance.patch(
    `organization/${orgId}/providerSigningKey/${keyId}`,
    { data: { type: "provider_signing_key", id: keyId, attributes: { description } } },
    { headers: { "Content-Type": JSON_API_CONTENT_TYPE } }
  );
};

// Refused with 409 while versions use the key; the detail names them.
export const deleteSigningKey = async (orgId: string, keyId: string) => {
  await axiosInstance.delete(`organization/${orgId}/providerSigningKey/${keyId}`);
};

// Publish events, newest first

export const listPublishEvents = async (orgId: string, providerName: string): Promise<ProviderPublishEventModel[]> => {
  const response = await axiosAuxiliary.get(`organization/${orgId}/providerPublishEvent`, {
    params: { "filter[provider_publish_event]": `providerName=='${providerName}'`, sort: "-createdDate" },
  });
  return response.data.data ?? [];
};

// Documentation

/** The documentation set of a version without its pages, or null when the version has none. */
export const getDocumentation = async (
  orgId: string,
  providerId: string,
  versionId: string
): Promise<ProviderDocumentationModel | null> => {
  const response = await axiosInstance.get(
    `organization/${orgId}/provider/${providerId}/version/${versionId}/documentation`,
    {
      params: {
        "fields[provider_documentation]": "navigation,pageCount,totalBytes,createdBy,createdDate,updatedBy,updatedDate",
      },
    }
  );
  return response.data.data ?? null;
};

/** One page, looked up by kind and slug. Pages are never listed: each carries its whole text. */
export const getDocumentationPage = async (
  orgId: string,
  providerId: string,
  versionId: string,
  documentationId: string,
  kind: DocsKind,
  slug: string
): Promise<ProviderDocumentationPageModel | null> => {
  const response = await axiosInstance.get(
    `organization/${orgId}/provider/${providerId}/version/${versionId}/documentation/${documentationId}/page`,
    { params: { "filter[provider_documentation_page]": `kind==${kind};slug=='${slug.replace(/'/g, "\\'")}'` } }
  );
  return (response.data.data as ProviderDocumentationPageModel[] | undefined)?.[0] ?? null;
};

export const uploadDocumentation = async (
  organizationName: string,
  providerName: string,
  version: string,
  archive: File,
  onProgress?: (percent: number) => void
): Promise<DocumentationUploadResult> => {
  const response = await axiosInstance.put(
    publishUrl(organizationName, providerName, version, "documentation"),
    archive,
    {
      headers: { "Content-Type": "application/zip" },
      onUploadProgress: progressHandler(onProgress),
    }
  );
  return response.data.data;
};

export const deleteDocumentation = async (
  orgId: string,
  providerId: string,
  versionId: string,
  documentationId: string
): Promise<void> => {
  await axiosInstance.delete(
    `organization/${orgId}/provider/${providerId}/version/${versionId}/documentation/${documentationId}`
  );
};

/**
 * Delete an imported provider and all its children (implementations, then versions).
 * Hosted providers are deleted with one request: see deleteHostedProvider.
 */
export const deleteProviderCascade = async (orgId: string, providerId: string): Promise<void> => {
  // 1. Get provider with versions and implementations
  const response = await axiosInstance.get(
    `organization/${orgId}/provider/${providerId}?include=version,version.implementation`
  );

  const included = response.data.included || [];

  // Collect implementation IDs and version IDs
  const implementations: { id: string; versionId: string }[] = [];
  const versionIds: string[] = [];

  for (const item of included) {
    if (item.type === "version") {
      versionIds.push(item.id);
    }
    if (item.type === "implementation") {
      implementations.push({
        id: item.id,
        versionId: item.relationships?.version?.data?.id || "",
      });
    }
  }

  // 2. Delete all implementations first
  for (const impl of implementations) {
    if (impl.versionId) {
      await axiosInstance.delete(
        `organization/${orgId}/provider/${providerId}/version/${impl.versionId}/implementation/${impl.id}`
      );
    }
  }

  // 3. Delete all versions
  for (const versionId of versionIds) {
    await axiosInstance.delete(`organization/${orgId}/provider/${providerId}/version/${versionId}`);
  }

  // 4. Delete the provider itself
  await axiosInstance.delete(`organization/${orgId}/provider/${providerId}`);
};

// Terraform Registry API functions (via backend proxy to avoid CORS)

export const searchTerraformRegistry = async (query: string): Promise<TerraformRegistrySearchResult> => {
  const response = await axiosRegistry.get("/registry/v1/providers", {
    params: {
      q: query,
      limit: 20,
    },
  });
  return response.data;
};

export const getProviderVersions = async (
  namespace: string,
  name: string
): Promise<TerraformRegistryProviderVersions> => {
  const response = await axiosRegistry.get(
    `/registry/v1/providers/${encodeURIComponent(namespace)}/${encodeURIComponent(name)}/versions`
  );
  return response.data;
};

export const getPublicProvider = async (
  namespace: string,
  name: string,
  version?: string
): Promise<TerraformRegistryProviderDetails> => {
  const path =
    `/registry/v1/providers/${encodeURIComponent(namespace)}/${encodeURIComponent(name)}` +
    (version ? `/${encodeURIComponent(version)}` : "");
  // The selected release's date and source are optional. A registry outage must
  // leave the version picker and any import confirmation on screen.
  const response = version
    ? await axiosAuxiliary.get(apiUrl(path), { auxClass: "provider-import", timeout: 15000 })
    : await axiosRegistry.get(path);
  return response.data;
};

export const getProviderDownload = async (
  namespace: string,
  name: string,
  version: string,
  os: string,
  arch: string
): Promise<TerraformRegistryProviderDownload> => {
  const path = [namespace, name, version, "download", os, arch].map(encodeURIComponent).join("/");
  // Losing one platform must not replace the page with a global backend error.
  const response = await axiosAuxiliary.get(apiUrl(`/registry/v1/providers/${path}`), {
    timeout: 35000,
    auxClass: "provider-import",
  });
  return response.data;
};

const STANDARD_PLATFORMS = [
  { os: "linux", arch: "amd64" },
  { os: "linux", arch: "arm64" },
  { os: "darwin", arch: "amd64" },
  { os: "darwin", arch: "arm64" },
  { os: "windows", arch: "amd64" },
];

export function importPlatforms(version: TerraformRegistryProviderVersions["versions"][number]) {
  const protocols = version.protocols ?? [];
  if (
    !isProviderVersion(version.version) ||
    !Array.isArray(version.platforms) ||
    !Array.isArray(protocols) ||
    !protocols.every((p) => typeof p === "string" && /^\d+\.\d+$/.test(p)) ||
    protocols.join(",").length > 64
  )
    return [];
  return STANDARD_PLATFORMS.filter(({ os, arch }) => version.platforms.some((p) => p?.os === os && p.arch === arch));
}

function validUrl(value: string) {
  if (typeof value !== "string" || value.length > 1024 || /\s/.test(value) || !/^https:\/\//i.test(value)) return false;
  const url = new URL(value);
  return url.protocol === "https:" && !url.username && !url.password;
}

function optionalText(value: string | undefined, limit: number, fallback = "") {
  if (value == null) return fallback;
  if (typeof value !== "string" || value.length > limit || value.includes("\0")) {
    throw new Error("Invalid signing metadata.");
  }
  return value;
}

function platformAttributes(download: TerraformRegistryProviderDownload, os: string, arch: string) {
  const urls = [download.download_url, download.shasums_url, download.shasums_signature_url];
  const key = download.signing_keys?.gpg_public_keys?.[0];
  const asciiArmor = optionalText(key?.ascii_armor, 256 * 1024);
  if (!asciiArmor.trim()) throw new Error("Missing provider public key.");
  if (
    download.os !== os ||
    download.arch !== arch ||
    typeof download.filename !== "string" ||
    !download.filename.trim() ||
    download.filename.length > 512 ||
    [".", ".."].includes(download.filename) ||
    /[/\\]/.test(download.filename) ||
    Array.from(download.filename).some((c) => c.charCodeAt(0) < 32) ||
    !urls.every(validUrl) ||
    typeof download.shasum !== "string" ||
    !/^[0-9a-f]{64}$/i.test(download.shasum)
  ) {
    throw new Error("Missing or inconsistent platform metadata.");
  }
  return {
    os,
    arch,
    filename: download.filename,
    downloadUrl: download.download_url,
    shasumsUrl: download.shasums_url,
    shasumsSignatureUrl: download.shasums_signature_url,
    shasum: download.shasum,
    keyId: optionalText(key?.key_id, 32),
    asciiArmor,
    trustSignature: optionalText(key?.trust_signature, 256 * 1024),
    source: optionalText(key?.source, 64, "unknown"),
    sourceUrl: optionalText(key?.source_url, 512, "https://unknown"),
  };
}

const ATOMIC_CONTENT_TYPE = 'application/vnd.api+json;ext="https://jsonapi.org/ext/atomic"';

// Only a failed write or an incomplete receipt can hide a committed import.
export class UnconfirmedImport extends Error {}

export const listProvidersForImport = async (orgId: string): Promise<{ data: ProviderModel[] }> => {
  const response = await axiosAuxiliary.get(`organization/${orgId}/provider`, {
    auxClass: "provider-import",
    timeout: 15000,
  });
  return response.data;
};

// Collect the five standard packages before committing anything. Provider creation schedules the
// background refresh immediately, so the selected version must already exist at that point.
export const importProvider = async (
  orgId: string,
  namespace: string,
  name: string,
  version: string,
  description?: string,
  prefetchedVersions?: TerraformRegistryProviderVersions
): Promise<{ provider: ProviderModel; version: ProviderVersionModel; missingPlatforms: string[] }> => {
  if (![orgId, namespace, name].every((part) => /^[a-zA-Z0-9][a-zA-Z0-9._-]*$/.test(part))) {
    throw new Error("Invalid provider address.");
  }
  const versions = prefetchedVersions ?? (await getProviderVersions(namespace, name));
  const info = versions.versions.find((v) => v.version === version);
  if (!info) throw new Error(`Version ${version} not found for provider ${namespace}/${name}`);
  const available = importPlatforms(info);
  if (!available.length) throw new Error(`Version ${version} has no supported platforms. Choose another version.`);

  const results = await Promise.allSettled(
    available.map(async ({ os, arch }) =>
      platformAttributes(await getProviderDownload(namespace, name, version, os, arch), os, arch)
    )
  );
  const missingPlatforms: string[] = [];
  const packages = results.flatMap((result, index) => {
    if (result.status === "fulfilled") return [result.value];
    const { os, arch } = available[index];
    missingPlatforms.push(`${os}/${arch}`);
    return [];
  });
  if (!packages.length) throw new Error("No platform metadata could be downloaded. Try again.");

  // IDs in the request link the operations together. Elide supplies the stored IDs in the response.
  const providerId = crypto.randomUUID();
  const versionId = crypto.randomUUID();
  const providers = `/organization/${orgId}/provider`;
  const versionPath = `${providers}/${providerId}/version`;
  const response = await axiosAuxiliary
    .post(
      "/operations",
      {
        "atomic:operations": [
          {
            op: "add",
            href: providers,
            data: {
              type: "provider",
              id: providerId,
              attributes: {
                name,
                description: (description || `${namespace}/${name}`).substring(0, 256),
                imported: true,
                registryNamespace: namespace,
              },
            },
          },
          {
            op: "add",
            href: versionPath,
            data: {
              type: "version",
              id: versionId,
              attributes: { versionNumber: version, protocols: info.protocols?.join(",") || "5.0" },
            },
          },
          ...packages.map((attributes) => ({
            op: "add",
            href: `${versionPath}/${versionId}/implementation`,
            data: { type: "implementation", id: crypto.randomUUID(), attributes },
          })),
        ],
      },
      {
        headers: { "Content-Type": ATOMIC_CONTENT_TYPE, Accept: ATOMIC_CONTENT_TYPE },
        auxClass: "provider-import",
        timeout: 35000,
      }
    )
    .catch((error: unknown) => {
      throw new UnconfirmedImport(error instanceof Error ? error.message : "Failed to add provider");
    });
  const saved = response.data?.["atomic:results"];
  const provider = saved?.[0]?.data;
  const savedVersion = saved?.[1]?.data;
  const expected = ["provider", "version", ...packages.map(() => "implementation")];
  if (
    !Array.isArray(saved) ||
    saved.length !== expected.length ||
    expected.some((type, i) => {
      const data = saved[i]?.data;
      return data?.type !== type || typeof data.id !== "string" || !/^[a-zA-Z0-9-]+$/.test(data.id);
    }) ||
    new Set(saved.map((item) => item.data.id)).size !== saved.length
  ) {
    throw new UnconfirmedImport("Could not confirm the import. Check the private registry before trying again.");
  }
  return { provider, version: savedVersion, missingPlatforms };
};
