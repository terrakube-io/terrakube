import { fireEvent, render, screen } from "@testing-library/react";
import { Form } from "antd";
import WorkspaceVariableFormModal from "../WorkspaceVariableFormModal";
import { CreateVariableForm } from "@/domain/types";

function Harness({ onSubmit }: { onSubmit: (values: CreateVariableForm) => void }) {
  const [form] = Form.useForm<CreateVariableForm>();
  return (
    <WorkspaceVariableFormModal
      open
      mode="create"
      category="TERRAFORM"
      onCategoryChange={() => {}}
      form={form}
      onCancel={() => {}}
      onSubmit={onSubmit}
      existingKeys={["region", "AWS_PROFILE"]}
    />
  );
}

describe("WorkspaceVariableFormModal", () => {
  const fill = (key: string) => {
    fireEvent.change(screen.getByLabelText("Key"), { target: { value: key } });
    fireEvent.change(screen.getByLabelText("Value"), { target: { value: "us-east-1" } });
    fireEvent.click(screen.getByRole("button", { name: "Save variable" }));
  };

  it("says the key is taken instead of sending a duplicate, whatever its category", async () => {
    const onSubmit = jest.fn();
    render(<Harness onSubmit={onSubmit} />);

    fill("AWS_PROFILE");

    expect(await screen.findByText("A variable with this key already exists in this workspace.")).toBeInTheDocument();
    expect(onSubmit).not.toHaveBeenCalled();
  });

  it("saves a new key", async () => {
    const onSubmit = jest.fn();
    render(<Harness onSubmit={onSubmit} />);

    fill("zone");

    await screen.findByRole("button", { name: "Save variable" });
    await new Promise((resolve) => setTimeout(resolve, 0));
    expect(onSubmit).toHaveBeenCalledWith(expect.objectContaining({ key: "zone" }));
  });
});
