import { render, screen, fireEvent, waitFor, within } from "@testing-library/react";
import { PolicyChecksOutput } from "../PolicyChecksOutput";
import { registerResourceLocator } from "../resourceNavigation";
import { PolicyEvaluationContext } from "../../types";

window._env_ = {
  REACT_APP_AUTHORITY: "http://localhost/authority",
  REACT_APP_CLIENT_ID: "client-id",
  REACT_APP_REDIRECT_URI: "http://localhost/redirect",
  REACT_APP_SCOPE: "openid",
  REACT_APP_TERRAKUBE_API_URL: "http://localhost:8080/api/v1",
  REACT_APP_TERRAKUBE_VERSION: "test",
  REACT_APP_REGISTRY_URI: "http://localhost:8080/registry",
};

const getMock = jest.fn();
const postMock = jest.fn();
const patchMock = jest.fn();

jest.mock("../../../config/axiosConfig", () => ({
  __esModule: true,
  default: {
    post: (...args: unknown[]) => postMock(...args),
    patch: (...args: unknown[]) => patchMock(...args),
    get: (...args: unknown[]) => getMock(...args),
  },
  axiosRegistry: {
    get: jest.fn().mockResolvedValue({ data: { data: [{ id: "polchk-1" }] } }),
    post: (...args: unknown[]) => postMock(...args),
  },
  getErrorMessage: (err: any) => err?.message || "Error",
}));

describe("PolicyChecksOutput", () => {
  const sampleEvaluation: PolicyEvaluationContext = {
    jobId: "123",
    passedRules: 8,
    warningRules: 1,
    softMandatoryViolations: 1,
    hardMandatoryViolations: 1,
    results: [
      {
        policySetName: "security-baseline",
        enforcementLevel: "hard-mandatory",
        violations: [
          {
            ruleId: "no_public_ssh",
            address: "azurerm_network_security_rule.allow_ssh",
            message: "Inbound SSH open to 0.0.0.0/0",
          },
        ],
      },
      {
        policySetName: "tagging-rules",
        enforcementLevel: "soft-mandatory",
        violations: [
          {
            ruleId: "require_owner_tag",
            address: "azurerm_resource_group.rg",
            message: "Resource group missing owner tag",
          },
        ],
      },
      {
        policySetName: "azure-networking",
        enforcementLevel: "hard-mandatory",
        exemptedViolations: [
          {
            ruleId: "azure_apim_no_public_network",
            address: "azurerm_api_management.partner_gateway",
            ticketReference: "SEC-8842",
            justification: "Approved third-party integration gateway for Partner Corp",
            expiresAt: "2026-12-31T00:00:00.000Z",
          },
        ],
      },
      {
        policySetName: "cost-advisory",
        enforcementLevel: "advisory",
        violations: [
          {
            ruleId: "expensive_vm_size",
            address: "azurerm_linux_virtual_machine.compute",
            message: "Standard_D16s_v5 exceeds recommended dev size",
          },
        ],
      },
    ],
  };

  beforeEach(() => {
    jest.clearAllMocks();
    getMock.mockResolvedValue({ data: { data: [] } });
    postMock.mockResolvedValue({ data: { success: true } });
    patchMock.mockResolvedValue({ data: { success: true } });
  });

  it("renders summary badges correctly", () => {
    render(<PolicyChecksOutput policyEvaluation={sampleEvaluation} jobId="123" />);

    expect(screen.getByTestId("pill-passed")).toHaveTextContent("Passed8");
    expect(screen.getByTestId("pill-exempted")).toHaveTextContent("Exempted1");
    expect(screen.getByTestId("pill-warning")).toHaveTextContent("Advisory1");
    expect(screen.getByTestId("pill-soft")).toHaveTextContent("Soft mandatory1");
    expect(screen.getByTestId("pill-hard")).toHaveTextContent("Hard mandatory1");
  });

  it("renders exemption card with ticket, countdown, and justification", () => {
    render(<PolicyChecksOutput policyEvaluation={sampleEvaluation} jobId="123" />);

    expect(screen.getByText("azure_apim_no_public_network")).toBeInTheDocument();
    expect(screen.getByTestId("exemption-card")).toBeInTheDocument();
    expect(screen.getByText(/Ticket: SEC-8842/)).toBeInTheDocument();
    expect(screen.getByText(/Approved third-party integration gateway for Partner Corp/)).toBeInTheDocument();
  });

  it("filters rules by category", () => {
    render(<PolicyChecksOutput policyEvaluation={sampleEvaluation} jobId="123" />);

    // Click 'Exempted' filter
    fireEvent.click(screen.getByRole("button", { name: /^exempted/i }));

    expect(screen.getByText("azure_apim_no_public_network")).toBeInTheDocument();
    expect(screen.queryByText("no_public_ssh")).not.toBeInTheDocument();

    // Hard and soft mandatory violations each have their own filter
    fireEvent.click(screen.getByRole("button", { name: /^hard mandatory/i }));
    expect(screen.getByText("no_public_ssh").closest('[data-testid="rule-card"]')).toHaveClass(
      "policy-rule-card--hard"
    );
    expect(screen.queryByText("require_owner_tag")).not.toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: /^soft mandatory/i }));
    expect(screen.getByText("require_owner_tag")).toBeInTheDocument();
    expect(screen.queryByText("no_public_ssh")).not.toBeInTheDocument();
    expect(screen.queryByText("azure_apim_no_public_network")).not.toBeInTheDocument();

    // Click 'Advisory' filter
    fireEvent.click(screen.getByRole("button", { name: /^advisory/i }));

    expect(screen.getByText("expensive_vm_size")).toBeInTheDocument();
    expect(screen.queryByText("no_public_ssh")).not.toBeInTheDocument();
    expect(screen.queryByText("require_owner_tag")).not.toBeInTheDocument();
  });

  it("supports deep-link to resource in plan diff", () => {
    const scrollMock = jest.fn();
    const dummyElement = document.createElement("div");
    dummyElement.id = "resource-azurerm_network_security_rule.allow_ssh";
    dummyElement.scrollIntoView = scrollMock;
    document.body.appendChild(dummyElement);

    render(<PolicyChecksOutput policyEvaluation={sampleEvaluation} jobId="123" />);

    const deepLinkBtn = screen.getByTestId("deep-link-no_public_ssh");
    fireEvent.click(deepLinkBtn);

    expect(scrollMock).toHaveBeenCalledWith({ behavior: "smooth", block: "center" });

    document.body.removeChild(dummyElement);
  });

  it("deep-links to a for_each resource whose address contains quotes", () => {
    const address = 'module.example.google_project_iam_member.secret_accessor["app-a"]';
    const evaluation: PolicyEvaluationContext = {
      jobId: "123",
      passedRules: 0,
      warningRules: 0,
      softMandatoryViolations: 0,
      hardMandatoryViolations: 1,
      results: [
        {
          policySetName: "iam-baseline",
          enforcementLevel: "hard-mandatory",
          violations: [{ ruleId: "no_secret_accessor", address, message: "Secret accessor granted" }],
        },
      ],
    };
    const scrollMock = jest.fn();
    const planRow = document.createElement("div");
    planRow.setAttribute("data-resource-address", address);
    planRow.scrollIntoView = scrollMock;
    document.body.appendChild(planRow);

    render(<PolicyChecksOutput policyEvaluation={evaluation} jobId="123" />);

    expect(() => fireEvent.click(screen.getByTestId("deep-link-no_secret_accessor"))).not.toThrow();
    expect(scrollMock).toHaveBeenCalledWith({ behavior: "smooth", block: "center" });

    document.body.removeChild(planRow);
  });

  it("scrolls a virtualized plan to a resource outside its window, then highlights it", async () => {
    const address = "azurerm_network_security_rule.allow_ssh";
    const scrollMock = jest.fn();
    const locator = jest.fn((target: string) => {
      // Stands in for StructuredPlanOutput: scrolling its viewport mounts the row.
      const row = document.createElement("div");
      row.setAttribute("data-resource-address", target);
      row.scrollIntoView = scrollMock;
      document.body.appendChild(row);
      return true;
    });
    const unregister = registerResourceLocator(locator);

    render(<PolicyChecksOutput policyEvaluation={sampleEvaluation} jobId="123" />);
    fireEvent.click(screen.getByTestId("deep-link-no_public_ssh"));

    expect(locator).toHaveBeenCalledWith(address);
    await waitFor(() => expect(scrollMock).toHaveBeenCalledWith({ behavior: "smooth", block: "center" }));

    unregister();
    document.querySelectorAll("[data-resource-address]").forEach((el) => el.remove());
  });

  it("opens override drawer and submits justification", async () => {
    const onOverrideSuccess = jest.fn();
    render(
      <PolicyChecksOutput
        policyEvaluation={sampleEvaluation}
        jobId="123"
        organizationId="org-123"
        canApprove
        onOverrideSuccess={onOverrideSuccess}
      />
    );

    const overrideBtn = screen.getByTestId("override-button");
    fireEvent.click(overrideBtn);

    expect(screen.getByText("Override soft-mandatory policy checks")).toBeInTheDocument();

    const textarea = screen.getByPlaceholderText(/Approved by SecOps for emergency mitigation/i);
    fireEvent.change(textarea, { target: { value: "Approved hotfix exception" } });

    const submitBtn = screen.getByTestId("submit-override-btn");
    fireEvent.click(submitBtn);

    await waitFor(() => {
      expect(postMock).toHaveBeenCalledWith("/remote/tfe/v2/policy-checks/polchk-1/actions/override", {
        justification: "Approved hotfix exception",
      });
      expect(patchMock).toHaveBeenCalledWith(
        "organization/org-123/job/123",
        { data: { type: "job", id: "123", attributes: { status: "approved" } } },
        { headers: { "Content-Type": "application/vnd.api+json" } }
      );
      expect(onOverrideSuccess).toHaveBeenCalled();
    });
  });

  it("correctly identifies SOFT_MANDATORY with underscore as soft mandatory violation card", () => {
    const underscoreEvaluation: PolicyEvaluationContext = {
      jobId: "124",
      passedRules: 0,
      warningRules: 0,
      softMandatoryViolations: 1,
      hardMandatoryViolations: 0,
      results: [
        {
          policySetName: "password-policy",
          enforcementLevel: "SOFT_MANDATORY",
          violations: [
            {
              ruleId: "password_length_soft_mandatory",
              address: "random_password.password",
              message: "Password length less than 16",
            },
          ],
        },
      ],
    };

    render(<PolicyChecksOutput policyEvaluation={underscoreEvaluation} jobId="124" />);

    const ruleCard = screen.getByTestId("rule-card");
    expect(ruleCard).toHaveClass("policy-rule-card--soft");
    expect(within(ruleCard).getByText("Soft mandatory")).toBeInTheDocument();
    expect(screen.queryByText("Hard mandatory")).not.toBeInTheDocument();
  });

  it("disables override and discard without the approve permission and says why", async () => {
    render(<PolicyChecksOutput policyEvaluation={sampleEvaluation} jobId="123" status="waitingApproval" />);

    const override = screen.getByTestId("override-button");
    expect(override).toBeDisabled();
    expect(screen.getByTestId("reject-button")).toBeDisabled();
    fireEvent.click(override);
    expect(screen.queryByText("Override soft-mandatory policy checks")).not.toBeInTheDocument();

    fireEvent.mouseOver(override.parentElement!);
    expect(
      (await screen.findAllByText("You do not have permission to approve runs on this workspace.")).length
    ).toBeGreaterThan(0);
  });

  it("names the result filter and the search box differently", () => {
    render(<PolicyChecksOutput policyEvaluation={sampleEvaluation} jobId="123" />);

    expect(screen.getByRole("group", { name: "Filter by result" })).toBeInTheDocument();
    expect(screen.getByRole("textbox", { name: "Search policy results" })).toBeInTheDocument();
    expect(screen.queryByLabelText("Filter policy results")).not.toBeInTheDocument();
  });

  it("hides the override banner and says Overridden once the evaluation was already overridden", () => {
    render(
      <PolicyChecksOutput
        policyEvaluation={sampleEvaluation}
        jobId="123"
        status="waitingApproval"
        canApprove
        overridden
      />
    );

    expect(screen.queryByTestId("override-button")).not.toBeInTheDocument();
    expect(screen.queryByTestId("reject-button")).not.toBeInTheDocument();
    expect(screen.queryByRole("region", { name: "Policy decision" })).not.toBeInTheDocument();
    expect(screen.getByTestId("policy-overridden-note")).toHaveTextContent(/Overridden/);
  });

  it("hides override and reject buttons when status is approved, rejected, or completed", () => {
    const { rerender } = render(
      <PolicyChecksOutput policyEvaluation={sampleEvaluation} jobId="123" status="waitingApproval" />
    );

    expect(screen.getByTestId("override-button")).toBeInTheDocument();
    expect(screen.getByTestId("reject-button")).toBeInTheDocument();

    rerender(<PolicyChecksOutput policyEvaluation={sampleEvaluation} jobId="123" status="approved" />);
    expect(screen.queryByTestId("override-button")).not.toBeInTheDocument();
    expect(screen.queryByTestId("reject-button")).not.toBeInTheDocument();

    rerender(<PolicyChecksOutput policyEvaluation={sampleEvaluation} jobId="123" status="rejected" />);
    expect(screen.queryByTestId("override-button")).not.toBeInTheDocument();
    expect(screen.queryByTestId("reject-button")).not.toBeInTheDocument();

    rerender(<PolicyChecksOutput policyEvaluation={sampleEvaluation} jobId="123" status="completed" />);
    expect(screen.queryByTestId("override-button")).not.toBeInTheDocument();
    expect(screen.queryByTestId("reject-button")).not.toBeInTheDocument();
  });

  it("rejects policy override from drawer and marks job as rejected", async () => {
    const onRejectSuccess = jest.fn();
    render(
      <PolicyChecksOutput
        policyEvaluation={sampleEvaluation}
        jobId="123"
        organizationId="org-123"
        status="waitingApproval"
        canApprove
        onRejectSuccess={onRejectSuccess}
      />
    );

    fireEvent.click(screen.getByTestId("override-button"));

    const textarea = screen.getByPlaceholderText(/Approved by SecOps for emergency mitigation/i);
    fireEvent.change(textarea, { target: { value: "Violates security policy - rejected" } });

    // Discarding asks first and states the consequence
    fireEvent.click(screen.getByTestId("reject-override-btn"));
    expect(screen.getByText(/The plan is not applied and the run is marked as discarded/)).toBeInTheDocument();
    expect(patchMock).not.toHaveBeenCalled();
    const confirm = screen
      .getAllByRole("button", { name: "Discard run" })
      .find((button) => button.classList.contains("ant-btn-primary"));
    fireEvent.click(confirm!);

    await waitFor(() => {
      expect(patchMock).toHaveBeenCalledWith(
        "organization/org-123/job/123",
        {
          data: {
            type: "job",
            id: "123",
            attributes: {
              status: "rejected",
              comments: "Violates security policy - rejected",
            },
          },
        },
        { headers: { "Content-Type": "application/vnd.api+json" } }
      );
      expect(onRejectSuccess).toHaveBeenCalled();
    });
  });

  it("does not render a cancel button in the override drawer", () => {
    render(
      <PolicyChecksOutput
        policyEvaluation={sampleEvaluation}
        jobId="123"
        organizationId="org-123"
        status="waitingApproval"
        canApprove
      />
    );

    fireEvent.click(screen.getByTestId("override-button"));
    expect(screen.queryByTestId("cancel-override-btn")).not.toBeInTheDocument();
    expect(screen.queryByText("Cancel")).not.toBeInTheDocument();
  });

  it("handles numeric timestamp expiresAt without throwing expiresAt.slice is not a function", () => {
    const timestampEvaluation: any = {
      status: "passed",
      results: [
        {
          policySetName: "password-policy",
          enforcementLevel: "hard-mandatory",
          exemptedViolations: [
            {
              ruleId: "password_length_hard_mandatory",
              address: "module.password",
              ticketReference: "SEC-101",
              justification: "Legacy waiver",
              expiresAt: 1924905600000, // Year 2031 timestamp (number)
            },
          ],
        },
      ],
    };

    render(<PolicyChecksOutput policyEvaluation={timestampEvaluation} jobId="123" organizationId="org-123" />);

    expect(screen.getByText(/Active policy exemption/)).toBeInTheDocument();
    expect(screen.getByText(/Expires/)).toBeInTheDocument();
    expect(screen.getByText(/2030-12-31/)).toBeInTheDocument();
  });

  it("extracts warning details from bufferedLogs when violations array was not populated", () => {
    const legacyWarningEvaluation: PolicyEvaluationContext = {
      jobId: "125",
      passedRules: 0,
      warningRules: 1,
      softMandatoryViolations: 1,
      hardMandatoryViolations: 0,
      results: [
        {
          policySetName: "password-length-advisory",
          enforcementLevel: "ADVISORY",
          warningRules: 1,
          violations: [],
          bufferedLogs: [
            "\u001B[36m[WARN]\u001B[0m Rule 'password_length_advisory' on 'random_password.db_password_advisory': Password length is 14 characters. While acceptable, 16 or more characters is strongly recommended.",
          ],
        },
        {
          policySetName: "password-length-soft-mandatory",
          enforcementLevel: "SOFT_MANDATORY",
          softMandatoryViolations: 1,
          violations: [
            {
              ruleId: "password_length_soft_mandatory",
              address: "random_password.db_password_soft_fail",
              message:
                "Password length of 10 characters is below organizational standard (min 12). Requires SecOps override approval.",
            },
          ],
        },
      ],
    };

    render(<PolicyChecksOutput policyEvaluation={legacyWarningEvaluation} jobId="125" />);

    // Click 'Warnings' filter
    fireEvent.click(screen.getByRole("button", { name: /^advisory/i }));

    expect(screen.getByText("password_length_advisory")).toBeInTheDocument();
    expect(screen.getByText("random_password.db_password_advisory")).toBeInTheDocument();
    expect(screen.getByText(/Password length is 14 characters/)).toBeInTheDocument();
    expect(screen.queryByText("No policy results match your filter.")).not.toBeInTheDocument();
  });

  it("identifies violation with status WARNING in HARD_MANDATORY policy set as warning card", () => {
    const mixedEvaluation: PolicyEvaluationContext = {
      jobId: "126",
      passedRules: 0,
      warningRules: 1,
      softMandatoryViolations: 0,
      hardMandatoryViolations: 1,
      results: [
        {
          policySetName: "security-suite",
          enforcementLevel: "HARD_MANDATORY",
          hardMandatoryViolations: 1,
          warningRules: 1,
          violations: [
            {
              ruleId: "s3_bucket_deny",
              address: "aws_s3_bucket.data",
              message: "S3 bucket is public",
              status: "FAILED",
            },
            {
              ruleId: "s3_lifecycle_warn",
              address: "aws_s3_bucket.data",
              message: "Lifecycle rule recommended",
              status: "WARNING",
            },
          ],
        },
      ],
    };

    render(<PolicyChecksOutput policyEvaluation={mixedEvaluation} jobId="126" />);

    // Click 'Warnings' filter
    fireEvent.click(screen.getByRole("button", { name: /^advisory/i }));

    expect(screen.getByText("s3_lifecycle_warn")).toBeInTheDocument();
    expect(screen.queryByText("s3_bucket_deny")).not.toBeInTheDocument();

    // Click 'Violations' filter
    fireEvent.click(screen.getByRole("button", { name: /^hard mandatory/i }));

    expect(screen.getByText("s3_bucket_deny").closest('[data-testid="rule-card"]')).toHaveClass(
      "policy-rule-card--hard"
    );
    expect(screen.queryByText("s3_lifecycle_warn")).not.toBeInTheDocument();
  });

  it("renders passed policies, passed tab, and allows toggling execution logs", () => {
    const passedEvaluation: PolicyEvaluationContext = {
      jobId: "127",
      passedRules: 2,
      warningRules: 0,
      softMandatoryViolations: 0,
      hardMandatoryViolations: 0,
      results: [
        {
          policySetName: "aws-baseline-security",
          enforcementLevel: "HARD_MANDATORY",
          status: "PASSED",
          passedRules: 1,
          bufferedLogs: [
            "\u001B[1;34m🔍 Checking Policy Set: aws-baseline-security\u001B[0m",
            "✔ All policy rules passed.",
          ],
        },
        {
          policySetName: "tagging-compliance",
          enforcementLevel: "ADVISORY",
          status: "PASSED",
          passedRules: 1,
          bufferedLogs: [
            "\u001B[1;34m🔍 Checking Policy Set: tagging-compliance\u001B[0m",
            "✔ Mandatory tags validated.",
          ],
        },
      ],
    };

    render(<PolicyChecksOutput policyEvaluation={passedEvaluation} jobId="127" />);

    // Filter chips: All 2 and Passed 2; empty severities stay hidden
    expect(screen.getByTestId("pill-passed")).toHaveTextContent("Passed2");
    expect(screen.getByRole("button", { name: "All 2" })).toBeInTheDocument();
    expect(screen.queryByTestId("pill-hard")).not.toBeInTheDocument();

    // Both passed cards rendered in 'All' view
    expect(screen.getByText("aws-baseline-security")).toBeInTheDocument();
    expect(screen.getByText("tagging-compliance")).toBeInTheDocument();
    const cards = screen.getAllByTestId("rule-card");
    expect(cards).toHaveLength(2);
    expect(within(cards[0]).getByText("Passed")).toBeInTheDocument();
    expect(within(cards[0]).getByText("Hard mandatory")).toBeInTheDocument();
    expect(within(cards[1]).getByText("Advisory")).toBeInTheDocument();

    // Execution logs can be expanded and collapsed
    const toggleLogsBtn = screen.getByTestId("toggle-logs-aws-baseline-security");
    expect(toggleLogsBtn).toHaveTextContent("View execution logs");
    fireEvent.click(toggleLogsBtn);

    expect(screen.getByTestId("logs-content-aws-baseline-security")).toBeInTheDocument();
    expect(screen.getByText(/✔ All policy rules passed\./)).toBeInTheDocument();
    expect(toggleLogsBtn).toHaveTextContent("Hide execution logs");

    fireEvent.click(toggleLogsBtn);
    expect(screen.queryByTestId("logs-content-aws-baseline-security")).not.toBeInTheDocument();
  });

  it("toggles filter when clicking summary pills in header", () => {
    const passedEvaluation: PolicyEvaluationContext = {
      jobId: "128",
      passedRules: 2,
      warningRules: 0,
      softMandatoryViolations: 0,
      hardMandatoryViolations: 0,
      results: [
        {
          policySetName: "aws-baseline-security",
          enforcementLevel: "HARD_MANDATORY",
          status: "PASSED",
          passedRules: 1,
        },
        {
          policySetName: "tagging-compliance",
          enforcementLevel: "ADVISORY",
          status: "PASSED",
          passedRules: 1,
        },
      ],
    };

    render(<PolicyChecksOutput policyEvaluation={passedEvaluation} jobId="128" />);

    const passedPill = screen.getByTestId("pill-passed");
    const allPill = screen.getByRole("button", { name: "All 2" });

    // Initial state is 'All'
    expect(allPill).toHaveAttribute("aria-pressed", "true");
    expect(passedPill).toHaveAttribute("aria-pressed", "false");

    // Click passed pill -> switches to passed
    fireEvent.click(passedPill);
    expect(passedPill).toHaveAttribute("aria-pressed", "true");
    expect(allPill).toHaveAttribute("aria-pressed", "false");

    // Click passed pill again -> toggles back to all
    fireEvent.click(passedPill);
    expect(allPill).toHaveAttribute("aria-pressed", "true");
    expect(passedPill).toHaveAttribute("aria-pressed", "false");
  });

  it("filters passed rules with search input", () => {
    const passedEvaluation: PolicyEvaluationContext = {
      jobId: "129",
      passedRules: 2,
      results: [
        {
          policySetName: "aws-baseline-security",
          enforcementLevel: "HARD_MANDATORY",
          status: "PASSED",
          passedRules: 1,
        },
        {
          policySetName: "tagging-compliance",
          enforcementLevel: "ADVISORY",
          status: "PASSED",
          passedRules: 1,
        },
      ],
    };

    render(<PolicyChecksOutput policyEvaluation={passedEvaluation} jobId="129" />);

    const searchInput = screen.getByRole("textbox", { name: "Search policy results" });
    fireEvent.change(searchInput, { target: { value: "tagging" } });

    expect(screen.getByText("tagging-compliance")).toBeInTheDocument();
    expect(screen.queryByText("aws-baseline-security")).not.toBeInTheDocument();

    fireEvent.change(searchInput, { target: { value: "nonexistent" } });
    expect(screen.getByText("No policy results match your filter.")).toBeInTheDocument();
  });

  it("preserves exemption modal edits and Never expires toggle across polling rerenders", async () => {
    getMock.mockImplementation((url: string) => {
      if (url.includes("/teams/permissions/organization/")) {
        return Promise.resolve({ data: { managePolicies: true } });
      }
      return Promise.resolve({ data: { data: [] } });
    });

    const { rerender } = render(
      <PolicyChecksOutput policyEvaluation={sampleEvaluation} jobId="123" organizationId="org-123" workspaceId="ws-1" />
    );

    const addExemptionBtn = screen.getByTestId("add-exemption-no_public_ssh");
    await waitFor(() => {
      expect(addExemptionBtn).toBeEnabled();
    });

    fireEvent.click(addExemptionBtn);

    expect(screen.getByText("Create exemption", { selector: ".ant-modal-title" })).toBeInTheDocument();
    await waitFor(() => {
      expect(getMock).toHaveBeenCalledWith("organization/org-123/policySet");
      expect(document.querySelector(".ant-select-loading")).not.toBeInTheDocument();
    });

    const addressInput = screen.getByLabelText("Resource address");
    expect(addressInput).toHaveValue("azurerm_network_security_rule.allow_ssh");
    fireEvent.change(addressInput, { target: { value: "" } });
    expect(screen.getByPlaceholderText("Why this rule does not apply here")).toHaveValue("");
    const ticketInput = screen.getByPlaceholderText("SEC-8842");
    const neverExpiresSwitch = screen.getByRole("switch", { name: "Never expires" });

    fireEvent.change(ticketInput, { target: { value: "SEC-7777" } });
    fireEvent.click(neverExpiresSwitch);

    expect(neverExpiresSwitch).toHaveAttribute("aria-checked", "true");
    await waitFor(() => {
      expect(screen.queryByText("Expires on")).not.toBeInTheDocument();
    });

    // Simulate Run Details polling passing a fresh policyEvaluation object reference
    const polledEvaluation: PolicyEvaluationContext = {
      ...sampleEvaluation,
      results: sampleEvaluation.results?.map((result) => ({ ...result })),
    };

    rerender(
      <PolicyChecksOutput policyEvaluation={polledEvaluation} jobId="123" organizationId="org-123" workspaceId="ws-1" />
    );

    expect(screen.getByDisplayValue("SEC-7777")).toBeInTheDocument();
    expect(screen.getByRole("switch", { name: "Never expires" })).toHaveAttribute("aria-checked", "true");
    expect(screen.queryByText("Expires on")).not.toBeInTheDocument();
  });

  it("passes workspaceName into PolicyExemptionModal lockedScope so workspaces and projects are not fetched", async () => {
    getMock.mockImplementation((url: string) => {
      if (url.includes("/teams/permissions/organization/")) {
        return Promise.resolve({ data: { managePolicies: true } });
      }
      if (url.includes("/policySet")) {
        return Promise.resolve({ data: { data: [{ id: "ps-1", attributes: { name: "security-baseline" } }] } });
      }
      return Promise.resolve({ data: { data: [] } });
    });

    render(
      <PolicyChecksOutput
        policyEvaluation={sampleEvaluation}
        jobId="123"
        organizationId="org-123"
        workspaceId="ws-1"
        workspaceName="prod-network"
      />
    );

    const addExemptionBtn = screen.getByTestId("add-exemption-no_public_ssh");
    await waitFor(() => {
      expect(addExemptionBtn).not.toBeDisabled();
    });

    getMock.mockClear();
    fireEvent.click(addExemptionBtn);

    await waitFor(() => {
      expect(getMock).toHaveBeenCalledWith("organization/org-123/policySet");
    });

    expect(screen.getByText("prod-network")).toBeInTheDocument();
    expect(getMock).toHaveBeenCalledTimes(1);
    expect(getMock).not.toHaveBeenCalledWith("organization/org-123/workspace?fields[workspace]=name");
    expect(getMock).not.toHaveBeenCalledWith("organization/org-123/project");
  });
});
