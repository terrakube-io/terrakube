import { CloudOutlined } from "@ant-design/icons";
import { FaAws, FaGoogle } from "@/config/iconList";
import { VscAzure } from "react-icons/vsc";

export const REGISTRY_ADDRESS_MISSING = "Ask your administrator to configure the registry address.";

// Logos take the text color of their tile so they stay visible in both themes.
export function providerIcon(provider?: string) {
  switch (provider?.toLowerCase()) {
    case "azurerm":
    case "azure":
      return <VscAzure />;
    case "aws":
      return <FaAws />;
    case "google":
    case "gcp":
      return <FaGoogle />;
    default:
      return <CloudOutlined />;
  }
}

// Registry names may start with digits or contain dots. HCL requires an identifier for the
// local block label. Keep the actual registry address and submodule path unchanged.
export function moduleBlockLabel(name: string): string {
  const label = name.replace(/[^A-Za-z0-9_-]+/g, "_");
  if (!label || /^_+$/.test(label)) return "registry_module";
  return /^[A-Za-z_]/.test(label) ? label : `module_${label}`;
}

export function registryHostname(fallback = "registry.example.com"): string {
  try {
    const uri = new URL(window._env_.REACT_APP_REGISTRY_URI);
    return uri.protocol === "https:" || uri.protocol === "http:" ? uri.host : fallback;
  } catch {
    return fallback;
  }
}

// Let long addresses wrap after the host without changing the copied source.
export function renderRegistryAddress(address: string) {
  const path = address.indexOf("/") + 1;
  return (
    <code>
      {address.slice(0, path)}
      <wbr />
      {address.slice(path)}
    </code>
  );
}

/**
 * Imported providers store their repository in the description ("Source: https://github.com/owner/repo").
 * Returns the description without it, and the URL with its owner/repo label.
 */
export function parseProviderDescription(description = "") {
  const match =
    description.match(/(?:\bSource:\s*|^Source\s+)(https?:\/\/\S+)/i) ?? description.match(/(https?:\/\/\S+)/i);
  const text = (match ? description.replace(match[0], "") : description).trim();
  // A clone URL ("…/repo.git") is not a page; links such as "/issues" are built on top of it.
  const url = match?.[1].replace(/\/+$/, "").replace(/\.git$/, "");
  let label = "";
  if (url) {
    try {
      label = new URL(url).pathname.replace(/^\//, "");
    } catch {
      /* invalid URL – show none */
    }
  }
  return { text, source: url && label ? { url, label } : undefined };
}

export const isPrerelease = (version: string) => version.split("+", 1)[0].includes("-");

export const versionLabel = (version: string) => (isPrerelease(version) ? `${version} (prerelease)` : version);

// A numeric dropdown width keeps Ant Design's virtual list enabled for large catalogues.
export const versionSelectProps = {
  "aria-label": "Version",
  showSearch: true,
  popupMatchSelectWidth: 360,
  classNames: { popup: { root: "registry-version-options" } },
};

// Older records may contain a branch name, an empty version or an invalid tag. Only
// offer a version the CLI can select. Build identifiers may have leading zeros.
export function isModuleVersion(version: unknown): version is string {
  if (typeof version !== "string") return false;
  const value = version.replace(/^v/, "");
  // Only the module parser stores major, minor and patch as signed 32-bit integers.
  return (
    isRegistryVersion(value) &&
    value
      .split(/[-+]/, 1)[0]
      .split(".")
      .every((part) => Number(part) <= 2147483647)
  );
}

export function isRegistryVersion(version: unknown): version is string {
  if (typeof version !== "string") return false;
  const parts = /^(\d+\.\d+\.\d+)(?:-([A-Za-z0-9.-]+))?(?:\+([A-Za-z0-9.-]+))?$/.exec(version);
  if (!parts) return false;
  const [, core, pre, build] = parts;
  const identifiers = [...core.split("."), ...(pre?.split(".") ?? [])];
  return identifiers.every((part) => part && !/^0\d+$/.test(part)) && !build?.split(".").includes("");
}

// SemVer compares numeric identifiers as numbers, before other identifiers. Use digit
// counts to preserve precision, and compare text in ASCII order regardless of browser locale.
function compareIdentifier(a: string, b: string): number {
  if (a === b) return 0;
  const numericA = /^\d+$/.test(a);
  const numericB = /^\d+$/.test(b);
  if (numericA !== numericB) return numericA ? -1 : 1;
  if (numericA && a.length !== b.length) return a.length - b.length;
  return a < b ? -1 : 1;
}

function compareParts(a: string, b: string): number {
  const left = a.split(".");
  const right = b.split(".");
  for (let i = 0; i < Math.min(left.length, right.length); i++) {
    const order = compareIdentifier(left[i], right[i]);
    if (order) return order;
  }
  return left.length - right.length;
}

/** Newest first. Ignore a leading v and build metadata when comparing registry versions. */
export function compareVersionsDesc(a: string, b: string): number {
  const [coreA, preA] = a.replace(/^v/, "").split("+", 1)[0].split(/-(.*)/);
  const [coreB, preB] = b.replace(/^v/, "").split("+", 1)[0].split(/-(.*)/);
  const byCore = compareParts(coreB, coreA);
  if (byCore !== 0 || preA === preB) return byCore;
  if (!preA) return -1;
  if (!preB) return 1;
  return compareParts(preB, preA);
}

/** The install default prefers stable releases, even if a preview targets a newer major. */
export function compareDefaultVersions(a: string, b: string): number {
  // Break precedence ties by spelling, independently of database order.
  return (
    Number(isPrerelease(a)) - Number(isPrerelease(b)) || compareVersionsDesc(a, b) || (a === b ? 0 : a < b ? -1 : 1)
  );
}
