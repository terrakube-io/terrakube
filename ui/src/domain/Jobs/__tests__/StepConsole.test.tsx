import { render, screen } from "@testing-library/react";
import { StepConsole } from "../StepConsole";

const mockUseStepLog = jest.fn();

jest.mock("../../../hooks", () => ({
  useStepLog: (...args: unknown[]) => mockUseStepLog(...args),
}));

jest.mock("../TerminalOutput", () => ({
  TerminalOutput: ({ outputLog, emptyLabel, error }: { outputLog: string; emptyLabel?: string; error?: boolean }) =>
    error ? (
      <div data-testid="terminal">
        Could not load this step&rsquo;s log.<button type="button">Retry</button>
      </div>
    ) : (
      <pre data-testid="terminal">{outputLog || emptyLabel}</pre>
    ),
}));

jest.mock("../LiveTerminalOutput", () => ({
  LiveTerminalOutput: () => <div data-testid="live" />,
}));

const item = { id: "s1", name: "Terraform Apply", stepNumber: 1, status: "failed", output: "", outputLog: "" } as never;

const renderConsole = () =>
  render(
    <StepConsole item={item} jobId="j" organizationId="o" structured={{ hasStructuredView: false }} uiType="console" />
  );

beforeEach(() => jest.clearAllMocks());

it("warns that the console output is incomplete when only the archived parts could be read", () => {
  mockUseStepLog.mockReturnValue({
    state: "success",
    text: "Applying...",
    truncated: false,
    incomplete: true,
    retry: jest.fn(),
  });

  renderConsole();

  expect(screen.getByTestId("console-output-incomplete")).toBeInTheDocument();
  expect(screen.getByText("Console output is incomplete")).toBeInTheDocument();
  expect(screen.getByTestId("terminal")).toHaveTextContent("Applying...");
});

it("shows no warning for a complete log", () => {
  mockUseStepLog.mockReturnValue({
    state: "success",
    text: "Apply complete!",
    truncated: false,
    incomplete: false,
    retry: jest.fn(),
  });

  renderConsole();

  expect(screen.queryByTestId("console-output-incomplete")).not.toBeInTheDocument();
});

it("shows no warning while the log is loading or failed to load", () => {
  mockUseStepLog.mockReturnValue({
    state: "error",
    text: "",
    truncated: false,
    incomplete: true,
    retry: jest.fn(),
  });

  renderConsole();

  expect(screen.queryByTestId("console-output-incomplete")).not.toBeInTheDocument();
});

describe("a step that was not executed", () => {
  const notExecutedApply = { ...(item as object), status: "notExecuted" } as never;

  const renderNotExecuted = () =>
    render(
      <StepConsole
        item={notExecutedApply}
        jobId="j"
        organizationId="o"
        structured={{ hasStructuredView: false }}
        uiType="structured"
        contextAvailability="unavailable"
      />
    );

  it("does not warn that structured output is unavailable", () => {
    mockUseStepLog.mockReturnValue({ state: "error", text: "", truncated: false, incomplete: false, retry: jest.fn() });

    renderNotExecuted();

    expect(screen.queryByText("Structured output temporarily unavailable")).not.toBeInTheDocument();
    expect(screen.getByTestId("terminal")).toHaveTextContent("This step was not executed.");
  });

  it("still shows a log when one exists", () => {
    mockUseStepLog.mockReturnValue({
      state: "success",
      text: "partial output",
      truncated: false,
      incomplete: false,
      retry: jest.fn(),
    });

    renderNotExecuted();

    expect(screen.getByTestId("terminal")).toHaveTextContent("partial output");
  });

  it("says the step was not executed when the log comes back empty", () => {
    mockUseStepLog.mockReturnValue({
      state: "empty",
      text: "",
      truncated: false,
      incomplete: false,
      retry: jest.fn(),
    });

    renderNotExecuted();

    expect(screen.queryByText("Structured output temporarily unavailable")).not.toBeInTheDocument();
    expect(screen.getByTestId("terminal")).toHaveTextContent("This step was not executed.");
  });
});

it("renders the UI template from the job context without active content", () => {
  mockUseStepLog.mockReturnValue({ state: "success", text: "", truncated: false, incomplete: false, retry: jest.fn() });

  const { container } = render(
    <StepConsole
      item={item}
      jobId="j"
      organizationId="o"
      structured={{
        hasStructuredView: true,
        template:
          '<table class="report"><tr><td>cost</td></tr></table>' +
          '<a href="https://example.test/report" style="position: fixed; inset: 0; color: red">report</a>' +
          '<iframe srcdoc="<script>alert(1)</script>"></iframe><img src="x" onerror="alert(1)">',
      }}
      uiType="structured"
    />
  );

  expect(screen.getByText("cost")).toBeInTheDocument();
  expect(container.querySelector("table.report")).not.toBeNull();
  expect(container.querySelector("iframe")).toBeNull();
  expect(container.querySelector("img")?.getAttribute("onerror")).toBeNull();

  const link = screen.getByRole("link", { name: "report" });
  expect(link).toHaveAttribute("rel", "noopener noreferrer");
  expect(link.getAttribute("style") ?? "").not.toMatch(/position\s*:/i);
  expect(link.closest('[style*="contain: paint"]')).not.toBeNull();
});

describe("a discarded step", () => {
  const rejectedStep = { ...(item as object), name: "Approve Apply", status: "rejected" } as never;

  const renderRejected = () =>
    render(
      <StepConsole
        item={rejectedStep}
        jobId="j"
        organizationId="o"
        structured={{ hasStructuredView: false, associatedPlanIsNoChange: true }}
        uiType="structured"
        contextAvailability="unavailable"
      />
    );

  it("shows its log, without a no-op or a structured output notice", () => {
    mockUseStepLog.mockReturnValue({
      state: "success",
      text: "onReject output",
      truncated: false,
      incomplete: false,
      retry: jest.fn(),
    });

    renderRejected();

    expect(screen.getByTestId("terminal")).toHaveTextContent("onReject output");
    expect(screen.queryByText("Apply completed with no changes.")).not.toBeInTheDocument();
    expect(screen.queryByText("Structured output temporarily unavailable")).not.toBeInTheDocument();
  });

  it.each([
    ["is not found", { state: "error", notFound: true }],
    ["is empty", { state: "empty", notFound: false }],
  ])("says the step was discarded when the log %s", (_, result) => {
    mockUseStepLog.mockReturnValue({ ...result, text: "", truncated: false, incomplete: false, retry: jest.fn() });

    renderRejected();

    expect(screen.getByTestId("terminal")).toHaveTextContent("This step was discarded.");
    expect(screen.queryByText(/Could not load/)).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Retry" })).not.toBeInTheDocument();
  });

  it("keeps the error notice and Retry when the log fails to load", () => {
    mockUseStepLog.mockReturnValue({
      state: "error",
      notFound: false,
      text: "",
      truncated: false,
      incomplete: false,
      retry: jest.fn(),
    });

    renderRejected();

    expect(screen.getByTestId("terminal")).toHaveTextContent(/Could not load/);
    expect(screen.getByRole("button", { name: "Retry" })).toBeInTheDocument();
    expect(screen.queryByText("This step was discarded.")).not.toBeInTheDocument();
  });
});
