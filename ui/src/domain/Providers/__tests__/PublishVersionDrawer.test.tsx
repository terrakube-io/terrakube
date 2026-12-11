import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import PublishVersionDrawer from "../components/PublishVersionDrawer";
import { findVersion, updateVersionProtocols, uploadReleaseFile } from "../providerService";

const permissions = { manageProvider: true };

jest.mock("@/modules/permissions/useOrgPermissions", () => ({
  useOrgPermissions: () => ({ permissions, loading: false }),
}));
jest.mock("../providerService", () => ({
  uploadReleaseFile: jest.fn(),
  findVersion: jest.fn(),
  updateVersionProtocols: jest.fn(),
}));

const upload = uploadReleaseFile as jest.Mock;

const prefix = "terraform-provider-internal_1.0.0_";
const releaseFile = (suffix: string) => new File(["content"], prefix + suffix);

const renderDrawer = (props: Partial<React.ComponentProps<typeof PublishVersionDrawer>> = {}) => {
  const onPublished = jest.fn();
  render(
    <PublishVersionDrawer
      open
      orgId="org-1"
      organizationName="acme"
      providerId="p1"
      providerName="internal"
      onClose={jest.fn()}
      onPublished={onPublished}
      {...props}
    />
  );
  return { onPublished };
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
    jest.clearAllMocks();
    permissions.manageProvider = true;
  });

  it("cannot be opened without manageProvider", () => {
    permissions.manageProvider = false;
    renderDrawer();
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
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
    expect(upload).toHaveBeenCalledWith("acme", "internal", "1.0.0", expect.any(File), expect.any(Function));

    const rows = screen.getAllByTestId("release-file");
    expect(within(rows[0]).getByText("Stored")).toBeInTheDocument();
    expect(within(rows[1]).getByText("Verified")).toBeInTheDocument();
    expect(within(rows[1]).getByText("The signing key expired on 2026-03-01.")).toBeInTheDocument();
    expect(within(rows[3]).getByText("Published")).toBeInTheDocument();
    // A manifest was chosen, so the protocol versions come from it.
    expect(screen.queryByLabelText("Protocol versions")).not.toBeInTheDocument();
    expect(updateVersionProtocols).not.toHaveBeenCalled();
    // Every file went through: uploading the same files again would change nothing.
    await waitFor(() => expect(screen.getByRole("button", { name: "Upload 4 files" })).toBeDisabled());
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
    // After a refusal the same files can be sent again, for example once the key is registered.
    await waitFor(() => expect(screen.getByRole("button", { name: "Upload 3 files" })).toBeEnabled());
  });

  it("reports invalid choices before any upload", async () => {
    renderDrawer();
    choose([releaseFile("linux_amd64.zip")]);

    expect(await screen.findByText(/SHA256SUMS is missing/)).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Upload 1 file" })).toBeDisabled();
    expect(upload).not.toHaveBeenCalled();
  });

  it("asks for the protocol versions without a manifest and sets them after the upload", async () => {
    upload.mockImplementation(async (_org, _provider, _version, file: File) => result(file.name));
    (findVersion as jest.Mock).mockResolvedValue({ id: "v1", protocols: "5.0" });
    const { onPublished } = renderDrawer();

    choose([releaseFile("SHA256SUMS"), releaseFile("SHA256SUMS.sig"), releaseFile("linux_amd64.zip")]);
    const protocols = await screen.findByLabelText("Protocol versions");
    expect(protocols).toHaveValue("5.0");
    fireEvent.change(protocols, { target: { value: "6.0" } });
    fireEvent.click(screen.getByRole("button", { name: "Upload 3 files" }));

    await waitFor(() => expect(updateVersionProtocols).toHaveBeenCalledWith("org-1", "p1", "v1", "6.0"));
    expect(findVersion).toHaveBeenCalledWith("org-1", "p1", "1.0.0");
    await waitFor(() => expect(onPublished).toHaveBeenCalled());
  });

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
