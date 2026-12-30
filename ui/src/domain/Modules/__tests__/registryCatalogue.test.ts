import { compareEntries, type ModuleEntry, type ProviderEntry, releaseFilter } from "../registryCatalogue";

const moduleEntry = (name: string, version?: string, updated?: string): ModuleEntry => ({
  id: name,
  name,
  source: "acme/" + name + "/aws",
  provider: "aws",
  kind: "module",
  downloads: 0,
  description: "",
  version,
  updated,
});

describe("registry order", () => {
  const modules = [
    moduleEntry("network-2", "1.9.1", "2026-01-01T00:00:00Z"),
    moduleEntry("network-10", "1.10.0", "2025-01-01T00:00:00Z"),
    moduleEntry("pending"),
  ];
  it.each([
    ["name", ["network-2", "network-10", "pending"]],
    ["-version", ["network-10", "network-2", "pending"]],
    ["version", ["network-2", "network-10", "pending"]],
    ["-updated", ["network-2", "network-10", "pending"]],
    ["updated", ["network-10", "network-2", "pending"]],
  ] as const)("orders by %s and keeps missing values last", (field, expected) => {
    expect([...modules].sort((a, b) => compareEntries(a, b, field)).map((item) => item.name)).toEqual(expected);
  });

  it("breaks ties consistently for modules with the same name on different providers", () => {
    const aws = modules[0];
    const azure = { ...aws, id: "other", provider: "azurerm", source: "acme/network-2/azurerm" };
    expect([azure, aws].sort((a, b) => compareEntries(a, b, "-downloads"))).toEqual([aws, azure]);
    expect([aws, azure].sort((a, b) => compareEntries(a, b, "-provider"))).toEqual([azure, aws]);
  });

  it("orders providers by the number of packages for the selected release", () => {
    const first: ProviderEntry = {
      id: "1",
      name: "test",
      origin: "Custom",
      deprecated: false,
      source: "acme/test",
      kind: "provider",
      version: "1.0.0",
      platforms: 2,
      description: "",
    };
    const second = { ...first, id: "2", name: "edge", source: "acme/edge", platforms: 4 };
    expect([first, second].sort((a, b) => compareEntries(a, b, "-platforms"))).toEqual([second, first]);
  });

  it("distinguishes prereleases and hyphens in build metadata", () => {
    expect(releaseFilter(moduleEntry("app", "1.0.0+eu-west.1"))).toBe("stable");
    expect(releaseFilter(moduleEntry("app", "2.0.0-preview.test.g123456789abc"))).toBe("prerelease");
    expect(releaseFilter(moduleEntry("app"))).toBe("unpublished");
  });
});
