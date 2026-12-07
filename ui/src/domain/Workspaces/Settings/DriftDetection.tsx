import { PlayCircleOutlined, SwapOutlined } from "@ant-design/icons";
import { Alert, Button, Form, Input, Select, Space, Switch, Tag, Typography, message } from "antd";
import cronstrue from "cronstrue";
import { useEffect, useMemo, useState } from "react";
import { useNavigate } from "react-router-dom";
import { RadioChoices } from "@/components/settings/RadioChoices";
import { SettingsForm } from "@/components/settings/SettingsForm";
import { SettingsPageHeader } from "@/components/settings/SettingsPageHeader";
import SettingsSection from "@/components/settings/SettingsSection/SettingsSection";
import axiosInstance, { getErrorMessage } from "@/config/axiosConfig";
import { triggerDriftCheck } from "@/modules/workspaces/driftService";
import { Workspace } from "../../types";

type Props = {
  workspace: Workspace;
  manageWorkspace: boolean;
  planJob?: boolean;
  onWorkspaceUpdate?: () => void;
};

type DriftSettingsForm = {
  driftDetectionEnabled: boolean;
  driftScheduleMode: "NIGHTLY_BATCH" | "CUSTOM";
  driftCron?: string;
  driftTimezone: string;
  driftAutoRemediate: boolean;
};

const COMMON_TIMEZONES = [
  "UTC",
  "America/New_York",
  "America/Chicago",
  "America/Denver",
  "America/Los_Angeles",
  "Europe/London",
  "Europe/Berlin",
  "Asia/Tokyo",
  "Australia/Sydney",
];

function formatCronPreview(cron?: string): { valid: boolean; description?: string } {
  if (!cron || !cron.trim()) {
    return { valid: false };
  }
  try {
    const description = cronstrue.toString(cron.trim(), { dayOfWeekStartIndexZero: false });
    return { valid: true, description };
  } catch {
    return { valid: false };
  }
}

export const WorkspaceDriftDetection = ({ workspace, manageWorkspace, planJob = false, onWorkspaceUpdate }: Props) => {
  const organizationId = workspace.relationships.organization.data.id;
  const navigate = useNavigate();
  const [form] = Form.useForm<DriftSettingsForm>();
  const [saving, setSaving] = useState(false);
  const [checkingNow, setCheckingNow] = useState(false);

  const enabled = Form.useWatch("driftDetectionEnabled", form);
  const scheduleMode = Form.useWatch("driftScheduleMode", form);
  const cronValue = Form.useWatch("driftCron", form);

  const isLocalMode = workspace.attributes?.executionMode === "local";
  const isLocked = workspace.attributes?.locked === true;
  const isAutoPaused = workspace.attributes?.driftAutoPaused === true;
  const consecutiveFailures = workspace.attributes?.driftConsecutiveFailures ?? 0;

  const timezoneOptions = useMemo(() => {
    const intl = Intl as unknown as { supportedValuesOf?: (key: string) => string[] };
    const zones = typeof intl.supportedValuesOf === "function" ? intl.supportedValuesOf("timeZone") : COMMON_TIMEZONES;
    const allZones = Array.from(new Set(["UTC", ...zones]));
    return allZones.map((tz) => ({ value: tz, label: tz }));
  }, []);

  useEffect(() => {
    form.setFieldsValue({
      driftDetectionEnabled: workspace.attributes?.driftDetectionEnabled ?? false,
      driftScheduleMode: workspace.attributes?.driftScheduleMode ?? "NIGHTLY_BATCH",
      driftCron: workspace.attributes?.driftCron ?? "0 0 3 * * ?",
      driftTimezone: workspace.attributes?.driftTimezone ?? "UTC",
      driftAutoRemediate: workspace.attributes?.driftAutoRemediate ?? false,
    });
  }, [workspace, form]);

  const cronPreview = formatCronPreview(cronValue);

  const saveAttributes = async (attributes: Record<string, unknown>, successMessage: string) => {
    setSaving(true);
    try {
      await axiosInstance.patch(
        `organization/${organizationId}/workspace/${workspace.id}`,
        {
          data: {
            type: "workspace",
            id: workspace.id,
            attributes,
          },
        },
        { headers: { "Content-Type": "application/vnd.api+json" } }
      );
      message.success(successMessage);
      onWorkspaceUpdate?.();
    } catch (err) {
      message.error(getErrorMessage(err) || "Failed to update drift detection settings");
    } finally {
      setSaving(false);
    }
  };

  const onFinish = async (values: DriftSettingsForm) => {
    const mode = values.driftScheduleMode ?? workspace.attributes?.driftScheduleMode ?? "NIGHTLY_BATCH";
    const timezone = values.driftTimezone ?? workspace.attributes?.driftTimezone ?? "UTC";
    const cron = values.driftCron ?? workspace.attributes?.driftCron ?? "0 0 3 * * ?";
    await saveAttributes(
      {
        driftDetectionEnabled: values.driftDetectionEnabled ?? false,
        driftScheduleMode: mode,
        driftCron: mode === "CUSTOM" ? cron.trim() : null,
        driftTimezone: timezone,
        driftAutoRemediate: values.driftAutoRemediate ?? false,
      },
      "Drift detection settings saved"
    );
  };

  const handleResume = async () => {
    await saveAttributes(
      {
        driftDetectionEnabled: true,
        driftScheduleMode: form.getFieldValue("driftScheduleMode") ?? "NIGHTLY_BATCH",
        driftCron:
          form.getFieldValue("driftScheduleMode") === "CUSTOM" ? form.getFieldValue("driftCron")?.trim() : null,
        driftTimezone: form.getFieldValue("driftTimezone") || "UTC",
      },
      "Drift detection resumed"
    );
  };

  const handleCheckNow = async () => {
    setCheckingNow(true);
    try {
      const result = await triggerDriftCheck(organizationId, workspace.id);
      message.success("Drift check queued");
      onWorkspaceUpdate?.();
      if (result?.jobId) {
        navigate(`/organizations/${organizationId}/workspaces/${workspace.id}/runs/${result.jobId}`);
      }
    } catch (err: any) {
      message.error(err?.response?.data?.message || getErrorMessage(err) || "Failed to start drift check");
    } finally {
      setCheckingNow(false);
    }
  };

  const canCheckNow = (manageWorkspace || planJob) && !isLocalMode && !isLocked;

  return (
    <div>
      <SettingsPageHeader
        title="Drift detection"
        description="Schedule periodic remote plan checks to detect out-of-band infrastructure drift."
        actions={
          <Button icon={<PlayCircleOutlined />} onClick={handleCheckNow} loading={checkingNow} disabled={!canCheckNow}>
            Check for drift now
          </Button>
        }
      />

      {isLocalMode && (
        <Alert
          type="info"
          showIcon
          style={{ marginBottom: 16 }}
          title="Remote execution required"
          description="Drift detection runs remote plans on Terrakube executors. Switch execution mode to Remote in General settings to run automated drift checks."
        />
      )}

      {isAutoPaused && (
        <Alert
          type="warning"
          showIcon
          style={{ marginBottom: 16 }}
          title="Drift detection auto-paused"
          description={`Automated drift checks were paused after ${consecutiveFailures} consecutive failed runs. Review the failing plan, fix credentials or configuration, and resume below.`}
          action={
            <Button size="small" type="primary" disabled={!manageWorkspace} loading={saving} onClick={handleResume}>
              Resume drift detection
            </Button>
          }
        />
      )}

      <SettingsForm
        form={form}
        onFinish={onFinish}
        saveDisabled={!manageWorkspace || isLocalMode}
        saving={saving}
        saveLabel="Save drift settings"
      >
        <SettingsSection title="Automated drift checks">
          <Form.Item
            name="driftDetectionEnabled"
            label="Enable scheduled drift detection"
            valuePropName="checked"
            extra="Runs a remote plan-only check to compare Terraform/OpenTofu state with live infrastructure."
          >
            <Switch disabled={!manageWorkspace || isLocalMode} />
          </Form.Item>

          {enabled && (
            <>
              <Form.Item name="driftScheduleMode" label="Schedule">
                <RadioChoices
                  disabled={!manageWorkspace || isLocalMode}
                  options={[
                    {
                      value: "NIGHTLY_BATCH",
                      label: "Nightly batch (Recommended)",
                      help: "Runs automatically at midnight UTC in controlled batches alongside other workspaces.",
                    },
                    {
                      value: "CUSTOM",
                      label: "Custom schedule",
                      help: "Run on a workspace-specific Quartz cron expression and timezone.",
                    },
                  ]}
                />
              </Form.Item>

              {scheduleMode === "CUSTOM" && (
                <>
                  <Form.Item
                    name="driftCron"
                    label="Quartz cron expression"
                    rules={[
                      { required: true, message: "Enter a Quartz cron expression (e.g. 0 0 3 * * ?)" },
                      {
                        validator: (_, value) =>
                          formatCronPreview(value).valid
                            ? Promise.resolve()
                            : Promise.reject(new Error("Enter a valid Quartz cron expression")),
                      },
                    ]}
                    extra={
                      <Space orientation="vertical" size={4}>
                        <Typography.Text type="secondary">
                          Quartz 6-field format: <code>seconds minutes hours day-of-month month day-of-week</code> (e.g.{" "}
                          <code>0 0 3 * * ?</code> for 03:00 daily).
                        </Typography.Text>
                        {cronPreview.valid && cronPreview.description && (
                          <Tag icon={<SwapOutlined />} color="blue">
                            {cronPreview.description}
                          </Tag>
                        )}
                      </Space>
                    }
                  >
                    <Input disabled={!manageWorkspace || isLocalMode} placeholder="0 0 3 * * ?" />
                  </Form.Item>

                  <Form.Item name="driftTimezone" label="Timezone">
                    <Select
                      showSearch
                      disabled={!manageWorkspace || isLocalMode}
                      options={timezoneOptions}
                      optionFilterProp="label"
                    />
                  </Form.Item>
                </>
              )}
            </>
          )}
        </SettingsSection>

        <SettingsSection
          title="Remediation"
          description="Choose whether detected drift should automatically start a remediation run."
        >
          <Form.Item
            name="driftAutoRemediate"
            label="Auto-remediate detected drift"
            valuePropName="checked"
            extra="Off by default. When enabled, a drifted check automatically queues a Plan & Apply job to reconcile cloud resources back to code. Workspace approval rules (requireApproveToApply) and OPA policies still apply."
          >
            <Switch disabled={!manageWorkspace || isLocalMode} />
          </Form.Item>
        </SettingsSection>
      </SettingsForm>
    </div>
  );
};
