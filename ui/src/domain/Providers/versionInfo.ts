import type { VersionStatus } from "@/components/modals/VersionStatusModal";
import { compareVersionsDesc } from "../Modules/registryHelpers";
import { ProviderImplementationModel, ProviderSigningKeyModel, ProviderVersionModel } from "./types";

export type PlatformInfo = {
  id: string;
  os: string;
  arch: string;
  sizeBytes?: number | null;
};

export type VersionInfo = {
  id: string;
  versionNumber: string;
  protocols: string;
  verified?: boolean;
  createdBy?: string;
  createdDate?: string;
  signingKeyId?: string;
  documentationId?: string;
  platforms: PlatformInfo[];
} & VersionStatus;

type Included = { id: string; type: string; attributes?: unknown; relationships?: unknown };

/** The versions of a provider read from `getProvider`, newest first, with their platforms and signing key. */
export function readVersions(included: Included[] = []): VersionInfo[] {
  const byId = (type: string) => new Map(included.filter((item) => item.type === type).map((item) => [item.id, item]));
  const platforms = byId("implementation") as Map<string, ProviderImplementationModel>;
  const keys = byId("provider_signing_key") as Map<string, ProviderSigningKeyModel>;

  return (included.filter((item) => item.type === "version") as ProviderVersionModel[])
    .map((v) => {
      const keyRef = v.relationships?.signingKey?.data;
      return {
        id: v.id,
        ...v.attributes,
        signingKeyId: keyRef ? keys.get(keyRef.id)?.attributes.keyId : undefined,
        documentationId: v.relationships?.documentation?.data?.id,
        platforms: (v.relationships?.implementation?.data ?? [])
          .map((ref) => platforms.get(ref.id))
          .filter((p): p is ProviderImplementationModel => !!p)
          .map((p) => ({ id: p.id, os: p.attributes.os, arch: p.attributes.arch, sizeBytes: p.attributes.sizeBytes }))
          .sort((a, b) => `${a.os}/${a.arch}`.localeCompare(`${b.os}/${b.arch}`)),
      };
    })
    .sort((a, b) => compareVersionsDesc(a.versionNumber, b.versionNumber));
}
