import { PlayCircleOutlined, SwapOutlined } from "@ant-design/icons";
import { Alert, Button, Form, Input, Modal, Select, Space, Switch, Tag, Tooltip, Typography, message } from "antd";
import cronstrue from "cronstrue";
import { useEffect, useMemo, useRef, useState } from "react";
import { Link } from "react-router-dom";
import { useTabNavigate } from "@/modules/workspaces/tabs/WorkspaceTabContext";
import { RadioChoices } from "@/components/settings/RadioChoices";
import { SettingsForm } from "@/components/settings/SettingsForm";
import { SettingsPageHeader } from "@/components/settings/SettingsPageHeader";
import SettingsSection from "@/components/settings/SettingsSection/SettingsSection";
import axiosInstance, { getErrorMessage } from "@/config/axiosConfig";
import { useOrgPermissions } from "@/modules/permissions/useOrgPermissions";
import { getDriftErrorMessage, resumeDriftDetection, triggerDriftCheck } from "@/modules/workspaces/driftService";
import { Workspace } from "../../types";

type Props = {
  workspace: Workspace;
  manageWorkspace: boolean;
  planJob?: boolean;
  approveJob?: boolean;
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

const CRON_PRESETS = [
  { label: "Every 6 hours", cron: "0 0 */6 * * ?" },
  { label: "Daily at 03:00", cron: "0 0 3 * * ?" },
  { label: "Weekdays at 06:00", cron: "0 0 6 ? * MON-FRI" },
  { label: "Weekly Sun 02:00", cron: "0 0 2 ? * SUN" },
] as const;

function isValidQuartzCron(trimmed: string): boolean {
  const fields = trimmed.split(/\s+/);
  if (fields.length !== 6) {
    return false;
  }
  const tokenPattern = /^[0-9A-Za-z*?,/#-]+$/;
  if (fields.some((field) => !tokenPattern.test(field))) {
    return false;
  }
  const dayOfMonth = fields[3];
  const dayOfWeek = fields[5];
  // Quartz requires '?' in strictly one of day-of-month or day-of-week.
  return (dayOfMonth === "?") !== (dayOfWeek === "?");
}

function formatCronPreview(cron?: string): { valid: boolean; description?: string } {
  const trimmed = cron?.trim();
  if (!trimmed || !isValidQuartzCron(trimmed)) {
    return { valid: false };
  }
  try {
    const description = cronstrue.toString(trimmed, { dayOfWeekStartIndexZero: false });
    return { valid: true, description };
  } catch {
    return { valid: false };
  }
}

function computeIsDirty(values: Partial<DriftSettingsForm>, initial: DriftSettingsForm): boolean {
  const currentEnabled = Boolean(values.driftDetectionEnabled);
  const currentMode = values.driftScheduleMode ?? initial.driftScheduleMode;
  const currentCron = (values.driftCron ?? initial.driftCron ?? "").trim();
  const initialCron = (initial.driftCron ?? "").trim();
  const currentTz = values.driftTimezone ?? initial.driftTimezone;
  const currentAuto = Boolean(values.driftAutoRemediate);
  return (
    currentEnabled !== initial.driftDetectionEnabled ||
    currentAuto !== initial.driftAutoRemediate ||
    (currentEnabled &&
      (currentMode !== initial.driftScheduleMode ||
        (currentMode === "CUSTOM" && (currentCron !== initialCron || currentTz !== initial.driftTimezone))))
  );
}

export const WorkspaceDriftDetection = ({
  workspace,
  manageWorkspace: workspaceManager,
  planJob = false,
  approveJob = false,
  onWorkspaceUpdate,
}: Props) => {
  const organizationId = workspace.relationships.organization.data.id;
  const { permissions: orgPermissions, loading: orgPermissionsLoading } = useOrgPermissions(organizationId);
  const manageWorkspace = workspaceManager || orgPermissions.superUser;
  const navigate = useTabNavigate();
  const [form] = Form.useForm<DriftSettingsForm>();
  const [modal, modalContextHolder] = Modal.useModal();
  const [saving, setSaving] = useState(false);
  const [resuming, setResuming] = useState(false);
  const [checkingNow, setCheckingNow] = useState(false);
  const [isDirty, setIsDirty] = useState(false);
  const isDirtyRef = useRef(false);
  const loadedWorkspaceIdRef = useRef<string | null>(null);

  const driftEnabledProp = workspace.attributes?.driftDetectionEnabled ?? false;
  const driftScheduleModeProp = workspace.attributes?.driftScheduleMode ?? "NIGHTLY_BATCH";
  const driftCronProp = workspace.attributes?.driftCron ?? "0 0 3 * * ?";
  const driftTimezoneProp = workspace.attributes?.driftTimezone ?? "UTC";
  const driftAutoRemediateProp = workspace.attributes?.driftAutoRemediate ?? false;

  const initialFormValues = useMemo<DriftSettingsForm>(
    () => ({
      driftDetectionEnabled: driftEnabledProp,
      driftScheduleMode: driftScheduleModeProp,
      driftCron: driftCronProp,
      driftTimezone: driftTimezoneProp,
      driftAutoRemediate: driftAutoRemediateProp,
    }),
    [driftEnabledProp, driftScheduleModeProp, driftCronProp, driftTimezoneProp, driftAutoRemediateProp]
  );

  const enabled = Form.useWatch("driftDetectionEnabled", form) ?? initialFormValues.driftDetectionEnabled;
  const scheduleMode = Form.useWatch("driftScheduleMode", form) ?? initialFormValues.driftScheduleMode;
  const cronValue = Form.useWatch("driftCron", form) ?? initialFormValues.driftCron;
  const autoRemediateValue = Form.useWatch("driftAutoRemediate", form) ?? initialFormValues.driftAutoRemediate;

  const effectiveMode = workspace.attributes?.effectiveExecutionMode ?? workspace.attributes?.executionMode;
  const isLocalMode = effectiveMode === "local";
  const isLocked = workspace.attributes?.locked === true;
  const isAutoPaused = workspace.attributes?.driftAutoPaused === true;
  const consecutiveFailures = workspace.attributes?.driftConsecutiveFailures ?? 0;
  const requireApprove = workspace.attributes?.requireApproveToApply === true;
  const canManageAutoRemediate = orgPermissions.superUser || (manageWorkspace && orgPermissions.manageWorkspace);
  const generalSettingsPath = `/organizations/${organizationId}/workspaces/${workspace.id}/settings/general`;
  const runsPath = `/organizations/${organizationId}/workspaces/${workspace.id}/runs`;
  const lastRunPath =
    workspace.attributes?.driftJobId != null ? `${runsPath}/${workspace.attributes.driftJobId}` : runsPath;

  const timezoneOptions = useMemo(() => {
    const intl = Intl as unknown as { supportedValuesOf?: (key: string) => string[] };
    const zones = typeof intl.supportedValuesOf === "function" ? intl.supportedValuesOf("timeZone") : COMMON_TIMEZONES;
    const allZones = Array.from(new Set(["UTC", ...zones]));
    return allZones.map((tz) => ({ value: tz, label: tz }));
  }, []);

  useEffect(() => {
    const workspaceChanged = loadedWorkspaceIdRef.current !== workspace.id;
    if (workspaceChanged || !isDirtyRef.current) {
      loadedWorkspaceIdRef.current = workspace.id;
      form.setFieldsValue(initialFormValues);
      isDirtyRef.current = false;
      setIsDirty(false);
    }
  }, [workspace.id, initialFormValues, form]);

  const markDirty = (dirty: boolean) => {
    isDirtyRef.current = dirty;
    setIsDirty(dirty);
  };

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
      markDirty(false);
      onWorkspaceUpdate?.();
    } catch (err) {
      message.error(getErrorMessage(err) || "Failed to update drift detection settings");
    } finally {
      setSaving(false);
    }
  };

  const submitSettings = async (values: DriftSettingsForm) => {
    const nextEnabled = values.driftDetectionEnabled ?? false;
    const nextMode = values.driftScheduleMode ?? initialFormValues.driftScheduleMode;
    const nextTimezone = values.driftTimezone ?? initialFormValues.driftTimezone;
    const nextCron = nextMode === "CUSTOM" ? (values.driftCron ?? initialFormValues.driftCron ?? "").trim() : null;
    const initialPersistedCron = workspace.attributes?.driftCron?.trim() ?? null;
    const nextAuto = values.driftAutoRemediate ?? false;

    const attributes: Record<string, unknown> = {};
    if (nextEnabled !== initialFormValues.driftDetectionEnabled) {
      attributes.driftDetectionEnabled = nextEnabled;
    }
    if (nextEnabled) {
      if (nextMode !== initialFormValues.driftScheduleMode) {
        attributes.driftScheduleMode = nextMode;
      }
      if (nextMode === "CUSTOM") {
        if (nextCron !== initialPersistedCron || nextMode !== initialFormValues.driftScheduleMode) {
          attributes.driftCron = nextCron;
        }
        if (nextTimezone !== initialFormValues.driftTimezone) {
          attributes.driftTimezone = nextTimezone;
        }
      } else if (nextMode !== initialFormValues.driftScheduleMode && initialPersistedCron != null) {
        attributes.driftCron = null;
      }
    }
    if (nextAuto !== initialFormValues.driftAutoRemediate) {
      attributes.driftAutoRemediate = nextAuto;
    }

    if (Object.keys(attributes).length === 0) {
      markDirty(false);
      return;
    }
    await saveAttributes(attributes, "Drift detection settings saved");
  };

  const onFinish = async (values: DriftSettingsForm) => {
    const wasEffectivelyAutoRemediate = initialFormValues.driftDetectionEnabled && initialFormValues.driftAutoRemediate;
    const willBeEffectivelyAutoRemediate = Boolean(values.driftDetectionEnabled) && Boolean(values.driftAutoRemediate);
    const enablingUnattendedAutoRemediate =
      willBeEffectivelyAutoRemediate && !wasEffectivelyAutoRemediate && !requireApprove;
    if (enablingUnattendedAutoRemediate) {
      modal.confirm({
        title: "Enable unattended auto-remediation?",
        content:
          "Manual approval before apply is currently OFF on this workspace. Any future drift check that detects changes will automatically queue and apply Terraform/OpenTofu changes against branch HEAD.",
        okText: "Enable auto-remediation",
        okButtonProps: { danger: true },
        cancelText: "Cancel",
        onOk: () => submitSettings(values),
      });
      return;
    }
    await submitSettings(values);
  };

  const handleResume = async () => {
    setResuming(true);
    try {
      await resumeDriftDetection(organizationId, workspace.id);
      message.success("Drift detection resumed");
      onWorkspaceUpdate?.();
    } catch (err) {
      message.error(getDriftErrorMessage(err, "Failed to resume drift detection"));
    } finally {
      setResuming(false);
    }
  };

  const handleCheckNow = async () => {
    setCheckingNow(true);
    try {
      const result = await triggerDriftCheck(organizationId, workspace.id);
      if (isDirty) {
        message.success("Drift check queued. Save or discard your unsaved changes before navigating away.");
      } else {
        message.success("Drift check queued");
        onWorkspaceUpdate?.();
        if (result?.jobId) {
          navigate(`/organizations/${organizationId}/workspaces/${workspace.id}/runs/${result.jobId}`);
        }
      }
    } catch (err) {
      message.error(getDriftErrorMessage(err, "Failed to start drift check"));
    } finally {
      setCheckingNow(false);
    }
  };

  const autoRemediateActive = workspace.attributes?.driftAutoRemediate === true;
  const checkDisabledReason = isLocalMode
    ? "Switch execution mode to Remote in General settings to run drift checks."
    : isLocked
      ? "Unlock this workspace to run a drift check."
      : !planJob && !orgPermissions.superUser
        ? "You need plan permission to run a drift check."
        : autoRemediateActive && !workspace.attributes.requireApproveToApply && !approveJob && !orgPermissions.superUser
          ? "You need approve permission to start unattended remediation."
          : undefined;
  const canCheckNow = !checkDisabledReason;

  const checkNowButton = (
    <Button icon={<PlayCircleOutlined />} onClick={handleCheckNow} loading={checkingNow} disabled={!canCheckNow}>
      Check for drift now
    </Button>
  );

  return (
    <div>
      {modalContextHolder}
      <SettingsPageHeader
        title="Drift detection"
        description="Schedule periodic remote plan checks to detect out-of-band infrastructure drift."
        actions={
          checkDisabledReason ? (
            <Tooltip title={checkDisabledReason}>
              <span style={{ display: "inline-block" }}>{checkNowButton}</span>
            </Tooltip>
          ) : (
            checkNowButton
          )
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
          title="Drift detection paused"
          description={
            <Space size={4} wrap>
              <span>
                Automated drift checks were paused after {consecutiveFailures} consecutive failed runs. Fix credentials
                or configuration and resume checks.
              </span>
              <Link to={lastRunPath}>View last failed check →</Link>
            </Space>
          }
          action={
            <Button
              size="small"
              type="default"
              disabled={!manageWorkspace || isLocalMode}
              loading={resuming}
              onClick={handleResume}
            >
              Resume drift detection
            </Button>
          }
        />
      )}

      {!isAutoPaused && consecutiveFailures > 0 && (
        <Alert
          type="warning"
          showIcon
          style={{ marginBottom: 16 }}
          title="Recent drift check failures"
          description={
            <Space size={4} wrap>
              <span>
                The last {consecutiveFailures} automated drift {consecutiveFailures === 1 ? "check" : "checks"} failed.
                Repeated failures will auto-pause scheduled checks.
              </span>
              <Link to={lastRunPath}>View latest run →</Link>
            </Space>
          }
        />
      )}

      <SettingsForm
        form={form}
        initialValues={initialFormValues}
        onValuesChange={(_, allValues) => markDirty(computeIsDirty(allValues, initialFormValues))}
        onFinish={onFinish}
        saveDisabled={!manageWorkspace || !isDirty}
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
            <Switch disabled={!manageWorkspace || (isLocalMode && !initialFormValues.driftDetectionEnabled)} />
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
                      help: "Runs automatically in controlled batches alongside other workspaces.",
                    },
                    {
                      value: "CUSTOM",
                      label: "Custom schedule",
                      help: "Run on a workspace-specific cron schedule and timezone.",
                    },
                  ]}
                />
              </Form.Item>

              {scheduleMode === "CUSTOM" && (
                <>
                  <Form.Item
                    name="driftCron"
                    label="Custom schedule (cron)"
                    rules={[
                      { required: true, message: "Enter a 6-field cron schedule (e.g. 0 0 3 * * ?)" },
                      {
                        validator: (_, value) =>
                          formatCronPreview(value).valid
                            ? Promise.resolve()
                            : Promise.reject(new Error("Enter a valid 6-field Quartz cron schedule")),
                      },
                    ]}
                    extra={
                      <Space orientation="vertical" size={6}>
                        <Space size={[6, 6]} wrap>
                          {CRON_PRESETS.map((preset) => (
                            <Button
                              key={preset.cron}
                              size="small"
                              disabled={!manageWorkspace || isLocalMode}
                              onClick={() => {
                                form.setFieldsValue({ driftCron: preset.cron });
                                markDirty(
                                  computeIsDirty(
                                    { ...form.getFieldsValue(), driftCron: preset.cron },
                                    initialFormValues
                                  )
                                );
                                void form.validateFields(["driftCron"]);
                              }}
                            >
                              {preset.label}
                            </Button>
                          ))}
                        </Space>
                        <Typography.Text type="secondary">
                          6-field cron format: <code>seconds minutes hours day-of-month month day-of-week</code> (at
                          least every 15 minutes, e.g. <code style={{ whiteSpace: "nowrap" }}>0 0 3 * * ?</code> for
                          03:00 daily).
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
            extra={
              !orgPermissionsLoading && !canManageAutoRemediate && manageWorkspace ? (
                "Only organization workspace managers can enable or modify auto-remediation."
              ) : enabled ? (
                <>
                  Off by default. When enabled, a drifted check automatically queues a run against branch HEAD using the
                  workspace&apos;s default template (or Plan &amp; Apply when approval is off) to reconcile cloud
                  resources back to code. <Link to={generalSettingsPath}>Require approval before apply</Link> (requires
                  an approval-team template) and OPA policies still apply. Workspaces with policies need a valid default
                  remediation template.
                </>
              ) : (
                "Enable scheduled drift detection above to turn on auto-remediation."
              )
            }
          >
            <Switch
              disabled={!canManageAutoRemediate || ((!enabled || isLocalMode) && !initialFormValues.driftAutoRemediate)}
            />
          </Form.Item>
          {enabled && autoRemediateValue && (
            <Alert
              type="warning"
              showIcon
              style={{ marginBottom: 16 }}
              title={requireApprove ? "Approval gate active" : "Unattended production apply"}
              description={
                requireApprove ? (
                  "Manual approval is ON for this workspace — auto-remediation will run a plan and pause for approval before applying."
                ) : (
                  <>
                    Manual approval is OFF on this workspace — drifted resources will be applied automatically without
                    human review. Enable <strong>Require approval before apply</strong> in{" "}
                    <Link to={generalSettingsPath}>General settings</Link> to require approval.
                  </>
                )
              }
            />
          )}
        </SettingsSection>
      </SettingsForm>
    </div>
  );
};
