import axiosInstance from "@/config/axiosConfig";
import { getProvider } from "../providerService";

jest.mock("@/config/axiosConfig", () => ({
  __esModule: true,
  default: { get: jest.fn() },
  axiosRegistry: { get: jest.fn() },
}));

const get = axiosInstance.get as jest.Mock;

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
