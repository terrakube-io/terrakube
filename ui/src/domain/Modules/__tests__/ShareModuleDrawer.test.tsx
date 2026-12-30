import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter, Route, Routes } from "react-router-dom";
import axiosInstance, { axiosAuxiliary } from "@/config/axiosConfig";
import { ModuleDetails } from "../Details";
import type { ModuleVersionAttributes } from "../../types";
import ShareModuleDrawer from "../components/ShareModuleDrawer";

let mockManageModule = false;
jest.mock("@/modules/permissions/useOrgPermissions", () => ({
  useOrgPermissions: () => ({ permissions: { manageModule: mockManageModule }, loading: false }),
}));

jest.mock("@/config/axiosConfig", () => ({
  __esModule: true,
  default: { get: jest.fn() },
  axiosAuxiliary: { get: jest.fn(), post: jest.fn(), delete: jest.fn() },
}));

const client = jest.mocked(axiosAuxiliary);
const organizationId = "2ed364d4-b293-4be4-ba8a-a95cf374bef0";
const consumerId = "8714f202-a657-4aac-bcac-64aaf59c9bdb";
const grant = { type: "module_share", id: "2818b1b3-ebd5-4ebe-a2a6-f06b0ab4b73a", attributes: { consumerId } };
const publisher = {
  id: "448b2075-2979-4323-96ff-d4bffcaf43db",
  type: "module",
  attributes: {
    name: "network",
    provider: "aws",
    registryPath: "platform/network/aws",
    tagPrefix: "net/",
    source: "https://example.test/network.git",
    description: "",
    downloadQuantity: 1,
    latestVersion: "1.2.3",
    versions: ["1.2.3"],
  },
};
const path = `organization/${organizationId}/module/${publisher.id}/share`;
const address = "terrakube-registry.test/platform/network/aws";
const stable: ModuleVersionAttributes = {
  version: "1.2.3",
  status: "active",
  gitTag: "net/v1.2.3",
  commit: "a".repeat(40),
};
const excluded: ModuleVersionAttributes[] = [
  { ...stable, version: "2.0.0-preview.dev", gitTag: "net/v2.0.0-preview.dev" },
  { ...stable, status: "removed" },
  { ...stable, status: "deprecated" },
  { ...stable, status: undefined },
  { ...stable, commit: "abcd" },
  { ...stable, gitTag: "other/v1.2.3" },
  { ...stable, version: "1.2", gitTag: "net/1.2" },
];
const page = <T,>(rows: T[], totalRecords = rows.length) => ({
  data: { data: rows, meta: { page: { totalRecords } } },
});
const empty = page([]);
const shared = page([grant]);
const onCopy = jest.fn();
const props = { organizationId, module: publisher, versions: [stable], onCopy, onClose: jest.fn() };

function review(id: string) {
  fireEvent.change(screen.getByRole("textbox", { name: "Organization ID" }), { target: { value: id } });
  fireEvent.click(screen.getByRole("button", { name: "Review access" }));
}

// Ant Design gives the drawer and modal the same aria-labelledby ID in tests.
async function confirmation(title: string) {
  const heading = await screen.findByText(title);
  return heading.closest<HTMLElement>('[role="dialog"]')!;
}

async function confirmShare() {
  await screen.findByLabelText("Organization ID");
  review(consumerId);
  const modal = await confirmation("Share this module?");
  await act(async () => {
    fireEvent.click(within(modal).getByRole("button", { name: "Share module" }));
  });
}

beforeEach(() => {
  jest.resetAllMocks();
  client.get.mockResolvedValue(empty);
  client.post.mockResolvedValue({});
  client.delete.mockResolvedValue({});
});

it("offers sharing only to managers, fetches only on open and clears the draft if access changes", async () => {
  const page = () => (
    <MemoryRouter initialEntries={[`/organizations/${organizationId}/registry/${publisher.id}`]}>
      <Routes>
        <Route path="/organizations/:orgid/registry/:id" element={<ModuleDetails organizationName="platform" />} />
      </Routes>
    </MemoryRouter>
  );
  jest.mocked(axiosInstance).get.mockResolvedValue({ data: { data: publisher, included: [] } });
  mockManageModule = false;
  const view = render(page());
  fireEvent.click(await screen.findByRole("button", { name: /Manage module/ }));
  await screen.findByRole("menuitem", { name: /Delete module/ });
  expect(screen.queryByRole("menuitem", { name: /Share module/ })).not.toBeInTheDocument();

  mockManageModule = true;
  view.rerender(page());
  const item = await screen.findByRole("menuitem", { name: /Share module/ });
  expect(client.get).not.toHaveBeenCalled();
  fireEvent.click(item);
  await screen.findByLabelText("Organization ID");
  review(consumerId);
  await confirmation("Share this module?");
  mockManageModule = false;
  view.rerender(page());
  expect(screen.queryByLabelText("Organization ID")).not.toBeInTheDocument();
  expect(screen.queryByText("Share this module?")).not.toBeInTheDocument();
  mockManageModule = true;
  view.rerender(page());
  expect(screen.queryByLabelText("Organization ID")).not.toBeInTheDocument();
  expect(client.post).not.toHaveBeenCalled();
});

it("keeps a private module private until the manager confirms the exact recipient and publisher", async () => {
  client.get.mockResolvedValueOnce(empty).mockResolvedValueOnce(shared);
  render(<ShareModuleDrawer {...props} />);
  expect(await screen.findByText(/private to the publisher/)).toBeInTheDocument();
  expect(client.get).toHaveBeenCalledTimes(1);
  expect(client.get).toHaveBeenCalledWith(path, expect.objectContaining({ signal: expect.any(AbortSignal) }));
  review(` ${consumerId.toUpperCase()} `);
  const modal = await confirmation("Share this module?");
  expect(modal).toHaveTextContent(address);
  expect(modal).toHaveTextContent(consumerId);
  expect(modal).toHaveTextContent("Read-only access includes source files for all current and future stable versions");
  expect(modal).toHaveTextContent("including deprecated releases");
  expect(modal).toHaveTextContent("Check these files for secrets before sharing.");
  expect(modal).toHaveTextContent("excludes prereleases, providers, workspace state and VCS credentials");
  expect(client.post).not.toHaveBeenCalled();
  expect(client.delete).not.toHaveBeenCalled();
  fireEvent.click(within(modal).getByRole("button", { name: "Share module" }));
  expect(await screen.findByRole("button", { name: `Revoke access for ${consumerId}` })).toBeInTheDocument();
  expect(client.post).toHaveBeenCalledTimes(1);
  expect(client.post).toHaveBeenCalledWith(
    path,
    { data: { type: "module_share", attributes: { consumerId } } },
    expect.objectContaining({ headers: { "Content-Type": "application/vnd.api+json" } })
  );
  expect(client.get).toHaveBeenCalledTimes(2);
  expect(screen.getByLabelText("Organization ID")).toHaveValue("");
});

it("allows revocation without a configured registry address and hides the install example", async () => {
  const previous = window._env_;
  window._env_ = { ...previous, REACT_APP_REGISTRY_URI: "" };
  try {
    client.get.mockResolvedValue(shared);
    render(<ShareModuleDrawer {...props} />);
    expect(await screen.findByText(/configure the registry address/)).toBeVisible();
    expect(screen.queryByRole("button", { name: "Copy configuration" })).not.toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: /Revoke access for/ }));
    const modal = await confirmation("Revoke module access?");
    expect(modal).toHaveTextContent("platform/network/aws");
    expect(screen.queryByText(/registry\.example\.com/)).not.toBeInTheDocument();
    expect(within(modal).getByRole("button", { name: "Revoke access" })).toBeEnabled();
  } finally {
    window._env_ = previous;
  }
});

it("does not submit after cancelling a share", async () => {
  render(<ShareModuleDrawer {...props} />);
  await screen.findByLabelText("Organization ID");
  review(consumerId);
  const modal = await confirmation("Share this module?");
  fireEvent.click(within(modal).getByRole("button", { name: "Cancel" }));
  await waitFor(() => expect(modal).not.toBeInTheDocument());
  expect(client.post).not.toHaveBeenCalled();
});

const fullPage = page(
  Array.from({ length: 500 }, (_, index) => ({
    ...grant,
    id: `de610900-3511-456b-9dda-${String(index).padStart(12, "0")}`,
    attributes: { consumerId: `bc142dcd-b160-4620-aacf-${String(index).padStart(12, "0")}` },
  })),
  501
);

it("holds access changes if a grant disappears between pages, then accepts a clean retry", async () => {
  client.get
    .mockResolvedValueOnce(page(fullPage.data.data, 502))
    .mockResolvedValueOnce(page([grant], 501))
    .mockResolvedValueOnce(fullPage)
    .mockResolvedValueOnce(page([grant], 501));
  render(<ShareModuleDrawer {...props} />);
  const retry = await screen.findByRole("button", { name: "Reload access" });
  expect(screen.queryByLabelText("Organization ID")).not.toBeInTheDocument();
  expect(screen.queryByText(/private to the publisher/)).not.toBeInTheDocument();
  fireEvent.click(retry);
  expect(await screen.findByText(/Organizations with access \(501\)/)).toBeVisible();
});

it("does not request an empty page when the total is an exact multiple", async () => {
  client.get.mockResolvedValueOnce(page(fullPage.data.data));
  render(<ShareModuleDrawer {...props} />);
  expect(await screen.findByText(/Organizations with access \(500\)/)).toBeVisible();
  expect(client.get).toHaveBeenCalledTimes(1);
});

it.each([{ data: { data: [] } }, page([], 1), page([], -1), page([grant], 0)])(
  "rejects a missing or inconsistent count %#",
  async (response) => {
    client.get.mockResolvedValueOnce(response);
    render(<ShareModuleDrawer {...props} />);
    expect(await screen.findByRole("button", { name: "Reload access" })).toBeVisible();
    expect(screen.queryByLabelText("Organization ID")).not.toBeInTheDocument();
  }
);

it("filters and revokes a grant beyond the first 500 without looking up recipients", async () => {
  client.get.mockResolvedValueOnce(fullPage).mockResolvedValueOnce(page([grant], 501));
  render(<ShareModuleDrawer {...props} />);
  const filter = await screen.findByRole("textbox", { name: "Filter by organization ID" });
  expect(client.get).toHaveBeenNthCalledWith(
    2,
    path,
    expect.objectContaining({ params: { "page[size]": 500, "page[number]": 2, "page[totals]": true, sort: "id" } })
  );
  expect(screen.getByText(/Organizations with access \(501\)/)).toBeInTheDocument();
  review(consumerId);
  expect(screen.getByText(/already has access/)).toBeVisible();
  fireEvent.change(filter, { target: { value: "not-an-id" } });
  expect(screen.getByText(/No organization IDs match/)).toBeVisible();
  fireEvent.change(filter, { target: { value: consumerId.slice(0, 8).toUpperCase() } });
  fireEvent.click(screen.getByRole("button", { name: `Revoke access for ${consumerId}` }));
  const modal = await confirmation("Revoke module access?");
  fireEvent.click(within(modal).getByRole("button", { name: /Revoke access/ }));
  await waitFor(() => expect(client.delete).toHaveBeenCalledWith(`${path}/${grant.id}`, expect.anything()));
  expect(client.post).not.toHaveBeenCalled();
});

it("rejects partial and repeated pages before offering changes", async () => {
  client.get
    .mockResolvedValueOnce(fullPage)
    .mockRejectedValueOnce(new Error("timeout"))
    .mockResolvedValueOnce(fullPage)
    .mockResolvedValueOnce(page([fullPage.data.data[0]], 501));
  render(<ShareModuleDrawer {...props} />);
  fireEvent.click(await screen.findByRole("button", { name: "Reload access" }));
  expect(await screen.findByRole("button", { name: "Reload access" })).toBeVisible();
  expect(client.get).toHaveBeenCalledTimes(4);
  expect(screen.queryByLabelText("Organization ID")).not.toBeInTheDocument();
});

it("rejects invalid, self and duplicate IDs locally, without searching other organizations", async () => {
  client.get.mockResolvedValueOnce(shared);
  render(<ShareModuleDrawer {...props} />);
  await screen.findByLabelText("Organization ID");
  review(consumerId + "-extra");
  expect(screen.getByText("Enter a valid organization ID.")).toBeVisible();
  review(organizationId.toUpperCase());
  expect(screen.getByText(/other than the publisher/)).toBeVisible();
  review(consumerId.toUpperCase());
  expect(screen.getByText(/already has access/)).toBeVisible();
  expect(screen.queryByText("Share this module?")).not.toBeInTheDocument();
  expect(client.get).toHaveBeenCalledTimes(1);
  expect(client.post).not.toHaveBeenCalled();
});

it("revokes only the selected grant after a warning about existing copies, then refreshes", async () => {
  client.get.mockResolvedValueOnce(shared);
  render(<ShareModuleDrawer {...props} />);
  fireEvent.click(await screen.findByRole("button", { name: `Revoke access for ${consumerId}` }));
  const modal = await confirmation("Revoke module access?");
  expect(modal).toHaveTextContent(address);
  expect(modal).toHaveTextContent(consumerId);
  expect(modal).toHaveTextContent("Previously downloaded copies remain available");
  expect(client.delete).not.toHaveBeenCalled();
  fireEvent.click(within(modal).getByRole("button", { name: "Revoke access" }));
  expect(await screen.findByText(/private to the publisher/)).toBeInTheDocument();
  expect(client.delete).toHaveBeenCalledTimes(1);
  expect(client.delete).toHaveBeenCalledWith(`${path}/${grant.id}`, expect.anything());
  await waitFor(() => expect(screen.getByRole("group", { name: "Module access" })).toHaveFocus());
});

it("copies an exact, active stable tag from the publisher even if a newer preview exists", async () => {
  render(
    <ShareModuleDrawer
      {...props}
      versions={[...excluded, { ...stable, version: "1.1.0+build-2", gitTag: "net/1.1.0+build-2" }]}
    />
  );
  fireEvent.click(await screen.findByRole("button", { name: /Copy configuration/ }));
  expect(onCopy).toHaveBeenCalledWith(`module "network" {
  source  = "${address}"
  version = "1.1.0+build-2"

  # Set the required inputs here.
}`);
});

it("does not recommend previews, deprecated, removed, invalid or unbound versions", async () => {
  render(<ShareModuleDrawer {...props} versions={excluded} />);
  expect(await screen.findByText(/No active stable release/)).toBeVisible();
  expect(screen.queryByRole("button", { name: /Copy configuration/ })).not.toBeInTheDocument();
});

it("disables mutations until the access list loads, with a local retry after errors or malformed results", async () => {
  client.get
    .mockRejectedValueOnce(new Error("internal error"))
    .mockResolvedValueOnce(page([{ ...grant, id: "../" }]))
    .mockResolvedValueOnce(page([{ ...grant, type: "module" }]))
    .mockResolvedValueOnce(page([{ ...grant, attributes: { consumerId: [consumerId] } }]));
  render(<ShareModuleDrawer {...props} />);
  for (let i = 0; i < 4; i++) {
    const retry = await screen.findByRole("button", { name: "Reload access" });
    expect(screen.queryByLabelText("Organization ID")).not.toBeInTheDocument();
    expect(screen.queryByText(/internal error/)).not.toBeInTheDocument();
    fireEvent.click(retry);
  }
  expect(await screen.findByLabelText("Organization ID")).toBeInTheDocument();
  expect(client.get).toHaveBeenCalledTimes(5);
  expect(client.post).not.toHaveBeenCalled();
});

it("requires a fresh read after an ambiguous save and does not retry the write", async () => {
  client.post.mockRejectedValueOnce(new Error("timeout"));
  client.get.mockResolvedValueOnce(empty).mockResolvedValueOnce(shared);
  render(<ShareModuleDrawer {...props} />);
  await confirmShare();
  expect(await screen.findByText(/Could not confirm the change/)).toBeInTheDocument();
  expect(screen.queryByText(/private to the publisher/)).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole("button", { name: "Reload access" }));
  expect(await screen.findByRole("button", { name: `Revoke access for ${consumerId}` })).toBeInTheDocument();
  expect(client.post).toHaveBeenCalledTimes(1);
});

it("aborts a stale load and isolates access when the drawer reopens", async () => {
  let finish!: (response: typeof shared) => void;
  client.get.mockReturnValueOnce(
    new Promise((resolve) => {
      finish = resolve;
    })
  );
  const first = render(<ShareModuleDrawer {...props} />);
  const signal = client.get.mock.calls[0][1]?.signal;
  first.unmount();
  expect(signal?.aborted).toBe(true);
  render(<ShareModuleDrawer {...props} />);
  await screen.findByText(/private to the publisher/);
  await act(async () => finish(shared));
  expect(screen.queryByText(consumerId)).not.toBeInTheDocument();
  expect(screen.getByText(/private to the publisher/)).toBeInTheDocument();
});

it("ignores a delayed save response after navigation", async () => {
  let finish!: () => void;
  client.post.mockReturnValueOnce(
    new Promise((resolve) => {
      finish = () => resolve({});
    })
  );
  const first = render(<ShareModuleDrawer {...props} />);
  await confirmShare();
  const signal = client.post.mock.calls[0][2]?.signal;
  first.unmount();
  expect(signal?.aborted).toBe(true);
  await act(async () => finish());
  expect(client.get).toHaveBeenCalledTimes(1);
});

it("accepts unprefixed stable tags and never copies a repository URL or a consumer namespace", async () => {
  const module = { ...publisher, attributes: { ...publisher.attributes, tagPrefix: undefined } };
  render(<ShareModuleDrawer {...props} module={module} versions={[{ ...stable, gitTag: "v1.2.3" }]} />);
  fireEvent.click(await screen.findByRole("button", { name: /Copy configuration/ }));
  expect(onCopy).toHaveBeenCalledWith(expect.stringContaining(`source  = "${address}"`));
  expect(onCopy).toHaveBeenCalledWith(expect.stringContaining('version = "1.2.3"'));
  expect(onCopy.mock.calls[0][0]).not.toContain(publisher.attributes.source);
});

it("keeps a denied revocation local and rechecks access without repeating the deletion", async () => {
  client.get.mockResolvedValue(shared);
  client.delete.mockRejectedValueOnce({ isAxiosError: true, response: { status: 403 } });
  render(<ShareModuleDrawer {...props} />);
  fireEvent.click(await screen.findByRole("button", { name: `Revoke access for ${consumerId}` }));
  const modal = await confirmation("Revoke module access?");
  fireEvent.click(within(modal).getByRole("button", { name: "Revoke access" }));
  expect(await screen.findByText(/Manage modules permission/)).toBeInTheDocument();
  expect(screen.queryByText(/Revoked access for/)).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole("button", { name: "Reload access" }));
  expect(await screen.findByRole("button", { name: `Revoke access for ${consumerId}` })).toBeInTheDocument();
  expect(client.delete).toHaveBeenCalledTimes(1);
});
