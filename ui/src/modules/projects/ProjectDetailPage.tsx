import { DeleteOutlined } from "@ant-design/icons";
import { ManagedInCodeBanner } from "@/components/settings/ManagedInCodeBanner";
import { useManagedInCode } from "@/modules/organizations/managedInCode";
import { Alert, Button, Flex, Form, Input, Select, Space, Spin, Typography, message } from "antd";
import { useCallback, useEffect, useRef, useState } from "react";
import { Link, useNavigate, useParams } from "react-router-dom";
import PageWrapper from "@/components/layout/PageWrapper/PageWrapper";
import projectService, { OrganizationTemplate } from "./projectService";
import { useProjectPermissions } from "@/modules/permissions/useProjectPermissions";
import ProjectWorkspaces from "./ProjectWorkspaces";
import ProjectAccessTab from "./ProjectAccessTab";
import ProjectDefaultTags from "./ProjectDefaultTags";
import DisabledReason from "./DisabledReason";
import ProjectDeleteDialog from "./ProjectDeleteDialog";
import ProjectEffectiveVariables from "./ProjectEffectiveVariables";
import ProjectOverview from "./ProjectOverview";
import AccessChip from "@/components/display/AccessChip/AccessChip";
import { accessLevelLabel, projectCapabilities } from "@/modules/permissions/accessModel";
import ProjectPoliciesTab from "./ProjectPoliciesTab";
import ProjectVariablesTab from "./ProjectVariablesTab";
import { PROJECT_TAB_LABELS, ProjectTab, resolveLandingTab } from "./projectLandingTab";
import { SECTION_LABELS, projectPath, sectionForTab, sectionFromParam } from "./projectNav";
import useApiRequest from "@/modules/api/useApiRequest";
import { Agent, ProjectModel, ProjectSummaryModel } from "@/domain/types";
import axiosInstance, { getErrorMessage } from "@/config/axiosConfig";
import { ORGANIZATION_NAME } from "../../config/actionTypes";
import { PROJECT_NAME_PATTERN } from "../../config/validation";
import { useOrgPermissions } from "@/modules/permissions/useOrgPermissions";
import { PermissionErrorMessage } from "@/components/feedback/PermissionErrorMessage";
import { SettingsPageHeader } from "@/components/settings/SettingsPageHeader";
import { RadioChoices } from "@/components/settings/RadioChoices";
import "./Projects.css";

// The banner explains what the person may do here, so it belongs where they act on access: not on every list.
const SECTIONS_WITH_ACCESS_BANNER: string[] = ["overview", "teams", "settings"];

type Props = {
  organizationName: string;
  setOrganizationName: React.Dispatch<React.SetStateAction<string>>;
};

type ProjectForm = {
  name: string;
  description?: string;
  landingTab?: string;
  defaultTerraformVersion?: string;
  defaultExecutionMode?: string;
  agentPoolMode?: "inherit" | "default" | "pool";
  agentSelection?: string;
  defaultTemplate?: string;
  ownerTeam?: string;
};

type GeneralProps = {
  orgid: string;
  projectId: string;
  project: ProjectModel | null;
  assignedWorkspacesCount: number;
  manageWorkspace: boolean;
  canUpdateProject: boolean;
  canManageCollection: boolean;
  canManagePolicies: boolean;
  onSaved: () => void;
};

function ProjectGeneralSettings({
  orgid,
  projectId,
  project,
  assignedWorkspacesCount,
  manageWorkspace,
  canUpdateProject,
  canManageCollection,
  canManagePolicies,
  onSaved,
}: GeneralProps) {
  // Read-only here when the organization is kept in code and says so; the delete button stays with its own right.
  const managed = useManagedInCode(orgid);
  const canEdit = canUpdateProject && !managed?.readOnly;
  const [waiting, setWaiting] = useState(false);
  const [form] = Form.useForm<ProjectForm>();
  const [selectedExecutionMode, setSelectedExecutionMode] = useState<string>();
  const [agentPoolMode, setAgentPoolMode] = useState<ProjectForm["agentPoolMode"]>();
  const agentBeforeInheritance = useRef<{
    mode: ProjectForm["agentPoolMode"];
    selection: ProjectForm["agentSelection"];
  } | null>(null);
  const navigate = useNavigate();
  const [deleteOpen, setDeleteOpen] = useState(false);
  const [templates, setTemplates] = useState<OrganizationTemplate[]>([]);
  const [agents, setAgents] = useState<Agent[]>([]);
  const [agentsLoading, setAgentsLoading] = useState(true);

  useEffect(() => {
    projectService
      .listOrganizationTemplates(orgid)
      .then(setTemplates)
      .catch(() => setTemplates([]));
  }, [orgid]);

  useEffect(() => {
    setAgentsLoading(true);
    axiosInstance
      .get(`organization/${orgid}/agent`)
      .then((response) => setAgents(response.data.data))
      .catch((error) => message.error(`Could not load agent pools: ${getErrorMessage(error)}`))
      .finally(() => setAgentsLoading(false));
  }, [orgid]);

  useEffect(() => {
    if (project) {
      const executionMode = project.defaultExecutionMode ?? "default";
      const poolMode: ProjectForm["agentPoolMode"] =
        project.inheritAgent !== false ? "inherit" : project.defaultAgentId ? "pool" : "default";
      form.setFieldsValue({
        name: project.name,
        description: project.description,
        landingTab: project.landingTab ?? "default",
        defaultTerraformVersion: project.defaultTerraformVersion,
        defaultExecutionMode: executionMode,
        agentPoolMode: poolMode,
        agentSelection: project.inheritAgent !== false ? undefined : (project.defaultAgentId ?? "default"),
        defaultTemplate: project.defaultTemplate ?? "default",
        ownerTeam: project.ownerTeam,
      });
      setSelectedExecutionMode(executionMode);
      setAgentPoolMode(poolMode);
      agentBeforeInheritance.current = null;
    }
  }, [project, form]);

  const onFinish = async (values: ProjectForm) => {
    if (values.agentPoolMode === "pool" && !values.agentSelection) {
      message.error("Select an agent pool under Agent (custom) before saving.");
      return;
    }
    setWaiting(true);
    try {
      await projectService.updateProject(orgid, projectId, {
        ...values,
        landingTab: !values.landingTab || values.landingTab === "default" ? null : values.landingTab,
        defaultTerraformVersion: values.defaultTerraformVersion?.trim() || null,
        defaultExecutionMode:
          !values.defaultExecutionMode || values.defaultExecutionMode === "default"
            ? null
            : values.defaultExecutionMode,
        inheritAgent: values.agentPoolMode === "inherit",
        defaultAgentId: values.agentPoolMode === "pool" ? values.agentSelection : null,
        defaultTemplate:
          !values.defaultTemplate || values.defaultTemplate === "default" ? null : values.defaultTemplate,
        ownerTeam: values.ownerTeam?.trim() || null,
      });
      message.success("Project updated successfully");
      onSaved();
    } catch (err: any) {
      if (err?.response?.status === 403) {
        message.error(<PermissionErrorMessage action="update projects" permission="Manage Workspaces" />);
      } else {
        message.error(err?.response?.data?.errors?.[0]?.detail ?? err?.message ?? "Project update failed");
      }
    } finally {
      setWaiting(false);
    }
  };

  return (
    <div className="project-settings-panel">
      <ManagedInCodeBanner orgId={orgid} readOnlyHere />
      <SettingsPageHeader title="General Settings" description="Adjust the name and description for this project." />
      <Spin spinning={waiting}>
        <Form form={form} layout="vertical" name="project-general-settings" onFinish={onFinish} requiredMark={false}>
          <Form.Item
            name="name"
            label="Name"
            rules={[
              { required: true, message: "Name is required" },
              { max: 256, message: "Project name must be 256 characters or fewer" },
              {
                validator: (_, value?: string) => {
                  if (!value || value === project?.name || PROJECT_NAME_PATTERN.test(value)) {
                    return Promise.resolve();
                  }
                  return Promise.reject(
                    new Error(
                      "Only letters, numbers, spaces, hyphens, and underscores are allowed, and it must not start or end with a space."
                    )
                  );
                },
              },
            ]}
          >
            <Input disabled={!canEdit} maxLength={256} />
          </Form.Item>
          <Form.Item name="description" label="Description" extra="Optional">
            <Input.TextArea rows={5} placeholder="Project description" disabled={!canEdit} />
          </Form.Item>
          <Form.Item
            name="ownerTeam"
            label="Owner"
            extra="The team that owns this project. It is shown in Needs attention, and people can limit it to their teams."
          >
            <Input disabled={!canEdit} placeholder="Team name" maxLength={256} />
          </Form.Item>
          <Form.Item
            name="landingTab"
            label="Opens on"
            extra="The tab this project opens on. People can still choose their own."
          >
            <Select
              disabled={!canEdit}
              options={[
                { value: "default", label: "Organization default" },
                ...Object.entries(PROJECT_TAB_LABELS).map(([value, label]) => ({ value, label })),
              ]}
            />
          </Form.Item>
          <Typography.Title level={5}>Defaults for new workspaces</Typography.Title>
          <Typography.Paragraph type="secondary">
            Terraform version and template are copied to new workspaces. Execution settings are inherited by workspaces
            that select the project default.
          </Typography.Paragraph>
          <Form.Item
            name="defaultTerraformVersion"
            label="Terraform version"
            extra={
              project?.defaultTerraformVersion
                ? "Defaulted from project"
                : "Not set: the create form suggests the latest"
            }
          >
            <Input disabled={!canEdit} placeholder="For example 1.9.8" maxLength={32} />
          </Form.Item>
          <Form.Item name="defaultExecutionMode" label="Execution mode">
            <RadioChoices
              disabled={!canEdit}
              onChange={(event) => {
                const mode = event.target.value;
                if (mode === "default") {
                  agentBeforeInheritance.current = {
                    mode: form.getFieldValue("agentPoolMode"),
                    selection: form.getFieldValue("agentSelection"),
                  };
                  form.setFieldsValue({ agentPoolMode: "inherit", agentSelection: undefined });
                  setAgentPoolMode("inherit");
                } else if (agentBeforeInheritance.current) {
                  const previous = agentBeforeInheritance.current;
                  form.setFieldsValue({ agentPoolMode: previous.mode, agentSelection: previous.selection });
                  setAgentPoolMode(previous.mode);
                  agentBeforeInheritance.current = null;
                }
                setSelectedExecutionMode(mode);
              }}
              options={[
                {
                  value: "default",
                  label: "Organization default",
                  help: (
                    <>
                      Organization: {project?.organizationExecutionMode === "local" ? "local" : "agent"}, pool:{" "}
                      {project?.organizationAgentName ?? "default executor"}.{" "}
                      <Link to={`/organizations/${orgid}/settings/general`}>Manage organization default</Link>
                    </>
                  ),
                },
                {
                  value: "local",
                  label: "Local (custom)",
                  help: "Users run plans and applies on their own machines.",
                },
                {
                  value: "remote",
                  label: "Agent (custom)",
                  help: "Terrakube runs plans and applies using an executor.",
                },
              ]}
            />
          </Form.Item>
          <Form.Item name="agentPoolMode" hidden>
            <Input />
          </Form.Item>
          <Form.Item
            name="agentSelection"
            label="Agent pool"
            hidden={selectedExecutionMode !== "remote"}
            extra={
              agentPoolMode === "inherit"
                ? `Currently inheriting ${project?.organizationAgentName ?? "the default executor"} from the organization. Selecting a pool overrides inheritance.`
                : agentPoolMode === "default"
                  ? "Uses the default executor without a pool."
                  : undefined
            }
            rules={
              selectedExecutionMode === "remote" && agentPoolMode === "pool"
                ? [{ required: true, message: "Select an agent pool" }]
                : []
            }
          >
            <Select
              disabled={!canEdit}
              placeholder="Select an agent pool"
              loading={agentsLoading}
              options={[
                { value: "default", label: "Default executor" },
                ...agents.map((agent) => ({ value: agent.id, label: agent.attributes.name })),
              ]}
              onChange={(value) => {
                const mode = value === "default" ? "default" : "pool";
                form.setFieldValue("agentPoolMode", mode);
                setAgentPoolMode(mode);
              }}
            />
          </Form.Item>
          {((selectedExecutionMode !== "remote" && agentPoolMode === "pool") ||
            (selectedExecutionMode === "default" && agentPoolMode === "default")) && (
            <Alert
              type="warning"
              showIcon
              message={
                agentPoolMode === "default"
                  ? "This project explicitly uses the default executor."
                  : "This project has an existing custom agent pool override."
              }
              description={
                selectedExecutionMode === "default"
                  ? "The override remains configured. To inherit the organization pool, select a custom mode, then select Organization default and save."
                  : "The override remains configured and applies to agent execution. Select Agent (custom) to change it."
              }
            />
          )}
          <Alert
            type="warning"
            showIcon
            message="Execution mode or agent pool changes are blocked while affected workspaces have active runs."
          />
          <Form.Item
            name="defaultTemplate"
            label="Template"
            extra={
              project?.defaultTemplate
                ? "Defaulted from project"
                : "Not set: the create form suggests the first template"
            }
          >
            <Select
              disabled={!canEdit}
              options={[
                { value: "default", label: "No default" },
                ...templates.map((template) => ({ value: template.id, label: template.name })),
              ]}
            />
          </Form.Item>
          <Form.Item>
            <Flex justify="flex-end">
              <DisabledReason
                disabled={!canEdit}
                reason={
                  managed?.readOnly
                    ? "This organization is managed in code. Change these settings in its repository."
                    : "Changing project settings needs the Admin role on this project, or Manage Workspaces in the organization."
                }
              >
                <Button type="primary" htmlType="submit" disabled={!canEdit}>
                  Save settings
                </Button>
              </DisabledReason>
            </Flex>
          </Form.Item>
        </Form>
      </Spin>

      <ProjectDefaultTags orgid={orgid} projectId={projectId} canManage={canEdit} />

      <div className="project-delete-section">
        <Typography.Text type="secondary">
          Deleting this project permanently removes all of its settings and history from Terrakube.
        </Typography.Text>
        <h3 className="project-delete-title">Delete this Project</h3>
        <div className="project-delete-notice">
          <Typography.Text type="secondary">
            <Typography.Text strong>Warning!</Typography.Text> This action cannot be undone.
          </Typography.Text>
        </div>
        <DisabledReason disabled={!manageWorkspace} reason="Deleting a project needs the Manage Workspaces permission.">
          <Button
            type="primary"
            danger
            className="project-delete-button"
            disabled={!manageWorkspace}
            onClick={() => setDeleteOpen(true)}
          >
            <Space>
              <DeleteOutlined />
              Delete Project
            </Space>
          </Button>
        </DisabledReason>
        <ProjectDeleteDialog
          orgid={orgid}
          projectId={projectId}
          projectName={project?.name ?? ""}
          workspaceCount={assignedWorkspacesCount}
          canManagePolicies={canManagePolicies}
          canManageCollection={canManageCollection}
          open={deleteOpen}
          onClose={() => setDeleteOpen(false)}
          onDeleted={() => navigate(`/organizations/${orgid}/projects`)}
        />
      </div>
    </div>
  );
}

export default function ProjectDetailPage({ organizationName, setOrganizationName }: Props) {
  const { orgid, id, section: sectionParam } = useParams();
  const navigate = useNavigate();
  const section = sectionFromParam(sectionParam);
  const [project, setProject] = useState<ProjectModel | null>(null);
  const landedOn = useRef<string | undefined>(undefined);
  const [summary, setSummary] = useState<ProjectSummaryModel | null>(null);
  const [summaryLoading, setSummaryLoading] = useState(true);
  const [summaryFailed, setSummaryFailed] = useState(false);
  const { permissions } = useOrgPermissions();
  const { permissions: projectPermissions } = useProjectPermissions(orgid, id);
  const canManageProject = permissions.manageWorkspace || projectPermissions.manageProject;

  const { loading, execute, error } = useApiRequest({
    action: () => projectService.getProject(orgid!, id!),
    onReturn: (data) => {
      setProject(data);
      // A bare project address opens on the right tab once, so reloading after a save does not move the user.
      if (landedOn.current !== data.id) {
        landedOn.current = data.id;
        if (!sectionParam) {
          const target = sectionForTab(resolveLandingTab(data.landingTab, data.organizationLandingTab));
          if (target !== "overview") navigate(projectPath(orgid!, data.id, target), { replace: true });
        }
      }
      const stored = sessionStorage.getItem(ORGANIZATION_NAME);
      if (stored) setOrganizationName(stored);
    },
  });

  useEffect(() => {
    execute();
  }, [id]);

  const loadSummary = useCallback(() => {
    if (!orgid || !id) return;
    setSummaryLoading(true);
    projectService
      .getProjectSummary(orgid, id)
      .then((res) => {
        setSummaryFailed(res.isError);
        setSummary(res.isError ? null : (res.data ?? null));
      })
      .finally(() => setSummaryLoading(false));
  }, [orgid, id]);

  useEffect(loadSummary, [loadSummary]);

  // Counts shown on Overview and in Settings change when something is moved or edited elsewhere.
  useEffect(() => {
    if (section === "overview" || section === "settings") loadSummary();
  }, [section, loadSummary]);

  const openTab = (tab: ProjectTab) => navigate(projectPath(orgid!, id!, sectionForTab(tab)));

  const renderContent = () => {
    switch (section) {
      case "workspaces":
        return (
          <ProjectWorkspaces
            key={`${orgid}:${id}`}
            orgid={orgid!}
            projectId={id!}
            projectName={project?.name}
            canManage={canManageProject}
            canRemove={permissions.manageWorkspace}
          />
        );
      case "policies":
        return <ProjectPoliciesTab orgid={orgid!} projectId={id!} />;
      case "teams":
        return <ProjectAccessTab orgid={orgid!} projectId={id!} canManage={canManageProject} />;
      case "variables":
        return (
          <>
            <ProjectVariablesTab orgid={orgid!} projectId={id!} canManage={permissions.manageCollection} />
            <ProjectEffectiveVariables orgid={orgid!} projectId={id!} />
          </>
        );
      case "settings":
        return (
          <ProjectGeneralSettings
            orgid={orgid!}
            projectId={id!}
            project={project}
            assignedWorkspacesCount={summary?.workspaceCount ?? 0}
            manageWorkspace={permissions.manageWorkspace}
            canUpdateProject={canManageProject}
            canManageCollection={permissions.manageCollection}
            canManagePolicies={permissions.managePolicies}
            onSaved={execute}
          />
        );
      case "overview":
      default:
        return (
          <ProjectOverview
            orgid={orgid!}
            summary={summary}
            loading={summaryLoading}
            failed={summaryFailed}
            onRetry={loadSummary}
            onOpenTab={openTab}
            canCreateWorkspace={permissions.manageWorkspace || projectPermissions.manageWorkspace}
            canMoveWorkspaces={canManageProject}
          />
        );
    }
  };

  const level = projectPermissions.accessLevel;
  const through = projectPermissions.grantedThrough;

  return (
    <PageWrapper
      width="full"
      title={project?.name ?? "Project"}
      subTitle={[
        project?.description || `Project in the ${organizationName} organization`,
        project?.ownerTeam && `Owner ${project.ownerTeam}`,
      ]
        .filter(Boolean)
        .join(" · ")}
      loadingText="Loading project..."
      loading={loading}
      error={error}
      breadcrumbs={[
        { label: organizationName, path: "/" },
        { label: "Projects", path: `/organizations/${orgid}/projects` },
        { label: project?.name ?? "Project", path: projectPath(orgid!, id!) },
        ...(section === "overview"
          ? []
          : [{ label: SECTION_LABELS[section], path: projectPath(orgid!, id!, section) }]),
      ]}
      actions={
        <Space>
          <AccessChip
            scope="project"
            level={projectPermissions.accessLevel}
            teams={projectPermissions.grantedThrough}
            items={projectCapabilities(projectPermissions, permissions.manageWorkspace)}
          />
          <DisabledReason
            disabled={!canManageProject}
            reason="Editing a project needs the Admin role on it, or Manage Workspaces in the organization."
          >
            <Button disabled={!canManageProject} onClick={() => navigate(projectPath(orgid!, id!, "settings"))}>
              Edit
            </Button>
          </DisabledReason>
          <DisabledReason
            disabled={!permissions.manageWorkspace && !projectPermissions.manageWorkspace}
            reason="Creating a workspace here needs write access to this project, or Manage Workspaces in the organization."
          >
            <Button
              type="primary"
              disabled={!permissions.manageWorkspace && !projectPermissions.manageWorkspace}
              onClick={() => navigate(`/organizations/${orgid}/workspaces/create?projectId=${id}`)}
            >
              New workspace
            </Button>
          </DisabledReason>
        </Space>
      }
    >
      {level && !canManageProject && SECTIONS_WITH_ACCESS_BANNER.includes(section) && (
        <Alert
          type="info"
          showIcon={false}
          className="project-access-banner"
          message={
            <>
              Your access in this project is <strong>{accessLevelLabel(level)}</strong>
              {through.length > 0 && (
                <>
                  , through {through.length === 1 ? "team" : "teams"} <strong>{through.join(", ")}</strong>
                </>
              )}
              . Editing the project, managing its access and deleting it need the Admin role on the project, or Manage
              Workspaces in the organization.
            </>
          }
        />
      )}
      {renderContent()}
    </PageWrapper>
  );
}
