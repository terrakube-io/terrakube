export function isPreviewBaseVersion(value: string): boolean {
  const parts = value.split(".");
  return parts.length === 3 && parts.every((part) => /^(0|[1-9][0-9]{0,8})$/.test(part));
}

export function isPreviewLabel(value: string): boolean {
  return /^[a-z][a-z0-9-]{0,23}$/.test(value) && !value.endsWith("-");
}

export function isPreviewCommit(value: string): boolean {
  return /^[0-9a-f]{40}$/.test(value);
}

export function previewVersion(baseVersion: string, label: string, commit: string): string | undefined {
  if (!isPreviewBaseVersion(baseVersion) || !isPreviewLabel(label) || !isPreviewCommit(commit)) return undefined;
  const version = `${baseVersion}-preview.${label}.g${commit.slice(0, 12)}`;
  return version.length <= 64 ? version : undefined;
}
