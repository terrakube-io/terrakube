import { fireEvent, render, screen } from "@testing-library/react";
import { renderToStaticMarkup } from "react-dom/server";
import { StructuredPlanOutput } from "../StructuredPlanOutput";

describe("StructuredPlanOutput", () => {
  it("renders a success-toned empty state when there are no changes", () => {
    render(<StructuredPlanOutput changes={[]} />);

    expect(screen.getByText("Your infrastructure matches the configuration — no changes needed.")).toBeInTheDocument();
  });

  it("shows an in-progress state instead of a false success state while the step is still running", () => {
    render(<StructuredPlanOutput changes={[]} isStepRunning />);

    expect(
      screen.queryByText("Your infrastructure matches the configuration — no changes needed.")
    ).not.toBeInTheDocument();
    expect(screen.getByText(/plan is running/i)).toBeInTheDocument();
  });

  it("surfaces diagnostics instead of a false success state when a failed plan produced no changes", () => {
    render(
      <StructuredPlanOutput
        changes={[]}
        jobDiagnostics={[{ severity: "error", summary: "Failed to initialize backend", detail: "connection refused" }]}
      />
    );

    expect(
      screen.queryByText("Your infrastructure matches the configuration — no changes needed.")
    ).not.toBeInTheDocument();
    expect(
      screen.getByText("Failed to initialize backend", { selector: ".structured-plan-jobDiagnostic--error span" })
    ).toBeInTheDocument();
  });

  it("counts and filters state removals separately from destroys, including older snapshots", () => {
    render(
      <StructuredPlanOutput
        changes={[
          { address: "aws_instance.old", action: "unknown", actions: ["forget"] },
          { address: "aws_instance.streamed", action: "remove" },
          { address: "aws_instance.current", action: "forget" },
          { address: "aws_instance.destroy", action: "delete" },
        ]}
      />
    );

    expect(screen.getByText("3 to forget")).toBeInTheDocument();
    expect(screen.getByText("1 to destroy")).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "Filter by operation" }));
    fireEvent.click(screen.getByRole("checkbox", { name: "Forget (3)" }));
    expect(screen.queryByText("aws_instance.destroy")).not.toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: /aws_instance.old/ }));
    expect(screen.getByText("forget")).toBeInTheDocument();
  });

  it("renders a normalized replacement label", () => {
    render(
      <StructuredPlanOutput
        changes={[
          {
            address: "aws_instance.example",
            action: "replace",
            actions: ["delete", "create"],
            before: {
              instance_type: "t3.small",
            },
            after: {
              instance_type: "t3.medium",
            },
          },
        ]}
      />
    );

    expect(screen.getByText("1 to create")).toBeInTheDocument();
    expect(screen.getByText("1 to destroy")).toBeInTheDocument();
    expect(screen.getByText("Actions: 0 to invoke")).toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: /aws_instance\.example/i }));

    expect(screen.getByText("replace")).toBeInTheDocument();
    expect(screen.getByText("aws_instance.example")).toBeInTheDocument();
    expect(screen.getByText("instance_type")).toBeInTheDocument();
    expect(screen.getByText('"t3.small"')).toBeInTheDocument();
    expect(screen.getByText('"t3.medium"')).toBeInTheDocument();
  });

  it("expands a newly created resource's attributes individually instead of collapsing to 'N attributes'", () => {
    render(
      <StructuredPlanOutput
        changes={[
          {
            address: "local_file.example",
            action: "create",
            actions: ["create"],
            after: {
              filename: "example.json",
              content: "hello",
            },
          },
        ]}
      />
    );

    fireEvent.click(screen.getByRole("button", { name: /local_file\.example/i }));

    expect(screen.getByText("filename")).toBeInTheDocument();
    expect(screen.getByText('"example.json"')).toBeInTheDocument();
    expect(screen.getByText("content")).toBeInTheDocument();
    expect(screen.getByText('"hello"')).toBeInTheDocument();
    expect(screen.queryByText("2 attributes")).not.toBeInTheDocument();
  });

  it("expands a deleted resource's attributes individually instead of collapsing to 'N attributes'", () => {
    render(
      <StructuredPlanOutput
        changes={[
          {
            address: "local_file.example",
            action: "delete",
            actions: ["delete"],
            before: {
              filename: "example.json",
              content: "hello",
            },
          },
        ]}
      />
    );

    fireEvent.click(screen.getByRole("button", { name: /local_file\.example/i }));

    expect(screen.getByText("filename")).toBeInTheDocument();
    expect(screen.getByText('"example.json"')).toBeInTheDocument();
    expect(screen.getByText("content")).toBeInTheDocument();
    expect(screen.getByText('"hello"')).toBeInTheDocument();
    expect(screen.queryByText("2 attributes")).not.toBeInTheDocument();
  });

  it("expands to reveal unchanged attributes on demand and collapses again", () => {
    render(
      <StructuredPlanOutput
        changes={[
          {
            address: "aws_instance.example",
            action: "update",
            actions: ["update"],
            before: {
              instance_type: "t3.small",
              ami: "ami-12345",
            },
            after: {
              instance_type: "t3.medium",
              ami: "ami-12345",
            },
          },
        ]}
      />
    );

    fireEvent.click(screen.getByRole("button", { name: /aws_instance\.example/i }));

    expect(screen.getByText("Show 1 unchanged attribute")).toBeInTheDocument();
    expect(screen.queryByText("ami")).not.toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: "Show 1 unchanged attribute" }));

    expect(screen.getByText("ami")).toBeInTheDocument();
    expect(screen.getByText('"ami-12345"')).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Hide unchanged attributes" })).toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: "Hide unchanged attributes" }));

    expect(screen.queryByText("ami")).not.toBeInTheDocument();
    expect(screen.getByText("Show 1 unchanged attribute")).toBeInTheDocument();
  });

  it("shows the full line diff of a long multi-line string on demand", () => {
    const before = ["replicas: 2", "image:", "  repository: nginx", "  tag: 1.27.0", "resources: {}"].join("\n");
    const after = ["replicas: 2", "image:", "  repository: nginx", "  tag: 1.27.1", "resources: {}"].join("\n");
    const { container } = render(
      <StructuredPlanOutput
        changes={[
          {
            address: "helm_release.web",
            action: "update",
            actions: ["update"],
            before: { values: [before], name: "web" },
            after: { values: [after], name: "web" },
          },
        ]}
      />
    );

    fireEvent.click(screen.getByRole("button", { name: /helm_release\.web/i }));
    expect(container.querySelector(".structured-plan-fullValueContent")).toBeNull();

    fireEvent.click(screen.getByRole("button", { name: /Show full change/ }));

    const lines = Array.from(container.querySelectorAll(".structured-plan-fullValueLine")).map((line) => [
      line.className.replace(/.*--/, ""),
      line.textContent,
    ]);
    expect(lines).toEqual([
      ["unchanged", "  replicas: 2"],
      ["unchanged", "  image:"],
      ["unchanged", "    repository: nginx"],
      ["removed", "-   tag: 1.27.0"],
      ["added", "+   tag: 1.27.1"],
      ["unchanged", "  resources: {}"],
    ]);

    fireEvent.click(screen.getByRole("button", { name: /Hide full change/ }));
    expect(container.querySelector(".structured-plan-fullValueContent")).toBeNull();
  });

  it("does not offer a full value view for short strings or sensitive values", () => {
    render(
      <StructuredPlanOutput
        changes={[
          {
            address: "aws_instance.example",
            action: "update",
            actions: ["update"],
            before: { instance_type: "t3.small", password: "a".repeat(100) },
            after: { instance_type: "t3.medium", password: "b".repeat(100) },
            beforeSensitive: { password: true },
            afterSensitive: { password: true },
          },
        ]}
      />
    );

    fireEvent.click(screen.getByRole("button", { name: /aws_instance\.example/i }));
    expect(screen.queryByRole("button", { name: /Show full/ })).not.toBeInTheDocument();
  });

  it("filters rows by multiple selected actions with counts shown", () => {
    render(
      <StructuredPlanOutput
        changes={[
          {
            address: "aws_instance.create_me",
            action: "create",
            actions: ["create"],
            after: { name: "new" },
          },
          {
            address: "aws_instance.update_me",
            action: "update",
            actions: ["update"],
            before: { name: "old" },
            after: { name: "new" },
          },
          {
            address: "aws_instance.delete_me",
            action: "delete",
            actions: ["delete"],
            before: { name: "old" },
          },
        ]}
      />
    );

    fireEvent.click(screen.getByRole("button", { name: /filter by operation/i }));

    expect(screen.getByText("Create (1)")).toBeInTheDocument();
    expect(screen.getByText("Change (1)")).toBeInTheDocument();
    expect(screen.getByText("Destroy (1)")).toBeInTheDocument();

    fireEvent.click(screen.getByRole("checkbox", { name: /Create \(1\)/i }));
    fireEvent.click(screen.getByRole("checkbox", { name: /Destroy \(1\)/i }));

    expect(screen.getByRole("button", { name: /aws_instance\.create_me/i })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: /aws_instance\.delete_me/i })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /aws_instance\.update_me/i })).not.toBeInTheDocument();
  });

  it("shows a live per-resource status badge and progress summary in apply mode", () => {
    render(
      <StructuredPlanOutput
        applyMode
        changes={[
          {
            address: "aws_instance.applied",
            action: "create",
            actions: ["create"],
            after: { id: "i-1" },
            status: "applied",
          },
          {
            address: "aws_instance.applying",
            action: "update",
            actions: ["update"],
            before: { name: "old" },
            after: { name: "new" },
            status: "applying",
          },
        ]}
      />
    );

    expect(screen.getByText("1 of 2 applied")).toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: /aws_instance\.applying/i }));
    expect(screen.getByText("modifying", { selector: ".structured-plan-applyStatus" })).toBeInTheDocument();
  });

  it("labels the apply-status badge for the resource's action, not a generic applied/errored", () => {
    render(
      <StructuredPlanOutput
        applyMode
        changes={[
          {
            address: "aws_instance.destroy_me",
            action: "delete",
            actions: ["delete"],
            before: { id: "i-1" },
            status: "applied",
          },
          {
            address: "aws_instance.destroy_failed",
            action: "delete",
            actions: ["delete"],
            before: { id: "i-2" },
            status: "errored",
          },
          {
            address: "random_string.imported_example",
            action: "import",
            actions: ["no-op"],
            after: { id: "abc" },
            importing: { id: "abc" },
            status: "applied",
          },
        ]}
      />
    );

    fireEvent.click(screen.getByRole("button", { name: /aws_instance\.destroy_me/i }));
    fireEvent.click(screen.getByRole("button", { name: /aws_instance\.destroy_failed/i }));
    fireEvent.click(screen.getByRole("button", { name: /random_string\.imported_example/i }));

    expect(screen.getByText("destroyed", { selector: ".structured-plan-applyStatus" })).toBeInTheDocument();
    expect(screen.getByText("destroy failed", { selector: ".structured-plan-applyStatus" })).toBeInTheDocument();
    expect(screen.getByText("imported", { selector: ".structured-plan-applyStatus" })).toBeInTheDocument();
  });

  it("surfaces the diagnostic error message as a tooltip on the errored badge", () => {
    render(
      <StructuredPlanOutput
        applyMode
        changes={[
          {
            address: "null_resource.fails",
            action: "create",
            actions: ["create"],
            after: {},
            status: "errored",
            diagnostics: [{ severity: "error", summary: "local-exec provisioner error" }],
          },
        ]}
      />
    );

    fireEvent.click(screen.getByRole("button", { name: /null_resource\.fails/i }));

    expect(screen.getByText("create failed", { selector: ".structured-plan-applyStatus" })).toHaveAttribute(
      "title",
      "local-exec provisioner error"
    );
  });

  it("renders interrupted status badge with action label and does not increment applied count", () => {
    render(
      <StructuredPlanOutput
        applyMode
        changes={[
          {
            address: "aws_instance.applied_one",
            action: "create",
            actions: ["create"],
            after: { id: "i-1" },
            status: "applied",
          },
          {
            address: "aws_instance.interrupted_update",
            action: "update",
            actions: ["update"],
            before: { id: "i-2" },
            after: { id: "i-2" },
            status: "interrupted",
          },
          {
            address: "aws_instance.interrupted_destroy",
            action: "delete",
            actions: ["delete"],
            before: { id: "i-3" },
            status: "interrupted",
          },
          {
            address: "aws_instance.pending_one",
            action: "create",
            actions: ["create"],
            after: { id: "i-4" },
            status: "pending",
          },
        ]}
      />
    );

    fireEvent.click(screen.getByRole("button", { name: /aws_instance\.applied_one/i }));
    fireEvent.click(screen.getByRole("button", { name: /aws_instance\.interrupted_update/i }));
    fireEvent.click(screen.getByRole("button", { name: /aws_instance\.interrupted_destroy/i }));
    fireEvent.click(screen.getByRole("button", { name: /aws_instance\.pending_one/i }));

    const updateInterruptedBadge = screen.getByText("update interrupted", { selector: ".structured-plan-applyStatus" });
    expect(updateInterruptedBadge).toBeInTheDocument();
    expect(updateInterruptedBadge).toHaveClass("structured-plan-applyStatus--interrupted");

    const destroyInterruptedBadge = screen.getByText("destroy interrupted", {
      selector: ".structured-plan-applyStatus",
    });
    expect(destroyInterruptedBadge).toBeInTheDocument();
    expect(destroyInterruptedBadge).toHaveClass("structured-plan-applyStatus--interrupted");

    // Applied counter: only 1 of 4 is applied (interrupted and pending do not count towards applied)
    expect(screen.getByText(/1 of 4 applied/i)).toBeInTheDocument();
  });

  it("renders interrupted badge outside applyMode when status is interrupted", () => {
    render(
      <StructuredPlanOutput
        changes={[
          {
            address: "aws_instance.interrupted_plan",
            action: "create",
            actions: ["create"],
            status: "interrupted",
          },
        ]}
      />
    );

    fireEvent.click(screen.getByRole("button", { name: /aws_instance\.interrupted_plan/i }));
    expect(screen.getByText("create interrupted", { selector: ".structured-plan-applyStatus" })).toBeInTheDocument();
  });

  it("renders not started badge and does not increment applied count", () => {
    render(
      <StructuredPlanOutput
        applyMode
        changes={[
          {
            address: "aws_instance.applied_one",
            action: "create",
            actions: ["create"],
            after: { id: "i-1" },
            status: "applied",
          },
          {
            address: "aws_instance.not_started_resource",
            action: "create",
            actions: ["create"],
            after: { id: "i-2" },
            status: "not-started",
          },
        ]}
      />
    );

    fireEvent.click(screen.getByRole("button", { name: /aws_instance\.not_started_resource/i }));
    const notStartedBadge = screen.getByText("not started", { selector: ".structured-plan-applyStatus" });
    expect(notStartedBadge).toBeInTheDocument();
    expect(notStartedBadge).toHaveClass("structured-plan-applyStatus--not-started");
    expect(screen.getByText(/1 of 2 applied/i)).toBeInTheDocument();
  });

  it("filters rows by address", () => {
    render(
      <StructuredPlanOutput
        changes={[
          {
            address: "aws_instance.example",
            action: "update",
            actions: ["update"],
            before: {
              instance_type: "t3.small",
            },
            after: {
              instance_type: "t3.medium",
            },
          },
          {
            address: "railway_service.img",
            action: "update",
            actions: ["update"],
            before: {
              name: "img",
            },
            after: {
              name: "img-api",
            },
          },
        ]}
      />
    );

    fireEvent.change(screen.getByPlaceholderText("Filter resources by address..."), {
      target: { value: "railway" },
    });

    expect(screen.queryByRole("button", { name: /aws_instance\.example/i })).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: /railway_service\.img/i })).toBeInTheDocument();
  });

  it("can show data sources when requested", () => {
    render(
      <StructuredPlanOutput
        changes={[
          {
            address: "aws_instance.example",
            action: "update",
            actions: ["update"],
            before: {
              instance_type: "t3.small",
            },
            after: {
              instance_type: "t3.medium",
            },
          },
          {
            address: "data.aws_caller_identity.current",
            action: "read",
            actions: ["read"],
            before: {
              account_id: "123456789012",
            },
            after: {
              account_id: "123456789012",
            },
          },
        ]}
      />
    );

    expect(screen.queryByRole("button", { name: /data\.aws_caller_identity\.current/i })).not.toBeInTheDocument();

    fireEvent.click(screen.getByLabelText(/show data sources/i));

    expect(screen.getByRole("button", { name: /data\.aws_caller_identity\.current/i })).toBeInTheDocument();
  });

  it("hides data sources on the initial render when managed resources are also present", () => {
    const html = renderToStaticMarkup(
      <StructuredPlanOutput
        changes={[
          {
            address: "aws_instance.example",
            action: "update",
            actions: ["update"],
            before: {
              instance_type: "t3.small",
            },
            after: {
              instance_type: "t3.medium",
            },
          },
          {
            address: "data.aws_caller_identity.current",
            action: "read",
            actions: ["read"],
            before: {
              account_id: "123456789012",
            },
            after: {
              account_id: "123456789012",
            },
          },
        ]}
      />
    );

    expect(html).toContain("aws_instance.example");
    expect(html).not.toContain("data.aws_caller_identity.current");
  });

  it("shows hidden unchanged attributes instead of dumping JSON", () => {
    render(
      <StructuredPlanOutput
        changes={[
          {
            address: "railway_service.img",
            action: "update",
            actions: ["update"],
            before: {
              name: "img",
              regions: {
                num_replicas: 2,
              },
            },
            after: {
              name: "img",
              regions: {
                num_replicas: 1,
              },
            },
          },
        ]}
      />
    );

    fireEvent.click(screen.getByRole("button", { name: /railway_service\.img/i }));

    expect(screen.getByText(/unchanged attribute/i)).toBeInTheDocument();
    expect(screen.queryByText('"after"')).not.toBeInTheDocument();
  });

  it("hides unchanged sensitive attributes when they only carry sensitivity metadata", () => {
    render(
      <StructuredPlanOutput
        changes={[
          {
            address: "aws_secretsmanager_secret_version.example",
            action: "update",
            actions: ["update"],
            before: {
              secret_string: null,
            },
            beforeSensitive: {
              secret_string: true,
            },
            after: {
              secret_string: null,
            },
            afterSensitive: {
              secret_string: true,
            },
          },
        ]}
      />
    );

    fireEvent.click(screen.getByRole("button", { name: /aws_secretsmanager_secret_version\.example/i }));

    expect(screen.getByText("No visible attribute changes.")).toBeInTheDocument();
    expect(screen.queryByText("secret_string")).not.toBeInTheDocument();
  });

  it("shows changed sensitive attributes when changed metadata is present", () => {
    render(
      <StructuredPlanOutput
        changes={[
          {
            address: "aws_secretsmanager_secret_version.example",
            action: "update",
            actions: ["update"],
            before: {
              secret_string: null,
            },
            beforeSensitive: {
              secret_string: true,
            },
            changedSensitive: {
              secret_string: true,
            },
            after: {
              secret_string: null,
            },
            afterSensitive: {
              secret_string: true,
            },
          },
        ]}
      />
    );

    fireEvent.click(screen.getByRole("button", { name: /aws_secretsmanager_secret_version\.example/i }));

    expect(screen.getByText("secret_string")).toBeInTheDocument();
    expect(screen.getAllByText("sensitive value")).toHaveLength(2);
  });

  it("treats a null changedSensitive marker like a missing legacy marker", () => {
    render(
      <StructuredPlanOutput
        changes={[
          {
            address: "aws_secretsmanager_secret_version.example",
            action: "update",
            actions: ["update"],
            before: {
              secret_string: null,
            },
            beforeSensitive: {
              secret_string: true,
            },
            changedSensitive: null,
            after: {
              secret_string: "known after sanitization drift",
            },
            afterSensitive: {
              secret_string: true,
            },
          },
        ]}
      />
    );

    fireEvent.click(screen.getByRole("button", { name: /aws_secretsmanager_secret_version\.example/i }));

    expect(screen.getByText("secret_string")).toBeInTheDocument();
    expect(screen.getAllByText("sensitive value")).toHaveLength(2);
  });

  it("expands array items so useful child fields are visible", () => {
    render(
      <StructuredPlanOutput
        changes={[
          {
            address: "railway_variable_collection.img",
            action: "update",
            actions: ["update"],
            before: {
              variables: [
                {
                  name: "CONSUMER_COUNT",
                  value: "1",
                },
                {
                  name: "UNCHANGED",
                  value: "same",
                },
              ],
            },
            after: {
              variables: [
                {
                  name: "CONSUMER_COUNT",
                  value: "2",
                },
                {
                  name: "UNCHANGED",
                  value: "same",
                },
              ],
            },
          },
        ]}
      />
    );

    fireEvent.click(screen.getByRole("button", { name: /railway_variable_collection\.img/i }));

    expect(screen.getByText("variables")).toBeInTheDocument();
    expect(screen.getByText("[0] CONSUMER_COUNT")).toBeInTheDocument();
    expect(screen.queryByText(/\[1\] UNCHANGED/i)).not.toBeInTheDocument();
    expect(screen.queryByText('"CONSUMER_COUNT"')).not.toBeInTheDocument();
    expect(screen.getByText('"1"')).toBeInTheDocument();
    expect(screen.getByText('"2"')).toBeInTheDocument();
    expect(screen.getAllByText(/unchanged attribute/i).length).toBeGreaterThan(0);
  });

  it("expands a JSON-encoded string attribute (e.g. an IAM policy document) into a nested diff", () => {
    const beforePolicy = JSON.stringify({
      Version: "2012-10-17",
      Statement: [{ Action: "s3:GetObject", Effect: "Allow" }],
    });
    const afterPolicy = JSON.stringify({
      Version: "2012-10-17",
      Statement: [{ Action: "s3:ListBucket", Effect: "Allow" }],
    });

    render(
      <StructuredPlanOutput
        changes={[
          {
            address: 'aws_s3_bucket_policy.this["origin"]',
            action: "update",
            actions: ["update"],
            before: {
              bucket: "example",
              policy: beforePolicy,
            },
            after: {
              bucket: "example",
              policy: afterPolicy,
            },
          },
        ]}
      />
    );

    fireEvent.click(screen.getByRole("button", { name: /aws_s3_bucket_policy/i }));

    expect(screen.getByText("policy")).toBeInTheDocument();
    expect(screen.getByText("jsonencode({")).toBeInTheDocument();
    expect(screen.getByText("Action")).toBeInTheDocument();
    expect(screen.getByText('"s3:GetObject"')).toBeInTheDocument();
    expect(screen.getByText('"s3:ListBucket"')).toBeInTheDocument();
    // The raw JSON blob should never be dumped as a single opaque token now that it's decoded.
    expect(screen.queryByText(new RegExp(beforePolicy.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")))).not.toBeInTheDocument();
  });

  it("leaves a plain string that merely starts with a brace alone when it isn't valid JSON", () => {
    render(
      <StructuredPlanOutput
        changes={[
          {
            address: "null_resource.example",
            action: "update",
            actions: ["update"],
            before: {
              note: "{not valid json",
            },
            after: {
              note: "{still not valid json",
            },
          },
        ]}
      />
    );

    fireEvent.click(screen.getByRole("button", { name: /null_resource\.example/i }));

    expect(screen.getByText('"{not valid json"')).toBeInTheDocument();
    expect(screen.getByText('"{still not valid json"')).toBeInTheDocument();
    expect(screen.queryByText("jsonencode({")).not.toBeInTheDocument();
  });

  it("shows an import's attributes expanded by default instead of a no-changes empty state", () => {
    render(
      <StructuredPlanOutput
        changes={[
          {
            address: "random_string.imported_example",
            action: "import",
            actions: ["no-op"],
            importing: { id: "AbcXyz1234567890" },
            before: { id: "AbcXyz1234567890", length: 16 },
            after: { id: "AbcXyz1234567890", length: 16 },
          },
        ]}
      />
    );

    fireEvent.click(screen.getByRole("button", { name: /random_string\.imported_example/i }));

    expect(screen.queryByText("No visible attribute changes.")).not.toBeInTheDocument();
    expect(screen.getByText("id")).toBeInTheDocument();
    expect(screen.getByText('"AbcXyz1234567890"')).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Hide unchanged attributes" })).toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: "Hide unchanged attributes" }));

    expect(screen.queryByText('"AbcXyz1234567890"')).not.toBeInTheDocument();
    expect(screen.getByText("No visible attribute changes.")).toBeInTheDocument();
  });

  it("renders an Outputs section in apply mode, masking sensitive values", () => {
    render(
      <StructuredPlanOutput
        applyMode
        changes={[
          {
            address: "random_password.example",
            action: "create",
            actions: ["create"],
            after: { id: "abc" },
            status: "applied",
          },
        ]}
        outputs={[
          { name: "random_value", value: "sad-otter", sensitive: false },
          { name: "random_password_result", value: null, sensitive: true },
        ]}
      />
    );

    expect(screen.getByText("Outputs")).toBeInTheDocument();
    expect(screen.getByText("random_value")).toBeInTheDocument();
    // Unquoted, unlike a diff row's value token - output values are meant to be read/copied as-is,
    // not viewed as a compact attribute diff.
    expect(screen.getByText("sad-otter")).toBeInTheDocument();
    expect(screen.getByText("random_password_result")).toBeInTheDocument();
    expect(screen.getByText("sensitive value")).toBeInTheDocument();
  });

  it("collapses and re-expands the whole Outputs section, expanded by default", () => {
    render(
      <StructuredPlanOutput
        applyMode
        changes={[
          {
            address: "random_pet.this",
            action: "create",
            actions: ["create"],
            after: { id: "abc" },
            status: "applied",
          },
        ]}
        outputs={[{ name: "random_value", value: "sad-otter", sensitive: false }]}
      />
    );

    expect(screen.getByText("random_value")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: /outputs/i })).toHaveAttribute("aria-expanded", "true");

    fireEvent.click(screen.getByRole("button", { name: /outputs/i }));

    expect(screen.queryByText("random_value")).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: /outputs/i })).toHaveAttribute("aria-expanded", "false");

    fireEvent.click(screen.getByRole("button", { name: /outputs/i }));

    expect(screen.getByText("random_value")).toBeInTheDocument();
  });

  it("collapses a nested object output behind a labeled toggle instead of dumping 'N attributes' inline", () => {
    render(
      <StructuredPlanOutput
        applyMode
        changes={[
          {
            address: "random_pet.this",
            action: "create",
            actions: ["create"],
            after: { id: "abc" },
            status: "applied",
          },
        ]}
        outputs={[
          {
            name: "app_cluster_config",
            value: { bucketName: "example-app-artifacts" },
            sensitive: false,
          },
        ]}
      />
    );

    expect(screen.getByText("app_cluster_config")).toBeInTheDocument();
    expect(screen.getByText("1 attribute")).toBeInTheDocument();
    expect(screen.queryByText("bucketName")).not.toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: /app_cluster_config/i }));

    expect(screen.getByText("bucketName")).toBeInTheDocument();
    expect(screen.getByText("example-app-artifacts")).toBeInTheDocument();
    expect(screen.queryByText("1 attribute")).not.toBeInTheDocument();
  });

  it("expands a JSON-encoded string output the same way as a resource attribute, once toggled open", () => {
    const policy = JSON.stringify({ Version: "2012-10-17", Statement: [{ Effect: "Allow" }] });

    render(
      <StructuredPlanOutput
        applyMode
        changes={[
          {
            address: "random_pet.this",
            action: "create",
            actions: ["create"],
            after: { id: "abc" },
            status: "applied",
          },
        ]}
        outputs={[{ name: "backup_role_policy", value: policy, sensitive: false }]}
      />
    );

    expect(screen.getByText("backup_role_policy")).toBeInTheDocument();
    expect(screen.getByText("jsonencode({")).toBeInTheDocument();
    expect(screen.queryByText("Effect")).not.toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: /backup_role_policy/i }));

    expect(screen.getByText("Effect")).toBeInTheDocument();
    expect(screen.getByText("Allow")).toBeInTheDocument();
    expect(screen.queryByText(policy)).not.toBeInTheDocument();
  });

  it("shows the full output value untruncated even when long, with the same text available on hover", () => {
    const longValue = "a".repeat(120);

    render(
      <StructuredPlanOutput
        applyMode
        changes={[
          {
            address: "random_pet.this",
            action: "create",
            actions: ["create"],
            after: { id: "abc" },
            status: "applied",
          },
        ]}
        outputs={[{ name: "long_output", value: longValue, sensitive: false }]}
      />
    );

    const valueEl = screen.getByText(longValue);
    expect(valueEl).toBeInTheDocument();
    expect(valueEl).toHaveAttribute("title", longValue);
  });

  it("shows a spinning indicator on the badge for an in-progress apply status", () => {
    render(
      <StructuredPlanOutput
        applyMode
        changes={[
          { address: "random_pet.this", action: "create", actions: ["create"], status: "applying" },
          { address: "random_pet.that", action: "create", actions: ["create"], status: "applied" },
        ]}
      />
    );

    fireEvent.click(screen.getByRole("button", { name: /random_pet\.this/i }));
    fireEvent.click(screen.getByRole("button", { name: /random_pet\.that/i }));

    const badges = document.querySelectorAll(".structured-plan-applyStatus");
    const applyingBadge = Array.from(badges).find((badge) => badge.textContent?.includes("creating"));
    const appliedBadge = Array.from(badges).find((badge) => badge.textContent?.includes("created"));

    expect(applyingBadge?.querySelector(".structured-plan-applyStatusSpinner")).toBeInTheDocument();
    expect(appliedBadge?.querySelector(".structured-plan-applyStatusSpinner")).not.toBeInTheDocument();
  });

  it("shows a destroy/create dot pair on a replaced badge, not on a plain applied badge", () => {
    render(
      <StructuredPlanOutput
        applyMode
        changes={[
          {
            address: "random_pet.this",
            action: "replace",
            actions: ["delete", "create"],
            before: {},
            after: {},
            status: "applied",
          },
          { address: "random_pet.that", action: "create", actions: ["create"], status: "applied" },
        ]}
      />
    );

    fireEvent.click(screen.getByRole("button", { name: /random_pet\.this/i }));
    fireEvent.click(screen.getByRole("button", { name: /random_pet\.that/i }));

    const badges = document.querySelectorAll(".structured-plan-applyStatus");
    const replacedBadge = Array.from(badges).find((badge) => badge.textContent?.includes("replaced"));
    const createdBadge = Array.from(badges).find((badge) => badge.textContent?.includes("created"));

    const dots = replacedBadge?.querySelectorAll(".structured-plan-applyStatusDot");
    expect(dots).toHaveLength(2);
    expect(replacedBadge?.querySelector(".structured-plan-applyStatusDot--destroy")).toBeInTheDocument();
    expect(replacedBadge?.querySelector(".structured-plan-applyStatusDot--create")).toBeInTheDocument();
    expect(createdBadge?.querySelector(".structured-plan-applyStatusDots")).not.toBeInTheDocument();
  });

  it("shows a plan-time 'will replace' indicator for a replace action, without applyMode", () => {
    render(
      <StructuredPlanOutput
        changes={[
          {
            address: "random_pet.this",
            action: "replace",
            actions: ["delete", "create"],
            before: { length: 6 },
            after: { length: 3 },
          },
          { address: "random_pet.that", action: "create", actions: ["create"], after: {} },
        ]}
      />
    );

    fireEvent.click(screen.getByRole("button", { name: /random_pet\.this/i }));
    fireEvent.click(screen.getByRole("button", { name: /random_pet\.that/i }));

    expect(screen.getByText("will replace")).toBeInTheDocument();
    expect(screen.queryByText("will replace", { selector: ".structured-plan-applyStatus--replaced" })).not.toBeNull();
  });

  it("does not show the plan-time 'will replace' indicator once an apply-status badge takes over", () => {
    render(
      <StructuredPlanOutput
        applyMode
        changes={[
          {
            address: "random_pet.this",
            action: "replace",
            actions: ["delete", "create"],
            before: {},
            after: {},
            status: "pending",
          },
        ]}
      />
    );

    fireEvent.click(screen.getByRole("button", { name: /random_pet\.this/i }));

    expect(screen.queryByText("will replace")).not.toBeInTheDocument();
    expect(screen.getByText("pending", { selector: ".structured-plan-applyStatus" })).toBeInTheDocument();
  });

  it("shows operation-filter counts that match what checking each box actually reveals", () => {
    // 1 pure create, 1 pure destroy, 2 replaces. summary.create/delete each count a replace too
    // (matching the top summary bar's Terraform-native convention), but the filter checkbox below
    // matches each row's own single action strictly - so "Create"/"Destroy" must show only the
    // pure counts (1 each), not 1+2=3, and "Replace" must show its own count (2), not
    // summary.create + summary.delete (which would wrongly total 6).
    render(
      <StructuredPlanOutput
        changes={[
          { address: "random_pet.pure_create", action: "create", actions: ["create"], after: {} },
          { address: "random_pet.pure_destroy", action: "delete", actions: ["delete"], before: {} },
          {
            address: "random_pet.replace_one",
            action: "replace",
            actions: ["delete", "create"],
            before: {},
            after: {},
          },
          {
            address: "random_pet.replace_two",
            action: "replace",
            actions: ["delete", "create"],
            before: {},
            after: {},
          },
        ]}
      />
    );

    fireEvent.click(screen.getByRole("button", { name: /filter by operation/i }));

    expect(screen.getByText("Create (1)")).toBeInTheDocument();
    expect(screen.getByText("Destroy (1)")).toBeInTheDocument();
    expect(screen.getByText("Replace (2)")).toBeInTheDocument();
  });

  it("excludes no-op resources from the row list entirely, matching terraform plan's own CLI output", () => {
    render(
      <StructuredPlanOutput
        applyMode
        changes={[
          { address: "random_pet.untouched", action: "no-op", actions: ["no-op"], status: "applied" },
          { address: "random_pet.created", action: "create", actions: ["create"], after: {}, status: "applied" },
        ]}
      />
    );

    expect(screen.queryByRole("button", { name: /random_pet\.untouched/i })).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: /random_pet\.created/i })).toBeInTheDocument();
  });

  // #3674: a warning/error attached to a resource with nothing to change previously had no row
  // to live in at all once the no-op filter above dropped it.
  it("keeps a no-op resource's row when it carries a diagnostic", () => {
    render(
      <StructuredPlanOutput
        applyMode
        changes={[
          {
            address: "random_pet.deprecated_config",
            action: "no-op",
            actions: ["no-op"],
            status: "applied",
            diagnostics: [{ severity: "warning", summary: "argument is deprecated" }],
          },
        ]}
      />
    );

    expect(screen.getByRole("button", { name: /random_pet\.deprecated_config/i })).toBeInTheDocument();
  });

  // #3674: a resource's diagnostics must stay visible even when its row is hidden by a filter.
  it("surfaces a resource-level diagnostic in the always-visible panel even when its row is filtered out by search", () => {
    render(
      <StructuredPlanOutput
        applyMode
        changes={[
          {
            address: "aws_instance.foo",
            action: "create",
            actions: ["create"],
            after: {},
            status: "applied",
            diagnostics: [{ severity: "warning", summary: "deprecated argument on foo" }],
          },
          { address: "aws_instance.bar", action: "create", actions: ["create"], after: {}, status: "applied" },
        ]}
      />
    );

    fireEvent.change(screen.getByPlaceholderText(/filter resources by address/i), { target: { value: "bar" } });

    expect(screen.queryByRole("button", { name: /aws_instance\.foo/i })).not.toBeInTheDocument();
    expect(
      screen.getByText("aws_instance.foo", { selector: ".structured-plan-jobDiagnostics code" })
    ).toBeInTheDocument();
    expect(screen.getByText(/deprecated argument on foo/)).toBeInTheDocument();
  });

  // #3674 PR feedback: a no-op row kept around only for its diagnostic isn't a change, so it
  // shouldn't inflate the "Showing X of Y changes" count.
  it("excludes a no-op resource kept for its diagnostic from the 'Showing X of Y changes' count", () => {
    render(
      <StructuredPlanOutput
        applyMode
        changes={[
          { address: "aws_instance.example", action: "create", actions: ["create"], after: {}, status: "applied" },
          {
            address: "random_pet.example_noop",
            action: "no-op",
            actions: ["no-op"],
            status: "applied",
            diagnostics: [{ severity: "warning", summary: "argument is deprecated" }],
          },
        ]}
      />
    );

    // Filter text that matches both addresses - isFilteredView becomes true without hiding
    // either row, isolating the count itself from the filtered-out-diagnostics behavior.
    fireEvent.change(screen.getByPlaceholderText(/filter resources by address/i), { target: { value: "example" } });

    expect(screen.getByRole("button", { name: /aws_instance\.example/i })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: /random_pet\.example_noop/i })).toBeInTheDocument();
    expect(screen.getByText("Showing 1 of 1 change")).toBeInTheDocument();
  });

  // #3674 PR feedback: terraform never applies an unchanged resource, so counting its no-op row
  // would leave "X of Y applied" permanently short of Y.
  it("excludes a no-op resource kept for its diagnostic from the apply progress count", () => {
    render(
      <StructuredPlanOutput
        applyMode
        changes={[
          { address: "aws_instance.example", action: "update", actions: ["update"], after: {}, status: "applied" },
          {
            address: "random_pet.example_noop",
            action: "no-op",
            actions: ["no-op"],
            status: "pending",
            diagnostics: [{ severity: "warning", summary: "argument is deprecated" }],
          },
        ]}
      />
    );

    expect(screen.getByText("1 of 1 applied")).toBeInTheDocument();
  });

  it("shows no apply progress when the only row is a no-op kept for its diagnostic", () => {
    render(
      <StructuredPlanOutput
        applyMode
        changes={[
          {
            address: "random_pet.example_noop",
            action: "no-op",
            actions: ["no-op"],
            status: "pending",
            diagnostics: [{ severity: "warning", summary: "argument is deprecated" }],
          },
        ]}
      />
    );

    expect(screen.queryByText(/applied$/)).not.toBeInTheDocument();
  });

  it("does not show a contradictory 'Showing 0 of 0 changes' when only no-op diagnostic rows exist", () => {
    render(
      <StructuredPlanOutput
        applyMode
        changes={[
          {
            address: "random_pet.example_noop",
            action: "no-op",
            actions: ["no-op"],
            status: "applied",
            diagnostics: [{ severity: "warning", summary: "argument is deprecated" }],
          },
        ]}
      />
    );

    fireEvent.change(screen.getByPlaceholderText(/filter resources by address/i), { target: { value: "example" } });

    expect(screen.getByRole("button", { name: /random_pet\.example_noop/i })).toBeInTheDocument();
    expect(screen.queryByText(/^Showing /)).not.toBeInTheDocument();
  });

  // #3674 originated from terraform plan output, so cover plan mode (no apply statuses) too.
  it("keeps a no-op resource's row when it carries a diagnostic in plan mode", () => {
    render(
      <StructuredPlanOutput
        changes={[
          {
            address: "random_pet.deprecated_config",
            action: "no-op",
            actions: ["no-op"],
            diagnostics: [{ severity: "warning", summary: "argument is deprecated" }],
          },
        ]}
      />
    );

    expect(screen.getByRole("button", { name: /random_pet\.deprecated_config/i })).toBeInTheDocument();
    expect(screen.queryByText(/applied$/)).not.toBeInTheDocument();
  });

  // #3674: a visible row already shows its own diagnostic one click away - mirroring it into the
  // always-visible panel too would duplicate it.
  it("does not mirror a visible (non-filtered-out) row's diagnostic into the always-visible panel", () => {
    render(
      <StructuredPlanOutput
        applyMode
        changes={[
          {
            address: "aws_instance.foo",
            action: "create",
            actions: ["create"],
            after: {},
            status: "applied",
            diagnostics: [{ severity: "warning", summary: "deprecated argument on foo" }],
          },
        ]}
      />
    );

    expect(screen.getByRole("button", { name: /aws_instance\.foo/i })).toBeInTheDocument();
    expect(document.querySelector(".structured-plan-jobDiagnostics")).not.toBeInTheDocument();
  });

  it("does not render an Outputs section when there are no outputs", () => {
    render(
      <StructuredPlanOutput
        applyMode
        changes={[
          {
            address: "random_pet.this",
            action: "create",
            actions: ["create"],
            after: { id: "abc" },
            status: "applied",
          },
        ]}
      />
    );

    expect(screen.queryByText("Outputs")).not.toBeInTheDocument();
  });

  it("distinguishes an output-only plan change from a genuine no-op plan", () => {
    render(
      <StructuredPlanOutput
        changes={[
          {
            address: "derived_value",
            resourceType: "output",
            action: "update",
            actions: ["update"],
            before: "old-value",
            after: "new-value",
            isOutputChange: true,
          },
        ]}
      />
    );

    // Not the "no changes needed" success state - a real change is about to happen.
    expect(
      screen.queryByText("Your infrastructure matches the configuration — no changes needed.")
    ).not.toBeInTheDocument();
    expect(screen.getByText("Outputs: 1 will change")).toBeInTheDocument();
    expect(screen.getByText("Output changes")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: /derived_value/i })).toBeInTheDocument();
    // Not rendered as a resource row - no provider badge, no resource-row diff table for it.
    expect(screen.queryByText("No resources match the current filters.")).not.toBeInTheDocument();
    expect(screen.getByText("No managed resource changes — see output changes below.")).toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: /derived_value/i }));
    expect(screen.getByText('"old-value"')).toBeInTheDocument();
    expect(screen.getByText('"new-value"')).toBeInTheDocument();
  });

  it("redacts a sensitive output change the same way a sensitive resource attribute is redacted", () => {
    render(
      <StructuredPlanOutput
        changes={[
          {
            address: "api_key",
            resourceType: "output",
            action: "update",
            actions: ["update"],
            before: null,
            beforeSensitive: true,
            after: null,
            afterSensitive: true,
            changedSensitive: true,
            isOutputChange: true,
          },
        ]}
      />
    );

    fireEvent.click(screen.getByRole("button", { name: /api_key/i }));
    expect(screen.getAllByText("sensitive value")).toHaveLength(2);
  });

  it("does not render the output changes panel or notice when nothing changed at all", () => {
    render(<StructuredPlanOutput changes={[]} />);

    expect(screen.getByText("Your infrastructure matches the configuration — no changes needed.")).toBeInTheDocument();
    expect(screen.queryByText("Output changes")).not.toBeInTheDocument();
    expect(screen.queryByText(/will change/i)).not.toBeInTheDocument();
  });

  it("renders a diagnostics list with severity styling instead of a single tooltip", () => {
    render(
      <StructuredPlanOutput
        applyMode
        changes={[
          {
            address: "null_resource.fails",
            action: "create",
            actions: ["create"],
            after: {},
            status: "errored",
            diagnostics: [
              { severity: "warning", summary: "deprecated argument" },
              { severity: "error", summary: "local-exec provisioner error", detail: "exit code 1" },
            ],
          },
        ]}
      />
    );

    fireEvent.click(screen.getByRole("button", { name: /null_resource\.fails/i }));

    expect(
      screen.getByText("deprecated argument", { selector: ".structured-plan-diagnostic--warning span" })
    ).toBeInTheDocument();
    expect(
      screen.getByText("local-exec provisioner error", { selector: ".structured-plan-diagnostic--error span" })
    ).toBeInTheDocument();
    expect(screen.getByText("exit code 1")).toBeInTheDocument();
  });

  it("surfaces an errored badge and its diagnostic for a plan row with no diff, outside apply mode", () => {
    render(
      <StructuredPlanOutput
        changes={[
          {
            address: "module.this.module.inner.aws_secretsmanager_secret.test",
            status: "errored",
            diagnostics: [{ severity: "error", summary: "No valid credential sources found" }],
          },
        ]}
      />
    );

    expect(screen.getByText("unknown failed")).toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: /aws_secretsmanager_secret\.test/i }));
    expect(
      screen.getByText("No valid credential sources found", { selector: ".structured-plan-diagnostic--error span" })
    ).toBeInTheDocument();
  });

  it("renders a job-level diagnostics panel for unaddressed diagnostics", () => {
    render(
      <StructuredPlanOutput
        applyMode
        changes={[{ address: "aws_instance.foo", action: "create", actions: ["create"], status: "applied" }]}
        jobDiagnostics={[{ severity: "warning", summary: "provider version is deprecated" }]}
      />
    );

    expect(
      screen.getByText("provider version is deprecated", { selector: ".structured-plan-jobDiagnostic--warning span" })
    ).toBeInTheDocument();
  });

  it("renders a collapsible provisioner-output section when present", () => {
    render(
      <StructuredPlanOutput
        applyMode
        changes={[
          {
            address: "null_resource.script",
            action: "create",
            actions: ["create"],
            status: "provisioning",
            currentProvisioner: "local-exec",
            provisionerOutput: ["hello from script"],
          },
        ]}
      />
    );

    fireEvent.click(screen.getByRole("button", { name: /null_resource\.script/i }));
    fireEvent.click(screen.getByRole("button", { name: /provisioner output/i }));

    expect(screen.getByText("hello from script")).toBeInTheDocument();
  });

  it("labels the new refreshing/provisioning/ephemeral badge states correctly", () => {
    render(
      <StructuredPlanOutput
        applyMode
        changes={[
          {
            address: "aws_instance.a",
            action: "update",
            actions: ["update"],
            before: {},
            after: {},
            status: "refreshing",
          },
          { address: "null_resource.b", action: "create", actions: ["create"], status: "provisioning" },
          { address: "random_password.c", action: "create", actions: ["create"], status: "ephemeral-opening" },
        ]}
      />
    );

    fireEvent.click(screen.getByRole("button", { name: /aws_instance\.a/i }));
    fireEvent.click(screen.getByRole("button", { name: /null_resource\.b/i }));
    fireEvent.click(screen.getByRole("button", { name: /random_password\.c/i }));

    expect(screen.getByText("refreshing", { selector: ".structured-plan-applyStatus" })).toBeInTheDocument();
    expect(screen.getByText("provisioning", { selector: ".structured-plan-applyStatus" })).toBeInTheDocument();
    expect(screen.getByText("opening", { selector: ".structured-plan-applyStatus" })).toBeInTheDocument();
  });

  it("shows a drift badge when a resource drifted outside Terraform/OpenTofu", () => {
    render(
      <StructuredPlanOutput
        changes={[
          {
            address: "aws_instance.drifted",
            action: "update",
            actions: ["update"],
            before: {},
            after: {},
            driftAction: "update",
          },
          { address: "aws_instance.stable", action: "update", actions: ["update"], before: {}, after: {} },
        ]}
      />
    );

    expect(screen.getByText("drift: update", { selector: ".structured-plan-drift" })).toBeInTheDocument();
  });

  it("renders an ephemeral resource row with its own action icon and status badge", () => {
    render(
      <StructuredPlanOutput
        applyMode
        changes={[
          {
            address: "ephemeral.random_password.session_secret",
            action: "ephemeral",
            status: "ephemeral-opening",
          },
        ]}
      />
    );

    expect(screen.getByRole("button", { name: /ephemeral\.random_password\.session_secret/i })).toBeInTheDocument();
    expect(screen.getByText("opening", { selector: ".structured-plan-applyStatus" })).toBeInTheDocument();
    expect(document.querySelector(".structured-plan-actionIcon--ephemeral")).toBeInTheDocument();
  });
});
