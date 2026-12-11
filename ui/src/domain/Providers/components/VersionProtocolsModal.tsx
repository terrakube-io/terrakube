import { Form, Input } from "antd";
import { useEffect, useState } from "react";
import { CrudFormModal } from "@/components/modals/CrudFormModal";

type FormValues = { protocols: string };

type Props = {
  open: boolean;
  version: string;
  protocols: string;
  onCancel: () => void;
  onSave: (protocols: string) => Promise<void>;
};

/** FR-003: the plugin protocol versions of a hosted version, normally read from its manifest file. */
export default function VersionProtocolsModal({ open, version, protocols, onCancel, onSave }: Props) {
  const [form] = Form.useForm<FormValues>();
  const [saving, setSaving] = useState(false);

  useEffect(() => {
    if (open) form.setFieldsValue({ protocols });
  }, [open, protocols, form]);

  const submit = async ({ protocols: value }: FormValues) => {
    setSaving(true);
    try {
      await onSave(
        value
          .split(",")
          .map((p) => p.trim())
          .join(",")
      );
    } finally {
      setSaving(false);
    }
  };

  return (
    <CrudFormModal<FormValues>
      open={open}
      title={`Protocol versions of version ${version}`}
      okText="Save"
      form={form}
      formName="versionProtocols"
      onCancel={onCancel}
      onSubmit={submit}
      confirmLoading={saving}
    >
      <Form.Item
        name="protocols"
        label="Protocol versions"
        extra="The plugin protocol versions the provider supports, separated by commas. 5.0 works with Terraform 0.12 and later; 6.0 needs Terraform 1.0 or later."
        rules={[
          { required: true, message: "Protocol versions are required" },
          {
            pattern: /^\s*\d+\.\d+(\s*,\s*\d+\.\d+)*\s*$/,
            message: "Use versions such as 5.0 or 6.0, separated by commas.",
          },
        ]}
      >
        <Input />
      </Form.Item>
    </CrudFormModal>
  );
}
