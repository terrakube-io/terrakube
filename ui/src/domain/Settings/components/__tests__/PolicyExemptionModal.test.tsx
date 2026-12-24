import { render, screen, fireEvent, waitFor } from "@testing-library/react";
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
      expect(axiosInstance.get).toHaveBeenCalledWith("organization/org-1/policySet");
      expect(axiosInstance.get).toHaveBeenCalledWith("organization/org-1/workspace?fields[workspace]=name");
      expect(axiosInstance.get).toHaveBeenCalledWith("organization/org-1/project");
    });
  });

  it("handles locked workspace scope properly", () => {
    render(
      <PolicyExemptionModal
        visible={true}
        mode="create"
        organizationId="org-1"
        lockedScope={{
          scopeType: "WORKSPACE",
          workspaceId: "ws-1",
          workspaceName: "frontend-prod",
        }}
        initialData={{
          ruleId: "aws_s3_bucket_no_public_access",
        }}
        onCancel={jest.fn()}
        onSuccess={jest.fn()}
      />
    );

    expect(screen.getByDisplayValue("aws_s3_bucket_no_public_access")).toBeInTheDocument();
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
});
