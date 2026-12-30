import { AuditFieldBase } from "@/modules/types";
import type { VersionStatusValue } from "@/components/modals/VersionStatusModal";

export type ProviderModel = {
  id: string;
  type: string;
  attributes: ProviderAttributes;
};

export type ProviderAttributes = {
  name: string;
  namespace: string;
  description: string;
  imported?: boolean;
  // A custom provider: its release files are uploaded to Terrakube. Set only when the provider is created.
  hosted?: boolean;
  registryNamespace?: string;
  latestVersion?: string;
} & AuditFieldBase;

export type FlatProvider = {
  id: string;
} & ProviderAttributes;

type ResourceIdentifier = { id: string; type: string };

export type ProviderVersionModel = {
  id: string;
  type: string;
  attributes: {
    versionNumber: string;
    protocols: string;
    status?: VersionStatusValue;
    deprecationMessage?: string | null;
    // Hosted versions: true once the signature of the checksums file was verified.
    verified?: boolean;
  } & AuditFieldBase;
  relationships?: {
    provider?: { data: ResourceIdentifier | null };
    implementation?: { data: ResourceIdentifier[] };
    signingKey?: { data: ResourceIdentifier | null };
    documentation?: { data: ResourceIdentifier | null };
  };
};

export type ProviderImplementationModel = {
  id: string;
  type: string;
  attributes: {
    os: string;
    arch: string;
    // The URL and key fields are null for the platforms of a hosted provider.
    filename: string | null;
    downloadUrl?: string | null;
    shasumsUrl?: string | null;
    shasumsSignatureUrl?: string | null;
    shasum?: string | null;
    keyId?: string | null;
    asciiArmor?: string | null;
    trustSignature?: string | null;
    source?: string | null;
    sourceUrl?: string | null;
    sizeBytes?: number | null;
  } & AuditFieldBase;
};

export type ProviderSigningKeyModel = {
  id: string;
  type: string;
  attributes: {
    asciiArmor?: string;
    keyId: string;
    fingerprint: string;
    algorithm?: string | null;
    identity?: string | null;
    expiresDate?: string | null;
    description?: string | null;
  } & AuditFieldBase;
};

export type ProviderPublishAction =
  | "provider_created"
  | "provider_deleted"
  | "version_verified"
  | "platform_published"
  | "platform_deleted"
  | "version_deleted"
  | "documentation_published"
  | "documentation_deleted"
  | "signing_key_added"
  | "signing_key_deleted";

export type ProviderPublishEventModel = {
  id: string;
  type: string;
  attributes: {
    action: ProviderPublishAction;
    providerName?: string | null;
    versionNumber?: string | null;
    detail?: string | null;
    actor?: string | null;
    createdDate?: string | null;
  };
};

// PUT /provider/v1/organization/{org}/provider/{name}/version/{version}/file/{file}
export type ReleaseUploadResult = {
  provider: string;
  version: string;
  file: string;
  role: string;
  os?: string;
  arch?: string;
  sizeBytes: number;
  result: "stored" | "verified" | "published" | "unchanged";
  versionState: "draft" | "verified" | "published";
  warnings: string[];
};

export type DocsKind =
  "overview" | "resource" | "data_source" | "function" | "guide" | "ephemeral_resource" | "action" | "list_resource";

export type DocsNavEntry = {
  kind: DocsKind;
  slug: string;
  title: string;
  subcategory?: string | null;
};

export type ProviderDocumentationModel = {
  id: string;
  type: string;
  attributes: {
    // JSON array of DocsNavEntry, sorted by kind, subcategory and title.
    navigation: string;
    pageCount: number;
    totalBytes?: number;
  } & AuditFieldBase;
};

export type ProviderDocumentationPageModel = {
  id: string;
  type: string;
  attributes: {
    kind: DocsKind;
    slug: string;
    title: string;
    subcategory?: string | null;
    description?: string | null;
    content: string;
  };
};

// PUT /provider/v1/organization/{org}/provider/{name}/version/{version}/documentation
export type DocumentationUploadResult = {
  provider: string;
  version: string;
  pageCount: number;
  totalBytes: number;
  skipped: { file: string; reason: string }[];
};

// Terraform Registry API response types
export type TerraformRegistryProvider = {
  id: string;
  namespace: string;
  name: string;
  alias: string;
  version: string;
  description: string;
  source: string;
  published_at: string;
  downloads: number;
  tier: string;
  logo_url: string;
};

// GET /v1/providers/{namespace}/{name}[/{version}] (proxied by the API).
export type TerraformRegistryProviderDetails = {
  id: string;
  namespace: string;
  name: string;
  version: string;
  description: string;
  source: string;
  published_at: string;
  downloads: number;
  tier: string;
  logo_url: string;
  versions: string[];
};

export type TerraformRegistryProviderVersions = {
  versions: {
    version: string;
    protocols: string[];
    platforms: {
      os: string;
      arch: string;
    }[];
  }[];
};

export type TerraformRegistryProviderDownload = {
  protocols: string[];
  os: string;
  arch: string;
  filename: string;
  download_url: string;
  shasums_url: string;
  shasums_signature_url: string;
  shasum: string;
  signing_keys: {
    gpg_public_keys: {
      key_id: string;
      ascii_armor: string;
      trust_signature: string;
      source: string;
      source_url: string;
    }[];
  };
};

export type TerraformRegistrySearchResult = {
  providers: TerraformRegistryProvider[];
};
