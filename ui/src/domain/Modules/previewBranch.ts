export function isPreviewBranch(value: string): boolean {
  return (
    /^[a-zA-Z0-9][a-zA-Z0-9_./-]{0,127}$/.test(value) &&
    !value.startsWith("refs/") &&
    !value.includes("..") &&
    !value.includes("//") &&
    !value.includes("/.") &&
    !value.endsWith("/") &&
    !value.endsWith(".") &&
    !value.split("/").some((part) => part.endsWith(".lock"))
  );
}
