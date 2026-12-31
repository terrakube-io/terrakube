import axiosInstance, { axiosAuxiliary } from "@/config/axiosConfig";
import { ModuleModel } from "../types";
import { ProviderModel, ProviderVersionModel } from "../Providers/types";
import { readProviderDocument } from "../Providers/providerDocument";
import { preferProviderVersion, PublishedCandidate } from "../Providers/versionInfo";
import { compareVersionsDesc, isModuleVersion, isPrerelease, parseProviderDescription } from "./registryHelpers";

export type RegistryTab = "modules" | "providers";
export type ReleaseFilter = "all" | "stable" | "prerelease" | "unpublished";

type Entry = {
  id: string;
  name: string;
  description: string;
  source: string;
  version?: string;
};

export type ModuleEntry = Entry & {
  kind: "module";
  provider: string;
  downloads: number;
  updated?: string;
};

export type ProviderEntry = Entry & {
  kind: "provider";
  origin: "Custom" | "Imported" | "Manual";
  namespace?: string;
  repository?: { url: string; label: string };
  platforms: number;
  deprecated: boolean;
};

export type RegistryEntry = ModuleEntry | ProviderEntry;
export type Catalogue = { organization: string; items: RegistryEntry[] };

type Resource = ModuleModel | ProviderModel | ProviderVersionModel;
type OrganizationResponse = {
  data: { attributes: { name: string } };
  included?: Resource[];
};

function modules(organization: string, included: Resource[]): ModuleEntry[] {
  return included
    .filter((record): record is ModuleModel => record.type === "module")
    .map(({ id, attributes }) => ({
      id,
      kind: "module",
      name: attributes.name,
      description: attributes.description ?? "",
      source: `${organization}/${attributes.name}/${attributes.provider}`,
      version: isModuleVersion(attributes.latestVersion) ? attributes.latestVersion : undefined,
      provider: attributes.provider,
      downloads: attributes.downloadQuantity ?? 0,
      updated:
        attributes.updatedDate && Number.isFinite(Date.parse(attributes.updatedDate))
          ? attributes.updatedDate
          : undefined,
    }));
}

function isVersion(item: Resource): item is ProviderVersionModel {
  return item.type === "version";
}

function providers(organization: string, included: Resource[]): ProviderEntry[] {
  const providers = new Map(
    included.filter((item): item is ProviderModel => item.type === "provider").map((p) => [p.id, p.attributes])
  );
  const latest = new Map<string, PublishedCandidate>();
  for (const item of included) {
    if (!isVersion(item)) continue;
    const providerId = item.relationships?.provider?.data?.id;
    if (!providerId) continue;
    const provider = providers.get(providerId);
    const release = { ...item.attributes, platforms: item.relationships?.implementation?.data ?? [] };
    if (provider && preferProviderVersion(provider, release, latest.get(providerId))) latest.set(providerId, release);
  }

  return Array.from(providers, ([id, provider]) => {
    const { text, source } = parseProviderDescription(provider.description ?? "");
    const version = latest.get(id);
    return {
      id,
      kind: "provider",
      name: provider.name,
      description: text,
      source: `${organization.toLowerCase()}/${provider.name}`,
      namespace: provider.registryNamespace,
      origin: provider.hosted ? "Custom" : provider.imported ? "Imported" : "Manual",
      repository: source,
      version: version?.versionNumber,
      platforms: version?.platforms.length ?? 0,
      deprecated: version?.status === "deprecated",
    };
  });
}

// The direct Elide collections silently stop at 500 and their permission checks
// disallow paging. The organization include returns all visible relationships.
// Read only the current tab. Platform IDs are enough to pick the same release as Details.
export async function fetchCatalogue(
  orgId: string,
  tab: RegistryTab,
  { signal, hasCachedTab }: { signal: AbortSignal; hasCachedTab: boolean }
): Promise<Catalogue> {
  // Report an initial outage globally. Once a tab has loaded, a failed read must leave it available.
  const client = hasCachedTab ? axiosAuxiliary : axiosInstance;
  const path = `organization/${orgId}`;
  const config = { signal, ...(hasCachedTab && { auxClass: "registry-catalogue" }) };
  const providerInclude = { include: "provider.version", "fields[organization]": "name" };
  const { data } =
    tab === "modules"
      ? await client.get<OrganizationResponse>(path, {
          ...config,
          params: {
            include: "module",
            "fields[organization]": "name",
            "fields[module]": "name,description,provider,latestVersion,downloadQuantity,updatedDate",
          },
        })
      : await readProviderDocument<OrganizationResponse>(
          client,
          path,
          config,
          {
            ...providerInclude,
            "fields[provider]": "name,description,hosted,imported,registryNamespace",
            "fields[version]": "versionNumber,status,verified,provider,implementation",
          },
          {
            ...providerInclude,
            "fields[provider]": "name,description,imported,registryNamespace",
            "fields[version]": "versionNumber,status,provider,implementation",
          }
        );
  const organization = data.data.attributes.name;
  const included = data.included ?? [];
  return {
    organization,
    items: tab === "modules" ? modules(organization, included) : providers(organization, included),
  };
}

export function releaseFilter(item: RegistryEntry): Exclude<ReleaseFilter, "all"> {
  if (!item.version) return "unpublished";
  return isPrerelease(item.version) ? "prerelease" : "stable";
}

export function sourceFilter(item: RegistryEntry) {
  return item.kind === "module" ? item.provider : item.origin;
}

export function matchesSearch(item: RegistryEntry, query: string) {
  if (!query) return true;
  const metadata =
    item.kind === "module" ? item.provider : [item.origin, item.namespace, item.repository?.label].join(" ");
  return [item.source, item.description, item.version, metadata].some((field) => field?.toLowerCase().includes(query));
}

export function sortOptions(tab: RegistryTab) {
  return [
    { value: "name", label: "Name A–Z" },
    { value: "-name", label: "Name Z–A" },
    { value: "-version", label: "Highest version" },
    { value: "version", label: "Lowest version" },
    ...(tab === "modules"
      ? [
          { value: "provider", label: "Provider A–Z" },
          { value: "-provider", label: "Provider Z–A" },
          { value: "-downloads", label: "Most downloads" },
          { value: "downloads", label: "Fewest downloads" },
          { value: "-updated", label: "Recently updated" },
          { value: "updated", label: "Least recently updated" },
        ]
      : [
          { value: "-platforms", label: "Most platforms" },
          { value: "platforms", label: "Fewest platforms" },
        ]),
  ];
}

const byName = new Intl.Collator(undefined, { numeric: true, sensitivity: "base" });
export function compareEntries(a: RegistryEntry, b: RegistryEntry, sort: string) {
  const direction = sort.startsWith("-") ? -1 : 1;
  const field = sort.replace(/^-/, "");
  let order = 0;
  if (field === "name") order = byName.compare(a.name, b.name);
  if (field === "version") {
    if (!a.version !== !b.version) return a.version ? -1 : 1;
    if (a.version && b.version) order = compareVersionsDesc(b.version, a.version);
  }
  if (a.kind === "module" && b.kind === "module") {
    if (field === "downloads") order = a.downloads - b.downloads;
    if (field === "provider") order = byName.compare(a.provider, b.provider);
    if (field === "updated") {
      if (!a.updated !== !b.updated) return a.updated ? -1 : 1;
      if (a.updated && b.updated) order = Date.parse(a.updated) - Date.parse(b.updated);
    }
  }
  if (field === "platforms" && a.kind === "provider" && b.kind === "provider") order = a.platforms - b.platforms;
  return direction * order || byName.compare(a.source, b.source) || a.id.localeCompare(b.id);
}
