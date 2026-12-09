import { Alert, Form, Input, message, Space, Typography, ColorPicker, Select } from "antd";
import { Loading } from "@/components/feedback/Loading";
import { useEffect, useState } from "react";
import { useParams } from "react-router-dom";
import axiosInstance, { getErrorMessage, isPermissionError } from "../../config/axiosConfig";
import { Agent, Organization, PrApplyRequirement, sparseFields, SparseOf } from "../types";
import { IconSelector } from "../Organizations/IconSelector";
import { organizationNameRules } from "../../config/validation";
import "./Settings.css";
import { AccessDeniedAlert } from "@/components/feedback/AccessDeniedAlert";
import { SettingsPageHeader } from "@/components/settings/SettingsPageHeader";
import { SettingsForm } from "@/components/settings/SettingsForm";
import { RadioChoices } from "@/components/settings/RadioChoices";
import { IdField } from "@/components/settings/IdField";
import { DangerZone } from "@/components/settings/DangerZone";
import { useOrganizationSummaries } from "@/modules/organizations/useOrganizationSummaries";
import { cacheOrganizationName } from "@/hooks/useOrganizationName";
import { clearManagedInCode, safeRepository } from "@/modules/organizations/managedInCode";
import { ManagedInCodeBanner } from "@/components/settings/ManagedInCodeBanner";

const DEFAULT_ICON = "FaBuilding";
const DEFAULT_COLOR = "#000000";

const ORGANIZATION_FIELDS = sparseFields<Organization>("organization")(
  "name",
  "description",
  "executionMode",
  "default_project_id",
  "icon",
  "projectLandingTab",
  "managedInCodeRepository",
  "managedInCodeMode",
  "prApplyMinRequirement"
);
type SparseOrganization = SparseOf<typeof ORGANIZATION_FIELDS> & {
  relationships?: { defaultAgent?: { data?: { id: string } | null } };
};

type ProjectOption = {
  id: string;
  attributes?: {
    name?: string;
  };
};

type GeneralSettingsForm = {
  name: string;
  description: string;
  default_project_id?: string | null;
  projectLandingTab?: string;
  managedInCodeRepository?: string;
  managedInCodeMode?: string;
  icon?: string;
  prApplyMinRequirement: PrApplyRequirement;
};

type ExecutionSettingsForm = {
  executionMode: "remote" | "local";
  defaultAgent?: string;
};

type Props = {
  managePermission?: boolean;
  manageExecutionPermission?: boolean;
};

export const GeneralSettings = ({ managePermission = true, manageExecutionPermission = false }: Props) => {
  const { orgid } = useParams();
  const { removeOrganization, updateOrganization } = useOrganizationSummaries();
  const [organization, setOrganization] = useState<SparseOrganization>();
  const [projects, setProjects] = useState<ProjectOption[]>([]);
  const [agents, setAgents] = useState<Agent[]>([]);
  const [agentLoadError, setAgentLoadError] = useState(false);
  const [loading, setLoading] = useState(false);
  const [waiting, setWaiting] = useState(false);
  const [error, setError] = useState<string>();
  const [form] = Form.useForm();
  const [executionForm] = Form.useForm();
  const [icon, setIcon] = useState<string>(DEFAULT_ICON);
  const [color, setColor] = useState<string>(DEFAULT_COLOR);

  const onFinish = (values: GeneralSettingsForm) => {
    setWaiting(true);
    const iconField = icon ? `${icon}:${color}` : undefined;
    const selectedProjectId = values.default_project_id?.trim() || undefined;
    const previousProjectId = organization?.attributes.default_project_id?.trim() || undefined;

    const attributes: Record<string, unknown> = {
      name: values.name,
      description: values.description,
      projectLandingTab:
        values.projectLandingTab && values.projectLandingTab !== "overview" ? values.projectLandingTab : null,
      managedInCodeRepository: values.managedInCodeRepository?.trim() || null,
      managedInCodeMode: values.managedInCodeRepository?.trim() ? values.managedInCodeMode || "warn" : null,
      icon: iconField,
      prApplyMinRequirement: values.prApplyMinRequirement,
    };

    if (selectedProjectId) {
      attributes.default_project_id = selectedProjectId;
    } else if (previousProjectId) {
      attributes.default_project_id = null;
    }

    const body = {
      data: {
        type: "organization",
        id: orgid,
        attributes,
      },
    };

    axiosInstance
      .patch(`organization/${orgid}`, body, {
        headers: {
          "Content-Type": "application/vnd.api+json",
        },
      })
      .then((response) => {
        if (response.status == 204) {
          message.success("Organization updated successfully");
          const nextDefaultProjectId = selectedProjectId ?? null;
          setOrganization((prev) =>
            prev
              ? {
                  ...prev,
                  attributes: {
                    ...prev.attributes,
                    default_project_id: nextDefaultProjectId,
                  },
                }
              : prev
          );
          if (orgid) {
            updateOrganization(orgid, { ...values, default_project_id: nextDefaultProjectId, icon: iconField });
            cacheOrganizationName(orgid, values.name);
            clearManagedInCode(orgid);
          }
        } else {
          message.error("Organization update failed");
        }
        setWaiting(false);
      })
      .catch((err) => {
        message.error(getErrorMessage(err));
        setWaiting(false);
      });
  };

  const onExecutionFinish = (values: ExecutionSettingsForm) => {
    setWaiting(true);
    axiosInstance
      .patch(
        `organization/${orgid}`,
        {
          data: {
            type: "organization",
            id: orgid,
            attributes: { executionMode: values.executionMode },
            relationships: {
              defaultAgent: {
                data:
                  values.defaultAgent && values.defaultAgent !== "default"
                    ? { type: "agent", id: values.defaultAgent }
                    : null,
              },
            },
          },
        },
        { headers: { "Content-Type": "application/vnd.api+json" } }
      )
      .then(() => message.success("Execution settings updated"))
      .catch((error) => message.error(getErrorMessage(error)))
      .finally(() => setWaiting(false));
  };

  const onDelete = () => {
    const body = {
      data: {
        type: "organization",
        id: orgid,
        attributes: {
          disabled: "true",
        },
      },
    };

    axiosInstance
      .patch(`organization/${orgid}`, body, {
        headers: {
          "Content-Type": "application/vnd.api+json",
        },
      })
      .then((response) => {
        if (response.status == 204) {
          message.success("Organization deleted successfully, please logout and login to Terrakube");
          if (orgid) {
            removeOrganization(orgid);
          }
        } else {
          message.error("Organization deletion failed");
        }
      })
      .catch((err) => {
        message.error(getErrorMessage(err));
      });
  };

  useEffect(() => {
    setLoading(true);
    setAgentLoadError(false);
    Promise.all([
      axiosInstance.get(`organization/${orgid}?${ORGANIZATION_FIELDS},defaultAgent`),
      axiosInstance.get(`organization/${orgid}/project`).catch(() => ({ data: { data: [] } })),
      axiosInstance.get(`organization/${orgid}/agent`).catch(() => {
        setAgentLoadError(true);
        return { data: { data: [] } };
      }),
    ])
      .then(([response, projectsResponse, agentsResponse]) => {
        const orgData = response.data.data;
        setOrganization(orgData);
        const projectList = projectsResponse?.data?.data;
        setProjects(Array.isArray(projectList) ? projectList : []);
        setAgents(agentsResponse.data.data);
        const iconField = orgData.attributes.icon;
        if (iconField) {
          const [iconName, iconColor] = iconField.split(":");
          setIcon(iconName || DEFAULT_ICON);
          setColor(iconColor || DEFAULT_COLOR);
        } else {
          setIcon(DEFAULT_ICON);
          setColor(DEFAULT_COLOR);
        }
        form.setFieldsValue({
          name: orgData.attributes.name,
          description: orgData.attributes.description,
          default_project_id: orgData.attributes.default_project_id || undefined,
          projectLandingTab: orgData.attributes.projectLandingTab ?? "overview",
          managedInCodeRepository: orgData.attributes.managedInCodeRepository,
          managedInCodeMode: orgData.attributes.managedInCodeMode ?? "warn",
          prApplyMinRequirement: orgData.attributes.prApplyMinRequirement ?? "WRITE",
        });
        executionForm.setFieldsValue({
          executionMode: orgData.attributes.executionMode ?? "remote",
          defaultAgent: orgData.relationships?.defaultAgent?.data?.id ?? "default",
        });
        setLoading(false);
      })
      .catch((err) => {
        if (isPermissionError(err)) {
          setError(getErrorMessage(err));
        } else {
          message.error("Failed to load organization settings");
        }
        setLoading(false);
      });
  }, [orgid, form, executionForm]);

  return (
    <div className="setting">
      <ManagedInCodeBanner orgId={orgid} />
      <SettingsPageHeader
        docUrl="https://docs.terrakube.io/user-guide/organizations"
        title="General settings"
        divider={false}
      />
      {error ? (
        <AccessDeniedAlert description={error} />
      ) : (
        <Loading loading={loading || organization === undefined} description="Loading organization settings...">
          <Loading overlay loading={waiting}>
            <SettingsForm
              form={form}
              name="form-settings"
              onFinish={onFinish}
              initialValues={{
                name: organization?.attributes.name,
                description: organization?.attributes.description,
                default_project_id: organization?.attributes.default_project_id || undefined,
                projectLandingTab: organization?.attributes.projectLandingTab ?? "overview",
                managedInCodeRepository: organization?.attributes.managedInCodeRepository,
                managedInCodeMode: organization?.attributes.managedInCodeMode ?? "warn",
                prApplyMinRequirement: organization?.attributes.prApplyMinRequirement ?? "WRITE",
              }}
              saveLabel="Update organization"
              saveDisabled={!managePermission}
            >
              <IdField id="organization-id" value={orgid ?? ""} />
              <Form.Item name="name" label="Name" rules={organizationNameRules}>
                <Input />
              </Form.Item>
              <Form.Item name="description" label="Description">
                <Input.TextArea autoSize={{ minRows: 2, maxRows: 4 }} />
              </Form.Item>
              <Form.Item label="Icon and color" extra="Shown for this organization throughout Terrakube.">
                <Space align="start">
                  <IconSelector value={icon} color={color} onChange={setIcon} />
                  <ColorPicker
                    value={color}
                    onChange={(colorObj) => setColor(colorObj.toHexString())}
                    presets={[
                      {
                        label: "Recommended",
                        colors: ["#000000", "#1890ff", "#722ED1", "#2eb039", "#fa8f37", "#FB0136"],
                      },
                    ]}
                  />
                </Space>
              </Form.Item>
              <Form.Item
                name="default_project_id"
                label="Default project"
                extra={
                  projects.length === 0
                    ? "No projects exist in this organization yet. Create a project first to set a default."
                    : "Optional. New or unassigned workspaces will use this project by default."
                }
              >
                <Select
                  allowClear
                  showSearch
                  optionFilterProp="label"
                  disabled={projects.length === 0 && !organization?.attributes.default_project_id}
                  placeholder={projects.length === 0 ? "No projects available" : "Select a default project (optional)"}
                  options={projects.map((project) => ({
                    value: project.id,
                    label: project.attributes?.name || project.id,
                  }))}
                />
              </Form.Item>

              <Typography.Title level={4} className="general-settings-subtitle">
                Project landing tab
              </Typography.Title>
              <Typography.Paragraph type="secondary">
                The tab projects open on. A project can set its own, and people can choose theirs.
              </Typography.Paragraph>
              <Form.Item name="projectLandingTab" label="Projects open on">
                <Select
                  options={[
                    { value: "overview", label: "Overview" },
                    { value: "workspaces", label: "Workspaces" },
                    { value: "variables", label: "Variables" },
                    { value: "policies", label: "Policies" },
                    { value: "teams", label: "Teams" },
                    { value: "general", label: "General" },
                  ]}
                />
              </Form.Item>
              <Typography.Title level={4} className="general-settings-subtitle">
                Managed in code
              </Typography.Title>
              <Typography.Paragraph type="secondary">
                Set this when the organization is kept in a repository. Settings screens then say that an edit made
                there is reverted by the next apply. It never blocks running, approving or locking.
              </Typography.Paragraph>
              <Form.Item
                name="managedInCodeRepository"
                label="Repository"
                rules={[
                  {
                    // The banner links to it, and only an http or https address is kept: anything else would be saved
                    // and then shown with no link and no word on why.
                    validator: (_, value?: string) =>
                      !value?.trim() || safeRepository(value.trim())
                        ? Promise.resolve()
                        : Promise.reject(new Error("Enter an http or https address")),
                  },
                ]}
              >
                <Input placeholder="https://github.com/example/tf-terrakube-admin" maxLength={512} />
              </Form.Item>
              <Form.Item name="managedInCodeMode" label="On the settings screens">
                <Select
                  options={[
                    { value: "warn", label: "Show a notice" },
                    { value: "readonly", label: "Show a notice and make them read-only" },
                  ]}
                />
              </Form.Item>

              <Typography.Title level={4} className="general-settings-subtitle">
                Apply from a pull request comment
              </Typography.Title>
              <Typography.Paragraph type="secondary">
                The least every workspace requires before <code>terrakube apply</code> on a pull request starts an
                apply. A workspace can require more, but not less. Checked on GitHub and GitLab.
              </Typography.Paragraph>
              <Form.Item name="prApplyMinRequirement" label="Minimum">
                <RadioChoices
                  options={[
                    {
                      value: "WRITE",
                      label: "Write access",
                      help: "The comment author needs write access to the repository (GitHub) or the Developer role (GitLab).",
                    },
                    {
                      value: "APPROVED",
                      label: "Approved pull request",
                      help: "Write access, and the pull request approved under the repository's own rules: on GitHub, branch protection must require a review; on GitLab, someone other than the author must approve. Bitbucket and Azure DevOps comments are refused.",
                    },
                  ]}
                />
              </Form.Item>
            </SettingsForm>

            <SettingsForm
              form={executionForm}
              name="form-execution-settings"
              onFinish={onExecutionFinish}
              saveLabel="Save execution settings"
              saveDisabled={!manageExecutionPermission || agentLoadError}
              disabled={!manageExecutionPermission || agentLoadError}
            >
              <Typography.Title level={4} className="general-settings-subtitle">
                Organizational default execution mode
              </Typography.Title>
              <Typography.Paragraph type="secondary">
                Projects and workspaces can inherit these settings or choose their own.
              </Typography.Paragraph>
              {agentLoadError && (
                <Alert
                  type="error"
                  showIcon
                  message="Agent pools could not be loaded. Reload this page before changing execution settings."
                />
              )}
              <Form.Item name="executionMode" label="Workspaces">
                <RadioChoices
                  options={[
                    { value: "remote", label: "Agent", help: "Terrakube runs remote plans and applies." },
                    { value: "local", label: "Local", help: "Plans and applies run on your machine." },
                  ]}
                />
              </Form.Item>
              <Form.Item name="defaultAgent" label="Default agent pool">
                <Select
                  options={[
                    { value: "default", label: "Default executor" },
                    ...agents.map((agent) => ({ value: agent.id, label: agent.attributes.name })),
                  ]}
                />
              </Form.Item>
              <Alert
                type="warning"
                showIcon
                message="An execution mode change is blocked while affected workspaces have active runs."
              />
            </SettingsForm>

            <DangerZone
              actionName="Delete this organization"
              description={`Deleting the ${organization?.attributes?.name} organization will permanently delete all workspaces associated with it. Please be certain that you understand this. This action cannot be undone.`}
              disabled={!managePermission}
              confirmValue={organization?.attributes?.name ?? ""}
              confirmMessage="The organization will be permanently deleted and all its workspaces will be marked as deleted. This action cannot be undone."
              onConfirm={onDelete}
            />
          </Loading>
        </Loading>
      )}
    </div>
  );
};
