import axiosInstance, { axiosAuxiliary } from "@/config/axiosConfig";
import { findVersion, getProvider, updateVersionProtocols, uploadReleaseFile } from "../providerService";

jest.mock("@/config/axiosConfig", () => ({
  __esModule: true,
  default: { get: jest.fn() },
  axiosRegistry: { get: jest.fn() },
  axiosAuxiliary: { get: jest.fn(), patch: jest.fn(), put: jest.fn() },
}));

const get = axiosInstance.get as jest.Mock;

describe("publish requests", () => {
  it("reports sent bytes without rounding an unfinished upload up to 100%", async () => {
    const progress = jest.fn();
    const file = new File(["x".repeat(1000)], "terraform-provider-internal_1.0.0_linux_amd64.zip");
    (axiosAuxiliary.put as jest.Mock).mockImplementationOnce(async (_url, _file, { onUploadProgress }) => {
      onUploadProgress({ loaded: 250 });
      onUploadProgress({ loaded: 999, total: 1000 });
      onUploadProgress({ loaded: 1000, total: 1000 });
      return { data: { data: { result: "published" } } };
    });
    await uploadReleaseFile("acme", "internal", "1.0.0", file, progress);
    expect(progress.mock.calls).toEqual([[25], [99], [100]]);
  });

  it("keeps errors local, forwards cancellation and only accepts the requested version", async () => {
    const signal = new AbortController().signal;
    (axiosAuxiliary.get as jest.Mock).mockResolvedValue({
      data: { data: [{ id: "v0", attributes: { versionNumber: "1.0.0", protocols: "5.0" } }] },
    });
    expect(await findVersion("o1", "p1", "1.1.0", signal)).toBeUndefined();
    expect(await findVersion("o1", "p1", "1.0.0", signal)).toEqual({ id: "v0", protocols: "5.0" });
    expect(axiosAuxiliary.get).toHaveBeenCalledWith(
      "organization/o1/provider/p1/version",
      expect.objectContaining({ signal })
    );
    await updateVersionProtocols("o1", "p1", "v0", "6.0", signal);
    expect(axiosAuxiliary.patch).toHaveBeenCalledWith(
      "organization/o1/provider/p1/version/v0",
      expect.anything(),
      expect.objectContaining({ signal })
    );
    const file = new File(["bytes"], "terraform-provider-internal_1.0.0_linux_amd64.zip");
    (axiosAuxiliary.put as jest.Mock).mockResolvedValue({ data: { data: { result: "published" } } });
    expect(await uploadReleaseFile("acme", "internal", "1.0.0", file, undefined, signal)).toEqual({
      result: "published",
    });
    expect(axiosAuxiliary.put).toHaveBeenCalledWith(
      expect.stringContaining("/organization/acme/provider/internal/version/1.0.0/file/"),
      file,
      expect.objectContaining({ signal })
    );
  });
});

describe("getProvider", () => {
  beforeEach(() => get.mockResolvedValue({ data: { data: { id: "p1", type: "provider", attributes: {} } } }));

  // Elide returns no attributes or relationships for a type that fields[...] leaves out once any type is listed,
  // so every type of the response is listed, with the relationships the page reads.
  it("lists the fields of every type it includes", async () => {
    await getProvider("org1", "p1");

    const params = get.mock.calls[0][1].params as Record<string, string>;
    const included = ["provider", ...params.include.split(",").map((path) => path.split(".").pop() as string)];
    const types: Record<string, string> = {
      provider: "provider",
      version: "version",
      implementation: "implementation",
      signingKey: "provider_signing_key",
    };
    for (const relationship of included) {
      expect(params[`fields[${types[relationship]}]`]).toBeTruthy();
    }
    expect(params["fields[provider]"].split(",")).toEqual(expect.arrayContaining(["name", "hosted", "version"]));
    expect(params["fields[version]"].split(",")).toEqual(
      expect.arrayContaining(["versionNumber", "status", "implementation", "signingKey", "documentation"])
    );
  });
});
