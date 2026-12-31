import { act, fireEvent, render, screen, within } from "@testing-library/react";
import { message } from "antd";
import { MemoryRouter, Route, Routes } from "react-router-dom";
import { PublicProviderDetails } from "../PublicProviderDetails";
import {
  getProviderVersions,
  getPublicProvider,
  importProvider,
  listProvidersForImport,
  UnconfirmedImport,
} from "../providerService";

jest.mock("@/modules/permissions/useOrgPermissions", () => ({
  useOrgPermissions: () => ({ permissions: { manageProvider: true } }),
}));

jest.mock("../providerService", () => ({
  ...jest.requireActual("../providerService"),
  getProviderVersions: jest.fn(),
  getPublicProvider: jest.fn(),
  importProvider: jest.fn(),
  listProvidersForImport: jest.fn(),
}));

const add = importProvider as jest.Mock;
const list = listProvidersForImport as jest.Mock;
const versions = getProviderVersions as jest.Mock;
const linux = [{ os: "linux", arch: "amd64" }];
const originalEnv = window._env_;

beforeEach(() => {
  window._env_ = { ...originalEnv, REACT_APP_REGISTRY_URI: "https://registry.example.test:8443" };
  jest.resetAllMocks();
  jest.spyOn(message, "warning").mockImplementation(jest.fn());
  jest.spyOn(message, "success").mockImplementation(jest.fn());
  (getPublicProvider as jest.Mock).mockResolvedValue({ name: "example", namespace: "vendor", version: "3.0.0" });
  list.mockResolvedValue({ data: [] });
  versions.mockResolvedValue({
    versions: [
      { version: "main", platforms: linux },
      { version: "4.0.0-beta.1", platforms: linux },
      { version: "3.0.0", platforms: [] },
      { version: "2.0.0", platforms: [...linux, { os: "darwin", arch: "arm64" }, { os: "windows", arch: "amd64" }] },
    ],
  });
});

afterEach(() => {
  window._env_ = originalEnv;
  jest.restoreAllMocks();
});

function openProvider(organizationName = "Acme", name = "example") {
  render(
    <MemoryRouter initialEntries={[`/acme/vendor/${name}`]}>
      <Routes>
        <Route
          path="/:orgid/:namespace/:name"
          element={<PublicProviderDetails organizationName={organizationName} />}
        />
        <Route path="/organizations/acme/registry/providers/saved" element={<div>Imported provider</div>} />
      </Routes>
    </MemoryRouter>
  );
}

async function confirmImport() {
  fireEvent.click(await screen.findByRole("button", { name: "Add to Terrakube" }));
  const dialog = await screen.findByRole("dialog");
  expect(within(dialog).getByText(/vendor \/ example · 2.0.0/)).toBeInTheDocument();
  expect(within(dialog).getByText("linux/amd64")).toBeInTheDocument();
  await act(async () => {
    fireEvent.click(within(dialog).getByRole("button", { name: "Add" }));
  });
}

it("withholds public provider installation without a configured registry address", async () => {
  window._env_.REACT_APP_REGISTRY_URI = "ftp://registry.example.test";
  openProvider();
  const usage = await screen.findByRole("region", { name: "Usage instructions" });
  expect(within(usage).getByRole("status")).toHaveTextContent(/configure the registry address/);
  expect(screen.queryByText(/copy its configuration/)).not.toBeInTheDocument();
  expect(screen.queryByRole("button", { name: "Copy configuration" })).not.toBeInTheDocument();
  expect(screen.queryByText(/registry\.example\.com/)).not.toBeInTheDocument();
});

it("withholds import and the source address until the organization name loads", async () => {
  openProvider("");
  expect(await screen.findByRole("button", { name: "Add to Terrakube" })).toBeDisabled();
  expect(screen.queryByText(/copy its configuration/)).not.toBeInTheDocument();
  expect(screen.queryByRole("button", { name: "Copy configuration" })).not.toBeInTheDocument();
  expect(screen.queryByText(/8443\s*\/\//)).not.toBeInTheDocument();
});

it("uses a valid local name for an imported provider starting with a digit", async () => {
  openProvider("Acme", "1password");
  const snippet = await screen.findByText(/registry.example.test:8443\/acme\/1password/);
  expect(screen.getByText(/copy its configuration/)).toBeVisible();
  expect(snippet).toHaveTextContent("provider-1password = {");
  expect(snippet).toHaveTextContent('version = "2.0.0"');
});

it("explains partial imports before saving the newest supported stable release", async () => {
  openProvider();
  fireEvent.click(await screen.findByRole("button", { name: "Add to Terrakube" }));
  const dialog = await screen.findByRole("dialog");
  expect(dialog).toHaveTextContent("Terrakube imports available platforms and lists any it can’t add.");
  expect(dialog).not.toHaveTextContent(/retry|refresh/i);
  expect(add).not.toHaveBeenCalled();
});

it.each([
  { missingPlatforms: ["darwin/arm64"], names: "darwin/arm64" },
  { missingPlatforms: ["darwin/arm64", "windows/amd64"], names: "darwin/arm64 and windows/amd64" },
])("warns that the saved version is missing $names", async ({ missingPlatforms, names }) => {
  add.mockResolvedValue({ provider: { id: "saved" }, missingPlatforms });
  openProvider();
  await confirmImport();
  expect(await screen.findByText("Imported provider")).toBeInTheDocument();
  expect(message.warning).toHaveBeenCalledWith(
    `Provider vendor/example 2.0.0 added to Acme without packages for ${names}.`,
    8
  );
  expect(message.success).not.toHaveBeenCalled();
});

it("keeps the dialog open for a retry when no platform could be saved", async () => {
  add.mockRejectedValue(new Error("No platform metadata could be downloaded. Try again."));
  openProvider();
  await confirmImport();
  expect(await screen.findByText("No platform metadata could be downloaded. Try again.")).toBeInTheDocument();
  expect(screen.getByRole("button", { name: "Add" })).toBeEnabled();
  expect(message.success).not.toHaveBeenCalled();
  expect(list).toHaveBeenCalledTimes(1);
});

it("keeps the retry dialog open when the write and recovery lookup both fail", async () => {
  list.mockResolvedValueOnce({ data: [] }).mockRejectedValueOnce(new Error("503 Service Unavailable"));
  add.mockRejectedValueOnce(new UnconfirmedImport("503 Service Unavailable"));
  openProvider();
  await confirmImport();
  expect(await screen.findByText("503 Service Unavailable")).toBeInTheDocument();
  expect(within(screen.getByRole("dialog")).getByRole("button", { name: "Add" })).toBeEnabled();
  expect(list).toHaveBeenCalledTimes(2);
  expect(add).toHaveBeenCalledTimes(1);
});

it("labels a prerelease explicitly and retains the registry port in its exact version snippet", async () => {
  versions.mockResolvedValue({ versions: [{ version: "4.0.0-beta.1", platforms: linux }] });
  (getPublicProvider as jest.Mock).mockResolvedValue({ version: "4.0.0-beta.1" });
  openProvider();
  expect(await screen.findByText("4.0.0-beta.1 (prerelease)")).toBeInTheDocument();
  expect(screen.getByText(/registry.example.test:8443\/acme\/example/)).toHaveTextContent('version = "4.0.0-beta.1"');
  expect(screen.queryByText(/\(latest\)/)).not.toBeInTheDocument();
});

it("links to a saved provider when a timeout hides the commit", async () => {
  list
    .mockResolvedValueOnce({ data: [] })
    .mockResolvedValueOnce({ data: [{ id: "saved", attributes: { name: "example" } }] });
  add.mockRejectedValue(new UnconfirmedImport("Timeout"));
  openProvider();
  await confirmImport();
  expect(await screen.findByText("In your registry")).toBeInTheDocument();
  expect(screen.queryByRole("button", { name: "Add to Terrakube" })).not.toBeInTheDocument();
  expect(add).toHaveBeenCalledTimes(1);
});

it("disables import and hides the snippet if no platform is supported", async () => {
  versions.mockResolvedValue({ versions: [{ version: "1.0.0", platforms: [{ os: "other", arch: "arm" }] }] });
  openProvider();
  expect(
    await screen.findByText("No supported platform packages are available for this provider.")
  ).toBeInTheDocument();
  expect(screen.getByRole("button", { name: "Add to Terrakube" })).toBeDisabled();
  expect(screen.queryByText(/Choose a version to see/)).not.toBeInTheDocument();
  expect(screen.queryByRole("button", { name: "Copy configuration" })).not.toBeInTheDocument();
});
