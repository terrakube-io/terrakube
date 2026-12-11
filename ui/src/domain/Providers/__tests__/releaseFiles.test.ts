import { parseReleaseFileName, planReleaseUpload } from "../releaseFiles";

const file = (name: string) => ({ name });
const names = (files: { name: string }[]) => files.map((f) => f.name);

describe("parseReleaseFileName", () => {
  it("reads the provider, version, and role from standard release names", () => {
    expect(parseReleaseFileName("terraform-provider-internal_1.0.0_SHA256SUMS")).toEqual({
      provider: "internal",
      version: "1.0.0",
      role: "checksums",
    });
    expect(parseReleaseFileName("terraform-provider-internal_1.0.0_SHA256SUMS.sig")).toMatchObject({
      role: "signature",
    });
    expect(parseReleaseFileName("terraform-provider-internal_1.0.0_manifest.json")).toMatchObject({
      role: "manifest",
    });
    expect(parseReleaseFileName("terraform-provider-my-cloud_2.1.0-beta.1_linux_amd64.zip")).toEqual({
      provider: "my-cloud",
      version: "2.1.0-beta.1",
      role: "package",
      os: "linux",
      arch: "amd64",
    });
  });

  it("rejects names that are not release files", () => {
    expect(parseReleaseFileName("terraform-provider-internal_v1.0.0_SHA256SUMS")).toBeNull();
    expect(parseReleaseFileName("internal_1.0.0_linux_amd64.zip")).toBeNull();
    expect(parseReleaseFileName("terraform-provider-internal_1.0.0_plan9_amd64.zip")).toBeNull();
    expect(parseReleaseFileName("README.md")).toBeNull();
  });
});

describe("planReleaseUpload", () => {
  const release = [
    "terraform-provider-internal_1.0.0_linux_amd64.zip",
    "terraform-provider-internal_1.0.0_manifest.json",
    "terraform-provider-internal_1.0.0_darwin_arm64.zip",
    "terraform-provider-internal_1.0.0_SHA256SUMS.sig",
    "terraform-provider-internal_1.0.0_SHA256SUMS",
  ].map(file);

  it("orders the files checksums file, signature, manifest, packages", () => {
    const plan = planReleaseUpload(release, { providerName: "internal" });
    expect(plan.errors).toEqual([]);
    expect(plan.version).toBe("1.0.0");
    expect(plan.hasManifest).toBe(true);
    expect(names(plan.files)).toEqual([
      "terraform-provider-internal_1.0.0_SHA256SUMS",
      "terraform-provider-internal_1.0.0_SHA256SUMS.sig",
      "terraform-provider-internal_1.0.0_manifest.json",
      "terraform-provider-internal_1.0.0_darwin_arm64.zip",
      "terraform-provider-internal_1.0.0_linux_amd64.zip",
    ]);
  });

  it("reports files of another provider", () => {
    const plan = planReleaseUpload([...release, file("terraform-provider-other_1.0.0_linux_arm64.zip")], {
      providerName: "internal",
    });
    expect(plan.errors).toEqual([expect.stringContaining("terraform-provider-other_1.0.0_linux_arm64.zip")]);
    expect(plan.errors[0]).toContain("internal");
  });

  it("reports mixed versions", () => {
    const plan = planReleaseUpload([...release, file("terraform-provider-internal_1.1.0_linux_arm64.zip")], {
      providerName: "internal",
    });
    expect(plan.errors).toEqual([expect.stringMatching(/more than one version.*1\.0\.0.*1\.1\.0/)]);
  });

  it("reports a name that is not a release file", () => {
    const plan = planReleaseUpload([...release, file("notes.txt")], { providerName: "internal" });
    expect(plan.errors).toEqual([expect.stringContaining("notes.txt")]);
  });

  it("reports a missing checksums file and a missing signature for a new version", () => {
    const packagesOnly = release.filter((f) => f.name.endsWith(".zip"));
    const plan = planReleaseUpload(packagesOnly, { providerName: "internal" });
    expect(plan.errors).toEqual([
      expect.stringContaining("terraform-provider-internal_1.0.0_SHA256SUMS is missing"),
      expect.stringContaining("terraform-provider-internal_1.0.0_SHA256SUMS.sig is missing"),
    ]);

    const noSignature = planReleaseUpload(
      release.filter((f) => !f.name.endsWith(".sig")),
      { providerName: "internal" }
    );
    expect(noSignature.errors).toEqual([expect.stringContaining("SHA256SUMS.sig is missing")]);
  });

  it("accepts only packages when adding platforms to a verified version", () => {
    const plan = planReleaseUpload([file("terraform-provider-internal_1.0.0_windows_amd64.zip")], {
      providerName: "internal",
      version: "1.0.0",
      verified: true,
    });
    expect(plan.errors).toEqual([]);
    expect(plan.hasManifest).toBe(false);
  });

  it("reports files for another version than the one platforms are added to", () => {
    const plan = planReleaseUpload([file("terraform-provider-internal_1.1.0_windows_amd64.zip")], {
      providerName: "internal",
      version: "1.0.0",
      verified: true,
    });
    expect(plan.errors).toEqual([expect.stringContaining("1.0.0")]);
  });

  it("reports the same file chosen twice", () => {
    const plan = planReleaseUpload([...release, file("terraform-provider-internal_1.0.0_linux_amd64.zip")], {
      providerName: "internal",
    });
    expect(plan.errors).toEqual([expect.stringContaining("more than once")]);
  });
});
