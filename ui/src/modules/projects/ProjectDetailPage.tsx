import { DeleteOutlined } from "@ant-design/icons";
import { ManagedInCodeBanner } from "@/components/settings/ManagedInCodeBanner";
import { useManagedInCode } from "@/modules/organizations/managedInCode";
import { Alert, AutoComplete, Button, Flex, Form, Input, Select, Space, Spin, Typography, message } from "antd";
import { Fragment, useCallback, useEffect, useRef, useState } from "react";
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
import {
  PROJECT_TAB_LABELS,
  ProjectTab,
  getStoredLandingTab,
  resolveLandingTab,
  setLandingTab,
} from "./projectLandingTab";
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
import { validateTerraformVersion } from "@/modules/workspaces/utils/versionValidation";
import "./Projects.css";

// The banner explains what the person may do here, so it belongs where they act on access: not on every list, and
// not on the overview, where the access chip already says it. Closing it keeps it closed for the rest of the visit.
const SECTIONS_WITH_ACCESS_BANNER: string[] = ["teams", "settings"];
const DELETE_PERMISSION_HINT = "Deleting a project requires Manage Workspaces in the organization.";
// A version (1.9.8, 1.10.0-rc1) or a constraint made of them (~> 1.9.0, >=1.5.7 <1.9.0), as the create form accepts.

const ACCESS_BANNER_DISMISSED_KEY = "terrakube-project-access-banner-dismissed";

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
  const [personalLanding, setPersonalLanding] = useState<ProjectTab | "default">(
    () => getStoredLandingTab() ?? "default"
  );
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
  const [teamNames, setTeamNames] = useState<string[]>([]);
  const ownerTeam = Form.useWatch("ownerTeam", form);
  const unknownOwner = Boolean(ownerTeam?.trim()) && teamNames.length > 0 && !teamNames.includes(ownerTeam!.trim());

  useEffect(() => {
    // The names only suggest an owner, so a reader who cannot edit does not need them.
    if (!canEdit) return;
    let alive = true;
    projectService
      .listOrganizationTeamNames(orgid)
      .then((names) => alive && setTeamNames(names))
      .catch(() => alive && setTeamNames([]));
    return () => {
      alive = false;
    };
  }, [orgid, canEdit]);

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
      message.error("Select an agent pool under Remote, on Terrakube agents before saving.");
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
      <SettingsPageHeader
        title="General Settings"
        description="The name and description, who owns the project, where it opens, and the defaults for its new workspaces."
      />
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
            validateStatus={unknownOwner ? "warning" : undefined}
            help={unknownOwner ? `No team in this organization is named "${ownerTeam?.trim()}".` : undefined}
            extra="The team that owns this project. It is shown in Needs attention, and people can limit it to their teams."
          >
            <AutoComplete
              disabled={!canEdit}
              placeholder="Team name"
              maxLength={256}
              allowClear
              options={teamNames.map((value) => ({ value }))}
              filterOption={(input, option) => (option?.value ?? "").toLowerCase().includes(input.toLowerCase())}
            />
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
            rules={[
              // The same rule as the workspace forms, so a value that is valid there can be kept here.
              { validator: validateTerraformVersion() },
            ]}
            extra={
              project?.defaultTerraformVersion
                ? "Defaulted from project"
                : "Not set: the create form suggests the latest"
            }
          >
            <Input disabled={!canEdit} placeholder="For example 1.9.8" maxLength={32} />
          </Form.Item>
          <Form.Item
            name="defaultExecutionMode"
            label="Execution mode"
            tooltip="Changing the execution mode or the agent pool is blocked while affected workspaces have active runs."
          >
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
                  label: "Local, on their machines",
                  help: "Users run plans and applies on their own machines.",
                },
                {
                  value: "remote",
                  label: "Remote, on Terrakube agents",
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
              title={
                agentPoolMode === "default"
                  ? "This project explicitly uses the default executor."
                  : "This project has an existing custom agent pool override."
              }
              description={
                selectedExecutionMode === "default"
                  ? "This project still has its own pool. To use the organization's pool instead, pick another Execution mode above, then Organization default again, and save."
                  : "The override remains configured and applies to agent execution. Choose Remote, on Terrakube agents to change it."
              }
            />
          )}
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
        <section className="project-personal-settings" aria-labelledby="project-personal-title">
          <Typography.Title level={5} id="project-personal-title">
            Only for you, in this browser
          </Typography.Title>
          <Typography.Paragraph type="secondary">
            This is saved as soon as you change it, not with the button above.
          </Typography.Paragraph>
          <Flex align="center" gap={8} wrap>
            <label htmlFor="personal-landing-tab">Open every project on</label>
            <Select
              id="personal-landing-tab"
              value={personalLanding}
              style={{ minWidth: 220 }}
              options={[
                { value: "default", label: "Whatever the project sets" },
                ...Object.entries(PROJECT_TAB_LABELS).map(([value, label]) => ({ value, label })),
              ]}
              onChange={(value: ProjectTab | "default") => {
                setPersonalLanding(value);
                setLandingTab(value === "default" ? null : value);
                message.success("Saved in this browser");
              }}
            />
          </Flex>
        </section>
      </Spin>

      <ProjectDefaultTags orgid={orgid} projectId={projectId} canManage={canEdit} />

      <section className="project-delete-section" aria-labelledby="project-delete-title">
        <h3 className="project-delete-title" id="project-delete-title">
          Delete this project
        </h3>
        <div className="project-delete-notice">
          <Typography.Text type="secondary">
            Deleting this project permanently removes all of its settings and history from Terrakube.
          </Typography.Text>{" "}
          <Typography.Text type="danger" strong>
            This action cannot be undone.
          </Typography.Text>
        </div>
        <DisabledReason disabled={!manageWorkspace} reason={DELETE_PERMISSION_HINT}>
          <Button
            type="primary"
            danger
            className="project-delete-button"
            disabled={!manageWorkspace}
            onClick={() => setDeleteOpen(true)}
          >
            <Space>
              <DeleteOutlined />
              Delete project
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
      </section>
    </div>
  );
}

export default function ProjectDetailPage({ organizationName, setOrganizationName }: Props) {
  const { orgid, id, section: sectionParam } = useParams();
  const navigate = useNavigate();
  const section = sectionFromParam(sectionParam);
  const [project, setProject] = useState<ProjectModel | null>(null);
  const landedOn = useRef<string | undefined>(undefined);
  const [bannerDismissed, setBannerDismissed] = useState(() => {
    try {
      return sessionStorage.getItem(`${ACCESS_BANNER_DISMISSED_KEY}:${id}`) === "1";
    } catch {
      return false;
    }
  });
  const [summary, setSummary] = useState<ProjectSummaryModel | null>(null);
  const [collectionRevision, setCollectionRevision] = useState(0);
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
    // The page stays mounted when the address moves to another project: what is on screen is the last one's, so it goes
    // before the new one loads, and cannot be saved over the new one.
    setProject(null);
    setSummary(null);
    setSummaryFailed(false);
    try {
      setBannerDismissed(sessionStorage.getItem(`${ACCESS_BANNER_DISMISSED_KEY}:${id}`) === "1");
    } catch {
      setBannerDismissed(false);
    }
    execute();
  }, [id]);

  // Only the newest request may fill the page: a quick switch to another project must not show the last one's counts.
  const summaryRequest = useRef(0);
  const loadSummary = useCallback(() => {
    if (!orgid || !id) return;
    const request = ++summaryRequest.current;
    setSummaryLoading(true);
    projectService
      .getProjectSummary(orgid, id)
      .then((res) => {
        if (request !== summaryRequest.current) return;
        setSummaryFailed(res.isError);
        setSummary(res.isError ? null : (res.data ?? null));
      })
      .finally(() => {
        if (request === summaryRequest.current) setSummaryLoading(false);
      });
  }, [orgid, id]);

  useEffect(loadSummary, [loadSummary]);

  // Counts shown on Overview and in Settings change when something is moved or edited elsewhere.
  useEffect(() => {
    if (section === "overview" || section === "settings") loadSummary();
  }, [section, loadSummary]);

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
            canCreate={permissions.manageWorkspace || projectPermissions.manageWorkspace}
            canRemove={permissions.manageWorkspace}
          />
        );
      case "policies":
        return <ProjectPoliciesTab orgid={orgid!} projectId={id!} />;
      case "teams":
        return <ProjectAccessTab orgid={orgid!} projectId={id!} canManage={canManageProject} />;
      case "variables":
        return (
          <Fragment key={`${orgid}:${id}`}>
            <ProjectVariablesTab
              orgid={orgid!}
              projectId={id!}
              canManage={permissions.manageCollection}
              onCollectionsChanged={() => setCollectionRevision((revision) => revision + 1)}
            />
            <ProjectEffectiveVariables orgid={orgid!} projectId={id!} collectionRevision={collectionRevision} />
          </Fragment>
        );
      case "settings":
        // The form is filled from the project once, when it mounts: it must not mount with the last project's.
        if (project?.id !== id) return null;
        return (
          <ProjectGeneralSettings
            // A new form per project: the values of the last one must not be there to be saved over this one.
            key={`${orgid}:${id}`}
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
            projectId={id}
            summary={summary}
            loading={summaryLoading}
            failed={summaryFailed}
            onRetry={loadSummary}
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
      // Only the first load replaces the page: a refresh after saving must not unmount the form being edited.
      loading={loading && !project}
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
        <Space className="project-page-actions">
          <AccessChip
            scope="project"
            level={projectPermissions.accessLevel}
            teams={projectPermissions.grantedThrough}
            items={projectCapabilities(projectPermissions, permissions.manageWorkspace)}
          />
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
      {level && !canManageProject && !bannerDismissed && SECTIONS_WITH_ACCESS_BANNER.includes(section) && (
        <Alert
          type="info"
          showIcon={false}
          closable
          onClose={() => {
            setBannerDismissed(true);
            try {
              sessionStorage.setItem(`${ACCESS_BANNER_DISMISSED_KEY}:${id}`, "1");
            } catch {
              // It stays closed on this page only.
            }
          }}
          className="project-access-banner"
          title={
            <>
              Your access in this project is <strong>{accessLevelLabel(level)}</strong>
              {through.length > 0 && (
                <>
                  , through {through.length === 1 ? "team" : "teams"} <strong>{through.join(", ")}</strong>
                </>
              )}
              . To edit this project or manage team access, you need the project Admin role or Manage Workspaces in the
              organization. {DELETE_PERMISSION_HINT}
            </>
          }
        />
      )}
      {renderContent()}
    </PageWrapper>
  );
}
