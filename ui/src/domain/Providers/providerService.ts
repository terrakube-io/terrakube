import axiosInstance, { axiosAuxiliary, axiosRegistry } from "../../config/axiosConfig";
import { apiUrl } from "../../config/apiUrls";
import { readProviderDocument } from "./providerDocument";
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

const JSON_API_CONTENT_TYPE = "application/vnd.api+json";

// Terrakube API functions

export const listProviders = async (orgId: string): Promise<{ data: ProviderModel[] }> => {
  const response = await axiosInstance.get(`organization/${orgId}/provider`);
  return response.data;
};

type ProviderDocument = {
  data: ProviderModel;
  included?: (ProviderVersionModel | ProviderImplementationModel | ProviderSigningKeyModel)[];
};

export const getProvider = async (
  orgId: string,
  providerId: string,
  options?: { background?: boolean; signal?: AbortSignal }
): Promise<ProviderDocument> => {
  // Platforms and signing keys only with the fields the page shows: an imported platform carries a whole public key.
  // Once any fields[...] is given, Elide returns no attributes or relationships for the types it does not list,
  // so the provider and its versions list theirs too.
  // A refresh after a partially successful upload must leave the drawer's retry queue mounted.
  const client = options?.background ? axiosAuxiliary : axiosInstance;
  const response = await readProviderDocument<ProviderDocument>(
    client,
    `organization/${orgId}/provider/${providerId}`,
    { signal: options?.signal },
    {
      include: "version,version.implementation,version.signingKey",
      "fields[provider]":
        "name,description,hosted,imported,registryNamespace,createdBy,createdDate,updatedBy,updatedDate,version",
      "fields[version]":
        "versionNumber,protocols,status,deprecationMessage,verified,createdBy,createdDate,updatedBy,updatedDate,implementation,signingKey,documentation",
      "fields[implementation]": "os,arch,sizeBytes,createdBy,createdDate",
      "fields[provider_signing_key]": "keyId,fingerprint,identity",
    },
    {
      include: "version,version.implementation",
      "fields[provider]": "name,description,imported,registryNamespace,version",
      "fields[version]": "versionNumber,protocols,status,deprecationMessage,implementation",
      "fields[implementation]": "os,arch",
    }
  );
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

export const createVersion = async (
  orgId: string,
  providerId: string,
  versionNumber: string,
  protocols: string
): Promise<{ data: ProviderVersionModel }> => {
  const response = await axiosInstance.post(
    `organization/${orgId}/provider/${providerId}/version`,
    {
      data: {
        type: "version",
        attributes: {
          versionNumber,
          protocols,
        },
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

export const createImplementation = async (
  orgId: string,
  providerId: string,
  versionId: string,
  impl: {
    os: string;
    arch: string;
    filename: string;
    downloadUrl: string;
    shasumsUrl: string;
    shasumsSignatureUrl: string;
    shasum: string;
    keyId: string;
    asciiArmor: string;
    trustSignature: string;
    source: string;
    sourceUrl: string;
  }
): Promise<{ data: ProviderImplementationModel }> => {
  const response = await axiosInstance.post(
    `organization/${orgId}/provider/${providerId}/version/${versionId}/implementation`,
    {
      data: {
        type: "implementation",
        attributes: impl,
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
  const response = await axiosRegistry.get(path);
  return response.data;
};

export const getProviderDownload = async (
  namespace: string,
  name: string,
  version: string,
  os: string,
  arch: string
): Promise<TerraformRegistryProviderDownload> => {
  const response = await axiosRegistry.get(
    `/registry/v1/providers/${namespace}/${name}/${version}/download/${os}/${arch}`
  );
  return response.data;
};

// Import provider from Terraform Registry to Terrakube
export const importProvider = async (
  orgId: string,
  namespace: string,
  name: string,
  version: string,
  description?: string,
  prefetchedVersions?: TerraformRegistryProviderVersions
): Promise<{ provider: ProviderModel; version: ProviderVersionModel }> => {
  // 1. Get versions from registry (or use pre-fetched data to avoid duplicate call)
  const versionsData = prefetchedVersions || (await getProviderVersions(namespace, name));
  const versionInfo = versionsData.versions.find((v) => v.version === version);

  if (!versionInfo) {
    throw new Error(`Version ${version} not found for provider ${namespace}/${name}`);
  }

  // 2. Create provider in Terrakube (use only the short name, not namespace/name)
  const desc = description || `${namespace}/${name}`;
  const providerResult = await createProvider(orgId, name, desc.substring(0, 256), {
    imported: true,
    registryNamespace: namespace,
  });
  const providerId = providerResult.data.id;

  // 3. Create version in Terrakube
  const protocols = versionInfo.protocols?.join(",") || "5.0";
  const versionResult = await createVersion(orgId, providerId, version, protocols);
  const versionId = versionResult.data.id;

  // 4. Get download info for each platform and create implementations (in parallel)
  const platforms = [
    { os: "linux", arch: "amd64" },
    { os: "linux", arch: "arm64" },
    { os: "darwin", arch: "amd64" },
    { os: "darwin", arch: "arm64" },
    { os: "windows", arch: "amd64" },
  ];

  // Filter to only available platforms
  const availablePlatforms = platforms.filter((platform) =>
    versionInfo.platforms?.some((p) => p.os === platform.os && p.arch === platform.arch)
  );

  // Fetch all download info in parallel
  const downloadResults = await Promise.allSettled(
    availablePlatforms.map((platform) => getProviderDownload(namespace, name, version, platform.os, platform.arch))
  );

  // Create all implementations in parallel
  const implementationPromises = downloadResults
    .filter(
      (result): result is PromiseFulfilledResult<TerraformRegistryProviderDownload> => result.status === "fulfilled"
    )
    .map((result) => {
      const downloadInfo = result.value;
      const gpgKey = downloadInfo.signing_keys?.gpg_public_keys?.[0];

      // Truncate/default values to fit database column constraints
      const trustSig = gpgKey?.trust_signature || "";
      const keyId = gpgKey?.key_id || "";
      const source = gpgKey?.source || "";
      const sourceUrl = gpgKey?.source_url || "";

      return createImplementation(orgId, providerId, versionId, {
        os: downloadInfo.os?.substring(0, 32) || "",
        arch: downloadInfo.arch?.substring(0, 32) || "",
        filename: downloadInfo.filename?.substring(0, 512) || "",
        downloadUrl: downloadInfo.download_url?.substring(0, 1024) || "",
        shasumsUrl: downloadInfo.shasums_url?.substring(0, 1024) || "",
        shasumsSignatureUrl: downloadInfo.shasums_signature_url?.substring(0, 1024) || "",
        shasum: downloadInfo.shasum?.substring(0, 1024) || "",
        keyId: keyId.substring(0, 32),
        asciiArmor: gpgKey?.ascii_armor || "",
        trustSignature: trustSig.substring(0, 32),
        source: source.substring(0, 64) || "unknown",
        sourceUrl: sourceUrl.substring(0, 512) || "https://unknown",
      }).catch((error) => {
        console.error(`Failed to create implementation for ${downloadInfo.os}/${downloadInfo.arch}:`, error);
      });
    });

  await Promise.allSettled(implementationPromises);

  return {
    provider: providerResult.data,
    version: versionResult.data,
  };
};
