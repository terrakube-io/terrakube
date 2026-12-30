import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { copyValue } from "@/modules/utils/clipboard";
import PublishVersionDrawer from "../components/PublishVersionDrawer";
import { findVersion, updateVersionProtocols, uploadReleaseFile } from "../providerService";

const permissions = { manageProvider: true };

jest.mock("@/modules/permissions/useOrgPermissions", () => ({
  useOrgPermissions: () => ({ permissions, loading: false }),
}));
jest.mock("@/modules/utils/clipboard", () => ({ copyValue: jest.fn() }));
jest.mock("../providerService", () => ({
  uploadReleaseFile: jest.fn(),
  findVersion: jest.fn(),
  updateVersionProtocols: jest.fn(),
}));

const upload = uploadReleaseFile as jest.Mock;

const prefix = "terraform-provider-internal_1.0.0_";
const releaseFile = (suffix: string) => new File(["content"], prefix + suffix);
const filesSent = () => upload.mock.calls.map((call) => (call[3] as File).name.slice(prefix.length));
const release = (...packages: string[]) => ["SHA256SUMS", "SHA256SUMS.sig", ...packages].map(releaseFile);
const verified = { versionNumber: "1.0.0", verified: true };

const pendingUpload = () => {
  let finish!: () => void;
  const response = new Promise((resolve) => {
    finish = () => resolve(result("accepted"));
  });
  return { response, finish: () => act(async () => finish()) };
};

const renderDrawer = (props: Partial<React.ComponentProps<typeof PublishVersionDrawer>> = {}) => {
  const onPublished = jest.fn();
  const current = {
    open: true,
    orgId: "org-1",
    organizationName: "acme",
    providerId: "p1",
    providerName: "internal",
    onClose: jest.fn(),
    onPublished,
    ...props,
  };
  const { rerender } = render(<PublishVersionDrawer {...current} />);
  return { onPublished, update: (next: typeof props) => rerender(<PublishVersionDrawer {...current} {...next} />) };
};

const choose = (files: File[]) => {
  const input = document.querySelector('input[type="file"]') as HTMLInputElement;
  fireEvent.change(input, { target: { files } });
};

const result = (file: string, extra: Record<string, unknown> = {}) => ({
  provider: "internal",
  version: "1.0.0",
  file,
  role: "package",
  sizeBytes: 7,
  result: "published",
  versionState: "published",
  warnings: [],
  ...extra,
});

describe("PublishVersionDrawer", () => {
  beforeEach(() => {
    jest.resetAllMocks();
    upload.mockImplementation(async (_org, _provider, _version, file: File) => result(file.name));
    (findVersion as jest.Mock).mockResolvedValue({ id: "v1", protocols: "5.0" });
    permissions.manageProvider = true;
  });

  it("cannot be opened without manageProvider", () => {
    permissions.manageProvider = false;
    renderDrawer();
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });

  it("stops queued packages and forgets the selected files when publish permission is lost", async () => {
    const sums = pendingUpload();
    upload.mockReturnValueOnce(sums.response);
    const { update } = renderDrawer();
    choose(release("linux_amd64.zip"));
    fireEvent.click(await screen.findByRole("button", { name: "Upload 3 files" }));
    permissions.manageProvider = false;
    update({});
    expect(upload.mock.calls[0][5].aborted).toBe(true);
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    await sums.finish();
    permissions.manageProvider = true;
    update({});
    expect(filesSent()).toEqual(["SHA256SUMS"]);
    expect(screen.queryByTestId("release-file")).not.toBeInTheDocument();
  });

  describe("hosted provider previews", () => {
    const sha = "0123456789abcdef0123456789abcdef01234567";
    const version = "1.1.0-preview.pr42.g0123456789ab";
    const names = ["SHA256SUMS", "SHA256SUMS.sig", "manifest.json", "linux_amd64.zip"].map(
      (suffix) => `terraform-provider-internal_${version}_${suffix}`
    );
    const bundle = () => names.map((name) => new File(["content"], name));
    const field = (name: string, value: string) => fireEvent.change(screen.getByLabelText(name), { target: { value } });
    const prepare = () => {
      fireEvent.click(screen.getByRole("button", { name: "Prepare a preview" }));
      field("Base version", "1.1.0");
      field("Preview label", "pr42");
      field("Reviewed commit SHA", sha);
    };

    it("keeps preview preparation optional and refuses malformed or oversized versions", () => {
      renderDrawer();
      expect(screen.queryByLabelText("Base version")).not.toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Upload files" })).toBeDisabled();
      prepare();
      field("Base version", "01.0.0");
      field("Preview label", "pr42-");
      field("Reviewed commit SHA", sha.slice(0, 12));
      for (const label of ["Base version", "Preview label", "Reviewed commit SHA"]) {
        expect(screen.getByLabelText(label)).toHaveAttribute("aria-invalid", "true");
      }
      expect(screen.queryByText(version)).not.toBeInTheDocument();
      expect(document.querySelector('input[type="file"]')).toBeDisabled();
      field("Base version", "123456789.123456789.123456789");
      field("Preview label", "a".repeat(24));
      field("Reviewed commit SHA", sha);
      expect(screen.getByText(/within 64 characters/)).toBeInTheDocument();
      expect(screen.queryByRole("button", { name: "Copy version" })).not.toBeInTheDocument();
      fireEvent.click(screen.getByRole("button", { name: "Cancel preview" }));
      expect(document.querySelector('input[type="file"]')).toBeEnabled();
      expect(upload).not.toHaveBeenCalled();
    });

    it("copies the exact preview version and example release filenames without uploading", async () => {
      jest.mocked(copyValue).mockResolvedValue(undefined);
      renderDrawer();
      prepare();
      expect(screen.getByText(version)).toBeVisible();
      fireEvent.click(screen.getByText("Expected filenames"));
      expect(screen.getByText(/manifest is optional/)).toBeVisible();
      await act(async () => {
        fireEvent.click(screen.getByRole("button", { name: "Copy version" }));
        fireEvent.click(screen.getByRole("button", { name: "Copy filenames" }));
      });
      expect(copyValue).toHaveBeenNthCalledWith(1, version);
      expect(copyValue).toHaveBeenNthCalledWith(2, names.join("\n"));
      expect(upload).not.toHaveBeenCalled();
    });

    it("blocks an otherwise complete stable bundle for a preview and resets when the destination changes", async () => {
      const { update } = renderDrawer();
      prepare();
      choose(release("linux_amd64.zip"));
      expect(await screen.findByText("These files are for version 1.0.0.")).toBeVisible();
      expect(screen.getByRole("button", { name: "Upload 3 files" })).toBeDisabled();
      expect(screen.queryByLabelText("Reviewed commit SHA")).not.toBeInTheDocument();
      expect(screen.queryByText("Cancel preview")).not.toBeInTheDocument();
      expect(upload).not.toHaveBeenCalled();
      update({ providerId: "p2" });
      expect(screen.queryByText(version)).not.toBeInTheDocument();
      fireEvent.click(screen.getByRole("button", { name: "Prepare a preview" }));
      expect(screen.getByLabelText("Reviewed commit SHA")).toHaveValue("");
    });

    it("still requires the signature and sends the actual matching files only on upload", async () => {
      const { onPublished } = renderDrawer();
      prepare();
      const [sums, sig, manifest, pkg] = bundle();
      choose([pkg, sums, manifest]);
      expect(await screen.findByText(/SHA256SUMS.sig is missing/)).toBeVisible();
      expect(screen.getByRole("button", { name: "Upload 3 files" })).toBeDisabled();
      choose([sig]);
      const submit = await screen.findByRole("button", { name: "Upload 4 files" });
      expect(submit).toBeEnabled();
      expect(upload).not.toHaveBeenCalled();
      fireEvent.click(submit);
      await waitFor(() => expect(onPublished).toHaveBeenCalledTimes(1));
      expect(upload).toHaveBeenCalledTimes(4);
      [sums, sig, manifest, pkg].forEach((file, index) => {
        expect(upload.mock.calls[index][2]).toBe(version);
        expect(upload.mock.calls[index][3]).toBe(file);
      });
    });

    it("stops a preview before its packages if signature verification fails", async () => {
      upload
        .mockResolvedValueOnce(result(names[0], { version, result: "stored" }))
        .mockRejectedValueOnce(new Error("signature rejected"));
      renderDrawer();
      prepare();
      choose(bundle());
      fireEvent.click(await screen.findByRole("button", { name: "Upload 4 files" }));
      expect(await screen.findByText("Refused")).toBeInTheDocument();
      expect(upload.mock.calls.map((call) => call[3].name)).toEqual(names.slice(0, 2));
    });

    it("never changes the target version when adding platforms", () => {
      renderDrawer({ version: verified });
      expect(screen.queryByText("Prepare a preview")).not.toBeInTheDocument();
    });
  });

  it("uploads the files in order and shows a result for each", async () => {
    upload.mockImplementation(async (_org, _provider, _version, file: File, onProgress: (p: number) => void) => {
      onProgress(100);
      return result(file.name, {
        result: file.name.endsWith("SHA256SUMS") ? "stored" : file.name.endsWith(".sig") ? "verified" : "published",
        warnings: file.name.endsWith(".sig") ? ["The signing key expired on 2026-03-01."] : [],
      });
    });
    const { onPublished } = renderDrawer();

    choose([
      releaseFile("linux_amd64.zip"),
      releaseFile("manifest.json"),
      releaseFile("SHA256SUMS.sig"),
      releaseFile("SHA256SUMS"),
    ]);
    fireEvent.click(await screen.findByRole("button", { name: "Upload 4 files" }));

    await waitFor(() => expect(onPublished).toHaveBeenCalled());
    expect(upload.mock.calls.map((call) => (call[3] as File).name)).toEqual([
      prefix + "SHA256SUMS",
      prefix + "SHA256SUMS.sig",
      prefix + "manifest.json",
      prefix + "linux_amd64.zip",
    ]);
    expect(upload).toHaveBeenCalledWith(
      "acme",
      "internal",
      "1.0.0",
      expect.any(File),
      expect.any(Function),
      expect.any(AbortSignal)
    );

    const rows = screen.getAllByTestId("release-file");
    expect(within(rows[0]).getByText("Stored")).toBeInTheDocument();
    expect(within(rows[1]).getByText("Verified")).toBeInTheDocument();
    expect(within(rows[1]).getByText("The signing key expired on 2026-03-01.")).toBeInTheDocument();
    expect(within(rows[3]).getByText("Published")).toBeInTheDocument();
    // A manifest was chosen, so the protocol versions come from it.
    expect(screen.queryByLabelText("Protocol versions")).not.toBeInTheDocument();
    expect(updateVersionProtocols).not.toHaveBeenCalled();
    // Every file went through: uploading the same files again would change nothing.
    await waitFor(() => expect(screen.getByRole("button", { name: "Files uploaded" })).toBeDisabled());
  });

  it("shows the server's refusal and stops the files after it", async () => {
    upload
      .mockResolvedValueOnce(result(prefix + "SHA256SUMS", { result: "stored", versionState: "draft" }))
      .mockRejectedValueOnce({
        isAxiosError: true,
        response: {
          status: 422,
          data: {
            errors: [
              {
                status: "422",
                code: "signing_key_unknown",
                detail: "The signature was made with key 34365D9472D7468F, which is not registered.",
              },
            ],
          },
        },
      });
    renderDrawer();

    choose([releaseFile("SHA256SUMS"), releaseFile("SHA256SUMS.sig"), releaseFile("linux_amd64.zip")]);
    fireEvent.click(await screen.findByRole("button", { name: "Upload 3 files" }));

    expect(
      await screen.findByText("The signature was made with key 34365D9472D7468F, which is not registered.")
    ).toBeInTheDocument();
    expect(upload).toHaveBeenCalledTimes(2);
    const rows = screen.getAllByTestId("release-file");
    expect(within(rows[0]).getByText("Stored")).toBeInTheDocument();
    expect(within(rows[1]).getByText("Refused")).toBeInTheDocument();
    expect(within(rows[2]).getByText("Not uploaded")).toBeInTheDocument();
    // Registering the key only requires retrying the signature and the skipped package.
    fireEvent.click(await screen.findByRole("button", { name: "Retry 2 files" }));
    await waitFor(() =>
      expect(filesSent()).toEqual(["SHA256SUMS", "SHA256SUMS.sig", "SHA256SUMS.sig", "linux_amd64.zip"])
    );
  });

  it("reports invalid choices before any upload", async () => {
    renderDrawer();
    choose([releaseFile("linux_amd64.zip")]);

    expect(await screen.findByText(/SHA256SUMS is missing/)).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Upload 1 file" })).toBeDisabled();
    expect(upload).not.toHaveBeenCalled();
  });

  it("lets the publisher remove an unrecognised file and rejects overlong protocols before sending anything", async () => {
    renderDrawer();
    choose([...release("linux_amd64.zip"), new File(["extra"], "notes.txt")]);
    fireEvent.click(await screen.findByRole("button", { name: "Remove notes.txt" }));
    expect(screen.queryByText(/not a release file/)).not.toBeInTheDocument();
    const input = screen.getByLabelText("Protocol versions");
    fireEvent.change(input, { target: { value: "5.0,".repeat(16) + "6.0" } });
    expect(screen.getByRole("button", { name: "Upload 3 files" })).toBeDisabled();
    fireEvent.change(input, { target: { value: "5.0, 6.0" } });
    expect(screen.getByRole("button", { name: "Upload 3 files" })).toBeEnabled();
    expect(upload).not.toHaveBeenCalled();
  });

  it("waits for the chosen protocols before making a package available without a manifest", async () => {
    const patch = pendingUpload();
    (updateVersionProtocols as jest.Mock).mockReturnValueOnce(patch.response);
    const { onPublished } = renderDrawer();

    choose([releaseFile("SHA256SUMS"), releaseFile("SHA256SUMS.sig"), releaseFile("linux_amd64.zip")]);
    const protocols = await screen.findByLabelText("Protocol versions");
    expect(protocols).toHaveValue("5.0");
    fireEvent.change(protocols, { target: { value: "6.0" } });
    fireEvent.click(screen.getByRole("button", { name: "Upload 3 files" }));

    await waitFor(() =>
      expect(updateVersionProtocols).toHaveBeenCalledWith("org-1", "p1", "v1", "6.0", expect.any(AbortSignal))
    );
    expect(findVersion).toHaveBeenCalledWith("org-1", "p1", "1.0.0", expect.any(AbortSignal));
    expect(filesSent()).toEqual(["SHA256SUMS", "SHA256SUMS.sig"]);
    await patch.finish();
    await waitFor(() => expect(onPublished).toHaveBeenCalled());
    expect(filesSent()).toEqual(["SHA256SUMS", "SHA256SUMS.sig", "linux_amd64.zip"]);
  });

  it("keeps packages waiting when the version lookup fails and retries only unfinished work", async () => {
    (findVersion as jest.Mock).mockResolvedValueOnce(undefined);
    renderDrawer();
    choose(release("linux_amd64.zip"));
    fireEvent.click(await screen.findByRole("button", { name: "Upload 3 files" }));
    expect(await screen.findByText(/could not find version 1\.0\.0/i)).toBeInTheDocument();
    expect(filesSent()).toEqual(["SHA256SUMS", "SHA256SUMS.sig"]);
    expect(screen.getByText("Not uploaded")).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "Retry 1 file" }));
    await waitFor(() => expect(filesSent()).toEqual(["SHA256SUMS", "SHA256SUMS.sig", "linux_amd64.zip"]));
  });

  it("retries a failed protocol change even when there are no packages", async () => {
    (updateVersionProtocols as jest.Mock).mockRejectedValueOnce(new Error("Could not save protocols"));
    const { onPublished } = renderDrawer();
    choose(release());
    fireEvent.change(await screen.findByLabelText("Protocol versions"), { target: { value: "5.0, 6.0" } });
    fireEvent.click(screen.getByRole("button", { name: "Upload 2 files" }));
    expect(await screen.findByText(/Could not save protocols/)).toBeInTheDocument();
    expect(screen.getByLabelText("Protocol versions")).toBeEnabled();
    fireEvent.click(screen.getByRole("button", { name: "Retry protocols" }));
    await waitFor(() => expect(onPublished).toHaveBeenCalledTimes(2));
    expect(updateVersionProtocols).toHaveBeenCalledTimes(2);
    expect(filesSent()).toEqual(["SHA256SUMS", "SHA256SUMS.sig"]);
    expect(screen.queryByText(/Could not save protocols/)).not.toBeInTheDocument();
    expect(screen.getByLabelText("Protocol versions")).toBeDisabled();
  });

  it("locks saved protocols after the checksums and signature until there is another file to send", async () => {
    const { onPublished } = renderDrawer();
    choose(release());
    const input = await screen.findByLabelText("Protocol versions");
    fireEvent.change(input, { target: { value: "5.0, 6.0" } });
    fireEvent.click(screen.getByRole("button", { name: "Upload 2 files" }));
    expect(await screen.findByRole("button", { name: "Files uploaded" })).toBeDisabled();
    expect(input).toBeDisabled();
    expect(updateVersionProtocols).toHaveBeenCalledWith("org-1", "p1", "v1", "5.0,6.0", expect.any(AbortSignal));
    choose([releaseFile("linux_amd64.zip")]);
    await waitFor(() => expect(input).toBeEnabled());
    fireEvent.change(input, { target: { value: "6.0" } });
    fireEvent.click(screen.getByRole("button", { name: "Upload 1 file" }));
    await waitFor(() => expect(onPublished).toHaveBeenCalledTimes(2));
    expect(updateVersionProtocols).toHaveBeenLastCalledWith("org-1", "p1", "v1", "6.0", expect.any(AbortSignal));
    expect(filesSent()).toEqual(["SHA256SUMS", "SHA256SUMS.sig", "linux_amd64.zip"]);
    expect(input).toBeDisabled();
  });

  it("finishes the manifest before starting up to two packages and keeps successful files on retry", async () => {
    const manifest = pendingUpload();
    const darwin = pendingUpload();
    const windows = pendingUpload();
    const { onPublished } = renderDrawer();
    upload
      .mockResolvedValueOnce(result("sums"))
      .mockResolvedValueOnce(result("sig"))
      .mockReturnValueOnce(manifest.response)
      .mockReturnValueOnce(darwin.response)
      .mockRejectedValueOnce(new Error("ZIP has the wrong checksum"))
      .mockReturnValueOnce(windows.response);
    choose(release("manifest.json", "linux_amd64.zip", "windows_arm64.zip", "darwin_arm64.zip"));
    fireEvent.click(await screen.findByRole("button", { name: "Upload 6 files" }));
    await waitFor(() => expect(filesSent()).toEqual(["SHA256SUMS", "SHA256SUMS.sig", "manifest.json"]));
    await manifest.finish();
    expect(await screen.findByText("ZIP has the wrong checksum")).toBeInTheDocument();
    expect(filesSent().slice(3)).toEqual(["darwin_arm64.zip", "linux_amd64.zip", "windows_arm64.zip"]);
    expect(onPublished).not.toHaveBeenCalled();
    await windows.finish();
    expect(onPublished).not.toHaveBeenCalled();
    await darwin.finish();
    expect(onPublished).toHaveBeenCalledTimes(1);
    choose([releaseFile("linux_amd64.zip")]);
    await waitFor(() => expect(screen.queryByText("ZIP has the wrong checksum")).not.toBeInTheDocument());
    fireEvent.click(screen.getByRole("button", { name: /1 file$/ }));
    await waitFor(() => expect(onPublished).toHaveBeenCalledTimes(2));
    expect(filesSent().slice(6)).toEqual(["linux_amd64.zip"]);
  });

  it("stops scheduling after the server runs out of slots and retries remaining packages serially", async () => {
    const darwin = pendingUpload();
    const linux = pendingUpload();
    upload
      .mockReturnValueOnce(darwin.response)
      .mockRejectedValueOnce({
        response: {
          status: 503,
          headers: { "retry-after": "0" },
          data: { errors: [{ code: "too_many_uploads", detail: "Too many packages." }] },
        },
      })
      .mockReturnValueOnce(linux.response);
    renderDrawer({ version: verified });
    choose(["darwin_arm64.zip", "linux_amd64.zip", "windows_arm64.zip"].map(releaseFile));
    fireEvent.click(await screen.findByRole("button", { name: "Upload 3 files" }));
    expect(await screen.findByText("Too many packages.")).toBeInTheDocument();
    await darwin.finish();
    expect(filesSent()).toEqual(["darwin_arm64.zip", "linux_amd64.zip"]);
    fireEvent.click(screen.getByRole("button", { name: "Retry 2 files" }));
    expect(filesSent().slice(2)).toEqual(["linux_amd64.zip"]);
    await linux.finish();
    expect(filesSent().slice(2)).toEqual(["linux_amd64.zip", "windows_arm64.zip"]);
  });

  it.each([
    [{ "retry-after": "3" }, 3, "too_many_uploads"],
    [{ "retry-after": "Wed, 21 Oct 2015 07:28:04 GMT" }, 4, "too_many_uploads"],
    [{ "retry-after": "Wed, 21 Oct 2015 07:27:59 GMT" }, 0, "too_many_uploads"],
    [{ "retry-after": "2.5" }, 10, "too_many_uploads"],
    [{ "retry-after": "invalid" }, 5, "storage_unavailable"],
    [undefined, 10, "too_many_uploads"],
  ] as const)(
    "respects the retry interval with headers %j without resending files automatically",
    async (headers, seconds, code) => {
      jest.useFakeTimers({ now: new Date("2015-10-21T07:28:00Z") });
      try {
        upload.mockRejectedValueOnce({
          response: {
            status: 503,
            headers,
            data: { errors: [{ code, detail: "Temporarily unavailable." }] },
          },
        });
        renderDrawer({ version: verified });
        choose([releaseFile("darwin_arm64.zip")]);
        fireEvent.click(await screen.findByRole("button", { name: "Upload 1 file" }));
        if (seconds) expect(await screen.findByRole("button", { name: `Retry in ${seconds}s` })).toBeDisabled();
        for (let i = 0; i < seconds; i++) {
          act(() => {
            jest.advanceTimersByTime(1000);
          });
        }
        expect(await screen.findByRole("button", { name: "Retry 1 file" })).toBeEnabled();
        expect(upload).toHaveBeenCalledTimes(1);
      } finally {
        jest.useRealTimers();
      }
    }
  );

  it.each(["late callback", "visible tab"])("rechecks the absolute retry deadline on a %s", async (resume) => {
    jest.useFakeTimers({ now: new Date("2026-05-04T10:00:00Z") });
    try {
      upload.mockRejectedValueOnce({
        response: { status: 503, headers: { "retry-after": "5" }, data: { errors: [{ code: "storage_unavailable" }] } },
      });
      renderDrawer({ version: verified });
      choose([releaseFile("darwin_arm64.zip")]);
      fireEvent.click(await screen.findByRole("button", { name: "Upload 1 file" }));
      expect(await screen.findByRole("button", { name: "Retry in 5s" })).toBeDisabled();
      // Elapsed wall time advances while the tab's timers are suspended.
      const start = Date.now();
      if (resume === "late callback") {
        jest.setSystemTime(start + 5_100);
        act(() => {
          jest.advanceTimersByTime(1000);
        });
      } else {
        jest.setSystemTime(start + 3_200);
        fireEvent(document, new Event("visibilitychange"));
        expect(screen.getByRole("button", { name: "Retry in 2s" })).toBeDisabled();
        jest.setSystemTime(start + 5_100);
        fireEvent(document, new Event("visibilitychange"));
      }
      expect(screen.getByRole("button", { name: "Retry 1 file" })).toBeEnabled();
      expect(upload).toHaveBeenCalledTimes(1);
    } finally {
      jest.useRealTimers();
    }
  });

  it("can stop an active upload and refresh accepted files without sending more packages", async () => {
    const onClose = jest.fn();
    const { onPublished, update } = renderDrawer({ onClose });
    const platform = pendingUpload();
    upload
      .mockResolvedValueOnce(result("sums"))
      .mockResolvedValueOnce(result("sig"))
      .mockReturnValue(platform.response);
    choose(release("darwin_arm64.zip", "linux_amd64.zip", "windows_arm64.zip"));
    fireEvent.click(await screen.findByRole("button", { name: "Upload 5 files" }));
    await waitFor(() => expect(upload).toHaveBeenCalledTimes(4));
    fireEvent.click(screen.getByRole("button", { name: "Stop and close" }));
    expect(onClose).toHaveBeenCalledTimes(1);
    expect(upload.mock.calls[3][5].aborted).toBe(true);
    expect(onPublished).not.toHaveBeenCalled();
    update({ open: false });
    await platform.finish();
    expect(upload).toHaveBeenCalledTimes(4);
    expect(onPublished).toHaveBeenCalledTimes(1);
  });

  it("refreshes after stopping the first PUT even if the server accepted it just before cancellation", async () => {
    const sums = pendingUpload();
    upload.mockReturnValueOnce(sums.response);
    const onClose = jest.fn();
    const { onPublished, update } = renderDrawer({ onClose });
    choose(release("linux_amd64.zip"));
    fireEvent.click(await screen.findByRole("button", { name: "Upload 3 files" }));
    fireEvent.click(screen.getByRole("button", { name: "Stop and close" }));
    expect(onClose).toHaveBeenCalledTimes(1);
    expect(upload.mock.calls[0][5].aborted).toBe(true);
    update({ open: false });
    expect(onPublished).not.toHaveBeenCalled();
    await sums.finish();
    expect(onPublished).toHaveBeenCalledTimes(1);
    expect(filesSent()).toEqual(["SHA256SUMS"]);
  });

  it("refreshes an existing version when its first package request rejects on abort", async () => {
    upload.mockImplementationOnce(
      (_org, _provider, _version, _file, _progress, signal: AbortSignal) =>
        new Promise((_resolve, reject) => signal.addEventListener("abort", () => reject(signal.reason), { once: true }))
    );
    const { onPublished, update } = renderDrawer({ version: verified });
    choose([releaseFile("linux_amd64.zip")]);
    fireEvent.click(await screen.findByRole("button", { name: "Upload 1 file" }));
    fireEvent.click(screen.getByRole("button", { name: "Stop and close" }));
    update({ open: false, version: undefined });
    await waitFor(() => expect(onPublished).toHaveBeenCalledTimes(1));
  });

  it.each([
    { open: false, providerId: "p2" },
    { open: true, version: verified },
  ])("does not refresh a new destination after stopping the previous PUT and switching to %j", async (next) => {
    const sums = pendingUpload();
    upload.mockReturnValueOnce(sums.response);
    const { onPublished, update } = renderDrawer();
    choose(release());
    fireEvent.click(await screen.findByRole("button", { name: "Upload 2 files" }));
    fireEvent.click(screen.getByRole("button", { name: "Stop and close" }));
    update({ open: false });
    update(next);
    await sums.finish();
    expect(onPublished).not.toHaveBeenCalled();
    expect(filesSent()).toEqual(["SHA256SUMS"]);
  });

  it("uses two package slots, keeps progress local to each file and ignores late progress", async () => {
    const darwin = pendingUpload();
    const linux = pendingUpload();
    const windows = pendingUpload();
    upload
      .mockReturnValueOnce(darwin.response)
      .mockReturnValueOnce(linux.response)
      .mockReturnValueOnce(windows.response);
    const { onPublished } = renderDrawer({ version: verified });
    choose(["darwin_arm64.zip", "linux_amd64.zip", "windows_arm64.zip"].map(releaseFile));
    fireEvent.click(await screen.findByRole("button", { name: "Upload 3 files" }));
    const report = upload.mock.calls[0][4];
    act(() => report(75));
    expect(filesSent()).toEqual(["darwin_arm64.zip", "linux_amd64.zip"]);
    const rows = screen.getAllByTestId("release-file");
    expect(within(rows[0]).getByText("75%")).toBeInTheDocument();
    expect(within(rows[2]).getByText("Waiting")).toBeInTheDocument();
    act(() => report(100));
    expect(within(rows[0]).getByText("Checking")).toBeInTheDocument();
    expect(screen.getByRole("status")).toHaveTextContent("0 of 3 files accepted");
    await darwin.finish();
    expect(filesSent()[2]).toEqual("windows_arm64.zip");
    act(() => report(100));
    expect(within(rows[0]).getByText("Published")).toBeInTheDocument();
    await windows.finish();
    await linux.finish();
    expect(screen.getByRole("status")).toHaveTextContent("3 of 3 files accepted");
    expect(onPublished).toHaveBeenCalledTimes(1);
  });

  it.each([{ providerId: "p2" }, { orgId: "org-2" }, { version: verified }, { open: false }])(
    "discards the previous upload when switching to %j",
    async (next) => {
      const sums = pendingUpload();
      const { onPublished, update } = renderDrawer();
      upload.mockReturnValueOnce(sums.response);
      choose(release("linux_amd64.zip"));
      fireEvent.click(await screen.findByRole("button", { name: "Upload 3 files" }));
      update(next);
      expect(upload.mock.calls[0][5].aborted).toBe(true);
      update({ open: true });
      await sums.finish();
      expect(filesSent()).toEqual(["SHA256SUMS"]);
      expect(onPublished).not.toHaveBeenCalled();
      expect(screen.queryByTestId("release-file")).not.toBeInTheDocument();
    }
  );

  it("adds platforms to an existing verified version", async () => {
    upload.mockImplementation(async (_org, _provider, _version, file: File) => result(file.name));
    renderDrawer({ version: { versionNumber: "1.0.0", verified: true } });

    expect(screen.getByRole("dialog")).toHaveTextContent("Add platform to version 1.0.0");
    choose([releaseFile("windows_amd64.zip")]);
    expect(screen.queryByLabelText("Protocol versions")).not.toBeInTheDocument();
    fireEvent.click(await screen.findByRole("button", { name: "Upload 1 file" }));

    await waitFor(() => expect(upload).toHaveBeenCalledTimes(1));
    expect(updateVersionProtocols).not.toHaveBeenCalled();
  });
});
