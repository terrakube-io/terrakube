import { act, render, screen, fireEvent, waitFor } from "@testing-library/react";
import { PolicyExemptionModal } from "../PolicyExemptionModal";
import axiosInstance from "../../../../config/axiosConfig";

jest.mock("../../../../config/axiosConfig", () => ({
  __esModule: true,
  default: {
    get: jest.fn(),
    post: jest.fn(),
    patch: jest.fn(),
  },
  getErrorMessage: (err: any) => err?.message || "Error",
}));

describe("PolicyExemptionModal", () => {
  beforeEach(() => {
    jest.clearAllMocks();
    (axiosInstance.get as jest.Mock).mockImplementation((url: string) => {
      if (url.includes("/policySet")) {
        return Promise.resolve({
          data: {
            data: [
              {
                id: "ps-1",
                attributes: { name: "AWS Security Baseline" },
                relationships: { organization: { data: { id: "org-1" } } },
              },
            ],
          },
        });
      }
      if (url.includes("/workspace")) {
        return Promise.resolve({
          data: {
            data: [{ id: "ws-1", attributes: { name: "frontend-prod" } }],
          },
        });
      }
      if (url.includes("/project")) {
        return Promise.resolve({
          data: {
            data: [{ id: "proj-1", attributes: { name: "Core Platform" } }],
          },
        });
      }
      return Promise.resolve({ data: { data: [] } });
    });
  });

  it("renders creation modal with form fields", async () => {
    render(
      <PolicyExemptionModal
        visible={true}
        mode="create"
        organizationId="org-1"
        onCancel={jest.fn()}
        onSuccess={jest.fn()}
      />
    );

    expect(screen.getByText("Create exemption", { selector: ".ant-modal-title" })).toBeInTheDocument();
    expect(screen.getByText("Policy set")).toBeInTheDocument();
    expect(screen.getByText("Rule ID")).toBeInTheDocument();
    expect(screen.getByText("Scope")).toBeInTheDocument();
    expect(screen.getByText("Organization-wide")).toBeInTheDocument();
    expect(screen.getByText("Project")).toBeInTheDocument();
    expect(screen.getByText("Workspace")).toBeInTheDocument();
    expect(screen.getByText("Ticket reference")).toBeInTheDocument();
    expect(screen.getByText("Justification")).toBeInTheDocument();
    expect(screen.getByText("Never expires")).toBeInTheDocument();

    await waitFor(() => {
      expect(axiosInstance.get).toHaveBeenCalledTimes(3);
      expect(axiosInstance.get).toHaveBeenCalledWith("organization/org-1/policySet");
      expect(axiosInstance.get).toHaveBeenCalledWith("organization/org-1/workspace?fields[workspace]=name");
      expect(axiosInstance.get).toHaveBeenCalledWith("organization/org-1/project");
    });
  });

  it("handles locked workspace scope with workspaceName without fetching workspaces or projects", async () => {
    render(
      <PolicyExemptionModal
        visible={true}
        mode="create"
        organizationId="org-1"
        lockedScope={{
          scopeType: "WORKSPACE",
          workspaceId: "ws-1",
          workspaceName: "my-ws",
        }}
        initialData={{
          ruleId: "aws_s3_bucket_no_public_access",
        }}
        onCancel={jest.fn()}
        onSuccess={jest.fn()}
      />
    );

    expect(screen.getByDisplayValue("aws_s3_bucket_no_public_access")).toBeInTheDocument();
    expect(screen.getByText("my-ws")).toBeInTheDocument();

    await waitFor(() => {
      expect(axiosInstance.get).toHaveBeenCalledWith("organization/org-1/policySet");
    });
    expect(axiosInstance.get).toHaveBeenCalledTimes(1);
    expect(axiosInstance.get).not.toHaveBeenCalledWith("organization/org-1/workspace?fields[workspace]=name");
    expect(axiosInstance.get).not.toHaveBeenCalledWith("organization/org-1/project");
  });

  it("fetches workspaces but skips projects when lockedScope omits workspaceName", async () => {
    render(
      <PolicyExemptionModal
        visible={true}
        mode="create"
        organizationId="org-1"
        lockedScope={{
          scopeType: "WORKSPACE",
          workspaceId: "ws-1",
        }}
        onCancel={jest.fn()}
        onSuccess={jest.fn()}
      />
    );

    await waitFor(() => {
      expect(axiosInstance.get).toHaveBeenCalledWith("organization/org-1/policySet");
      expect(axiosInstance.get).toHaveBeenCalledWith("organization/org-1/workspace?fields[workspace]=name");
      expect(screen.getByText("frontend-prod")).toBeInTheDocument();
    });
    expect(axiosInstance.get).toHaveBeenCalledTimes(2);
    expect(axiosInstance.get).not.toHaveBeenCalledWith("organization/org-1/project");
  });

  it("falls back to fetching workspaces when lockedScope has an empty or whitespace-only workspaceName", async () => {
    render(
      <PolicyExemptionModal
        visible={true}
        mode="create"
        organizationId="org-1"
        lockedScope={{
          scopeType: "WORKSPACE",
          workspaceId: "ws-1",
          workspaceName: "   ",
        }}
        onCancel={jest.fn()}
        onSuccess={jest.fn()}
      />
    );

    await waitFor(() => {
      expect(axiosInstance.get).toHaveBeenCalledWith("organization/org-1/policySet");
      expect(axiosInstance.get).toHaveBeenCalledWith("organization/org-1/workspace?fields[workspace]=name");
      expect(screen.getByText("frontend-prod")).toBeInTheDocument();
    });
    expect(axiosInstance.get).toHaveBeenCalledTimes(2);
    expect(axiosInstance.get).not.toHaveBeenCalledWith("organization/org-1/project");
  });

  it("submits locked workspace relationship when lockedScope provides workspaceName without fetching workspaces", async () => {
    (axiosInstance.post as jest.Mock).mockResolvedValueOnce({
      data: { data: { id: "ex-locked-1" } },
    });

    const onSuccessMock = jest.fn();

    render(
      <PolicyExemptionModal
        visible={true}
        mode="create"
        organizationId="org-1"
        lockedScope={{
          scopeType: "WORKSPACE",
          workspaceId: "ws-locked-42",
          workspaceName: "prod-network",
        }}
        initialData={{
          policySetId: "ps-1",
          ruleId: "aws_s3_no_public",
          ticketReference: "SEC-300",
          justification: "Locked workspace exemption",
        }}
        onCancel={jest.fn()}
        onSuccess={onSuccessMock}
      />
    );

    await waitFor(() => {
      expect(axiosInstance.get).toHaveBeenCalledWith("organization/org-1/policySet");
    });

    const submitBtn = screen.getByRole("button", { name: "Create exemption" });
    fireEvent.click(submitBtn);

    await waitFor(() => {
      expect(axiosInstance.post).toHaveBeenCalledWith(
        "policy_exemption",
        expect.objectContaining({
          data: expect.objectContaining({
            type: "policy_exemption",
            relationships: expect.objectContaining({
              workspace: {
                data: {
                  type: "workspace",
                  id: "ws-locked-42",
                },
              },
              project: { data: null },
            }),
          }),
        }),
        expect.anything()
      );
    });

    expect(axiosInstance.get).toHaveBeenCalledTimes(1);
    expect(axiosInstance.get).not.toHaveBeenCalledWith("organization/org-1/workspace?fields[workspace]=name");
    expect(onSuccessMock).toHaveBeenCalled();
  });

  it("requires confirmation to clear a saved restriction and preserves a custom justification", async () => {
    (axiosInstance.patch as jest.Mock).mockResolvedValueOnce({ data: {} });
    render(
      <PolicyExemptionModal
        visible
        mode="edit"
        organizationId="org-1"
        initialData={{
          id: "ex-1",
          policySetId: "ps-1",
          ruleId: "test_rule",
          resourceAddress: "terraform_data.sample[0]",
          ticketReference: "SEC-4252",
          justification: "Reviewed exception",
        }}
        onCancel={jest.fn()}
        onSuccess={jest.fn()}
      />
    );
    await waitForRefsLoaded();
    fireEvent.change(screen.getByDisplayValue("terraform_data.sample[0]"), { target: { value: "" } });
    fireEvent.click(screen.getByRole("button", { name: "Save exemption" }));
    fireEvent.click(await screen.findByRole("button", { name: "Keep editing" }));
    expect(axiosInstance.patch).not.toHaveBeenCalled();
    await waitFor(() => expect(screen.queryByText("Keep editing")).not.toBeInTheDocument());
    fireEvent.click(screen.getByRole("button", { name: "Save exemption" }));
    fireEvent.click(await screen.findByRole("button", { name: "Waive for all resources" }));
    await waitFor(() => expect(axiosInstance.patch).toHaveBeenCalledTimes(1));
    expect((axiosInstance.patch as jest.Mock).mock.calls[0][1].data.attributes).toMatchObject({
      resourceAddress: null,
      justification: "Reviewed exception",
    });
  });

  it("submits create exemption payload", async () => {
    (axiosInstance.post as jest.Mock).mockResolvedValueOnce({
      data: { data: { id: "ex-new-1" } },
    });

    const onSuccessMock = jest.fn();

    render(
      <PolicyExemptionModal
        visible={true}
        mode="create"
        organizationId="org-1"
        initialData={{
          policySetId: "ps-1",
          ruleId: "aws_s3_no_public",
          ticketReference: "SEC-100",
          resourceAddress: 'aws_s3_bucket.assets["public"]',
          justification: "Approved exception for public assets",
        }}
        onCancel={jest.fn()}
        onSuccess={onSuccessMock}
      />
    );

    const submitBtn = screen.getByRole("button", { name: "Create exemption" });
    fireEvent.click(submitBtn);

    await waitFor(() => {
      expect(axiosInstance.post).toHaveBeenCalledWith(
        "policy_exemption",
        expect.objectContaining({
          data: expect.objectContaining({
            type: "policy_exemption",
            attributes: expect.objectContaining({
              ruleId: "aws_s3_no_public",
              ticketReference: "SEC-100",
              resourceAddress: 'aws_s3_bucket.assets["public"]',
              justification: "Approved exception for public assets",
            }),
          }),
        }),
        expect.anything()
      );
    });

    expect(onSuccessMock).toHaveBeenCalled();
  });

  it("toggles indefinite exemption when clicking the switch or label text", async () => {
    (axiosInstance.post as jest.Mock).mockResolvedValueOnce({
      data: { data: { id: "ex-new-2" } },
    });

    const onSuccessMock = jest.fn();

    render(
      <PolicyExemptionModal
        visible={true}
        mode="create"
        organizationId="org-1"
        initialData={{
          policySetId: "ps-1",
          ruleId: "aws_s3_no_public",
          ticketReference: "SEC-200",
          justification: "Permanent exception for legacy setup",
        }}
        onCancel={jest.fn()}
        onSuccess={onSuccessMock}
      />
    );

    // Initially, Expiration Date is visible
    expect(screen.getByText("Expires on")).toBeInTheDocument();

    // Click label text to toggle indefinite on
    const toggleLabel = screen.getByText("Never expires");
    fireEvent.click(toggleLabel);

    // Expiration date field should now be hidden
    await waitFor(() => {
      expect(screen.queryByText("Expires on")).not.toBeInTheDocument();
    });

    // Submit form and verify expiresAt is null
    const submitBtn = screen.getByRole("button", { name: "Create exemption" });
    fireEvent.click(submitBtn);

    await waitFor(() => {
      expect(axiosInstance.post).toHaveBeenCalledWith(
        "policy_exemption",
        expect.objectContaining({
          data: expect.objectContaining({
            attributes: expect.objectContaining({
              ruleId: "aws_s3_no_public",
              expiresAt: null,
            }),
          }),
        }),
        expect.anything()
      );
    });

    expect(onSuccessMock).toHaveBeenCalled();
  });

  const waitForRefsLoaded = () =>
    waitFor(() => {
      expect(axiosInstance.get).toHaveBeenCalledWith("organization/org-1/policySet");
      expect(document.querySelector(".ant-select-loading")).not.toBeInTheDocument();
    });

  it("preserves user edits and Never expires toggle across parent re-renders with new prop references", async () => {
    const onCancel = jest.fn();
    const onSuccess = jest.fn();

    const { rerender } = render(
      <PolicyExemptionModal
        visible={true}
        mode="create"
        organizationId="org-1"
        lockedScope={{ scopeType: "WORKSPACE", workspaceId: "ws-1" }}
        initialData={{
          policySetId: "ps-1",
          ruleId: "aws_s3_no_public",
          justification: "Initial default justification",
        }}
        onCancel={onCancel}
        onSuccess={onSuccess}
      />
    );

    await waitForRefsLoaded();

    const ticketInput = screen.getByPlaceholderText("SEC-8842");
    const justificationInput = screen.getByPlaceholderText("Why this rule does not apply here");
    const neverExpiresSwitch = screen.getByRole("switch", { name: "Never expires" });

    fireEvent.change(ticketInput, { target: { value: "SEC-9999" } });
    fireEvent.change(justificationInput, { target: { value: "Custom user justification" } });
    fireEvent.click(neverExpiresSwitch);

    expect(neverExpiresSwitch).toHaveAttribute("aria-checked", "true");
    await waitFor(() => {
      expect(screen.queryByText("Expires on")).not.toBeInTheDocument();
    });

    // Simulate parent polling re-render with fresh inline object literals for lockedScope and initialData
    rerender(
      <PolicyExemptionModal
        visible={true}
        mode="create"
        organizationId="org-1"
        lockedScope={{ scopeType: "WORKSPACE", workspaceId: "ws-1" }}
        initialData={{
          policySetId: "ps-1",
          ruleId: "aws_s3_no_public",
          justification: "Initial default justification",
        }}
        onCancel={onCancel}
        onSuccess={onSuccess}
      />
    );

    expect(screen.getByDisplayValue("SEC-9999")).toBeInTheDocument();
    expect(screen.getByDisplayValue("Custom user justification")).toBeInTheDocument();
    expect(screen.getByRole("switch", { name: "Never expires" })).toHaveAttribute("aria-checked", "true");
    expect(screen.queryByText("Expires on")).not.toBeInTheDocument();
  });

  it("re-initializes form to defaults when closed and re-opened", async () => {
    const onCancel = jest.fn();
    const onSuccess = jest.fn();

    const { rerender } = render(
      <PolicyExemptionModal
        visible={true}
        mode="create"
        organizationId="org-1"
        initialData={{
          policySetId: "ps-1",
          ruleId: "aws_s3_no_public",
          justification: "Default justification",
        }}
        onCancel={onCancel}
        onSuccess={onSuccess}
      />
    );

    await waitForRefsLoaded();

    fireEvent.change(screen.getByPlaceholderText("SEC-8842"), { target: { value: "SEC-555" } });
    fireEvent.change(screen.getByPlaceholderText("Why this rule does not apply here"), {
      target: { value: "Edited before cancel" },
    });
    fireEvent.click(screen.getByRole("switch", { name: "Never expires" }));
    expect(screen.getByRole("switch", { name: "Never expires" })).toHaveAttribute("aria-checked", "true");

    // Close modal
    rerender(
      <PolicyExemptionModal
        visible={false}
        mode="create"
        organizationId="org-1"
        initialData={{
          policySetId: "ps-1",
          ruleId: "aws_s3_no_public",
          justification: "Default justification",
        }}
        onCancel={onCancel}
        onSuccess={onSuccess}
      />
    );

    // Re-open modal
    rerender(
      <PolicyExemptionModal
        visible={true}
        mode="create"
        organizationId="org-1"
        initialData={{
          policySetId: "ps-1",
          ruleId: "aws_s3_no_public",
          justification: "Default justification",
        }}
        onCancel={onCancel}
        onSuccess={onSuccess}
      />
    );

    await waitForRefsLoaded();

    expect(screen.getByPlaceholderText("SEC-8842")).toHaveValue("");
    expect(screen.getByPlaceholderText("Why this rule does not apply here")).toHaveValue("Default justification");
    expect(screen.getByRole("switch", { name: "Never expires" })).toHaveAttribute("aria-checked", "false");
    expect(screen.getByText("Expires on")).toBeInTheDocument();
  });

  it("re-initializes cleanly when switching edit mode to a different initialData.id, but preserves edits for the same id", async () => {
    const onCancel = jest.fn();
    const onSuccess = jest.fn();

    const { rerender } = render(
      <PolicyExemptionModal
        visible={true}
        mode="edit"
        organizationId="org-1"
        initialData={{
          id: "ex-1",
          policySetId: "ps-1",
          ruleId: "rule_one",
          ticketReference: "SEC-111",
          justification: "First exemption",
          expiresAt: "2027-06-01T00:00:00.000Z",
        }}
        onCancel={onCancel}
        onSuccess={onSuccess}
      />
    );

    await waitForRefsLoaded();

    expect(screen.getByDisplayValue("SEC-111")).toBeInTheDocument();
    expect(screen.getByRole("switch", { name: "Never expires" })).toHaveAttribute("aria-checked", "false");

    // Edit ticket reference while staying on ex-1
    fireEvent.change(screen.getByPlaceholderText("SEC-8842"), { target: { value: "SEC-111-EDITED" } });

    // Re-render with new object reference for the same id -> edits preserved
    rerender(
      <PolicyExemptionModal
        visible={true}
        mode="edit"
        organizationId="org-1"
        initialData={{
          id: "ex-1",
          policySetId: "ps-1",
          ruleId: "rule_one",
          ticketReference: "SEC-111",
          justification: "First exemption",
          expiresAt: "2027-06-01T00:00:00.000Z",
        }}
        onCancel={onCancel}
        onSuccess={onSuccess}
      />
    );
    expect(screen.getByDisplayValue("SEC-111-EDITED")).toBeInTheDocument();

    // Switch to a different edit record (ex-2, indefinite) -> form re-initializes
    rerender(
      <PolicyExemptionModal
        visible={true}
        mode="edit"
        organizationId="org-1"
        initialData={{
          id: "ex-2",
          policySetId: "ps-1",
          ruleId: "rule_two",
          ticketReference: "SEC-222",
          justification: "Second exemption",
          expiresAt: null,
        }}
        onCancel={onCancel}
        onSuccess={onSuccess}
      />
    );

    expect(screen.getByDisplayValue("rule_two")).toBeInTheDocument();
    expect(screen.getByDisplayValue("SEC-222")).toBeInTheDocument();
    expect(screen.getByDisplayValue("Second exemption")).toBeInTheDocument();
    expect(screen.getByRole("switch", { name: "Never expires" })).toHaveAttribute("aria-checked", "true");
    await waitFor(() => {
      expect(screen.queryByText("Expires on")).not.toBeInTheDocument();
    });
  });

  it("restores default 90-day expiry when toggling Never expires ON then OFF and submits non-null expiresAt", async () => {
    (axiosInstance.post as jest.Mock).mockResolvedValueOnce({
      data: { data: { id: "ex-new-3" } },
    });

    const onSuccessMock = jest.fn();

    render(
      <PolicyExemptionModal
        visible={true}
        mode="create"
        organizationId="org-1"
        initialData={{
          policySetId: "ps-1",
          ruleId: "aws_s3_no_public",
          ticketReference: "SEC-300",
          justification: "Temporary waiver",
        }}
        onCancel={jest.fn()}
        onSuccess={onSuccessMock}
      />
    );

    await waitForRefsLoaded();

    const neverExpiresSwitch = screen.getByRole("switch", { name: "Never expires" });

    // First pick a non-default 30-day expiry so toggling OFF must actively restore 90 days
    fireEvent.click(screen.getByRole("button", { name: "30 days" }));

    // Toggle ON -> clears expiresAt and hides date picker
    fireEvent.click(neverExpiresSwitch);
    expect(neverExpiresSwitch).toHaveAttribute("aria-checked", "true");
    await waitFor(() => {
      expect(screen.queryByText("Expires on")).not.toBeInTheDocument();
    });

    // Toggle OFF -> restores default 90-day expiry and shows date picker
    fireEvent.click(neverExpiresSwitch);
    expect(neverExpiresSwitch).toHaveAttribute("aria-checked", "false");
    await waitFor(() => {
      expect(screen.getByText("Expires on")).toBeInTheDocument();
    });

    fireEvent.click(screen.getByRole("button", { name: "Create exemption" }));

    await waitFor(() => {
      expect(axiosInstance.post).toHaveBeenCalledTimes(1);
    });

    const submittedPayload = (axiosInstance.post as jest.Mock).mock.calls[0][1];
    const submittedExpiresAt = submittedPayload.data.attributes.expiresAt;
    expect(typeof submittedExpiresAt).toBe("string");
    const daysUntilExpiry = (new Date(submittedExpiresAt).getTime() - Date.now()) / (1000 * 60 * 60 * 24);
    expect(daysUntilExpiry).toBeGreaterThan(89);
    expect(daysUntilExpiry).toBeLessThan(91);
    expect(onSuccessMock).toHaveBeenCalled();
  });

  it("re-initializes form when switching mode from create to edit while visible", async () => {
    const onCancel = jest.fn();
    const onSuccess = jest.fn();

    const { rerender } = render(
      <PolicyExemptionModal
        visible={true}
        mode="create"
        organizationId="org-1"
        initialData={{
          policySetId: "ps-1",
          ruleId: "rule_create",
        }}
        onCancel={onCancel}
        onSuccess={onSuccess}
      />
    );

    await waitForRefsLoaded();

    fireEvent.change(screen.getByPlaceholderText("SEC-8842"), { target: { value: "SEC-DRAFT" } });
    expect(screen.getByDisplayValue("SEC-DRAFT")).toBeInTheDocument();

    rerender(
      <PolicyExemptionModal
        visible={true}
        mode="edit"
        organizationId="org-1"
        initialData={{
          id: "ex-9",
          policySetId: "ps-1",
          ruleId: "rule_edit",
          ticketReference: "SEC-900",
          justification: "Existing exemption",
          expiresAt: null,
        }}
        onCancel={onCancel}
        onSuccess={onSuccess}
      />
    );

    expect(screen.getByText("Edit exemption", { selector: ".ant-modal-title" })).toBeInTheDocument();
    expect(screen.getByDisplayValue("rule_edit")).toBeInTheDocument();
    expect(screen.getByDisplayValue("SEC-900")).toBeInTheDocument();
    expect(screen.getByDisplayValue("Existing exemption")).toBeInTheDocument();
    expect(screen.getByRole("switch", { name: "Never expires" })).toHaveAttribute("aria-checked", "true");
    await waitFor(() => {
      expect(screen.queryByText("Expires on")).not.toBeInTheDocument();
    });
  });

  it("keeps Workspace select out of loading state while Policy set select is loading when lockedScope provides workspaceName", async () => {
    let resolvePolicySets!: (value: unknown) => void;
    (axiosInstance.get as jest.Mock).mockImplementation((url: string) => {
      if (url.includes("/policySet")) {
        return new Promise((resolve) => {
          resolvePolicySets = resolve;
        });
      }
      return Promise.resolve({ data: { data: [] } });
    });

    render(
      <PolicyExemptionModal
        visible={true}
        mode="create"
        organizationId="org-1"
        lockedScope={{
          scopeType: "WORKSPACE",
          workspaceId: "ws-1",
          workspaceName: "my-ws",
        }}
        onCancel={jest.fn()}
        onSuccess={jest.fn()}
      />
    );

    const policySetSelect = screen.getByLabelText("Policy set").closest(".ant-select");
    const workspaceSelect = screen.getByLabelText("Workspace").closest(".ant-select");

    expect(policySetSelect).toHaveClass("ant-select-loading");
    expect(workspaceSelect).not.toHaveClass("ant-select-loading");

    await act(async () => {
      resolvePolicySets({
        data: { data: [{ id: "ps-1", attributes: { name: "AWS Security Baseline" } }] },
      });
    });

    await waitFor(() => {
      expect(policySetSelect).not.toHaveClass("ant-select-loading");
    });
    expect(workspaceSelect).not.toHaveClass("ant-select-loading");
  });

  it("cancels pending ref fetch cleanly on close and resets loadingRefs without applying stale state", async () => {
    let resolvePolicySets!: (value: unknown) => void;
    (axiosInstance.get as jest.Mock).mockImplementation((url: string) => {
      if (url.includes("/policySet")) {
        return new Promise((resolve) => {
          resolvePolicySets = resolve;
        });
      }
      return Promise.resolve({ data: { data: [] } });
    });

    const { rerender } = render(
      <PolicyExemptionModal
        visible={true}
        mode="create"
        organizationId="org-1"
        onCancel={jest.fn()}
        onSuccess={jest.fn()}
      />
    );

    expect(screen.getByLabelText("Policy set").closest(".ant-select")).toHaveClass("ant-select-loading");

    rerender(
      <PolicyExemptionModal
        visible={false}
        mode="create"
        organizationId="org-1"
        onCancel={jest.fn()}
        onSuccess={jest.fn()}
      />
    );

    await act(async () => {
      resolvePolicySets({
        data: { data: [{ id: "ps-stale", attributes: { name: "Stale Policy Set" } }] },
      });
    });

    rerender(
      <PolicyExemptionModal
        visible={true}
        mode="create"
        organizationId=""
        initialData={{ policySetId: "ps-stale" }}
        onCancel={jest.fn()}
        onSuccess={jest.fn()}
      />
    );

    expect(screen.getByLabelText("Policy set").closest(".ant-select")).not.toHaveClass("ant-select-loading");
    expect(screen.queryByText("Stale Policy Set")).not.toBeInTheDocument();
  });

  it("updates Workspace select label when lockedScope workspaceName arrives on rerender while visible", async () => {
    let resolveWorkspaces!: (value: unknown) => void;
    (axiosInstance.get as jest.Mock).mockImplementation((url: string) => {
      if (url.includes("/policySet")) {
        return Promise.resolve({
          data: { data: [{ id: "ps-1", attributes: { name: "AWS Security Baseline" } }] },
        });
      }
      if (url.includes("/workspace")) {
        return new Promise((resolve) => {
          resolveWorkspaces = resolve;
        });
      }
      return Promise.resolve({ data: { data: [] } });
    });

    const { rerender } = render(
      <PolicyExemptionModal
        visible={true}
        mode="create"
        organizationId="org-1"
        lockedScope={{
          scopeType: "WORKSPACE",
          workspaceId: "ws-1",
        }}
        onCancel={jest.fn()}
        onSuccess={jest.fn()}
      />
    );

    expect(screen.getByLabelText("Workspace").closest(".ant-select")).toHaveClass("ant-select-loading");
    expect(screen.queryByText("resolved-workspace")).not.toBeInTheDocument();

    rerender(
      <PolicyExemptionModal
        visible={true}
        mode="create"
        organizationId="org-1"
        lockedScope={{
          scopeType: "WORKSPACE",
          workspaceId: "ws-1",
          workspaceName: "resolved-workspace",
        }}
        onCancel={jest.fn()}
        onSuccess={jest.fn()}
      />
    );

    expect(screen.getByText("resolved-workspace")).toBeInTheDocument();
    expect(screen.getByLabelText("Workspace").closest(".ant-select")).not.toHaveClass("ant-select-loading");

    await act(async () => {
      resolveWorkspaces({
        data: { data: [{ id: "ws-1", attributes: { name: "stale-workspace" } }] },
      });
    });

    expect(screen.getByText("resolved-workspace")).toBeInTheDocument();
    expect(screen.queryByText("stale-workspace")).not.toBeInTheDocument();
  });
});
