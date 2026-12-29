import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import type { AxiosAdapter } from "axios";
import { useSyncExternalStore } from "react";
import { MemoryRouter, Route, Routes } from "react-router-dom";
import axiosInstance, { axiosAuxiliary } from "@/config/axiosConfig";
import { getBackendError, setBackendError, subscribeBackendStatus } from "@/modules/api/backendStatus";
import { ProviderDetails } from "../ProviderDetails";

jest.mock("@/config/authConfig", () => ({ mgr: { removeUser: jest.fn() } }));
jest.mock("@/config/authUser", () => ({ __esModule: true, default: () => null }));
jest.mock("@/modules/permissions/useOrgPermissions", () => ({
  useOrgPermissions: () => ({ permissions: { manageProvider: true }, loading: false }),
}));

// Like App, unmount the route if either request activates the global error screen.
function ProviderRoute() {
  const error = useSyncExternalStore(subscribeBackendStatus, getBackendError);
  return error ? <div>Backend error {error}</div> : <ProviderDetails organizationName="acme" />;
}

const originalCoreAdapter = axiosInstance.defaults.adapter;
const originalAuxiliaryAdapter = axiosAuxiliary.defaults.adapter;

afterEach(() => {
  axiosInstance.defaults.adapter = originalCoreAdapter;
  axiosAuxiliary.defaults.adapter = originalAuxiliaryAdapter;
  setBackendError(null);
});

it.each(["provider", "activity"])(
  "keeps the retry queue when a ZIP and the %s refresh both return 503",
  async (failedRead) => {
    const sent: string[] = [];
    const failed: string[] = [];
    const failedZip = "windows_arm64.zip";
    const names = ["SHA256SUMS", "SHA256SUMS.sig", "linux_amd64.zip", failedZip];
    const prefix = "terraform-provider-internal_1.0.0_";
    const files = names.map((suffix) => new File(["content"], prefix + suffix));
    const adapter: AxiosAdapter = async (config) => {
      const ok = (data: unknown) => ({ config, data, status: 200, statusText: "OK", headers: {} });
      const unavailable = (step: string) => {
        failed.push(step);
        const data = { errors: [{ code: "storage_unavailable", detail: "Try again later." }] };
        return Promise.reject({
          config,
          isAxiosError: true,
          response: { config, status: 503, data, headers: { "retry-after": "0" } },
        });
      };
      if (config.method === "put") {
        const suffix = config.url!.split(prefix)[1];
        sent.push(suffix);
        if (suffix === failedZip && !failed.length) return unavailable("zip");
        return ok({ data: { result: "published", warnings: [] } });
      }
      if (config.url?.endsWith("/version")) {
        return ok({ data: [{ id: "v1", attributes: { versionNumber: "1.0.0", protocols: "5.0" } }] });
      }
      const read = config.url?.endsWith("/providerPublishEvent") ? "activity" : "provider";
      if (failed.length === 1 && read === failedRead) return unavailable(read);
      if (read === "activity") return ok({ data: [] });
      return ok({ data: { id: "p1", type: "provider", attributes: { name: "internal", hosted: true } }, included: [] });
    };
    // Use the production request and response interceptors on both clients.
    axiosInstance.defaults.adapter = adapter;
    axiosAuxiliary.defaults.adapter = adapter;
    render(
      <MemoryRouter initialEntries={["/organizations/org/registry/providers/p1"]}>
        <Routes>
          <Route path="/organizations/:orgid/registry/providers/:providerid" element={<ProviderRoute />} />
        </Routes>
      </MemoryRouter>
    );
    await screen.findByText("Nothing has been published yet.");
    fireEvent.click(screen.getByRole("button", { name: /Publish version/ }));
    fireEvent.change(document.querySelector('input[type="file"]')!, { target: { files } });
    fireEvent.click(await screen.findByRole("button", { name: "Upload 4 files" }));
    await waitFor(() => expect(failed).toEqual(["zip", failedRead]));
    expect(getBackendError()).toBeNull();
    if (failedRead === "activity") {
      expect(await screen.findByText(/Could not load the activity: Try again later/)).toBeInTheDocument();
    }
    expect(await screen.findByText("3 of 4 files accepted, 1 failed")).toBeInTheDocument();
    expect(sent).toEqual(names);
    fireEvent.click(await screen.findByRole("button", { name: "Retry 1 file" }));
    expect(await screen.findByText("4 of 4 files accepted")).toBeInTheDocument();
    expect(sent).toEqual([...names, failedZip]);
    expect(await screen.findByText("Nothing has been published yet.")).toBeInTheDocument();
    expect(getBackendError()).toBeNull();
  }
);
