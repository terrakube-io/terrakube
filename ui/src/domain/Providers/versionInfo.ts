import type { VersionStatus, VersionStatusValue } from "@/components/modals/VersionStatusModal";
import {
  compareDefaultVersions,
  compareVersionsDesc,
  isPrerelease,
  isRegistryVersion,
} from "../Modules/registryHelpers";
import {
  ProviderAttributes,
  ProviderImplementationModel,
  ProviderSigningKeyModel,
  ProviderVersionModel,
} from "./types";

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

export type PublishedCandidate = {
  versionNumber: string;
  verified?: boolean;
  status?: VersionStatusValue;
  platforms: unknown[];
};

/** Hosted versions are installable only after signature verification and the first platform. */
export function isPublishedVersion(v: PublishedCandidate): boolean {
  return !!v.verified && v.platforms.length > 0 && v.status !== "removed";
}

export function isProviderVersion(version: unknown): version is string {
  return isRegistryVersion(version) && version.length <= 64;
}

type ProviderKind = Pick<ProviderAttributes, "hosted" | "imported">;

export function isInstallableVersion(provider: ProviderKind, version: PublishedCandidate): boolean {
  if (!isProviderVersion(version.versionNumber)) return false;
  if (provider.hosted) return isPublishedVersion(version);
  return version.status !== "removed" && (!provider.imported || version.platforms.length > 0);
}

// Hosted documentation and release pages show the newest published stable, even if deprecated.
function releaseOrder(provider: ProviderKind, candidate: PublishedCandidate, current: PublishedCandidate) {
  if (provider.hosted) return compareDefaultVersions(candidate.versionNumber, current.versionNumber);
  return (
    Number(isPrerelease(candidate.versionNumber)) - Number(isPrerelease(current.versionNumber)) ||
    Number(candidate.status === "deprecated") - Number(current.status === "deprecated") ||
    compareDefaultVersions(candidate.versionNumber, current.versionNumber)
  );
}

export function preferProviderVersion(
  provider: ProviderKind,
  candidate: PublishedCandidate,
  current?: PublishedCandidate
) {
  return isInstallableVersion(provider, candidate) && (!current || releaseOrder(provider, candidate, current) < 0);
}

export function preferredProviderVersion<T extends PublishedCandidate>(
  provider: ProviderKind,
  versions: T[]
): T | undefined {
  let latest: T | undefined;
  for (const version of versions) {
    if (preferProviderVersion(provider, version, latest)) latest = version;
  }
  return latest;
}

export function latestPublishedVersion<T extends PublishedCandidate>(versions: T[]): T | undefined {
  return preferredProviderVersion({ hosted: true }, versions);
}
