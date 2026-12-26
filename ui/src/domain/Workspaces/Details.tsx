import { apiUrl } from "@/config/apiUrls";
import { ApprovalAttribution } from "@/components/display/ApprovalAttribution";
import {
  projectOrigin,
  rememberWorkspaceOrigin,
  useWorkspaceOrigin,
  workspaceOriginOf,
} from "@/modules/workspaces/workspaceOrigin";
import {
  ArrowRightOutlined,
  BranchesOutlined,
  ClockCircleOutlined,
  DollarOutlined,
  FolderOutlined,
  InfoCircleOutlined,
  LockOutlined,
  ProfileOutlined,
  ProjectOutlined,
  ThunderboltOutlined,
  UnlockOutlined,
  UserOutlined,
} from "@ant-design/icons";
import {
  Alert,
  Avatar,
  Button,
  Col,
  Empty,
  message,
  Row,
  Space,
  Table,
  Tabs,
  Tag,
  Tooltip,
  Typography,
  Modal,
} from "antd";

import { lazy, Suspense, useEffect, useRef, useState } from "react";
import { useJobStatusSubscription, usePolling } from "../../hooks";
import { BiTerminal } from "react-icons/bi";
import { FiGitCommit } from "react-icons/fi";
import { HiOutlineExternalLink } from "react-icons/hi";
import { Link, useParams } from "react-router-dom";
import DisabledReason from "@/modules/projects/DisabledReason";
const ActionLoader = lazy(() => import("../../ActionLoader"));
import { ORGANIZATION_ARCHIVE, ORGANIZATION_NAME } from "../../config/actionTypes";
import axiosInstance, { getErrorMessage } from "../../config/axiosConfig";
import { CreateJob } from "../Jobs/Create";
import AccessChip from "@/components/display/AccessChip/AccessChip";
import { WorkspacePermissionSet, workspaceCapabilities } from "@/modules/permissions/accessModel";
import PolicyStatusTag from "@/components/display/PolicyStatusTag";
import {
  Action,
  ActionWithSettings,
  FlatJob,
  FlatJobHistory,
  FlatSchedule,
  FlatVariable,
  IncludedItem,
  Organization,
  Resource,
  Template,
  VcsType,
  Workspace,
} from "../types.js";
import { CLIDriven } from "../Workspaces/CLIDriven";
import { ResourceDrawer } from "../Workspaces/ResourceDrawer";
import { RunTriggers } from "../Workspaces/RunTriggers";
import { Schedules } from "../Workspaces/Schedules";
import { Tags } from "../Workspaces/Tags";
import { Variables } from "../Workspaces/Variables";
import { getServiceIcon } from "./Icons.jsx";
import { getIaCIconById, getIaCNameById } from "./Workspaces";
import "./Workspaces.css";
import { UNLOCK_CONFIRM_TEXT } from "./Settings/lockingCopy";
import LoadingFallback from "@/components/feedback/LoadingFallback";
import PageWrapper from "@/components/layout/PageWrapper/PageWrapper";
import { LinkButton } from "@/components/navigation/LinkButton";
import RunList, { PolicyReadState } from "@/modules/workspaces/components/RunList";
import WorkspaceStates from "@/modules/workspaces/components/WorkspaceStates";
import { PolicyResult, listRunPolicyResults } from "@/modules/workspaces/runPolicyService";
import PlanSummaryText from "@/modules/workspaces/components/PlanSummaryText";
import VcsRunRef, { JobViaRef } from "@/modules/workspaces/components/VcsRunRef";
import runVcsLinks from "@/modules/workspaces/utils/runVcsLinks";
import { shortAgo } from "@/modules/projects/projectHealth";
import WorkspaceStatusTag from "@/components/display/WorkspaceStatusTag";

import {
  setupWorkspaceIncludes,
  getResourceAddress,
  isValidUrl,
  fixSshURL,
  StateOutputVariableWithName,
  workspacePageRequest,
  addsCollection,
} from "./workspaceDataUtils";
import VcsLogo from "@/components/display/VcsLogo";
import { formatDateTime, formatDuration, relativeTime, NEVER_RUN_LABEL } from "@/modules/utils/dates";
import { COST_ESTIMATION_DISCLAIMER, formatMonthlyCost } from "@/modules/workspaces/utils/costFormat";
import { computeWorkspaceMetrics, FINISHED_JOB_STATUSES } from "./workspaceMetrics";
import { selectCurrentRun } from "./currentRun";
import { CurrentRunApproval } from "./components/CurrentRunApproval";
const DetailsJob = lazy(() => import("../Jobs/Details").then((m) => ({ default: m.DetailsJob })));
const States = lazy(() => import("../Workspaces/States").then((m) => ({ default: m.States })));
const WorkspaceSettings = lazy(() =>
  import("./Settings/WorkspaceSettings").then((m) => ({ default: m.WorkspaceSettings }))
);

const { Paragraph } = Typography;

// The tabs of the workspace page, by the key the address and the tab bar use.
const TAB_OVERVIEW = "1";
/** The heading of a failed load follows the HTTP status, not the wording of the server's message. */
const loadErrorTitle = (status?: number) =>
  status === 401 || status === 403 ? "Access Denied" : status === 404 ? "Workspace not found" : "Error";

const TAB_RUNS = "2";
const TAB_SETTINGS = "6";
const TAB_STATES = "3";
const TAB_VARIABLES = "4";
const TAB_SCHEDULES = "5";
const TAB_TRIGGERS = "7";

const WORKSPACE_SECTION_LABELS: Record<string, string> = {
  [TAB_OVERVIEW]: "Overview",
  [TAB_RUNS]: "Runs",
  [TAB_STATES]: "States",
  [TAB_VARIABLES]: "Variables",
  [TAB_SCHEDULES]: "Schedules",
  [TAB_SETTINGS]: "Settings",
  [TAB_TRIGGERS]: "Run triggers",
};

const WORKSPACE_SETTINGS_SECTION_LABELS: Record<string, string> = {
  general: "General",
  policies: "Policies",
  locking: "Locking",
  sshkey: "SSH key",
  webhook: "Webhook",
  notifications: "Notifications",
  drift: "Drift detection",
  "state-shared": "State shared",
  "team-access": "Team access",
  advanced: "Destruction and deletion",
};

type Props = {
  setOrganizationName: React.Dispatch<React.SetStateAction<string>>;
  setWorkspaceManageState: React.Dispatch<React.SetStateAction<boolean>>;
  selectedTab?: string;
  settingsSection?: string;
};

type Params = {
  id: string;
  runid: string;
  orgid: string;
};

export const WorkspaceDetails = ({
  setOrganizationName,
  setWorkspaceManageState,
  selectedTab,
  settingsSection,
}: Props) => {
  const { id, runid, orgid } = useParams<Params>();
  if (orgid !== null && orgid !== undefined && orgid !== "") {
    sessionStorage.setItem(ORGANIZATION_ARCHIVE, orgid);
  }
  const organizationId = sessionStorage.getItem(ORGANIZATION_ARCHIVE)!;
  const [workspace, setWorkspace] = useState<Workspace>();
  const [manageWorkspace, setManageWorkspace] = useState(false);
  // A second click while the first is still on its way would send the same change twice.
  const [lockPending, setLockPending] = useState(false);
  const [manageState, setManageState] = useState(false);
  const [planJob, setPlanJob] = useState(false);
  const [approveJob, setApproveJob] = useState(false);
  // The same answer as the four flags above, with the role and the teams it comes through, for the access chip.
  const [workspaceAccess, setWorkspaceAccess] = useState<{
    permissions: WorkspacePermissionSet;
    level?: string;
    teams: string[];
  }>();
  const [permissionsLoaded, setPermissionsLoaded] = useState(false);
  // Tab collections stay null until a load that carries them lands.
  const [variables, setVariables] = useState<FlatVariable[] | null>(null);
  const [collectionVariables, setCollectionVariables] = useState<any[]>([]);
  const [collectionEnvVariables, setCollectionEnvVariables] = useState<any[]>([]);
  const [globalVariables, setGlobalVariables] = useState<FlatVariable[]>([]);
  const [globalEnvVariables, setGlobalEnvVariables] = useState<FlatVariable[]>([]);
  const [history, setHistory] = useState<FlatJobHistory[]>([]);
  const [schedule, setSchedule] = useState<FlatSchedule[] | null>(null);
  const [open, setOpen] = useState(false);
  const [resource, setResource] = useState<Resource>();
  const [envVariables, setEnvVariables] = useState<FlatVariable[] | null>(null);
  const [jobs, setJobs] = useState<FlatJob[] | null>(null);
  const [stateDetailsVisible, setStateDetailsVisible] = useState(false);
  const [jobId, setJobId] = useState<string>();
  const [loading, setLoading] = useState(false);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [loadErrorStatus, setLoadErrorStatus] = useState<number | undefined>();
  const [jobVisible, setJobVisible] = useState(false);
  const [organizationNameLocal, setOrganizationNameLocal] = useState<string>();
  const [workspaceName, setWorkspaceName] = useState("...");
  const [activeKey, setActiveKey] = useState(selectedTab ?? TAB_OVERVIEW);
  const [templates, setTemplates] = useState([]);
  const [executionMode, setExecutionMode] = useState("...");
  const [orgTemplates, setOrgTemplates] = useState([]);
  const [vcsProvider, setVCSProvider] = useState<VcsType>(VcsType.UNKNOWN);
  const [resources, setResources] = useState<Resource[]>([]);
  const [outputs, setOutputs] = useState<StateOutputVariableWithName[]>([]);
  const [currentStateId, setCurrentStateId] = useState("");
  const [actions, setActions] = useState<Action[]>([]);
  const [contextState, setContextState] = useState({});
  const [projectName, setProjectName] = useState<string | null>(null);
  const [projectId, setProjectId] = useState<string | null>(null);

  const runLink = (jobid: string) => `/organizations/${organizationId}/workspaces/${id}/runs/${jobid}`;

  const getOutputValueFromState = (outputName: string): string => {
    const outputValue = (contextState as any)?.values?.outputs?.[outputName];
    if (outputValue) {
      if (typeof outputValue.type === "string") {
        return outputValue.value;
      } else {
        return JSON.stringify(outputValue.value);
      }
    }
    return "";
  };

  const outputColumns = [
    {
      title: "Name",
      dataIndex: "name",
      key: "name",
      sorter: (a: StateOutputVariableWithName, b: StateOutputVariableWithName) => a.name.localeCompare(b.name),
    },
    {
      title: "Type",
      dataIndex: "type",
      key: "type",
      sorter: (a: StateOutputVariableWithName, b: StateOutputVariableWithName) => a.type.localeCompare(b.type),
    },
    {
      title: "Value",
      dataIndex: "value",
      key: "value",
      render: (text: string, record: StateOutputVariableWithName) => (
        <Paragraph
          className="workspace-output-value"
          copyable={{ tooltips: false, text: getOutputValueFromState(record.name) }}
        >
          {text}
        </Paragraph>
      ),
    },
  ];

  const resourceColumns = [
    {
      title: "Name",
      dataIndex: "name",
      key: "name",
      sorter: (a: Resource, b: Resource) => {
        const nameA =
          a.index !== undefined && a.index !== null
            ? typeof a.index === "string"
              ? `${a.name}["${a.index}"]`
              : `${a.name}[${a.index}]`
            : a.name;
        const nameB =
          b.index !== undefined && b.index !== null
            ? typeof b.index === "string"
              ? `${b.name}["${b.index}"]`
              : `${b.name}[${b.index}]`
            : b.name;
        return nameA.localeCompare(nameB);
      },
      render: (text: string, record: Resource) => {
        const displayName =
          record.index !== undefined && record.index !== null
            ? typeof record.index === "string"
              ? `${text}["${record.index}"]`
              : `${text}[${record.index}]`
            : text;
        return (
          <Button onClick={() => showDrawer(record)} type="link" className="resource-name-link" title={displayName}>
            <span className="resource-name-text">{displayName}</span>
            <HiOutlineExternalLink aria-hidden />
          </Button>
        );
      },
      width: "27%",
      ellipsis: true,
    },
    {
      title: "Provider",
      dataIndex: "provider",
      key: "provider",
      sorter: (a: Resource, b: Resource) => a.provider.localeCompare(b.provider),
      // Drop only the default registry host: "registry.terraform.io/hashicorp/null" reads "hashicorp/null".
      render: (text: string) => (
        <code className="resource-provider" title={text}>
          {text?.replace(/^registry\.(terraform\.io|opentofu\.org)\//, "")}
        </code>
      ),
      width: "25%",
      ellipsis: true,
    },
    {
      title: "Type",
      dataIndex: "type",
      key: "type",
      onFilter: (value: React.Key | boolean, record: Resource) => record.type.indexOf(value as any) === 0,
      sorter: (a: Resource, b: Resource) => a.type.localeCompare(b.type),
      render: (text: string, record: Resource) => (
        <span className="resource-type" title={text}>
          <img src={getServiceIcon(record.provider, record.type)} alt="" width={16} height={16} />
          <span>{text}</span>
        </span>
      ),
      width: "27%",
      ellipsis: true,
    },
    {
      title: "Module",
      dataIndex: "module",
      key: "module",
      ellipsis: true,
    },
  ];

  const loadOrgTemplates = () => {
    axiosInstance
      .get(`organization/${organizationId}/template`)
      .then((response) => {
        setOrgTemplates(response.data.data);
        setTemplates(response.data.data);
      })
      .catch((err) => {
        console.error("Failed to load org templates:", err);
      });
  };

  const showDrawer = (record: Resource) => {
    setOpen(true);
    setResource(record);
  };

  const evaluateCriteria = (criteria: any, _: any) => {
    try {
      const result = eval(criteria.filter);

      if (result) {
        if (!criteria.settings) {
          return {};
        }
        return criteria.settings.reduce((acc: any, setting: any) => {
          acc[setting.key] = setting.value;
          return acc;
        }, {});
      }
    } catch (error) {
      console.error("Error evaluating criteria:", error);
    }
    return null;
  };

  const fetchActions = async () => {
    try {
      const response = await axiosInstance.get("action", {
        params: { "filter[action]": "active==true;type=in=('Workspace/Action')" },
      });

      const fetchedActions = response.data.data || [];
      setActions(fetchedActions);
    } catch (error) {
      console.error("Error fetching actions:", error);
    }
  };

  // The page stays mounted across tabs and runs, so only a collection the last request lacked needs a load;
  // the poll and job events keep the rest current.
  const tabRequest = workspacePageRequest(selectedTab ?? TAB_OVERVIEW, Boolean(runid));
  const loadedRequest = useRef(tabRequest);

  useEffect(() => {
    // A load only replaces the collections its tab asks for, so another workspace's must not outlive the switch.
    setJobs(null);
    setVariables(null);
    setEnvVariables(null);
    setSchedule(null);
    setCollectionVariables([]);
    setCollectionEnvVariables([]);
    setGlobalVariables([]);
    setGlobalEnvVariables([]);
    setVCSProvider(VcsType.UNKNOWN);
    loadedRequest.current = tabRequest;
    setLoading(true);
    setLoadError(null);
    loadWorkspace(true, true, true);
    loadPermissionSet();
    loadOrgTemplates();
    // Polling is now handled by usePolling hook below
  }, [id]);

  useEffect(() => {
    setWorkspaceManageState(manageState);
  }, [manageState, setWorkspaceManageState]);

  useEffect(() => {
    setActiveKey(selectedTab ?? TAB_OVERVIEW);
  }, [selectedTab]);

  useEffect(() => {
    const loaded = loadedRequest.current;
    loadedRequest.current = tabRequest;
    if (addsCollection(tabRequest, loaded)) loadWorkspace(false);
  }, [tabRequest]);

  // Keep the Runs view in sync with the URL: viewing /runs/:runid shows that job's
  // details, but navigating back to the bare /runs list (e.g. via the sidebar) must
  // reset jobVisible, otherwise it stays stuck showing the last-viewed job forever.
  useEffect(() => {
    if (runid) {
      setJobId(runid);
      setJobVisible(true);
    } else {
      setJobVisible(false);
    }
  }, [runid]);

  // The page stays mounted across runs, so a run change refreshes what a page load fetches besides the workspace.
  const previousRunid = useRef(runid);
  useEffect(() => {
    if (previousRunid.current === runid) return;
    previousRunid.current = runid;
    loadPermissionSet();
    loadOrgTemplates();
    fetchActions();
  }, [runid]);

  // Polling for workspace updates
  usePolling(
    () => {
      loadWorkspace(false, false, false);
    },
    { interval: 10000, enabled: Boolean(id), immediate: false }
  );

  // Pushes an immediate refresh on real job status changes; the poll above stays as a fallback for a
  // dropped WebSocket connection.
  useJobStatusSubscription({
    workspaceId: id ?? "",
    enabled: Boolean(id),
    onEvent: () => loadWorkspace(false, false, false),
  });

  const changeJob = (id: string) => {
    setJobId(id);
    setJobVisible(true);
    setActiveKey(TAB_RUNS);
  };

  const loadPermissionSet = () => {
    const url = `${apiUrl("")}/access-token/v1/teams/permissions/organization/${organizationId}`;
    axiosInstance
      .get(url)
      .then((response) => {
        setManageState(response.data.manageState);
        setManageWorkspace(response.data.manageWorkspace);
        setPlanJob(response.data.planJob);
        setApproveJob(response.data.approveJob);

        if (id === undefined || id === null) setPermissionsLoaded(true);
        if (id !== undefined && id !== null) {
          const urlWorkspaceAccess = `${apiUrl(
            ""
          )}/access-token/v1/teams/permissions/organization/${organizationId}/workspace/${id}`;
          axiosInstance
            .get(urlWorkspaceAccess)
            .then((response) => {
              setManageState(response.data.manageState);
              setManageWorkspace(response.data.manageWorkspace);
              setPlanJob(response.data.planJob);
              setApproveJob(response.data.approveJob);
              setWorkspaceAccess({
                permissions: {
                  manageWorkspace: response.data.manageWorkspace ?? false,
                  manageState: response.data.manageState ?? false,
                  manageJob: response.data.manageJob ?? false,
                  planJob: response.data.planJob ?? false,
                  approveJob: response.data.approveJob ?? false,
                },
                level: response.data.accessLevel ?? undefined,
                teams: response.data.grantedThrough ?? [],
              });
              setPermissionsLoaded(true);
            })
            .catch((err) => {
              console.error("Failed to load workspace permissions:", err);
              setPermissionsLoaded(true);
            });
        }
      })
      .catch((err) => {
        console.error("Failed to load org permissions:", err);
        setPermissionsLoaded(true);
      });
  };

  const loadWorkspace = (_loadVersions: boolean, _loadTemplates = false, _loadPermissionSet = false) => {
    const templatesRequest: Promise<any[]> = _loadTemplates
      ? axiosInstance.get(`organization/${organizationId}/template`).then((template) => {
          setTemplates(template.data.data);
          return template.data.data;
        })
      : Promise.resolve(templates);
    const request = workspacePageRequest(selectedTab ?? TAB_OVERVIEW, Boolean(runid));
    templatesRequest
      .then((templateList) => {
        axiosInstance
          .get(`organization/${organizationId}/workspace/${id}?${request.query}`)
          .then(async (response) => {
            if (_loadPermissionSet) loadPermissionSet();

            setWorkspace(response.data.data);

            await setupWorkspaceIncludes(
              response.data,
              request,
              setVariables,
              setJobs,
              setEnvVariables,
              setHistory,
              setSchedule,
              templateList,
              setVCSProvider,
              setCurrentStateId,
              currentStateId,
              axiosInstance,
              setResources,
              setOutputs,
              setContextState,
              setCollectionVariables,
              setCollectionEnvVariables,
              setGlobalVariables,
              setGlobalEnvVariables,
              organizationId,
              id!
            );

            const organization: Organization | undefined = response.data.included?.find(
              (item: IncludedItem<Organization>) => item.type === "organization"
            );
            if (organization) {
              const organizationName = organization.attributes.name;
              setOrganizationName(organizationName);
              sessionStorage.setItem(ORGANIZATION_NAME, organizationName);
            }

            const proj = response.data.included?.find((item: any) => item.type === "project");
            if (proj) {
              setProjectName(proj.attributes?.name ?? null);
              setProjectId(proj.id ?? null);
              // Opened by a direct link or after a refresh: the workspace belongs to this project, so go back there.
              if (proj.id && !workspaceOriginOf(id)) {
                rememberWorkspaceOrigin(id!, projectOrigin(organizationId!, proj.id));
              }
            } else {
              setProjectName(null);
              setProjectId(null);
            }
            setOrganizationNameLocal(sessionStorage.getItem(ORGANIZATION_NAME)!);
            setWorkspaceName(response.data.data.attributes.name);
            setExecutionMode(
              response.data.data.attributes.effectiveExecutionMode ??
                response.data.data.attributes.executionMode ??
                "remote"
            );
            if (_loadVersions) fetchActions();
            setLoadError(null);
          })
          .catch((err) => {
            setLoadError(getErrorMessage(err));
            setLoadErrorStatus(err?.response?.status);
          })
          .finally(() => {
            setLoading(false);
          });
      })
      .catch((err) => {
        setLoadError(getErrorMessage(err));
        setLoadErrorStatus(err?.response?.status);
        setLoading(false);
      });
  };

  const workspaceSettingsPath = `/organizations/${organizationId}/workspaces/${id}/settings`;

  const [lockModal, lockModalContext] = Modal.useModal();

  // Unlocking asks the same question as the Locking settings page; locking from the header stays one click.
  const confirmLockButton = (locked: boolean) => {
    if (!locked) {
      handleLockButton(false);
      return;
    }
    lockModal.confirm({
      title: `Unlock ${workspaceName}?`,
      content: UNLOCK_CONFIRM_TEXT,
      okText: "Unlock workspace",
      cancelText: "Cancel",
      onOk: () => handleLockButton(true),
    });
  };

  const handleLockButton = (locked: boolean) => {
    if (lockPending) return;
    setLockPending(true);
    const body = {
      data: {
        type: "workspace",
        id: id,
        attributes: {
          locked: !locked,
        },
      },
    };
    axiosInstance
      .patch(`organization/${organizationId}/workspace/${id}`, body, {
        headers: {
          "Content-Type": "application/vnd.api+json",
        },
      })
      .then(() => {
        loadWorkspace(true);
        const newstatus = locked ? "unlocked" : "locked";
        message.success("Workspace " + newstatus + " successfully");
      })
      .catch((error) => {
        const newstatus = locked ? "unlock" : "lock";
        message.error("Workspace " + newstatus + " failed: " + getErrorMessage(error));
      })
      .finally(() => setLockPending(false));
  };

  // The policy result of every run, read when the Runs tab is opened and again whenever a run is added or changes
  // status. A run is created before its policy is evaluated, and the result appears when it reaches waitingApproval,
  // so a count of runs would never read it again for the newest run.
  const [policyByRun, setPolicyByRun] = useState<Record<string, PolicyResult>>({});
  const [policyState, setPolicyState] = useState<PolicyReadState>("loading");
  const runStatuses = (jobs ?? []).map((job) => `${job.id}:${job.status}`).join(",");
  // Another workspace has other runs: what was read for the last one says nothing about this one.
  useEffect(() => {
    setPolicyByRun({});
  }, [id, organizationId]);
  useEffect(() => {
    if (activeKey !== TAB_RUNS || !id || !organizationId) return;
    let alive = true;
    // Approving waits for every read, not only the first: a status change can bring a policy result that the last read
    // did not have, and no result is not a clean result.
    setPolicyState("loading");
    listRunPolicyResults(organizationId, id)
      .then((results) => {
        if (!alive) return;
        setPolicyByRun(results);
        setPolicyState("ready");
      })
      .catch(() => {
        if (!alive) return;
        setPolicyByRun({});
        setPolicyState("failed");
      });
    return () => {
      alive = false;
    };
  }, [activeKey, id, organizationId, runStatuses]);

  const currentRun = selectCurrentRun(jobs ?? []);
  const latestJob = currentRun?.job;
  const runCardTitle = currentRun?.active ? "Current run" : "Latest run";
  const metrics = computeWorkspaceMetrics(jobs ?? []);

  const renderSection = (workspace: Workspace) => {
    const latestJobVcs = latestJob
      ? runVcsLinks({
          source: workspace.attributes.source,
          vcsType: vcsProvider,
          via: latestJob.via,
          prNumber: latestJob.prNumber,
          commitId: latestJob.commitId,
        })
      : {};
    switch (activeKey) {
      case TAB_OVERVIEW:
        return (
          <Row>
            <Col xs={24} lg={18} className="workspace-overview-main">
              <WorkspaceStates
                orgId={organizationId}
                workspace={workspace}
                run={
                  latestJob
                    ? { id: latestJob.id, status: latestJob.status, at: latestJob.updatedDate, via: latestJob.via }
                    : undefined
                }
                runLink={runLink}
                onRunClick={changeJob}
                canCheckDrift={
                  planJob &&
                  (!workspace.attributes?.driftAutoRemediate ||
                    workspace.attributes.requireApproveToApply ||
                    approveJob)
                }
              />
              {workspace.attributes.source === "empty" &&
              workspace.attributes.branch === "remote-content" &&
              (workspace.relationships?.history?.data?.length || 0) < 1 ? (
                <CLIDriven organizationName={organizationNameLocal} workspaceName={workspaceName} />
              ) : (
                <div>
                  <div className="latest-run-header">
                    <Typography.Title level={3}>{runCardTitle}</Typography.Title>
                    {jobs && jobs.length > 0 && (
                      <Link to={`/organizations/${organizationId}/workspaces/${id}/runs`}>
                        View all runs <ArrowRightOutlined aria-hidden />
                      </Link>
                    )}
                  </div>
                  {latestJob ? (
                    <article className="latest-run" aria-label={runCardTitle}>
                      <div className="latest-run-title">
                        <Typography.Title level={4}>
                          <Link
                            to={runLink(latestJob.id)}
                            onClick={() => changeJob(latestJob.id)}
                            title={latestJob.title}
                          >
                            {latestJob.title}
                          </Link>
                        </Typography.Title>
                        <WorkspaceStatusTag status={latestJob.status} />
                      </div>
                      <p className="latest-run-byline">
                        <Avatar size={20} shape="square" icon={<UserOutlined />} />
                        <span>
                          <strong>{latestJob.createdBy}</strong> triggered a run {latestJob.latestChange} via{" "}
                          <strong>
                            <JobViaRef via={latestJob.via} pullRequest={latestJobVcs.pullRequest} />
                          </strong>
                          {latestJobVcs.commit && (
                            <>
                              {" · "}
                              <FiGitCommit aria-label="commit" />{" "}
                              <VcsRunRef link={latestJobVcs.commit}>
                                <code>{latestJobVcs.commit.label}</code>
                              </VcsRunRef>
                            </>
                          )}{" "}
                          <ApprovalAttribution approvedBy={latestJob.approvedBy} approvedAt={latestJob.approvedAt} />
                        </span>
                      </p>
                      <dl className="latest-run-facts">
                        <div>
                          <dt>Template</dt>
                          <dd>
                            {(templates as Template[]).find((t) => t.id === latestJob.templateReference)?.attributes
                              ?.name ?? "—"}
                          </dd>
                        </div>
                        {latestJob.planAdd != null && (
                          <div>
                            <dt>Plan</dt>
                            <dd>
                              <PlanSummaryText
                                add={latestJob.planAdd}
                                change={latestJob.planChange}
                                destroy={latestJob.planDestroy}
                              />
                            </dd>
                          </div>
                        )}
                        <div>
                          <dt>Policy checks</dt>
                          <dd>
                            <PolicyStatusTag
                              status={workspace.attributes?.policyComplianceStatus}
                              organizationId={organizationId}
                              workspaceId={id}
                              clickable
                            />
                          </dd>
                        </div>
                        <div>
                          <dt>Duration</dt>
                          <dd>
                            {FINISHED_JOB_STATUSES.includes(latestJob.status)
                              ? (formatDuration(latestJob.createdDate, latestJob.updatedDate) ?? "—")
                              : "In progress"}
                          </dd>
                        </div>
                        <div>
                          <dt>Run</dt>
                          <dd>
                            <code>#{latestJob.id}</code>
                          </dd>
                        </div>
                      </dl>
                      {currentRun && currentRun.queuedBehind.length > 0 && (
                        <p className="latest-run-queued">
                          <Link to={`/organizations/${organizationId}/workspaces/${id}/runs`}>
                            {currentRun.queuedBehind.length === 1
                              ? "1 more run queued behind this one"
                              : `${currentRun.queuedBehind.length} more runs queued behind this one`}
                          </Link>
                        </p>
                      )}
                      {currentRun?.active && (
                        <div className="latest-run-approval">
                          <CurrentRunApproval
                            organizationId={organizationId}
                            jobId={latestJob.id}
                            status={latestJob.status}
                            canApprove={approveJob}
                            permissionsLoaded={permissionsLoaded}
                            approvalTeam={latestJob.approvalTeam}
                            onChanged={() => loadWorkspace(false)}
                          />
                        </div>
                      )}
                      <div className="latest-run-actions">
                        <LinkButton to={runLink(latestJob.id)} onClick={() => changeJob(latestJob.id)}>
                          See details
                        </LinkButton>
                      </div>
                    </article>
                  ) : jobs === null ? (
                    <LoadingFallback />
                  ) : (
                    <div className="latest-run latest-run--empty">
                      <Empty
                        image={Empty.PRESENTED_IMAGE_SIMPLE}
                        description={
                          manageWorkspace
                            ? "No runs yet. Use Run now above to trigger your first plan."
                            : "No runs yet."
                        }
                      />
                    </div>
                  )}
                  <Tabs
                    type="card"
                    className="workspace-overview-tabs"
                    items={[
                      {
                        label: `Resources (${resources.length})`,
                        key: "1",
                        // Fills the column; scrolls only when it is narrower than 560px.
                        children: (
                          <Table
                            size="middle"
                            dataSource={resources}
                            columns={resourceColumns}
                            rowKey={getResourceAddress}
                            scroll={{ x: 560 }}
                          />
                        ),
                      },
                      {
                        label: `Outputs (${outputs.length})`,
                        key: "2",
                        children: (
                          <Table
                            size="middle"
                            dataSource={outputs}
                            columns={outputColumns}
                            rowKey="name"
                            scroll={{ x: "max-content" }}
                          />
                        ),
                      },
                    ]}
                  />

                  <ResourceDrawer resource={resource} workspace={workspace} setOpen={setOpen} open={open} />
                </div>
              )}
            </Col>
            <Col xs={24} lg={6}>
              <aside className="workspace-rail" aria-label="Workspace details">
                <ul className="workspace-rail-facts">
                  <li>
                    {workspace.attributes.branch !== "remote-content" &&
                    isValidUrl(fixSshURL(workspace.attributes.source)) ? (
                      <>
                        <VcsLogo type={vcsProvider} />
                        <a href={fixSshURL(workspace.attributes.source)} target="_blank" rel="noreferrer">
                          {new URL(fixSshURL(workspace.attributes.source))?.pathname?.replace(".git", "")?.substring(1)}
                        </a>
                      </>
                    ) : (
                      <>
                        <BiTerminal aria-hidden />
                        <span>CLI/API-driven workflow</span>
                      </>
                    )}
                  </li>
                  {workspace.attributes.branch && workspace.attributes.branch !== "remote-content" && (
                    <li>
                      <BranchesOutlined aria-hidden />
                      <span className="workspace-rail-label">Branch:</span>
                      <code>{workspace.attributes.branch}</code>
                    </li>
                  )}
                  <li>
                    <ThunderboltOutlined aria-hidden />
                    <span className="workspace-rail-label">Execution mode:</span>
                    <Link to={`/organizations/${organizationId}/workspaces/${id}/settings/general`}>
                      {executionMode === "..." ? "..." : executionMode.charAt(0).toUpperCase() + executionMode.slice(1)}
                    </Link>
                  </li>
                  {workspace.attributes.folder && (
                    <li>
                      <FolderOutlined aria-hidden />
                      <span className="workspace-rail-label">Working directory:</span>
                      <code>{workspace.attributes.folder}</code>
                    </li>
                  )}
                  <li>
                    <ProjectOutlined aria-hidden />
                    <span className="workspace-rail-label">Project:</span>
                    {projectName && projectId ? (
                      <Link to={`/organizations/${organizationId}/projects/${projectId}`}>{projectName}</Link>
                    ) : (
                      <span>None</span>
                    )}
                  </li>
                  {workspace.attributes.currentMonthlyCost != null && (
                    <li data-testid="workspace-rail-cost">
                      <DollarOutlined aria-hidden />
                      <span className="workspace-rail-label">Est. monthly cost:</span>
                      <strong>
                        {formatMonthlyCost(workspace.attributes.currentMonthlyCost, workspace.attributes.costCurrency)}
                      </strong>
                      {workspace.attributes.costUpdatedAt && (
                        <time
                          className="workspace-rail-heading-note"
                          dateTime={workspace.attributes.costUpdatedAt}
                          title={formatDateTime(workspace.attributes.costUpdatedAt)}
                        >
                          ({relativeTime(workspace.attributes.costUpdatedAt) ?? workspace.attributes.costUpdatedAt})
                        </time>
                      )}
                      <Tooltip title={COST_ESTIMATION_DISCLAIMER}>
                        <InfoCircleOutlined aria-label="Cost estimation disclaimer" />
                      </Tooltip>
                    </li>
                  )}
                </ul>
                {metrics && (
                  <section className="workspace-rail-section" aria-labelledby="workspace-rail-metrics">
                    <Typography.Title level={4} id="workspace-rail-metrics">
                      Metrics{" "}
                      <span className="workspace-rail-heading-note">
                        (last {metrics.runCount === 1 ? "run" : `${metrics.runCount} runs`})
                      </span>
                    </Typography.Title>
                    <dl className="workspace-rail-metrics">
                      <div>
                        <dt>Average run duration</dt>
                        <dd>{metrics.averageDuration ?? "—"}</dd>
                      </div>
                      <div>
                        <dt>Failed runs</dt>
                        <dd>{metrics.failedRuns}</dd>
                      </div>
                      <div>
                        <dt>Last success</dt>
                        <dd>
                          {metrics.lastSuccessfulRun ? (
                            <time
                              dateTime={metrics.lastSuccessfulRun}
                              title={formatDateTime(metrics.lastSuccessfulRun)}
                            >
                              {relativeTime(metrics.lastSuccessfulRun)}
                            </time>
                          ) : (
                            "None"
                          )}
                        </dd>
                      </div>
                    </dl>
                  </section>
                )}
                <section className="workspace-rail-section" aria-labelledby="workspace-rail-tags">
                  <Typography.Title level={4} id="workspace-rail-tags">
                    Tags
                  </Typography.Title>
                  <Tags organizationId={organizationId} workspaceId={id!} manageWorkspace={manageWorkspace} />
                </section>
              </aside>
            </Col>
          </Row>
        );
      case TAB_RUNS:
        if (jobVisible) {
          return (
            <Suspense fallback={<LoadingFallback />}>
              <DetailsJob key={jobId} jobId={jobId!} workspaceName={workspaceName} canApprove={approveJob} />
            </Suspense>
          );
        }
        return jobs === null ? (
          <LoadingFallback />
        ) : (
          <RunList
            key={id}
            workspaceId={id}
            source={workspace.attributes.source}
            vcsType={vcsProvider}
            jobs={jobs}
            onRunClick={changeJob}
            runLink={runLink}
            canApprove={approveJob}
            policyByRun={policyByRun}
            policyState={policyState}
            onApproved={() => loadWorkspace(false)}
          />
        );
      case TAB_STATES:
        return (
          <Suspense fallback={<LoadingFallback />}>
            <States
              history={history}
              setStateDetailsVisible={setStateDetailsVisible}
              stateDetailsVisible={stateDetailsVisible}
              workspace={workspace}
              onRollback={loadWorkspace}
              manageState={manageState}
            />
          </Suspense>
        );
      case TAB_VARIABLES:
        if (variables === null || envVariables === null) return <LoadingFallback />;
        return (
          <Variables
            organizationId={organizationId}
            workspaceId={id!}
            vars={variables}
            env={envVariables}
            manageWorkspace={manageWorkspace}
            collectionVars={collectionVariables}
            collectionEnvVars={collectionEnvVariables}
            globalVariables={globalVariables}
            globalEnvVariables={globalEnvVariables}
            reload={() => loadWorkspace(false)}
          />
        );
      case TAB_SCHEDULES:
        return templates && schedule ? (
          <Schedules
            organizationId={organizationId}
            workspaceId={id!}
            schedules={schedule}
            manageWorkspace={manageWorkspace}
            reload={() => loadWorkspace(false)}
          />
        ) : (
          <LoadingFallback />
        );
      case TAB_TRIGGERS:
        return (
          <RunTriggers
            organizationId={organizationId}
            workspaceId={id!}
            workspaceName={workspaceName}
            manageWorkspace={manageWorkspace}
          />
        );
      case TAB_SETTINGS:
        return (
          <Suspense fallback={<LoadingFallback />}>
            <WorkspaceSettings
              workspace={workspace}
              vcsProvider={vcsProvider}
              orgTemplates={orgTemplates}
              manageWorkspace={manageWorkspace}
              planJob={planJob}
              approveJob={approveJob}
              onWorkspaceUpdate={() => loadWorkspace(false)}
              activeSection={settingsSection || "general"}
            />
          </Suspense>
        );
      default:
        return null;
    }
  };

  const origin = useWorkspaceOrigin(id);
  // A remembered project can be an old one: the workspace may have been moved since. The project it is in now is the
  // one to name and link, and the remembered entry is corrected so the sidebar's way back leads there too.
  const originIsThisProject =
    origin?.kind === "project" && Boolean(projectId) && origin.path.endsWith(`/projects/${projectId}`);
  useEffect(() => {
    if (!id || !organizationId || !projectId || origin?.kind !== "project" || originIsThisProject) return;
    rememberWorkspaceOrigin(id, projectOrigin(organizationId, projectId));
  }, [id, organizationId, projectId, origin, originIsThisProject]);
  const pageBreadcrumbs = [
    { label: organizationNameLocal ?? "", path: `/organizations/${organizationId}/workspaces` },
    ...(origin?.kind === "project" && projectName && projectId
      ? [
          { label: "Projects", path: `/organizations/${organizationId}/projects` },
          { label: projectName, path: `/organizations/${organizationId}/projects/${projectId}` },
        ]
      : origin?.kind === "inbox"
        ? [{ label: "Inbox", path: origin.path }]
        : [{ label: "Workspaces", path: `/organizations/${organizationId}/workspaces` }]),
    { label: workspaceName, path: `/organizations/${organizationId}/workspaces/${id}` },
    ...(activeKey === TAB_SETTINGS && settingsSection
      ? [
          { label: "Settings", path: `/organizations/${organizationId}/workspaces/${id}/settings/general` },
          { label: WORKSPACE_SETTINGS_SECTION_LABELS[settingsSection] ?? "General" },
        ]
      : [{ label: WORKSPACE_SECTION_LABELS[activeKey ?? TAB_OVERVIEW] ?? "Overview" }]),
  ];

  const isSettings = activeKey === TAB_SETTINGS;
  // Settings pages drop the header entirely; General settings shows the ID as a field.
  const showWorkspaceId = !isSettings;

  const pageActions =
    !loading && workspace && !isSettings ? (
      <Space orientation="horizontal">
        {actions &&
          actions
            .reduce((acc: ActionWithSettings[], action: ActionWithSettings) => {
              if (!action.attributes.displayCriteria) {
                acc.push(action);
                return acc;
              }

              let displayCriteria;
              try {
                displayCriteria = JSON.parse(action.attributes.displayCriteria);
              } catch (error) {
                console.error("Error parsing displayCriteria JSON:", error);
                return acc;
              }

              for (const criteria of displayCriteria) {
                const settings = evaluateCriteria(criteria, {
                  workspace: workspace,
                  state: contextState,
                  resources: resources,
                  apiUrl: apiUrl(""),
                  settings: action.settings,
                });
                if (settings) {
                  // A copy: the action is state, and render must not change it.
                  acc.push({ ...action, settings });
                  break;
                }
              }

              return acc;
            }, [])
            .filter((action) => action?.attributes.type === "Workspace/Action")
            .map((action, index) => (
              <Suspense key={index} fallback={<LoadingFallback />}>
                <ActionLoader
                  action={action?.attributes.action}
                  context={{
                    workspace: workspace,
                    state: contextState,
                    resources: resources,
                    apiUrl: apiUrl(""),
                    settings: action.settings,
                  }}
                />
              </Suspense>
            ))}
        {workspaceAccess && (
          <AccessChip
            scope="workspace"
            level={workspaceAccess.level}
            teams={workspaceAccess.teams}
            items={workspaceCapabilities(workspaceAccess.permissions)}
          />
        )}
        <DisabledReason
          disabled={!manageWorkspace}
          reason="Locking or unlocking a workspace needs the Manage Workspaces permission."
        >
          <Button
            type="default"
            htmlType="button"
            onClick={() => confirmLockButton(workspace.attributes.locked)}
            icon={workspace.attributes.locked ? <UnlockOutlined /> : <LockOutlined />}
            disabled={!manageWorkspace}
            loading={lockPending}
          >
            {workspace.attributes.locked ? "Unlock" : "Lock"}
          </Button>
        </DisabledReason>
        <CreateJob
          organizationId={organizationId}
          workspaceId={id!}
          changeJob={changeJob}
          planJob={planJob}
          resources={resources}
          disabledReason={
            workspace.attributes.source === "empty" && workspace.attributes.branch === "remote-content"
              ? "This CLI/API driven workspace has no applied configuration yet. Upload and apply a configuration with the terraform CLI/API before using Run now."
              : undefined
          }
        />
      </Space>
    ) : undefined;

  return (
    <PageWrapper
      title={workspaceName}
      showTitle={!isSettings}
      breadcrumbs={pageBreadcrumbs}
      error={loadError ? { title: loadErrorTitle(loadErrorStatus), message: loadError } : undefined}
      loading={!loadError && (loading || !workspace)}
      loadingText="Loading Workspace..."
      actions={pageActions}
    >
      {lockModalContext}
      {workspace && (
        <div className="orgWrapper">
          <Space className="workspace-details" orientation="vertical">
            {showWorkspaceId && (
              <Paragraph className="workspace-id" copyable={{ text: id, tooltips: false }}>
                <Typography.Text type="secondary"> ID: {id} </Typography.Text>
              </Paragraph>
            )}
            {isSettings ? null : workspace.attributes?.description === "" ? (
              <Link className="workspace-button" to={workspaceSettingsPath} onClick={() => setActiveKey(TAB_SETTINGS)}>
                Add workspace description
              </Link>
            ) : (
              <Typography.Text type="secondary">{workspace.attributes.description}</Typography.Text>
            )}
            {!isSettings && workspace.attributes.locked && (
              <Alert
                className="workspace-status-lock"
                title="Workspace locked"
                description={workspace.attributes.lockDescription}
                type="warning"
                showIcon
              />
            )}
            {!isSettings && (
              <div className="workspace-status-strip">
                {/* What needs a decision first: whether runs can start, whether it drifted, whether policy passes. */}
                <div className="workspace-status-group">
                  {/* Only a lock is news: the header button already says whether the workspace can be locked or unlocked. */}
                  {workspace.attributes.driftStatus === "drifted" && (
                    <Tag color="warning" className="workspace-status-drift">
                      {workspace.attributes.driftJobId != null ? (
                        <Link
                          to={`/organizations/${organizationId}/workspaces/${id}/runs/${workspace.attributes.driftJobId}`}
                        >
                          Drifted {shortAgo(workspace.attributes.driftFirstSeen)}
                        </Link>
                      ) : (
                        <span>Drifted {shortAgo(workspace.attributes.driftFirstSeen)}</span>
                      )}
                    </Tag>
                  )}
                  <PolicyStatusTag
                    status={workspace.attributes?.policyComplianceStatus}
                    organizationId={organizationId}
                    workspaceId={id}
                    clickable
                  />
                </div>
                {/* What describes the workspace. */}
                <div className="workspace-status-group workspace-status-meta">
                  <Typography.Text>
                    <ProfileOutlined /> Resources <span className="workspace-status-value">{resources.length}</span>
                  </Typography.Text>
                  <span className="workspace-status-iac">
                    {getIaCIconById(workspace.attributes?.iacType)}
                    <Typography.Text>
                      {getIaCNameById(workspace.attributes?.iacType)}{" "}
                      <Link
                        to={workspaceSettingsPath}
                        onClick={() => setActiveKey(TAB_SETTINGS)}
                        className="workspace-button"
                      >
                        {workspace.attributes.terraformVersion}
                      </Link>
                    </Typography.Text>
                  </span>
                  <Typography.Text>
                    <ClockCircleOutlined /> Last run{" "}
                    <span className="workspace-status-value">
                      {relativeTime(workspace.attributes.lastJobDate) ?? NEVER_RUN_LABEL}
                    </span>
                  </Typography.Text>
                </div>
              </div>
            )}
          </Space>

          {renderSection(workspace)}
        </div>
      )}
    </PageWrapper>
  );
};
