import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter, Route, Routes } from "react-router-dom";
import axiosInstance from "../../../config/axiosConfig";
import { ProviderSigningKeysSettings } from "../ProviderSigningKeys";

jest.mock("../../../config/axiosConfig", () => ({
  __esModule: true,
  default: { get: jest.fn(), post: jest.fn(), patch: jest.fn(), delete: jest.fn() },
  getErrorMessage: (err: any) => err?.response?.data?.errors?.[0]?.detail || err?.message || "Error",
  isPermissionError: () => false,
}));

const key = {
  id: "k1",
  type: "provider_signing_key",
  attributes: {
    keyId: "34365D9472D7468F",
    fingerprint: "6A8F2C1B0E5D4F3A9B7C34365D9472D7468F",
    algorithm: "RSA 4096",
    identity: "Release Bot <release@example.com>",
    description: "CI release key",
    createdBy: "alice@example.com",
    createdDate: "2026-12-01T09:00:00Z",
  },
};

const renderKeys = (managePermission = true) =>
  render(
    <MemoryRouter initialEntries={["/organizations/org-1/settings/provider-signing-keys"]}>
      <Routes>
        <Route
          path="/organizations/:orgid/settings/provider-signing-keys"
          element={<ProviderSigningKeysSettings managePermission={managePermission} />}
        />
      </Routes>
    </MemoryRouter>
  );

describe("ProviderSigningKeysSettings", () => {
  beforeEach(() => {
    jest.clearAllMocks();
    (axiosInstance.get as jest.Mock).mockResolvedValue({ data: { data: [key] } });
  });

  it("lists keys with key id, identity, who added them, and when", async () => {
    renderKeys();
    expect(await screen.findByRole("heading", { name: "Provider signing keys (1)" })).toBeInTheDocument();
    expect(axiosInstance.get).toHaveBeenCalledWith("organization/org-1/providerSigningKey");
    expect(screen.getByText("34365D9472D7468F")).toBeInTheDocument();
    expect(screen.getByText("Release Bot <release@example.com>")).toBeInTheDocument();
    expect(screen.getByText(/Added by alice@example.com/)).toHaveTextContent(/2026/);
    expect(screen.getByText("CI release key")).toBeInTheDocument();
  });

  it("adds a key from the pasted public key", async () => {
    (axiosInstance.post as jest.Mock).mockResolvedValue({ data: { data: key } });
    renderKeys();
    await screen.findByText("34365D9472D7468F");

    fireEvent.click(screen.getByRole("button", { name: /Add key/ }));
    const dialog = await screen.findByRole("dialog");
    fireEvent.change(within(dialog).getByLabelText("Public key"), {
      target: { value: "-----BEGIN PGP PUBLIC KEY BLOCK-----\nabc\n-----END PGP PUBLIC KEY BLOCK-----" },
    });
    fireEvent.change(within(dialog).getByLabelText("Description"), { target: { value: "CI release key" } });
    fireEvent.click(within(dialog).getByRole("button", { name: "Add key" }));

    await waitFor(() =>
      expect(axiosInstance.post).toHaveBeenCalledWith(
        "organization/org-1/providerSigningKey",
        {
          data: {
            type: "provider_signing_key",
            attributes: {
              asciiArmor: "-----BEGIN PGP PUBLIC KEY BLOCK-----\nabc\n-----END PGP PUBLIC KEY BLOCK-----",
              description: "CI release key",
            },
          },
        },
        expect.anything()
      )
    );
  });

  it("describes a key", async () => {
    (axiosInstance.patch as jest.Mock).mockResolvedValue({});
    renderKeys();
    fireEvent.click(await screen.findByRole("button", { name: "Edit description of key 34365D9472D7468F" }));
    const dialog = await screen.findByRole("dialog");
    const description = within(dialog).getByLabelText("Description");
    expect(description).toHaveValue("CI release key");
    fireEvent.change(description, { target: { value: "Rotated in 2027" } });
    fireEvent.click(within(dialog).getByRole("button", { name: "Save" }));

    await waitFor(() =>
      expect(axiosInstance.patch).toHaveBeenCalledWith(
        "organization/org-1/providerSigningKey/k1",
        { data: { type: "provider_signing_key", id: "k1", attributes: { description: "Rotated in 2027" } } },
        expect.anything()
      )
    );
  });

  it("deletes a key after confirmation and shows the refusal for a key in use", async () => {
    (axiosInstance.delete as jest.Mock).mockRejectedValue({
      response: {
        status: 409,
        data: { errors: [{ detail: "Key 34365D9472D7468F signs internal 1.0.0. Delete those versions first." }] },
      },
    });
    renderKeys();
    fireEvent.click(await screen.findByRole("button", { name: "Delete key 34365D9472D7468F" }));
    const dialog = await screen.findByRole("dialog");
    fireEvent.change(within(dialog).getByLabelText("Type the name to confirm"), {
      target: { value: "34365D9472D7468F" },
    });
    fireEvent.click(within(dialog).getByRole("button", { name: "Delete key" }));

    await waitFor(() => expect(axiosInstance.delete).toHaveBeenCalledWith("organization/org-1/providerSigningKey/k1"));
    expect(
      await screen.findByText(/Key 34365D9472D7468F signs internal 1.0.0. Delete those versions first./)
    ).toBeInTheDocument();
  });

  it("disables write actions without manageProvider", async () => {
    renderKeys(false);
    await screen.findByText("34365D9472D7468F");
    expect(screen.getByRole("button", { name: /Add key/ })).toBeDisabled();
    expect(screen.getByRole("button", { name: "Edit description of key 34365D9472D7468F" })).toBeDisabled();
    expect(screen.getByRole("button", { name: "Delete key 34365D9472D7468F" })).toBeDisabled();
  });
});
