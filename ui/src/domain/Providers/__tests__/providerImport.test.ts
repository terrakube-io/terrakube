import { axiosAuxiliary } from "@/config/axiosConfig";
import { getPublicProvider, importProvider, listProvidersForImport, UnconfirmedImport } from "../providerService";

jest.mock("@/config/axiosConfig", () => ({
  __esModule: true,
  default: {},
  axiosRegistry: { get: jest.fn() },
  axiosAuxiliary: { get: jest.fn(), post: jest.fn() },
}));

describe("provider imports", () => {
  const get = axiosAuxiliary.get as jest.Mock;
  const post = axiosAuxiliary.post as jest.Mock;
  const platforms = [
    { os: "linux", arch: "amd64" },
    { os: "darwin", arch: "arm64" },
  ];
  const download = {
    os: "linux",
    arch: "amd64",
    filename: "example.zip",
    download_url: "https://example.org/download.zip",
    shasum: "1".repeat(64),
    shasums_url: "https://example.org/SHA256SUMS",
    shasums_signature_url: "https://example.org/SHA256SUMS.sig",
    signing_keys: { gpg_public_keys: [{ ascii_armor: "public-key", trust_signature: "x".repeat(100) }] },
  };
  const runImport = (available = platforms) =>
    importProvider("org-1", "vendor", "example", "2.0.0", undefined, {
      versions: [{ version: "2.0.0", protocols: ["5.0", "6.0"], platforms: available }],
    });

  beforeEach(() => {
    get.mockReset();
    post.mockReset();
  });

  it("writes the provider and platforms in one request and uses the server-assigned IDs", async () => {
    get.mockResolvedValueOnce({ data: download }).mockRejectedValueOnce(new Error("unavailable"));
    post.mockResolvedValueOnce({
      data: {
        "atomic:results": [
          { data: { id: "provider-id", type: "provider" } },
          { data: { id: "version-id", type: "version" } },
          { data: { id: "linux-id", type: "implementation" } },
        ],
      },
    });
    const result = await runImport([...platforms, ...platforms]);
    expect(result.provider.id).toBe("provider-id");
    expect(result.version.id).toBe("version-id");
    expect(result.missingPlatforms).toEqual(["darwin/arm64"]);
    expect(get).toHaveBeenCalledTimes(2);
    expect(get).toHaveBeenCalledWith(
      expect.stringContaining("/registry/v1/providers/vendor/example/2.0.0/download/linux/amd64"),
      expect.objectContaining({ auxClass: "provider-import" })
    );
    expect(post).toHaveBeenCalledTimes(1);
    const [path, body, options] = post.mock.calls[0];
    expect(path).toBe("/operations");
    expect(options.headers.Accept).toContain("https://jsonapi.org/ext/atomic");
    const [provider, version, platform] = body["atomic:operations"];
    expect(provider.data.attributes).toMatchObject({ name: "example", imported: true, registryNamespace: "vendor" });
    expect(version.href).toBe(`/organization/org-1/provider/${provider.data.id}/version`);
    expect(version.data.attributes.protocols).toBe("5.0,6.0");
    expect(platform.href).toBe(`${version.href}/${version.data.id}/implementation`);
    expect(platform.data.attributes).toMatchObject({ os: "linux", arch: "amd64", trustSignature: "x".repeat(100) });
  });

  it("saves all five packages in a single write", async () => {
    const all = [
      { os: "linux", arch: "amd64" },
      { os: "linux", arch: "arm64" },
      { os: "darwin", arch: "amd64" },
      { os: "darwin", arch: "arm64" },
      { os: "windows", arch: "amd64" },
    ];
    all.forEach((platform) => get.mockResolvedValueOnce({ data: { ...download, ...platform } }));
    post.mockResolvedValueOnce({
      data: {
        "atomic:results": Array.from({ length: 7 }, (_, i) => ({
          data: { id: String(i), type: ["provider", "version"][i] ?? "implementation" },
        })),
      },
    });
    expect((await runImport(all)).missingPlatforms).toEqual([]);
    expect(get).toHaveBeenCalledTimes(5);
    expect(post).toHaveBeenCalledTimes(1);
    expect(post.mock.calls[0][1]["atomic:operations"]).toHaveLength(7);
  });

  it("does not create an empty provider when every package is unavailable or inconsistent", async () => {
    get.mockResolvedValueOnce({ data: { ...download, shasum: "" } }).mockResolvedValueOnce({ data: download });
    await expect(runImport()).rejects.toThrow("No platform metadata");
    expect(post).not.toHaveBeenCalled();
  });

  it("saves only the usable packages when another has no signing key", async () => {
    get.mockResolvedValueOnce({ data: download }).mockResolvedValueOnce({
      data: { ...download, ...platforms[1], signing_keys: { gpg_public_keys: [{ ascii_armor: " " }] } },
    });
    post.mockResolvedValueOnce({
      data: {
        "atomic:results": [
          { data: { id: "p", type: "provider" } },
          { data: { id: "v", type: "version" } },
          { data: { id: "i", type: "implementation" } },
        ],
      },
    });
    expect((await runImport()).missingPlatforms).toEqual(["darwin/arm64"]);
    expect(post.mock.calls[0][1]["atomic:operations"]).toHaveLength(3);
    expect(post.mock.calls[0][1]["atomic:operations"][2].data.attributes.asciiArmor).toBe("public-key");
  });

  it("keeps a failed lookup of the selected version's metadata local to the provider page", async () => {
    get.mockRejectedValueOnce(new Error("503"));
    await expect(getPublicProvider("vendor", "example", "2.0.0")).rejects.toThrow("503");
    expect(get).toHaveBeenCalledWith(expect.stringMatching(/\/registry\/v1\/providers\/vendor\/example\/2\.0\.0$/), {
      auxClass: "provider-import",
      timeout: 15000,
    });
  });

  it("looks up an unconfirmed commit without a global backend error", async () => {
    get.mockRejectedValueOnce(new Error("503"));
    await expect(listProvidersForImport("org-1")).rejects.toThrow("503");
    expect(get).toHaveBeenCalledWith("organization/org-1/provider", { auxClass: "provider-import", timeout: 15000 });
  });

  it("does not start an import when none of the advertised platforms are supported", async () => {
    await expect(runImport([{ os: "other", arch: "arm" }])).rejects.toThrow("no supported platforms");
    expect(get).not.toHaveBeenCalled();
    expect(post).not.toHaveBeenCalled();
  });

  it.each([
    { filename: "../escape.zip" },
    { download_url: "http://example.org/unsafe" },
    { shasums_url: "https://user@example.org/invalid" },
    { signing_keys: undefined },
    { signing_keys: { gpg_public_keys: [] } },
    { signing_keys: { gpg_public_keys: [{ trust_signature: "signature" }] } },
    { signing_keys: { gpg_public_keys: [{ ascii_armor: "  \n " }] } },
    { signing_keys: { gpg_public_keys: [{ ascii_armor: "public-key", key_id: "x".repeat(33) }] } },
  ])("rejects unusable package metadata before attempting a write", async (invalid) => {
    get.mockResolvedValueOnce({ data: { ...download, ...invalid } });
    await expect(runImport([platforms[0]])).rejects.toThrow("No platform metadata");
    expect(post).not.toHaveBeenCalled();
  });

  it.each([
    {},
    { data: { id: "p", type: "implementation" } },
    { data: { id: "impl", type: "version" } },
    { data: { id: " ", type: "implementation" } },
  ])("treats an incomplete or inconsistent receipt as unconfirmed", async (receipt) => {
    get.mockResolvedValueOnce({ data: download });
    post.mockResolvedValueOnce({
      data: {
        "atomic:results": [{ data: { id: "p", type: "provider" } }, { data: { id: "v", type: "version" } }, receipt],
      },
    });
    await expect(runImport([platforms[0]])).rejects.toThrow("Could not confirm");
    expect(post).toHaveBeenCalledTimes(1);
  });

  it("reports a failed atomic write and does not resend the operation", async () => {
    get.mockResolvedValueOnce({ data: download });
    post.mockRejectedValueOnce(new Error("Could not save"));
    await expect(runImport([platforms[0]])).rejects.toBeInstanceOf(UnconfirmedImport);
    expect(post).toHaveBeenCalledTimes(1);
  });
});
