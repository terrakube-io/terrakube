import { apiUrl } from "@/config/apiUrls";
import { DownOutlined, GithubOutlined, GitlabOutlined, LockOutlined } from "@ant-design/icons";
import {
  Alert,
  AutoComplete,
  Button,
  Card,
  Dropdown,
  Flex,
  Form,
  Input,
  List,
  Segmented,
  Select,
  Space,
  Steps,
  Tag,
  message,
  Typography,
} from "antd";
import { useEffect, useRef, useState } from "react";
import { IconContext } from "react-icons";
import { BiBookBookmark, BiTerminal, BiUpload } from "react-icons/bi";
import { SiBitbucket, SiGit } from "react-icons/si";
import { VscAzureDevops } from "react-icons/vsc";
import { Link, useNavigate, useParams, useSearchParams } from "react-router-dom";
import { ORGANIZATION_ARCHIVE, ORGANIZATION_NAME } from "../../config/actionTypes";
import axiosInstance, { getErrorMessage } from "../../config/axiosConfig";
import organizationService from "@/modules/organizations/organizationService";
import {
  Organization,
  ProjectModel,
  SshKey,
  Template,
  TofuRelease,
  VcsConnectionType,
  VcsModel,
  VcsRepositoryGroup,
  VcsRepositoryPage,
  VcsRepositorySummary,
  VcsTypeExtended,
  sparseFields,
} from "../types";
import { compareVersions, gitRepoUrlPattern, validateTerraformVersion } from "./Workspaces";
import projectService from "@/modules/projects/projectService";
import { withBasePath } from "../../config/basePath";
import PageWrapper from "@/components/layout/PageWrapper/PageWrapper";
import { PermissionErrorMessage } from "@/components/feedback/PermissionErrorMessage";
import VcsLogo from "@/components/display/VcsLogo";
import LoadingFallback from "@/components/feedback/LoadingFallback";
import "./CreateImport.css";

const validateMessages = {
  required: "${label} is required!",
  types: {
    url: "${label} is not a valid git url",
  },
};
const { Option } = Select;
const ORGANIZATION_FIELDS = sparseFields<Organization>("organization")("default_project_id");

type IacType = {
  id: string;
  name: string;
  description?: string;
  icon?: string;
};

type CreateWorkspaceForm = {
  source: string;
  folder: string;
  name: string;
  terraformVersion: string;
  branch: string;
  iacType: string;
  defaultTemplate: string;
  sshKey?: string;
  project?: string;
};

export const CreateWorkspace = () => {
  const [organizationName, setOrganizationName] = useState<string | null>();
  const [executionMode, setExecutionMode] = useState<string | null>();
  const [projectDefaultMode, setProjectDefaultMode] = useState<string>();
  const [projectDefaultVersion, setProjectDefaultVersion] = useState<string>();
  const [terraformVersions, setTerraformVersions] = useState<string[]>([]);
  const [vcs, setVCS] = useState<VcsModel[]>([]);
  const [sshKeys, setSSHKeys] = useState<SshKey[]>([]);
  const [orgTemplates, setOrgTemplates] = useState<Template[]>([]);
  const [loading, setLoading] = useState(false);
  const [creating, setCreating] = useState(false);
  const [vcsButtonsVisible, setVCSButtonsVisible] = useState(true);
  const [vcsId, setVcsId] = useState("");
  const [current, setCurrent] = useState(0);
  const [step3Hidden, setStep4Hidden] = useState(true);
  const [step2Hidden, setStep3Hidden] = useState(true);
  const [sshKeysVisible, setSSHKeysVisible] = useState(false);
  const [versionControlFlow, setVersionControlFlow] = useState(true);
  const [requiredVcsPush, setRequiredVcsPush] = useState(true);
  const { orgid } = useParams<{ orgid?: string }>();
  if (orgid) {
    sessionStorage.setItem(ORGANIZATION_ARCHIVE, orgid);
  }
  const organizationId = orgid || sessionStorage.getItem(ORGANIZATION_ARCHIVE);
  const [repoPickerMode, setRepoPickerMode] = useState<"list" | "manual">("list");
  const [discoveryUnsupported, setDiscoveryUnsupported] = useState(false);
  const [vcsGroups, setVcsGroups] = useState<VcsRepositoryGroup[]>([]);
  const [selectedGroup, setSelectedGroup] = useState<string>("");
  const [groupsLoading, setGroupsLoading] = useState(false);
  const [repoResults, setRepoResults] = useState<VcsRepositorySummary[]>([]);
  const [repoSearch, setRepoSearch] = useState("");
  const [repoPage, setRepoPage] = useState(1);
  const [repoHasMore, setRepoHasMore] = useState(false);
  const [repoLoading, setRepoLoading] = useState(false);
  const [selectedRepoUrl, setSelectedRepoUrl] = useState("");
  const [repoError, setRepoError] = useState<string | null>(null);
  const repoSearchDebounce = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const [iacTypes, setIacTypes] = useState<IacType[]>([]);
  const [iacType, setIacType] = useState<IacType>({
    id: "terraform",
    name: "Terraform",
  });
  const [projectList, setProjectList] = useState<ProjectModel[]>([]);
  const [orgDefaultProjectId, setOrgDefaultProjectId] = useState<string>();
  const vcsLink = (vcsType: VcsTypeExtended, connectionType?: VcsConnectionType) =>
    `/organizations/${organizationId}/settings/vcs/new/${vcsType}${connectionType ? `?connectionType=${connectionType}` : ""}`;

  const gitlabItems = [
    {
      label: <Link to={vcsLink(VcsTypeExtended.GITLAB)}>GitLab.com</Link>,
      key: "1",
    },
    {
      label: <Link to={vcsLink(VcsTypeExtended.GITLAB_COMMUNITY)}>GitLab Community Edition</Link>,
      key: "2",
    },
    {
      label: <Link to={vcsLink(VcsTypeExtended.GITLAB_ENTERPRISE)}>GitLab Enterprise Edition</Link>,
      key: "3",
    },
  ];

  const githubItems = [
    {
      label: (
        <Link to={vcsLink(VcsTypeExtended.GITHUB_APP, VcsConnectionType.STANDALONE)}>GitHub.com (GitHub App)</Link>
      ),
      key: "1",
    },
    {
      label: <Link to={vcsLink(VcsTypeExtended.GITHUB)}>GitHub.com (oAuth App)</Link>,
      key: "2",
    },
    {
      label: (
        <Link to={vcsLink(VcsTypeExtended.GITHUB_ENTERPRISE, VcsConnectionType.STANDALONE)}>
          GitHub Enterprise (GitHub App)
        </Link>
      ),
      key: "3",
    },
    {
      label: <Link to={vcsLink(VcsTypeExtended.GITHUB_ENTERPRISE)}>GitHub Enterprise (oAuth App)</Link>,
      key: "4",
    },
  ];

  const bitBucketItems = [
    {
      label: <Link to={vcsLink(VcsTypeExtended.BITBUCKET)}>Bitbucket Cloud</Link>,
      key: "1",
    },
  ];

  const azDevOpsItems = [
    {
      label: <Link to={vcsLink(VcsTypeExtended.AZURE_DEVOPS)}>Azure DevOps Services</Link>,
      key: "1",
    },
  ];
  const navigate = useNavigate();
  const [searchParams] = useSearchParams();
  const preselectedProjectId = searchParams.get("projectId");

  useEffect(() => {
    if (!organizationId) {
      setLoading(false);
      return;
    }
    sessionStorage.setItem(ORGANIZATION_ARCHIVE, organizationId);
    const storedOrgName = sessionStorage.getItem(ORGANIZATION_NAME);
    if (storedOrgName) {
      setOrganizationName(storedOrgName);
    }
    if (orgid) {
      organizationService.getOrganizationNameGraphQL(orgid).then((name) => {
        if (name) {
          sessionStorage.setItem(ORGANIZATION_NAME, name);
          setOrganizationName(name);
        }
      });
    }

    setLoading(true);
    getIacTypes();

    const versionsApi = `${apiUrl("")}/${iacType.id}/index.json`;

    // Parallel load: versions, SSH keys, templates, VCS, projects, and organization default project
    Promise.all([
      axiosInstance.get(versionsApi),
      axiosInstance.get(`organization/${organizationId}/ssh`),
      axiosInstance.get(`organization/${organizationId}/template`),
      axiosInstance.get(`organization/${organizationId}/vcs`),
      projectService.listProjects(organizationId),
      axiosInstance.get(`organization/${organizationId}?${ORGANIZATION_FIELDS}`).catch(() => null),
    ])
      .then(([versionsRes, sshRes, templatesRes, vcsRes, projectsRes, orgRes]) => {
        // Process versions
        const tfVersions: string[] = [];
        if (iacType.id === "tofu") {
          (versionsRes.data as TofuRelease[]).forEach((release) => {
            if (!release.tag_name.includes("-")) tfVersions.push(release.tag_name.replace("v", ""));
          });
        } else {
          for (const version in versionsRes.data.versions) {
            if (!version.includes("-")) tfVersions.push(version);
          }
        }
        tfVersions.sort(compareVersions).reverse();
        setTerraformVersions(tfVersions);
        if (tfVersions.length > 0) {
          form.setFieldsValue({ terraformVersion: tfVersions[0] });
        }

        // Set SSH keys
        setSSHKeys(sshRes.data.data);

        // Set templates
        setOrgTemplates(templatesRes.data.data);
        if (templatesRes.data.data.length > 0) {
          form.setFieldsValue({ defaultTemplate: templatesRes.data.data[0].id });
        }

        // Set VCS
        setVCS(vcsRes.data.data);

        const defaultProjectId: string | undefined = orgRes?.data?.data?.attributes?.default_project_id || undefined;
        setOrgDefaultProjectId(defaultProjectId);

        // Set projects
        if (!projectsRes.isError) {
          const loadedProjects = projectsRes.data ?? [];
          setProjectList(loadedProjects);
          if (preselectedProjectId) {
            form.setFieldsValue({ project: preselectedProjectId });
          } else if (defaultProjectId && loadedProjects.some((p) => p.id === defaultProjectId)) {
            form.setFieldsValue({ project: defaultProjectId });
          }
        }

        setLoading(false);
      })
      .catch((error) => {
        console.error("Failed to load workspace creation data:", error);
        message.error(getErrorMessage(error));
        setLoading(false);
      });
  }, [organizationId, orgid]);

  const handleClick = () => {
    setCurrent(2);
    setVersionControlFlow(true);
    form.setFieldsValue({ source: "", branch: "" });
  };

  const handleIacTypeClick = (iacType: IacType) => {
    setCurrent(1);
    setIacType(iacType);
    loadVersions(iacType);
  };

  const handleGitClick = (id: string) => {
    if (id === "git") {
      setSSHKeysVisible(true);
      setRepoPickerMode("manual");
    } else {
      setSSHKeysVisible(false);
      setVcsId(id);
      setRepoPickerMode("list");
      setDiscoveryUnsupported(false);
      setVcsGroups([]);
      setRepoResults([]);
      setRepoSearch("");
      setSelectedRepoUrl("");
      fetchVcsGroups(id);
    }
    setCurrent(3);
    setRequiredVcsPush(true);
    setStep3Hidden(false);
  };

  const vcsApiUrl = (path: string) => `${apiUrl("")}${path}`;

  const fetchVcsGroups = (id: string) => {
    setGroupsLoading(true);
    setRepoError(null);
    axiosInstance
      .get(vcsApiUrl(`/vcs/v1/${id}/groups`))
      .then((response) => {
        const groups: VcsRepositoryGroup[] = response.data || [];
        setVcsGroups(groups);
        setGroupsLoading(false);
        if (groups.length > 0) {
          setSelectedGroup(groups[0].id);
          fetchRepositories(id, groups[0].id, "", 1, false);
        } else {
          message.warning(
            "No organizations were found for this VCS connection. Enter the repository URL manually instead."
          );
          setRepoPickerMode("manual");
        }
      })
      .catch(() => {
        setGroupsLoading(false);
        setDiscoveryUnsupported(true);
        setRepoPickerMode("manual");
        message.warning(
          "We couldn't automatically list repositories for this connection. Enter the repository URL manually instead."
        );
      });
  };

  const fetchRepositories = (id: string, group: string, search: string, page: number, append: boolean) => {
    setRepoLoading(true);
    if (!append) {
      setRepoError(null);
    }
    axiosInstance
      .get(vcsApiUrl(`/vcs/v1/${id}/repositories`), { params: { group, search, page } })
      .then((response) => {
        const data: VcsRepositoryPage = response.data;
        setRepoResults((prev) => (append ? [...prev, ...data.items] : data.items));
        setRepoHasMore(data.hasMore);
        setRepoPage(data.page);
        setRepoLoading(false);
        setRepoError(null);
      })
      .catch(() => {
        setRepoLoading(false);
        setRepoError("Something went wrong while loading repositories from the VCS provider.");
      });
  };

  const handleGroupChange = (group: string) => {
    setSelectedGroup(group);
    fetchRepositories(vcsId, group, repoSearch, 1, false);
  };

  const handleRepoSearchChange = (value: string) => {
    setRepoSearch(value);
    if (repoSearchDebounce.current) {
      clearTimeout(repoSearchDebounce.current);
    }
    repoSearchDebounce.current = setTimeout(() => {
      fetchRepositories(vcsId, selectedGroup, value, 1, false);
    }, 400);
  };

  const handleLoadMoreRepos = () => {
    fetchRepositories(vcsId, selectedGroup, repoSearch, repoPage + 1, true);
  };

  const handleRepoSelect = (repo: VcsRepositorySummary) => {
    setSelectedRepoUrl(repo.url);
    form.setFieldsValue({ source: repo.url });
  };

  const handleConnectDifferent = () => {
    setVCSButtonsVisible(false);
  };

  const handleConnectExisting = () => {
    setVCSButtonsVisible(true);
  };

  const [form] = Form.useForm();

  // A project can set the Terraform version and execution mode its workspaces start with. The API applies the mode
  // when none is sent, but the CLI driven flow always sends one, so the project's own default is used instead of
  // that fixed value when the project has one. The version is always sent, so it is prefilled.
  const selectedProject = Form.useWatch("project", form);
  useEffect(() => {
    setProjectDefaultVersion(undefined);
    setProjectDefaultMode(undefined);
    if (!organizationId || !selectedProject || selectedProject === "none") return;
    let cancelled = false;
    projectService.getProject(organizationId, selectedProject).then((response) => {
      if (cancelled || response.isError) return;
      setProjectDefaultMode(response.data?.defaultExecutionMode ?? undefined);
      const version = response.data?.defaultTerraformVersion;
      if (version && terraformVersions.includes(version)) {
        form.setFieldsValue({ terraformVersion: version });
        setProjectDefaultVersion(version);
      }
      const template = response.data?.defaultTemplate;
      if (template && orgTemplates.some((item) => item.id === template)) {
        form.setFieldsValue({ defaultTemplate: template });
      }
    });
    return () => {
      cancelled = true;
    };
  }, [selectedProject, organizationId, terraformVersions, orgTemplates]);
  const handleGitContinueClick = () => {
    setCurrent(4);
    setStep4Hidden(false);
    setStep3Hidden(true);
    const source = form.getFieldValue("source");

    if (source != null) {
      const nameValue = source.match("/([^/]+)/?$");
      if (nameValue != null && nameValue.length > 0) {
        form.setFieldsValue({ name: nameValue[1].replace(".git", "") });
      }
    }
  };

  const handleCliDriven = () => {
    setVersionControlFlow(false);
    setCurrent(2);
    setStep4Hidden(false);
    setSSHKeysVisible(false);
    setRequiredVcsPush(false);
    setExecutionMode("local");
    form.setFieldsValue({ source: "empty", branch: "remote-content" });
  };

  const loadVersions = (iacType: IacType) => {
    const versionsApi = `${apiUrl("")}/${iacType.id}/index.json`;
    axiosInstance.get(versionsApi).then((resp) => {
      const tfVersions = [];
      if (iacType.id === "tofu") {
        (resp.data as TofuRelease[]).forEach((release) => {
          if (!release.tag_name.includes("-")) tfVersions.push(release.tag_name.replace("v", ""));
        });
      } else {
        for (const version in resp.data.versions) {
          if (!version.includes("-")) tfVersions.push(version);
        }
      }
      tfVersions.sort(compareVersions).reverse();
      setTerraformVersions(tfVersions);
      if (tfVersions.length > 0) {
        form.setFieldsValue({ terraformVersion: tfVersions[0] });
      }
    });
  };

  const onFinish = async (values: CreateWorkspaceForm) => {
    // Guard against double-submits (e.g. an impatient second click before the
    // first request resolves).
    if (creating) return;
    setCreating(true);

    const workspace_lid = crypto.randomUUID();
    const body = {
      "atomic:operations": [
        {
          op: "add",
          href: `/organization/${organizationId}/workspace`,
          data: {
            type: "workspace",
            lid: workspace_lid,
            attributes: {
              source: values.source,
              folder: values.folder,
              name: values.name,
              terraformVersion: values.terraformVersion,
              branch: values.branch,
              iacType: iacType.id,
              defaultTemplate: values.defaultTemplate,
              executionMode: executionMode ? (projectDefaultMode ?? executionMode) : executionMode,
              inheritExecutionMode: !executionMode || Boolean(projectDefaultMode),
              inheritAgent: true,
            },
            relationships: {},
          },
        },
      ],
    };

    if (vcsId !== "") {
      (body["atomic:operations"][0].data.relationships as any)["vcs"] = {
        data: {
          type: "vcs",
          id: vcsId,
        },
      };
    }

    if (values.sshKey) {
      (body["atomic:operations"][0].data.relationships as any)["ssh"] = {
        data: {
          type: "ssh",
          id: values.sshKey,
        },
      };
    }

    if (values.project && values.project !== "none") {
      (body["atomic:operations"][0].data.relationships as any)["project"] = {
        data: {
          type: "project",
          id: values.project,
        },
      };
    }

    try {
      // axios only resolves for 2xx responses, so getting here always means success —
      // checking for one specific status code risks silently doing nothing if the API
      // ever returns a different 2xx.
      const response = await axiosInstance.post(`/operations`, body, {
        headers: {
          "Content-Type": 'application/vnd.api+json;ext="https://jsonapi.org/ext/atomic"',
          Accept: 'application/vnd.api+json;ext="https://jsonapi.org/ext/atomic"',
        },
      });
      const workspaceId = response.data["atomic:results"][0].data.id;
      message.success("Workspace created successfully");
      navigate(`/organizations/${organizationId}/workspaces/${workspaceId}`);
    } catch (error: any) {
      if (error.response?.status === 403) {
        message.error(<PermissionErrorMessage action="create workspaces" permission="Manage Workspaces" />);
      } else {
        console.error("Failed to create workspace:", error.response?.status, error.response?.data, error);
        message.error(
          error.response?.data?.errors?.[0]?.detail ||
            "An error occurred while submitting the workspace. Please contact your system administrator."
        );
      }
    } finally {
      setCreating(false);
    }
  };

  const handleChange = (currentVal: number) => {
    // The breadcrumb can only step backward. Going forward again always requires redoing the
    // actual step action (a card click / Continue button), never a direct jump, so stale
    // choices from a step you've backed out of can't be skipped past silently.
    if (currentVal >= current) {
      return;
    }
    setCurrent(currentVal);
    if (currentVal === 3) {
      setStep3Hidden(false);
      setStep4Hidden(true);
    }

    if (currentVal === 4) {
      setStep4Hidden(false);
      setStep3Hidden(true);
    }

    if (currentVal === 2 || currentVal === 1 || currentVal === 0) {
      setStep4Hidden(true);
      setStep3Hidden(true);
      setVersionControlFlow(true);
    }
  };

  const getIacTypes = () => {
    const iacTypes = [
      {
        id: "terraform",
        name: "Terraform",
        description: "Create an empty template. So you can define your template from scratch.",
        icon: withBasePath("/providers/terraform.svg"),
      },
      { id: "tofu", name: "OpenTofu", icon: withBasePath("/providers/opentofu.png") },
    ];

    setIacTypes(iacTypes);
  };

  return (
    <PageWrapper
      title="New Workspace"
      subTitle="Workspaces determine how Terrakube organizes infrastructure. A workspace contains your configuration (infrastructure as code), shared variable values, your current and historical state, and run logs."
      breadcrumbs={[
        { label: organizationName ?? "", path: `/organizations/${organizationId}/workspaces` },
        { label: "Workspaces", path: `/organizations/${organizationId}/workspaces` },
        { label: "New Workspace" },
      ]}
      width="reading"
    >
      <div className="ws-create-steps">
        <Steps
          current={current}
          onChange={handleChange}
          responsive
          items={(versionControlFlow
            ? [
                { title: "Choose engine", description: "Terraform or OpenTofu" },
                { title: "Choose workflow", description: "How runs are triggered" },
                { title: "Connect to VCS", description: "Pick a git provider" },
                { title: "Choose a repository", description: "Select your source code" },
                { title: "Configure settings", description: "Name, branch & defaults" },
              ]
            : [
                { title: "Choose engine", description: "Terraform or OpenTofu" },
                { title: "Choose workflow", description: "How runs are triggered" },
                { title: "Configure settings", description: "Name & defaults" },
              ]
          ).map((step, index) => ({ ...step, disabled: index >= current }))}
        />
      </div>
      {current == 0 && (
        <Space className="chooseType" orientation="vertical">
          <Typography.Title level={3} className="ws-create-title">
            Choose your IaC type{" "}
          </Typography.Title>
          <List
            grid={{
              gutter: 24,
              xs: 1,
              sm: Math.min(iacTypes.length || 1, 2),
              md: Math.min(iacTypes.length || 1, 3),
              lg: Math.min(iacTypes.length || 1, 3),
              xl: Math.min(iacTypes.length || 1, 3),
            }}
            dataSource={iacTypes}
            renderItem={(item) => (
              <List.Item>
                <Card className="ws-create-iac-card" hoverable onClick={() => handleIacTypeClick(item)}>
                  <Flex vertical align="center" gap="middle">
                    <img className="ws-create-iac-logo" alt={item.name} src={item.icon} />
                    <span className="ws-create-iac-name">{item.name}</span>
                  </Flex>
                </Card>
              </List.Item>
            )}
          />
        </Space>
      )}

      {current === 1 && (
        <Space className="chooseType" orientation="vertical">
          <Typography.Title level={3} className="ws-create-title">
            Choose your workflow{" "}
          </Typography.Title>
          <Card hoverable onClick={handleClick}>
            <IconContext.Provider value={{ size: "1.3em" }}>
              <BiBookBookmark />
            </IconContext.Provider>
            <span className="workflowType">Version control workflow</span>
            <div className="workflowDescription App-text">
              Store your {iacType?.name} configuration in a git repository, and trigger runs based on pull requests and
              merges.
            </div>
          </Card>
          <Card hoverable onClick={handleCliDriven}>
            <IconContext.Provider value={{ size: "1.3em" }}>
              <BiTerminal />
            </IconContext.Provider>
            <span className="workflowType">CLI-driven workflow</span>
            <div className="workflowDescription App-text">
              Trigger remote {iacType?.name} runs from your local command line.
            </div>
          </Card>
          <Card hoverable onClick={handleCliDriven}>
            <IconContext.Provider value={{ size: "1.3em" }}>
              <BiUpload />
            </IconContext.Provider>
            <span className="workflowType">API-driven workflow</span>
            <div className="workflowDescription App-text">
              A more advanced option. Integrate {iacType?.name} into a larger pipeline using the {iacType?.name} API.
            </div>
          </Card>
        </Space>
      )}

      {current === 2 && versionControlFlow && (
        <Space className="chooseType" orientation="vertical">
          <Typography.Title level={3} className="ws-create-title">
            Connect to a version control provider
          </Typography.Title>
          <div className="workflowDescription2 App-text">
            Choose the version control provider that hosts the {iacType?.name}&nbsp; configuration for this workspace.
          </div>

          {vcsButtonsVisible ? (
            <div>
              <Space orientation="horizontal">
                <Button
                  icon={<SiGit />}
                  onClick={() => {
                    handleGitClick("git");
                  }}
                  size="large"
                >
                  &nbsp;Git
                </Button>
                {loading ? (
                  <LoadingFallback />
                ) : (
                  vcs.map(function (item) {
                    return (
                      <Button
                        key={item.id}
                        icon={<VcsLogo type={item.attributes.vcsType} size={20} />}
                        onClick={() => {
                          handleGitClick(item.id);
                        }}
                        size="large"
                      >
                        &nbsp;{item.attributes.name}
                      </Button>
                    );
                  })
                )}
              </Space>{" "}
              <br />
              <Button onClick={handleConnectDifferent} className="link" type="link">
                Connect to a different VCS
              </Button>
            </div>
          ) : (
            <div>
              <Space orientation="horizontal">
                <Dropdown menu={{ items: githubItems }}>
                  <Button size="large">
                    <Space>
                      <GithubOutlined /> GitHub <DownOutlined />
                    </Space>
                  </Button>
                </Dropdown>
                <Dropdown menu={{ items: gitlabItems }}>
                  <Button size="large">
                    <Space>
                      <GitlabOutlined />
                      GitLab <DownOutlined />
                    </Space>
                  </Button>
                </Dropdown>
                <Dropdown menu={{ items: bitBucketItems }}>
                  <Button size="large">
                    <SiBitbucket /> &nbsp; Bitbucket <DownOutlined />
                  </Button>
                </Dropdown>
                <Dropdown menu={{ items: azDevOpsItems }}>
                  <Button size="large">
                    <Space>
                      <VscAzureDevops /> Azure Devops <DownOutlined />
                    </Space>
                  </Button>
                </Dropdown>
              </Space>
              <br />
              <Button onClick={handleConnectExisting} className="link" type="link">
                Use an existing VCS connection
              </Button>
            </div>
          )}
        </Space>
      )}

      <Form
        form={form}
        name="create-workspace"
        layout="vertical"
        onFinish={onFinish}
        validateMessages={validateMessages}
        initialValues={{ folder: "/" }}
      >
        <Space hidden={step2Hidden} className="chooseType" orientation="vertical">
          <Typography.Title level={3} className="ws-create-title">
            Choose a repository
          </Typography.Title>
          <div className="workflowDescription2 App-text">
            Choose the repository that hosts your {iacType?.name} source code.
          </div>

          {!discoveryUnsupported && vcsId !== "" && (
            <Segmented
              value={repoPickerMode}
              onChange={(value) => setRepoPickerMode(value as "list" | "manual")}
              options={[
                { label: "Browse repositories", value: "list" },
                { label: "Enter URL manually", value: "manual" },
              ]}
              className="ws-create-repo-mode"
            />
          )}

          {repoPickerMode === "list" && (
            <div className="ws-create-repo-picker">
              <Card size="small" className="ws-create-repo-card">
                <Flex wrap="wrap" gap="small" justify="space-between" align="center" className="ws-create-repo-toolbar">
                  <Select
                    className="ws-create-repo-group"
                    loading={groupsLoading}
                    value={selectedGroup || undefined}
                    placeholder="Select organization"
                    onChange={handleGroupChange}
                    options={vcsGroups.map((group) => ({ label: group.name, value: group.id }))}
                  />
                  <Input.Search
                    placeholder="Filter repositories by name"
                    allowClear
                    className="ws-create-repo-search"
                    value={repoSearch}
                    onChange={(e) => handleRepoSearchChange(e.target.value)}
                  />
                </Flex>

                {repoError && <Alert type="error" showIcon banner title={repoError} className="ws-create-repo-error" />}

                <List
                  loading={repoLoading && repoResults.length === 0}
                  className="ws-create-repo-list"
                  dataSource={repoResults}
                  locale={{
                    emptyText: repoSearch ? `No repositories match "${repoSearch}"` : "No repositories found",
                  }}
                  renderItem={(repo: VcsRepositorySummary) => (
                    <List.Item
                      onClick={() => handleRepoSelect(repo)}
                      className={
                        selectedRepoUrl === repo.url ? "ws-create-repo ws-create-repo--selected" : "ws-create-repo"
                      }
                    >
                      <Flex justify="space-between" align="center" className="ws-create-repo-row">
                        <Space orientation="vertical" size={0}>
                          <span className="ws-create-repo-name">{repo.name}</span>
                          <Typography.Text type="secondary" className="ws-create-repo-full-name">
                            {repo.fullName}
                          </Typography.Text>
                        </Space>
                        {repo.privateRepo && (
                          <Tag icon={<LockOutlined />} className="ws-create-repo-private">
                            Private
                          </Tag>
                        )}
                      </Flex>
                    </List.Item>
                  )}
                />

                {repoHasMore && (
                  <div className="ws-create-repo-more">
                    <Button onClick={handleLoadMoreRepos} loading={repoLoading} type="link" size="small">
                      Load more repositories
                    </Button>
                  </div>
                )}
              </Card>
            </div>
          )}

          <Form.Item
            name="source"
            label="Git repo"
            tooltip="e.g. https://github.com/Terrakube/terraform-sample-repository.git or git@github.com:AzBuilder/terraform-azurerm-webapp-sample.git"
            extra="The Git repo must be a valid git URL, using either the https or the ssh protocol."
            hidden={repoPickerMode === "list"}
            rules={[
              {
                required: true,
                pattern: gitRepoUrlPattern,
                message: "Enter a valid git URL that starts with https://, ssh:// or git@.",
              },
            ]}
          >
            <Input />
          </Form.Item>

          <Form.Item>
            <Flex justify="flex-end">
              <Button onClick={handleGitContinueClick} type="primary">
                Continue
              </Button>
            </Flex>
          </Form.Item>
        </Space>

        <Space hidden={step3Hidden} className="chooseType" orientation="vertical">
          <Typography.Title level={3} className="ws-create-title">
            Configure settings
          </Typography.Title>
          <Form.Item
            name="name"
            label="Workspace Name"
            rules={[
              { required: true },
              { max: 128 },
              {
                pattern: /^[A-Za-z0-9_-]+$/,
                message: "Only dashes, underscores, and alphanumeric characters are permitted.",
              },
            ]}
            extra="The name of your workspace is unique and used in tools, routing and addresses, so it has no spaces. Dashes, underscores and alphanumeric characters are permitted. Up to 128 characters."
          >
            <Input maxLength={128} />
          </Form.Item>

          <Form.Item
            name="branch"
            label="VCS branch"
            extra="The branch from which the runs are kicked off, this is used for runs issued from the UI."
            rules={[{ required: true, message: "Enter the branch the runs start from." }]}
            hidden={!versionControlFlow}
          >
            <Input placeholder="Branch name" />
          </Form.Item>
          <Form.Item
            name="folder"
            label={iacType?.name + " Working Directory"}
            extra="The default workspace directory. Use / for the root folder."
            rules={[{ required: true, message: "Enter the working directory. Use / for the root folder." }]}
            hidden={!versionControlFlow}
          >
            <Input placeholder="/" />
          </Form.Item>
          <Form.Item
            name="defaultTemplate"
            label="Default Template"
            tooltip="Template used for the terrakube apply PR comment command, and to pre-fill the template when manually creating a run."
            rules={[{ required: requiredVcsPush, message: "Choose the default template." }]}
            hidden={!versionControlFlow}
          >
            <Select placeholder="Select Template" className="ws-create-field">
              {orgTemplates.map(function (template) {
                return (
                  <Option key={template?.id} value={template?.id}>
                    {template?.attributes?.name}
                  </Option>
                );
              })}
            </Select>
          </Form.Item>
          <Form.Item
            name="terraformVersion"
            label={iacType?.name + " Version"}
            rules={[{ required: true }, { validator: validateTerraformVersion(terraformVersions) }]}
            extra={
              "The version of " +
              iacType?.name +
              " to use for this workspace. It will not upgrade automatically. Version constraints are also supported (e.g. ~>1.11.0, >=1.5.7 <1.9.0)."
            }
          >
            <AutoComplete
              placeholder="e.g. 1.11.0 or ~>1.11.0"
              options={terraformVersions.map((v) => ({ value: v }))}
              filterOption={(input, option) => (option?.value ?? "").includes(input)}
              className="ws-create-field"
            />
          </Form.Item>
          <Form.Item
            hidden={!sshKeysVisible}
            name="sshKey"
            label="SSH Key"
            tooltip="Select an SSH Key that will be used to clone this repo."
            extra="To use the SSH support in modules the source should be used like git@github.com:AzBuilder/terrakube-docker-compose.git"
            rules={[{ required: false }]}
          >
            <Select placeholder="select SSH Key" className="ws-create-field">
              {sshKeys.map(function (sshKey) {
                return (
                  <Option key={sshKey?.id} value={sshKey?.id}>
                    {sshKey?.attributes?.name}
                  </Option>
                );
              })}
            </Select>
          </Form.Item>
          <Form.Item
            name="project"
            label="Project"
            extra={
              projectDefaultVersion
                ? `Terraform version ${projectDefaultVersion} was defaulted from this project.`
                : !preselectedProjectId && orgDefaultProjectId && selectedProject === orgDefaultProjectId
                  ? "Pre-selected from the organization's default project. You can change it or choose (No project)."
                  : "Optional. Assigning a project lets you group and filter workspaces."
            }
          >
            <Select placeholder="(No project)" className="ws-create-field">
              {!preselectedProjectId && (
                <Option key="none" value="none">
                  (No project)
                </Option>
              )}
              {projectList.map((p) => (
                <Option key={p.id} value={p.id}>
                  {p.name}
                </Option>
              ))}
            </Select>
          </Form.Item>
          <Form.Item>
            <Flex justify="flex-end">
              <Button type="primary" htmlType="submit" loading={creating} disabled={creating}>
                Create Workspace
              </Button>
            </Flex>
          </Form.Item>
        </Space>
      </Form>
    </PageWrapper>
  );
};
