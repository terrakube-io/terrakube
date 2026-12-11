import { Form, Input, Typography, message } from "antd";
import { useEffect, useState } from "react";
import { useNavigate } from "react-router-dom";
import { CrudFormModal } from "@/components/modals/CrudFormModal";
import { getErrorMessage } from "@/config/axiosConfig";
import { createProvider } from "../providerService";

type FormValues = {
  name: string;
  description?: string;
};

type Props = {
  open: boolean;
  orgId: string;
  organizationName: string;
  onCancel: () => void;
};

// Research D15: the provider type in a source address.
const PROVIDER_NAME = /^[a-z0-9](?:[a-z0-9-]{0,30}[a-z0-9])?$/;

export default function CreateProviderModal({ open, orgId, organizationName, onCancel }: Props) {
  const [form] = Form.useForm<FormValues>();
  const [saving, setSaving] = useState(false);
  const navigate = useNavigate();
  const name = Form.useWatch("name", form);

  useEffect(() => {
    if (open) form.resetFields();
  }, [open, form]);

  const submit = async (values: FormValues) => {
    setSaving(true);
    try {
      const response = await createProvider(orgId, values.name, values.description?.trim() ?? "", { hosted: true });
      message.success(`Provider ${values.name} created. Publish its first version next.`);
      navigate(`/organizations/${orgId}/registry/providers/${response.data.id}`);
    } catch (error) {
      const status = (error as { response?: { status?: number } })?.response?.status;
      const detail = getErrorMessage(error);
      if (status === 409) {
        form.setFields([{ name: "name", errors: [detail || `A provider named ${values.name} already exists.`] }]);
      } else {
        message.error(`Could not create the provider: ${detail}`);
      }
    } finally {
      setSaving(false);
    }
  };

  return (
    <CrudFormModal<FormValues>
      open={open}
      title="Publish provider"
      okText="Create provider"
      form={form}
      formName="createProvider"
      onCancel={onCancel}
      onSubmit={submit}
      confirmLoading={saving}
    >
      <Typography.Paragraph type="secondary">
        Create a custom provider, then upload the release files of its versions. Terraform finds it at{" "}
        <Typography.Text code>
          {organizationName.toLowerCase()}/{name || "name"}
        </Typography.Text>{" "}
        in this registry.
      </Typography.Paragraph>
      <Form.Item
        name="name"
        label="Name"
        extra="1 to 32 lowercase letters, digits, and hyphens; it cannot start or end with a hyphen."
        rules={[
          { required: true, message: "Name is required" },
          {
            pattern: PROVIDER_NAME,
            message: "Use 1 to 32 lowercase letters, digits, and hyphens, not starting or ending with a hyphen.",
          },
        ]}
      >
        <Input autoComplete="off" placeholder="internal" />
      </Form.Item>
      <Form.Item name="description" label="Description" rules={[{ max: 256 }]}>
        <Input.TextArea rows={3} />
      </Form.Item>
    </CrudFormModal>
  );
}
