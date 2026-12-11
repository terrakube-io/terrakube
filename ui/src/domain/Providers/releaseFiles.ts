// Release file names as provider release tooling writes them (research D15, publish-api.md).
const OPERATING_SYSTEMS = [
  "aix",
  "darwin",
  "dragonfly",
  "freebsd",
  "illumos",
  "linux",
  "netbsd",
  "openbsd",
  "solaris",
  "windows",
];
const ARCHITECTURES = [
  "386",
  "amd64",
  "arm",
  "arm64",
  "loong64",
  "mips",
  "mips64",
  "mips64le",
  "mipsle",
  "ppc64",
  "ppc64le",
  "riscv64",
  "s390x",
];

export type ReleaseRole = "checksums" | "signature" | "manifest" | "package";

export type ReleaseFileName = {
  provider: string;
  version: string;
  role: ReleaseRole;
  os?: string;
  arch?: string;
};

const NAME = "[a-z0-9](?:[a-z0-9-]{0,30}[a-z0-9])?";
const VERSION = "\\d+\\.\\d+\\.\\d+(?:-[0-9A-Za-z.-]+)?(?:\\+[0-9A-Za-z.-]+)?";
const RELEASE_FILE = new RegExp(
  `^terraform-provider-(${NAME})_(${VERSION})_(?:(SHA256SUMS)|(SHA256SUMS\\.sig)|(manifest\\.json)|([a-z0-9]+)_([a-z0-9]+)\\.zip)$`
);

const ROLE_ORDER: Record<ReleaseRole, number> = { checksums: 0, signature: 1, manifest: 2, package: 3 };

export const releaseFileName = (provider: string, version: string, suffix: string) =>
  `terraform-provider-${provider}_${version}_${suffix}`;

export function parseReleaseFileName(name: string): ReleaseFileName | null {
  const match = RELEASE_FILE.exec(name);
  if (!match) return null;
  const [, provider, version, checksums, signature, manifest, os, arch] = match;
  if (checksums) return { provider, version, role: "checksums" };
  if (signature) return { provider, version, role: "signature" };
  if (manifest) return { provider, version, role: "manifest" };
  if (!OPERATING_SYSTEMS.includes(os) || !ARCHITECTURES.includes(arch)) return null;
  return { provider, version, role: "package", os, arch };
}

export type ReleaseUploadPlan<T> = {
  // The version the files belong to, when they agree on one.
  version?: string;
  // The files in upload order: checksums file, signature, manifest, packages.
  files: T[];
  errors: string[];
  hasManifest: boolean;
};

type PlanOptions = {
  providerName: string;
  // Set when platforms are added to an existing version: every file must be for it.
  version?: string;
  // A verified version already has its checksums file and signature, so packages alone are enough.
  verified?: boolean;
};

/** Checks that the chosen files make one upload of one version of this provider, and orders them. */
export function planReleaseUpload<T extends { name: string }>(
  files: T[],
  { providerName, version, verified }: PlanOptions
): ReleaseUploadPlan<T> {
  const errors: string[] = [];
  const parsed: { file: T; name: ReleaseFileName }[] = [];
  const seen = new Set<string>();

  for (const file of files) {
    if (seen.has(file.name)) {
      errors.push(`${file.name} is chosen more than once.`);
      continue;
    }
    seen.add(file.name);
    const name = parseReleaseFileName(file.name);
    if (!name) {
      errors.push(
        `${file.name} is not a release file. Expected ${releaseFileName(providerName, "{version}", "SHA256SUMS")}, ` +
          `its .sig, ${releaseFileName(providerName, "{version}", "manifest.json")}, or ` +
          `${releaseFileName(providerName, "{version}", "{os}_{arch}.zip")}.`
      );
      continue;
    }
    if (name.provider !== providerName) {
      errors.push(`${file.name} belongs to provider ${name.provider}, not ${providerName}.`);
      continue;
    }
    parsed.push({ file, name });
  }

  const versions = [...new Set(parsed.map((p) => p.name.version))];
  if (versions.length > 1) {
    errors.push(`The files are for more than one version (${versions.join(", ")}). Upload one version at a time.`);
  } else if (version && versions.length === 1 && versions[0] !== version) {
    errors.push(`The files are for version ${versions[0]}, but you are adding platforms to version ${version}.`);
  }

  const releaseVersion = versions.length === 1 ? versions[0] : undefined;
  if (releaseVersion && !verified && errors.length === 0) {
    const roles = new Set(parsed.map((p) => p.name.role));
    if (!roles.has("checksums")) {
      errors.push(`${releaseFileName(providerName, releaseVersion, "SHA256SUMS")} is missing.`);
    }
    if (!roles.has("signature")) {
      errors.push(`${releaseFileName(providerName, releaseVersion, "SHA256SUMS.sig")} is missing.`);
    }
  }

  const ordered = [...parsed].sort(
    (a, b) => ROLE_ORDER[a.name.role] - ROLE_ORDER[b.name.role] || a.file.name.localeCompare(b.file.name)
  );
  return {
    version: releaseVersion,
    files: ordered.map((p) => p.file),
    errors,
    hasManifest: parsed.some((p) => p.name.role === "manifest"),
  };
}
