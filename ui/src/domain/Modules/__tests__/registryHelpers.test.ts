import {
  compareDefaultVersions,
  compareVersionsDesc,
  isModuleVersion,
  isPrerelease,
  moduleBlockLabel,
  parseProviderDescription,
  registryHostname,
} from "../registryHelpers";

describe("moduleBlockLabel", () => {
  it.each([
    ["network", "network"],
    ["network-vpc", "network-vpc"],
    ["123-network", "module_123-network"],
    ["internal.network", "internal_network"],
    ["vpc/private", "vpc_private"],
    ["", "registry_module"],
  ])("generates a valid local HCL label for %s", (name, label) => {
    expect(moduleBlockLabel(name)).toBe(label);
  });
});

describe("registryHostname", () => {
  const previous = window._env_;
  afterEach(() => {
    window._env_ = previous;
  });

  it.each([
    ["https://registry.example.com:8443/registry", "registry.example.com:8443"],
    ["https://registry.example.com:443/terraform", "registry.example.com"],
  ])("preserves custom registry ports and omits discovery paths for %s", (address, host) => {
    window._env_ = { ...previous, REACT_APP_REGISTRY_URI: address };
    expect(registryHostname()).toBe(host);
  });
});

describe("parseProviderDescription", () => {
  it("keeps words containing source and only removes the label next to a link", () => {
    expect(
      parseProviderDescription("Azure subscriptions and resource groups. Source: https://github.com/acme/x").text
    ).toBe("Azure subscriptions and resource groups.");
    expect(parseProviderDescription("Open source https://github.com/acme/x").text).toBe("Open source");
    expect(parseProviderDescription("Source HTTPS://github.com/acme/x").source?.label).toBe("acme/x");
    expect(parseProviderDescription("Source control for resources").text).toBe("Source control for resources");
  });
  it("uses the labelled repository even when the documentation link comes first", () => {
    expect(
      parseProviderDescription("Docs at https://docs.example.com/x. Source: https://github.com/org/repo.git")
    ).toEqual({
      text: "Docs at https://docs.example.com/x.",
      source: { url: "https://github.com/org/repo", label: "org/repo" },
    });
  });

  it("keeps a description with an unlabelled repository link readable", () => {
    expect(parseProviderDescription("Storage resources. https://git.example.org/cloud/storage")).toEqual({
      text: "Storage resources.",
      source: { url: "https://git.example.org/cloud/storage", label: "cloud/storage" },
    });
  });

  it("drops a .git suffix so links built on the URL resolve", () => {
    expect(parseProviderDescription("Source: https://github.com/acme/terraform-provider-x.git").source).toEqual({
      url: "https://github.com/acme/terraform-provider-x",
      label: "acme/terraform-provider-x",
    });
  });
});

describe("isModuleVersion", () => {
  it("applies the API's integer bounds to each component", () => {
    expect(isModuleVersion("2147483647.2147483647.2147483647")).toBe(true);
    expect(isModuleVersion("2147483648.1.1")).toBe(false);
    expect(isModuleVersion("1.2147483648.1")).toBe(false);
    expect(isModuleVersion("1.1.2147483648")).toBe(false);
  });

  it("breaks precedence ties by spelling in either input order", () => {
    const releases = ["1.0.0", "1.0.0+build-a", "1.0.0+build-b", "v1.0.0"];
    expect([...releases].sort(compareDefaultVersions)).toEqual(releases);
    expect([...releases].reverse().sort(compareDefaultVersions)).toEqual(releases);
  });

  it.each([null, "", "Version pending", "branch/x", "v1.02.0", "1.2.0-rc..1", "1.0.0-rc.01", "1.0.0+"])(
    "rejects an unusable version %s",
    (value) => {
      expect(isModuleVersion(value)).toBe(false);
    }
  );

  it.each(["1.0.0", "1.0.0-rc.10", "1.2.0+build.001", "2.0.0-preview.pr42.g1234+linux-amd64"])(
    "keeps version %s",
    (value) => {
      expect(isModuleVersion(value)).toBe(true);
    }
  );
});

describe("compareVersionsDesc", () => {
  it("ignores build metadata, including dashes in the build name", () => {
    expect(compareVersionsDesc("1.2.3+linux-amd64", "1.2.3+mac")).toBe(0);
    expect(isPrerelease("1.2.3+linux-amd64")).toBe(false);
    expect(isPrerelease("1.2.3-dev.10+build")).toBe(true);
  });

  it("compares prerelease identifiers in SemVer order, independently of display locale", () => {
    const suffixes = ["alpha.1", "alpha", "alpha.A", "alpha.a", "alpha.11", "alpha.2"];
    expect(suffixes.map((v) => "1.0.0-" + v).sort(compareVersionsDesc)).toEqual(
      ["alpha.a", "alpha.A", "alpha.11", "alpha.2", "alpha.1", "alpha"].map((v) => "1.0.0-" + v)
    );
  });

  it("keeps previews selectable without recommending one over a stable release", () => {
    expect(["2.0.0-preview.1", "1.2.0", "2.0.0-preview.2", "1.10.0"].sort(compareDefaultVersions)).toEqual([
      "1.10.0",
      "1.2.0",
      "2.0.0-preview.2",
      "2.0.0-preview.1",
    ]);
  });

  it("sorts newest first, numerically, with releases before their pre-releases", () => {
    expect(["1.9.0", "v1.10.0", "2.0.0-beta.2", "2.0.0", "2.0.0-beta.10"].sort(compareVersionsDesc)).toEqual([
      "2.0.0",
      "2.0.0-beta.10",
      "2.0.0-beta.2",
      "v1.10.0",
      "1.9.0",
    ]);
  });
});
