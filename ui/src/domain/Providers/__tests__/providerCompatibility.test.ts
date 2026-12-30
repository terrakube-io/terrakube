import axiosInstance, { axiosAuxiliary } from "@/config/axiosConfig";
import { fetchCatalogue } from "../../Modules/registryCatalogue";
import { getProvider } from "../providerService";
import { preferredProviderVersion, readVersions } from "../versionInfo";

jest.mock("@/config/axiosConfig", () => ({
  __esModule: true,
  default: { get: jest.fn() },
  axiosAuxiliary: { get: jest.fn() },
}));

const initial = axiosInstance.get as jest.Mock;
const background = axiosAuxiliary.get as jest.Mock;
const provider = { type: "provider", id: "p", attributes: { name: "dns", imported: true, registryNamespace: "acme" } };
const platform = { type: "implementation", id: "linux" };
const release = {
  type: "version",
  id: "v1",
  attributes: { versionNumber: "1.2.3", protocols: "5.0", status: "active" },
  relationships: { provider: { data: { type: "provider", id: "p" } }, implementation: { data: [platform] } },
};
const withdrawn = { ...release, id: "v2", attributes: { versionNumber: "2.0.0", status: "removed" } };
const missingHosted = "Invalid value: provider does not contain the fields: [hosted]";
const missingVerified = "Invalid value: version does not contain the fields: [verified]";
const oldProvider =
  "Invalid value: provider does not contain the fields: [hosted, createdBy, createdDate, updatedBy, updatedDate]";

function rejected(detail: string, status = 400, method = "get") {
  return { isAxiosError: true, config: { method }, response: { status, data: { errors: [{ detail }] } } };
}

beforeEach(() => {
  jest.resetAllMocks();
});

it.each([missingHosted, missingVerified])("keeps the cached tab when the API rejects %s", async (detail) => {
  const signal = new AbortController().signal;
  background.mockRejectedValueOnce(rejected(detail)).mockResolvedValueOnce({
    data: { data: { attributes: { name: "Example" } }, included: [provider, withdrawn, release] },
  });

  const { items } = await fetchCatalogue("o", "providers", { signal, hasCachedTab: true });

  expect(items).toMatchObject([{ source: "example/dns", origin: "Imported", version: "1.2.3", platforms: 1 }]);
  expect(initial).not.toHaveBeenCalled();
  expect(background).toHaveBeenCalledTimes(2);
  expect(background).toHaveBeenLastCalledWith("organization/o", {
    signal,
    auxClass: "registry-catalogue",
    params: {
      include: "provider.version",
      "fields[organization]": "name",
      "fields[provider]": "name,description,imported,registryNamespace",
      "fields[version]": "versionNumber,status,provider,implementation",
    },
  });
});

it("reads imported platforms without requesting signing keys or entire packages from an older API", async () => {
  const signal = new AbortController().signal;
  const linux = { ...platform, attributes: { os: "linux", arch: "amd64" } };
  initial.mockRejectedValueOnce(rejected(oldProvider)).mockResolvedValueOnce({
    data: { data: provider, included: [withdrawn, release, linux] },
  });

  const { data, included } = await getProvider("o", "p", { signal });

  const versions = readVersions(included);
  expect(versions).toHaveLength(2);
  expect(preferredProviderVersion(data.attributes, versions)).toMatchObject({
    versionNumber: "1.2.3",
    platforms: [{ os: "linux", arch: "amd64" }],
  });
  expect(initial).toHaveBeenCalledTimes(2);
  expect(initial).toHaveBeenLastCalledWith("organization/o/provider/p", {
    signal,
    params: {
      include: "version,version.implementation",
      "fields[provider]": "name,description,imported,registryNamespace,version",
      "fields[version]": "versionNumber,protocols,status,deprecationMessage,implementation",
      "fields[implementation]": "os,arch",
    },
  });
});

it("keeps a failed compatibility read local to the provider drawer and stops after one retry", async () => {
  const failure = rejected(missingHosted);
  background.mockRejectedValueOnce(rejected(missingVerified)).mockRejectedValueOnce(failure);
  await expect(getProvider("o", "p", { background: true })).rejects.toBe(failure);
  expect(initial).not.toHaveBeenCalled();
  expect(background).toHaveBeenCalledTimes(2);
});

it("keeps the hosted release checks when the current query succeeds", async () => {
  const hosted = { ...provider, attributes: { name: "dns", hosted: true } };
  const draft = { ...release, attributes: { versionNumber: "1.2.3", verified: false } };
  initial.mockResolvedValueOnce({ data: { data: { attributes: { name: "Example" } }, included: [hosted, draft] } });
  const { items } = await fetchCatalogue("o", "providers", {
    signal: new AbortController().signal,
    hasCachedTab: false,
  });
  expect(items).toMatchObject([{ origin: "Custom", version: undefined }]);
  expect(initial).toHaveBeenCalledTimes(1);
});

it("does not start the compatibility read after navigation", async () => {
  const controller = new AbortController();
  const error = rejected(missingHosted);
  initial.mockRejectedValueOnce(error);
  const read = fetchCatalogue("o", "providers", { signal: controller.signal, hasCachedTab: false });
  controller.abort();
  await expect(read).rejects.toBe(error);
  expect(initial).toHaveBeenCalledTimes(1);
});

it.each([
  rejected(missingHosted, 401),
  rejected(missingHosted, 403),
  rejected(missingHosted, 429),
  rejected(missingHosted, 503),
  rejected(missingHosted, 400, "post"),
  rejected("Invalid value: version does not contain the fields: [verified, status]"),
  rejected("Invalid value: provider does not contain the fields: [newField]"),
  rejected("Invalid value: module does not contain the fields: [hosted]"),
  rejected("Invalid filter"),
  new Error("Offline"),
])("propagates unrelated provider failures without a retry (%#)", async (failure) => {
  initial.mockRejectedValueOnce(failure);
  await expect(getProvider("o", "p")).rejects.toBe(failure);
  expect(initial).toHaveBeenCalledTimes(1);
});
