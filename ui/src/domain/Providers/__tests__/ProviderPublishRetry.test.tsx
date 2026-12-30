import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import type { AxiosAdapter } from "axios";
import { useSyncExternalStore } from "react";
import { Link, MemoryRouter, Route, Routes } from "react-router-dom";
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

function renderPage(adapter: AxiosAdapter) {
  // Use the production request and response interceptors on both clients.
  axiosInstance.defaults.adapter = adapter;
  axiosAuxiliary.defaults.adapter = adapter;
  render(
    <MemoryRouter initialEntries={["/organizations/org/registry/providers/p1"]}>
      <Link to="/organizations/org/registry/providers/p2">Next provider</Link>
      <Routes>
        <Route path="/organizations/:orgid/registry/providers/:providerid" element={<ProviderRoute />} />
      </Routes>
    </MemoryRouter>
  );
}

function deferredRead() {
  let finish!: () => void;
  const pending = new Promise<void>((resolve) => {
    finish = resolve;
  });
  return { pending, finish };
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
    renderPage(adapter);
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

it("keeps the new platform and selected version when the pre-retry refresh finishes last", async () => {
  const previous = deferredRead();
  const provider = { id: "p1", type: "provider", attributes: { name: "internal", hosted: true } };
  const version = {
    id: "v1",
    type: "version",
    attributes: { versionNumber: "1.0.0", protocols: "5.0", verified: true },
    relationships: { implementation: { data: [{ id: "i1" }] } },
  };
  const platform = { id: "i1", type: "implementation", attributes: { os: "linux", arch: "amd64" } };
  let refused = false;
  let reads = 0;
  let activity = 0;
  renderPage(async (config) => {
    const ok = (data: unknown) => ({ config, data, status: 200, statusText: "OK", headers: {} });
    if (config.method === "put") {
      if (!refused && config.url?.endsWith(".sig")) {
        refused = true;
        return Promise.reject({
          config,
          isAxiosError: true,
          response: { config, status: 503, headers: { "retry-after": "0" } },
        });
      }
      return ok({ data: { result: "published", warnings: [] } });
    }
    if (config.url?.endsWith("/version")) return ok({ data: [version] });
    if (config.url?.endsWith("/providerPublishEvent")) {
      activity++;
      return ok({ data: [] });
    }
    const read = ++reads;
    if (read === 2) await previous.pending;
    return ok({ data: provider, included: read === 3 ? [version, platform] : [] });
  });

  await screen.findByText("Nothing has been published yet.");
  fireEvent.click(screen.getByRole("button", { name: /Publish version/ }));
  const files = ["SHA256SUMS", "SHA256SUMS.sig", "linux_amd64.zip"].map(
    (suffix) => new File(["content"], "terraform-provider-internal_1.0.0_" + suffix)
  );
  fireEvent.change(document.querySelector('input[type="file"]')!, { target: { files } });
  fireEvent.click(await screen.findByRole("button", { name: "Upload 3 files" }));
  await waitFor(() => expect(reads).toBe(2));
  fireEvent.click(await screen.findByRole("button", { name: "Retry 2 files" }));
  const versions = screen.getByRole("region", { name: "Versions" });
  await within(versions).findByText("linux/amd64");
  await waitFor(() => expect(activity).toBe(2));
  await act(async () => previous.finish());
  expect(within(versions).getByText("linux/amd64")).toBeInTheDocument();
  expect(screen.getByRole("region", { name: "Usage" })).toHaveTextContent('version = "1.0.0"');
  expect(activity).toBe(2);
});

it("discards a late initial 503 after navigating to a different provider", async () => {
  const previous = deferredRead();
  let started = false;
  renderPage(async (config) => {
    if (config.url?.endsWith("/provider/p1")) {
      started = true;
      await previous.pending;
      return Promise.reject({ config, isAxiosError: true, response: { config, status: 503 } });
    }
    const data = { data: { id: "p2", type: "provider", attributes: { name: "second" } } };
    return { config, data, status: 200, statusText: "OK", headers: {} };
  });
  await waitFor(() => expect(started).toBe(true));
  fireEvent.click(screen.getByText("Next provider"));
  await screen.findByRole("heading", { name: "second" });
  await act(async () => previous.finish());
  expect(getBackendError()).toBeNull();
  expect(screen.getByRole("heading", { name: "second" })).toBeInTheDocument();
});

it("closes the previous provider's publish drawer when the route changes", async () => {
  renderPage(async (config) => {
    const id = config.url?.endsWith("/p1") ? "p1" : "p2";
    const data = config.url?.endsWith("/providerPublishEvent")
      ? { data: [] }
      : { data: { id, type: "provider", attributes: { name: id, hosted: true } } };
    return { config, data, status: 200, statusText: "OK", headers: {} };
  });
  fireEvent.click(await screen.findByRole("button", { name: /Publish version/ }));
  await screen.findByRole("button", { name: "Upload files" });
  fireEvent.click(screen.getByText("Next provider"));
  await screen.findByRole("heading", { name: /p2/ });
  expect(screen.queryByRole("button", { name: "Upload files" })).not.toBeInTheDocument();
});
