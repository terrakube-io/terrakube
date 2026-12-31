import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { Link, MemoryRouter, Route, Routes } from "react-router-dom";
import { ModuleDetails } from "../Details";
import PublishPreviewModal from "../components/PublishPreviewModal";

const input = {
  branch: "feature/network",
  commit: "7a153feccad51b5bac133b354046959aa0644d98",
  baseVersion: "1.2.0",
  label: "pr42",
};
const receipt = {
  version: "1.2.0-preview.pr42.g7a153feccad5",
  commit: input.commit,
  branch: input.branch,
  sha256: "ab".repeat(32),
};
const publisher = {
  id: "m1",
  type: "module",
  attributes: {
    name: "network",
    registryPath: "acme/network/aws",
    provider: "aws",
    description: "",
    downloadQuantity: 0,
    versions: ["1.0.0"],
    latestVersion: "1.0.0",
    source: "https://github.com/example/network",
  },
};
const stable = { id: "v1", type: "module_version", attributes: { version: "1.0.0", commit: "d".repeat(40) } };
const preview = {
  id: "d2951622-455a-4706-a8a2-7485a437cac0",
  type: "module_version",
  attributes: {
    version: receipt.version,
    commit: receipt.commit,
    previewSha256: receipt.sha256,
    previewBranch: receipt.branch,
    status: "active",
  },
};
const mockRead = jest.fn();
const mockVersion = jest.fn();
const mockPost = jest.fn();
const mockCopy = jest.fn();
const mockPublished = jest.fn();
const mockClose = jest.fn();
let mockManager = true;
const originalRegistry = window._env_.REACT_APP_REGISTRY_URI;

jest.mock("@/modules/permissions/useOrgPermissions", () => ({
  useOrgPermissions: () => ({ permissions: { manageModule: mockManager }, loading: false }),
}));
jest.mock("@/config/axiosConfig", () => ({
  __esModule: true,
  default: { get: (...args: unknown[]) => mockRead(...args) },
  axiosAuxiliary: {
    post: (...args: unknown[]) => mockPost(...args),
    get: (url: string, config: unknown) =>
      url.includes("/details") ? mockRead(url, config) : mockVersion(url, config),
  },
}));

beforeEach(() => {
  jest.clearAllMocks();
  mockManager = true;
  window._env_.REACT_APP_REGISTRY_URI = "https://registry.example.test:8443";
  mockRead.mockImplementation((url: string) =>
    Promise.resolve({
      data: url.includes("/details")
        ? { variables: [], outputs: [], resources: [], readme: null, submodules: ["private"] }
        : {
            data: url.includes("/m2?")
              ? {
                  ...publisher,
                  id: "m2",
                  attributes: { ...publisher.attributes, name: "cluster", registryPath: "acme/cluster/aws" },
                }
              : publisher,
            included: [stable],
          },
    })
  );
  mockPost.mockResolvedValue({ status: 201, data: receipt });
  mockVersion.mockResolvedValue({ data: { data: [preview] } });
});

afterEach(() => {
  window._env_.REACT_APP_REGISTRY_URI = originalRegistry;
  jest.useRealTimers();
});

function renderModal() {
  return render(
    <PublishPreviewModal
      module={publisher}
      versions={[{ id: preview.id, ...preview.attributes, status: "active" }]}
      organizationId="org-1"
      organizationName="acme"
      onClose={mockClose}
      onCopy={mockCopy}
      onPublished={() => mockPublished}
    />
  );
}

function renderPage() {
  return render(
    <MemoryRouter initialEntries={["/organizations/org-1/registry/m1"]}>
      <Link to="/organizations/org-1/registry/m2">Other module</Link>
      <Routes>
        <Route path="/organizations/:orgid/registry/:id" element={<ModuleDetails organizationName="acme" />} />
      </Routes>
    </MemoryRouter>
  );
}

async function openPreview() {
  fireEvent.click(await screen.findByRole("button", { name: /Manage module/ }));
  fireEvent.click(await screen.findByRole("menuitem", { name: "Publish preview…" }));
  return screen.findByRole("dialog");
}

function change(field: string, value: string) {
  fireEvent.change(screen.getByLabelText(field), { target: { value } });
}

function fill() {
  change("Branch", input.branch);
  change("Reviewed commit", input.commit);
  change("Target version", input.baseVersion);
  change("Preview label", input.label);
}

const confirmReview = () => screen.getByRole("checkbox", { name: /I reviewed this commit/ });
const publishButton = () => screen.getByRole("button", { name: "Publish preview" });

async function submit() {
  fill();
  fireEvent.click(confirmReview());
  await act(async () => {
    fireEvent.click(publishButton());
  });
}

describe("Publish preview", () => {
  it("requires valid fields, an exact computed version and a fresh confirmation after edits", async () => {
    renderModal();
    expect(screen.getByRole("dialog")).toHaveTextContent("Previews are never shared with other organizations.");
    expect(confirmReview()).toBeDisabled();
    fill();
    expect(screen.getByRole("status")).toHaveTextContent(receipt.version);
    expect(publishButton()).toBeDisabled();
    fireEvent.click(confirmReview());
    expect(publishButton()).toBeEnabled();
    change("Branch", "feature/different");
    expect(confirmReview()).not.toBeChecked();
    expect(publishButton()).toBeDisabled();
    change("Branch", "refs/heads/main");
    expect(confirmReview()).toBeDisabled();
    change("Branch", "main\nother-branch");
    expect(confirmReview()).toBeDisabled();
    change("Branch", "main");
    change("Reviewed commit", input.commit + "\n");
    expect(confirmReview()).toBeDisabled();
    change("Reviewed commit", input.commit.slice(0, 12));
    expect(confirmReview()).toBeDisabled();
    change("Reviewed commit", input.commit);
    change("Target version", "999999999.888888888.777777777");
    change("Preview label", "a".repeat(13));
    expect(screen.getByRole("status")).toHaveTextContent("64 characters");
    expect(confirmReview()).toBeDisabled();
    expect(mockPost).not.toHaveBeenCalled();
  });

  it("shows the pinned receipt without a configured registry address but offers no install example", async () => {
    window._env_.REACT_APP_REGISTRY_URI = "";
    renderModal();
    await submit();
    const result = screen.getByRole("dialog", { name: "Preview published" });
    expect(result).toHaveTextContent(/configure the registry address/);
    expect(result).toHaveTextContent(receipt.version);
    expect(result).toHaveTextContent(receipt.commit);
    expect(within(result).queryByRole("button", { name: "Copy configuration" })).not.toBeInTheDocument();
  });

  it.each([200, 201])(
    "accepts HTTP %i, verifies the returned version and copies the exact root pin with the configured port",
    async (code) => {
      mockPost.mockResolvedValueOnce({ status: code, data: receipt });
      renderModal();
      await submit();
      const title = code === 201 ? "Preview published" : "Preview already published";
      const result = screen.getByRole("dialog", { name: title });
      expect(within(result).getByText(title)).toHaveFocus();
      expect(mockPost).toHaveBeenCalledTimes(1);
      expect(mockPost).toHaveBeenCalledWith(
        "https://terrakube-api.test/module/v1/organization/org-1/module/m1/preview",
        input,
        expect.objectContaining({ signal: expect.any(AbortSignal), auxClass: "module-preview" })
      );
      expect(mockVersion).toHaveBeenCalledTimes(1);
      expect(mockVersion).toHaveBeenCalledWith(
        `organization/org-1/module/m1/version?filter[module_version]=version=='${receipt.version}'`,
        expect.objectContaining({ signal: expect.any(AbortSignal) })
      );
      expect(mockPublished).toHaveBeenCalledWith({ id: preview.id, ...preview.attributes });
      expect(result).toHaveTextContent(input.commit);
      expect(result).toHaveTextContent(receipt.sha256);
      expect(result).toHaveTextContent(input.branch);
      fireEvent.click(within(result).getByRole("button", { name: "Copy configuration" }));
      expect(mockCopy).toHaveBeenCalledWith(`module "network" {
  source  = "registry.example.test:8443/acme/network/aws"
  version = "${receipt.version}"
}`);
      fireEvent.click(screen.getByRole("button", { name: "Done" }));
      expect(mockClose).toHaveBeenCalledTimes(1);
    }
  );

  it.each([
    [400, "Check the branch"],
    [403, "Manage modules permission"],
    [404, "unavailable or you don’t have access"],
    [409, "The branch moved"],
    [413, "32 MiB"],
    [422, "Symlinks and Git submodules"],
    [429, "five seconds"],
    [503, "temporarily unavailable"],
    [500, "Could not confirm publication"],
  ])("shows local guidance for HTTP %i and requires another confirmation", async (code, guidance) => {
    renderModal();
    mockPost.mockRejectedValueOnce({ response: { status: code, data: "sensitive diagnostic" } });
    await submit();
    expect(within(screen.getByRole("alert")).getByText(String(guidance), { exact: false })).toHaveFocus();
    expect(screen.queryByText("sensitive diagnostic")).not.toBeInTheDocument();
    expect(screen.getByLabelText("Branch")).toHaveValue(input.branch);
    expect(confirmReview()).not.toBeChecked();
    expect(publishButton()).toBeDisabled();
    expect(mockVersion).not.toHaveBeenCalled();
  });

  it.each([{ branch: "other" }, { commit: "0".repeat(40) }, { version: "2.0.0" }, { sha256: "zzz" }])(
    "refuses an inconsistent publication receipt %j",
    async (change) => {
      renderModal();
      mockPost.mockResolvedValueOnce({ status: 201, data: { ...receipt, ...change } });
      await submit();
      expect(screen.getByRole("alert")).toHaveTextContent("Could not verify");
      expect(mockVersion).not.toHaveBeenCalled();
      expect(mockPublished).not.toHaveBeenCalled();
      expect(screen.queryByRole("button", { name: "Copy configuration" })).not.toBeInTheDocument();
    }
  );

  it("blocks a second submission and cancels a pending version read on unmount", async () => {
    let resolve!: (value: unknown) => void;
    mockVersion.mockImplementationOnce(
      () =>
        new Promise((done) => {
          resolve = done;
        })
    );
    const view = renderModal();
    await submit();
    expect(screen.getByLabelText("Reviewed commit")).toBeDisabled();
    const busy = screen.getByRole("button", { name: /Publish preview/ });
    expect(busy).toBeDisabled();
    fireEvent.click(busy);
    expect(mockPost).toHaveBeenCalledTimes(1);
    const signal = mockVersion.mock.calls[0][1].signal;
    view.unmount();
    expect(signal.aborted).toBe(true);
    await act(async () => resolve({ data: { data: [preview] } }));
    expect(mockPublished).not.toHaveBeenCalled();
  });

  it("keeps a verified receipt when Elide is unavailable and never republishes automatically", async () => {
    renderModal();
    mockVersion.mockRejectedValueOnce(new Error("unavailable"));
    await submit();
    expect(screen.getByRole("alert")).toHaveTextContent("Reload the module");
    expect(screen.getByRole("dialog")).toHaveTextContent(receipt.version);
    expect(screen.queryByRole("button", { name: "Copy configuration" })).not.toBeInTheDocument();
    expect(mockPublished).not.toHaveBeenCalled();
    expect(mockPost).toHaveBeenCalledTimes(1);
    expect(screen.queryByRole("button", { name: "Publish preview" })).not.toBeInTheDocument();
  });

  it.each(
    [
      [{ ...preview, id: ".." }],
      [{ ...preview, attributes: { ...preview.attributes, gitTag: "v1.0.0" } }],
      [{ ...preview, attributes: { ...preview.attributes, previewSha256: "e".repeat(64) } }],
      [{ ...preview, attributes: { ...preview.attributes, previewBranch: "main" } }],
      [{ ...preview, attributes: { ...preview.attributes, status: undefined } }],
      [{ ...preview, attributes: { ...preview.attributes, commit: receipt.commit.slice(0, 12) + "1".repeat(28) } }],
      [preview, preview],
      [],
    ].map((rows) => ({ rows }))
  )("does not add an ambiguous or mismatched saved version to the list (%#)", async ({ rows }) => {
    renderModal();
    mockVersion.mockResolvedValueOnce({ data: { data: rows } });
    await submit();
    expect(mockPublished).not.toHaveBeenCalled();
    expect(screen.getByRole("alert")).toHaveTextContent("did not match");
    expect(screen.queryByRole("button", { name: "Copy configuration" })).not.toBeInTheDocument();
  });

  it.each(["removed", "deprecated"])("does not offer a pin when the idempotent preview has been %s", async (status) => {
    renderModal();
    mockPost.mockResolvedValueOnce({ status: 200, data: receipt });
    mockVersion.mockResolvedValueOnce({
      data: { data: [{ ...preview, attributes: { ...preview.attributes, status } }] },
    });
    await submit();
    expect(screen.getByRole("dialog")).toHaveAccessibleName(`Preview ${status}`);
    expect(screen.getByRole("alert")).toHaveTextContent(status);
    expect(screen.queryByRole("button", { name: "Copy configuration" })).not.toBeInTheDocument();
  });
});

describe("Module details preview integration", () => {
  it("shows provenance to readers while hiding the publish action", async () => {
    mockManager = false;
    mockRead.mockResolvedValueOnce({ data: { data: publisher, included: [preview] } });
    renderPage();
    expect(await screen.findByRole("region", { name: "Usage" })).toHaveTextContent("Private preview");
    const details = screen.getByRole("complementary", { name: "Module details" });
    expect(details).toHaveTextContent(receipt.branch);
    expect(details).toHaveTextContent(receipt.commit);
    expect(details).toHaveTextContent(receipt.sha256);
    fireEvent.click(screen.getByRole("button", { name: /Manage module/ }));
    await screen.findByRole("menuitem", { name: /Delete module/ });
    expect(screen.queryByRole("menuitem", { name: "Publish preview…" })).not.toBeInTheDocument();
  });

  it("makes the first preview visible on a pending module and clears the dialog on close", async () => {
    mockRead.mockResolvedValueOnce({ data: { data: publisher, included: [] } });
    renderPage();
    expect(await screen.findByRole("region", { name: "Usage" })).toHaveTextContent("No versions published");
    await openPreview();
    await submit();
    fireEvent.click(screen.getByRole("button", { name: "Done" }));
    expect(screen.getByRole("region", { name: "Usage" })).toHaveTextContent(receipt.version);
    await openPreview();
    expect(screen.getByLabelText("Branch")).toHaveValue("");
    expect(confirmReview()).not.toBeChecked();
  });

  it("stops offering the selected preview if the retry finds that it has been withdrawn", async () => {
    mockRead.mockResolvedValueOnce({ data: { data: publisher, included: [preview] } });
    mockPost.mockResolvedValueOnce({ status: 200, data: receipt });
    mockVersion.mockResolvedValueOnce({
      data: { data: [{ ...preview, attributes: { ...preview.attributes, status: "removed" } }] },
    });
    renderPage();
    const usage = await screen.findByRole("region", { name: "Usage" });
    expect(usage).toHaveTextContent(receipt.version);
    await openPreview();
    await submit();
    expect(within(screen.getByRole("dialog")).getByRole("alert")).toHaveTextContent("removed");
    fireEvent.click(screen.getByRole("button", { name: "Done" }));
    expect(usage).toHaveTextContent("no longer served");
    expect(usage).not.toHaveTextContent("version =");
    expect(mockPost).toHaveBeenCalledTimes(1);
  });

  it("retains a published preview if an older version list arrives after publication", async () => {
    jest.useFakeTimers();
    const revision = 1;
    let finish!: (response: unknown) => void;
    mockVersion
      .mockResolvedValueOnce({ data: { data: { attributes: { refreshRevision: revision } } } })
      .mockImplementationOnce(
        () =>
          new Promise((resolve) => {
            finish = resolve;
          })
      );
    mockPost.mockResolvedValueOnce({ status: 202, data: { refreshRevision: 0 } });
    renderPage();
    const check = await screen.findByRole("button", { name: "Check for new versions" });
    await act(async () => {
      fireEvent.click(check);
    });
    await act(async () => jest.advanceTimersByTimeAsync(2_000));
    expect(finish).toEqual(expect.any(Function));
    await openPreview();
    await submit();
    const result = within(screen.getByRole("dialog"));
    expect(result.getByText("Preview published")).toBeInTheDocument();
    const details = within(screen.getByRole("complementary", { name: "Module details" }));
    expect(details.getByText("2")).toBeInTheDocument();
    await act(async () =>
      finish({
        data: {
          data: { ...publisher, attributes: { ...publisher.attributes, refreshRevision: revision } },
          included: [stable],
        },
      })
    );
    expect(details.getByText("2")).toBeInTheDocument();
    expect(result.getByRole("button", { name: "Copy configuration" })).toBeEnabled();
    fireEvent.click(result.getByRole("button", { name: "Done" }));
    expect(screen.getByRole("button", { name: "Checking versions…" })).toBeDisabled();
    mockVersion
      .mockResolvedValueOnce({ data: { data: { attributes: { refreshRevision: revision } } } })
      .mockResolvedValueOnce({
        data: {
          data: { ...publisher, attributes: { ...publisher.attributes, refreshRevision: revision } },
          included: [stable, preview],
        },
      });
    await act(async () => jest.advanceTimersByTimeAsync(4_000));
    expect(screen.getByRole("button", { name: "Check for new versions" })).toBeEnabled();
    expect(screen.getByText("No version changes.")).toBeInTheDocument();
    expect(details.getByText("2")).toBeInTheDocument();
    expect(mockPost).toHaveBeenCalledTimes(2);
    await act(async () => jest.runOnlyPendingTimersAsync());
  });

  it.each(["before", "after"])("keeps a newer list that arrives %s the preview verification", async (order) => {
    jest.useFakeTimers();
    let verify!: (response: unknown) => void;
    let refresh!: (response: unknown) => void;
    mockPost.mockResolvedValueOnce({ status: 202, data: { refreshRevision: 0 } });
    mockVersion
      .mockImplementationOnce(
        () =>
          new Promise((resolve) => {
            verify = resolve;
          })
      )
      .mockResolvedValueOnce({ data: { data: { attributes: { refreshRevision: 1 } } } })
      .mockImplementationOnce(
        () =>
          new Promise((resolve) => {
            refresh = resolve;
          })
      );
    renderPage();
    const check = await screen.findByRole("button", { name: "Check for new versions" });
    await act(async () => {
      fireEvent.click(check);
    });
    await openPreview();
    await submit();
    await act(async () => jest.advanceTimersByTimeAsync(2_000));
    const active = { data: { data: [preview] } };
    const removed = {
      data: {
        data: { ...publisher, attributes: { ...publisher.attributes, refreshRevision: 1 } },
        included: [stable, { ...preview, attributes: { ...preview.attributes, status: "removed" } }],
      },
    };
    if (order === "before") await act(async () => refresh(removed));
    await act(async () => verify(active));
    if (order === "after") await act(async () => refresh(removed));

    const result = within(screen.getByRole("dialog"));
    expect(result.getByText("Preview removed")).toBeInTheDocument();
    expect(result.getByRole("alert")).toHaveTextContent("removed");
    expect(result.queryByRole("button", { name: "Copy configuration" })).not.toBeInTheDocument();
    expect(mockPost).toHaveBeenCalledTimes(2);
  });

  it.each([
    { reason: "omitted", rows: [] },
    { reason: "replaced", rows: [{ ...preview, id: "2a401bee-01b9-4525-9b35-160361a7cb59" }] },
    { reason: "changed", rows: [{ ...preview, attributes: { ...preview.attributes, previewSha256: "e".repeat(64) } }] },
    { reason: "retagged", rows: [{ ...preview, attributes: { ...preview.attributes, gitTag: "v1.4.0" } }] },
    { reason: "moved", rows: [{ ...preview, attributes: { ...preview.attributes, commit: "f".repeat(40) } }] },
    { reason: "renamed", rows: [{ ...preview, attributes: { ...preview.attributes, previewBranch: "other" } }] },
    { reason: "removed", rows: [{ ...preview, attributes: { ...preview.attributes, status: "removed" } }] },
    {
      reason: "deprecated",
      rows: [{ ...preview, attributes: { ...preview.attributes, status: "deprecated" } }],
      focus: "Done",
    },
  ])("withdraws the open receipt's copy action when a fresh check finds it $reason", async ({ rows, focus }) => {
    jest.useFakeTimers();
    mockPost.mockResolvedValueOnce({ status: 202, data: { refreshRevision: 0 } });
    renderPage();
    const check = await screen.findByRole("button", { name: "Check for new versions" });
    await act(async () => {
      fireEvent.click(check);
    });
    await openPreview();
    await submit();
    const result = screen.getByRole("dialog");
    expect(result).toHaveTextContent("Preview published");
    const copy = within(result).getByRole("button", { name: "Copy configuration" });
    expect(copy).toBeEnabled();
    const control = focus ? within(result).getByRole("button", { name: focus }) : copy;
    control.focus();
    expect(control).toHaveFocus();
    mockVersion
      .mockResolvedValueOnce({ data: { data: { attributes: { refreshRevision: 1 } } } })
      .mockResolvedValueOnce({
        data: {
          data: { ...publisher, attributes: { ...publisher.attributes, refreshRevision: 1 } },
          included: [stable, ...rows],
        },
      });
    await act(async () => jest.advanceTimersByTimeAsync(2_000));
    const warning = within(result).getByRole("alert");
    expect(warning).toHaveTextContent(/did not match|removed|deprecated/);
    if (focus) expect(control).toHaveFocus();
    else expect(within(warning).getByText(/did not match|removed/)).toHaveFocus();
    expect(within(result).queryByRole("button", { name: "Copy configuration" })).not.toBeInTheDocument();
    expect(result).toHaveTextContent(receipt.sha256);
    expect(mockPost).toHaveBeenCalledTimes(2);
  });

  it("adds the preview to the version picker without changing the chosen stable submodule", async () => {
    renderPage();
    fireEvent.mouseDown(await screen.findByRole("combobox", { name: "Submodule" }));
    await act(async () => {
      fireEvent.click(screen.getByText("modules/private"));
    });
    await openPreview();
    await submit();
    const result = screen.getByRole("dialog");
    expect(result).toHaveTextContent("Preview published");
    expect(result).toHaveTextContent("registry.example.test:8443/acme/network/aws");
    expect(result).not.toHaveTextContent("//modules/private");
    fireEvent.click(within(result).getByRole("button", { name: "Done" }));
    const usage = screen.getByRole("region", { name: "Usage" });
    expect(usage).toHaveTextContent('version = "1.0.0"');
    expect(usage).toHaveTextContent("//modules/private");
    fireEvent.mouseDown(screen.getByRole("combobox", { name: "Version" }));
    await act(async () => {
      fireEvent.click(screen.getByText(receipt.version + " (private preview)"));
    });
    expect(usage).toHaveTextContent(receipt.version);
    expect(usage).not.toHaveTextContent("//modules/private");
  });

  it("aborts the in-flight request and ignores a late response on module navigation", async () => {
    let resolve!: (response: unknown) => void;
    mockPost.mockImplementationOnce(
      () =>
        new Promise((done) => {
          resolve = done;
        })
    );
    renderPage();
    await openPreview();
    await submit();
    const signal = mockPost.mock.calls[0][2].signal;
    expect(screen.getByLabelText("Branch")).toBeDisabled();
    fireEvent.click(screen.getByText("Other module"));
    await waitFor(() => expect(signal.aborted).toBe(true));
    await act(async () => resolve({ status: 201, data: receipt }));
    expect(mockVersion).not.toHaveBeenCalled();
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(await screen.findByRole("region", { name: "Usage" })).toHaveTextContent("acme/cluster/aws");
  });
});
