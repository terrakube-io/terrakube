import { CopyOutlined, DeleteOutlined, DownOutlined, SettingOutlined, ShareAltOutlined } from "@ant-design/icons";
import {
  Alert,
  Button,
  ConfigProvider,
  Dropdown,
  Grid,
  message,
  Select,
  Spin,
  Table,
  Tabs,
  Tooltip,
  Typography,
} from "antd";
import { lazy, Suspense, useEffect, useId, useMemo, useRef, useState } from "react";
import { useNavigate, useParams } from "react-router-dom";
import LoadingFallback from "@/components/feedback/LoadingFallback";
import PageWrapper from "@/components/layout/PageWrapper/PageWrapper";
import DeleteConfirmationModal from "@/components/modals/DeleteConfirmationModal/DeleteConfirmationModal";
import { copyValue } from "@/modules/utils/clipboard";
import { ORGANIZATION_ARCHIVE } from "../../config/actionTypes";
import axiosInstance, { axiosAuxiliary, getErrorMessage } from "../../config/axiosConfig";
import ModuleVersionCheck, { type CheckResult } from "./components/ModuleVersionCheck";
import { readModuleDocument, type ModuleDocument } from "./moduleDocument";
import { ModuleModel, ModuleVersionAttributes, VcsType } from "../types";
import {
  compareDefaultVersions,
  isModuleVersion,
  isPrerelease,
  moduleBlockLabel,
  providerIcon,
  REGISTRY_ADDRESS_MISSING,
  registryHostname,
  renderRegistryAddress,
  versionLabel,
  versionSelectProps,
} from "./registryHelpers";
import PublishPreviewModal from "./components/PublishPreviewModal";
import "./Module.css";
import VcsLogo from "@/components/display/VcsLogo";
import { relativeTime } from "@/modules/utils/dates";
import { formatCount } from "@/modules/utils/formatCount";
import VersionStatusModal, {
  recommendedVersion,
  VersionStatus,
  VersionStatusAlert,
  versionStatusChangeMessage,
  versionStatusSuffix,
} from "@/components/modals/VersionStatusModal";
import { useOrgPermissions } from "@/modules/permissions/useOrgPermissions";
import ShareModuleDrawer from "./components/ShareModuleDrawer";

type ModuleDetails = {
  submodules: string[];
  variables: { name: string; type: string | null; description: string | null; defaultValue: string | null }[];
  outputs: { name: string; description: string | null }[];
  resources: { type: string; name: string }[];
  readme: string | null;
};

const Markdown = lazy(async () => {
  const [{ default: ReactMarkdown }, { default: remarkGfm }, { default: rehypeRaw }, { default: rehypeSanitize }] =
    await Promise.all([
      import("react-markdown"),
      import("remark-gfm"),
      import("rehype-raw"),
      import("rehype-sanitize"),
    ]);

  const MarkdownWithPlugins = ({ children }: { children: string }) => {
    return (
      // READMEs come from module repositories: keep their HTML, but sanitize it so it can't run script.
      <ReactMarkdown remarkPlugins={[remarkGfm]} rehypePlugins={[rehypeRaw, rehypeSanitize]}>
        {children}
      </ReactMarkdown>
    );
  };

  return { default: MarkdownWithPlugins };
});

type Props = {
  organizationName: string;
};

type Params = {
  orgid: string;
  id: string;
};

type ModuleVersionItem = ModuleVersionAttributes & { id: string };

type ModuleAction = "preview" | "share" | "status" | "delete";

type DetailsState = "loading" | "restoring" | "ready" | "failed" | "removed" | "pending" | "unconfigured";

// CacheConfig keeps removed versions for 30 seconds. Check at 1, 3, 7, 15 and 31 seconds.
const RESTORE_RETRY_MS = [1000, 2000, 4000, 8000, 16000];

const UNAVAILABLE: Record<Exclude<DetailsState, "ready">, React.ReactNode> = {
  loading: <Spin />,
  restoring: <span role="status">Restoring module details…</span>,
  pending: "Available after the first version is published.",
  unconfigured: null,
  failed: "The module details could not be loaded.",
  removed: "Not available because this version was removed from the registry.",
};

const machineValue = (value: string | null) =>
  value ? <code className="registry-mono registry-pre">{value}</code> : <span aria-label="none">—</span>;

// The menu, drawer and dialogs render outside the module page.
const moduleOverlay = { className: "registry-module-controls" };

export const ModuleDetails = ({ organizationName }: Props) => {
  const { orgid, id } = useParams<Params>();
  return (
    <ConfigProvider drawer={moduleOverlay} dropdown={moduleOverlay} modal={moduleOverlay}>
      <ModuleView key={`${orgid}/${id}`} organizationName={organizationName} orgid={orgid!} id={id!} />
    </ConfigProvider>
  );
};

const ModuleView = ({ organizationName, orgid, id }: Props & Params) => {
  const registryHost = registryHostname("");
  const modulePath = `organization/${encodeURIComponent(orgid)}/module/${encodeURIComponent(id)}`;
  const currentSelection = useRef<{ item: ModuleVersionItem; path: string } | undefined>(undefined);
  const detailsRequest = useRef<AbortController | undefined>(undefined);
  const [module, setModule] = useState<ModuleModel>();
  const [features, setFeatures] = useState<ModuleDocument["features"]>();
  const [moduleName, setModuleName] = useState("...");
  const [version, setVersion] = useState("...");
  const [allVersions, setAllVersions] = useState<ModuleVersionItem[]>([]);
  const versionEdits = useRef(0);
  const menuId = useId();
  const manageButton = useRef<HTMLButtonElement>(null);
  const previousAction = useRef<ModuleAction | undefined>(undefined);
  const [menuOpen, setMenuOpen] = useState(false);
  const [requestedAction, setAction] = useState<ModuleAction>();
  const [vcsProvider, setVCSProvider] = useState<VcsType>();
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [details, setDetails] = useState<ModuleDetails | null>(null);
  const [detailsState, setDetailsState] = useState<DetailsState>("loading");
  const [submodules, setSubmodules] = useState<string[]>([]);
  const [submodule, setSubmodule] = useState("");
  const narrow = Grid.useBreakpoint().md === false;
  // Keep the chosen path visible while checking the contents of a replacement archive.
  const verifyingSubmodule = Boolean(submodule) && submodules.length === 0;
  const navigate = useNavigate();
  const { permissions, loading: checkingPermissions } = useOrgPermissions();
  const canManage = Boolean(!checkingPermissions && permissions.manageModule && orgid && id && module?.id === id);
  const supported = requestedAction === "share" || requestedAction === "preview" ? features?.[requestedAction] : true;
  const action = canManage && supported ? requestedAction : undefined;
  useEffect(() => {
    if (requestedAction && !action) setAction(undefined);
  }, [requestedAction, action]);

  // Ant renders the menu in a portal. Keep focus on the trigger when its dialog or menu closes.
  useEffect(() => {
    const trigger = manageButton.current;
    const menu = document.getElementById(menuId);
    if (!action && !menuOpen && (previousAction.current || menu?.contains(document.activeElement))) {
      trigger?.focus({ preventScroll: true });
    }
    previousAction.current = action;
    if (!menuOpen) return;
    const frame = requestAnimationFrame(() => {
      if (document.activeElement !== trigger) return;
      document
        .getElementById(menuId)
        ?.querySelector<HTMLElement>('[role="menuitem"]:not([aria-disabled="true"])')
        ?.focus({ preventScroll: true });
    });
    return () => cancelAnimationFrame(frame);
  }, [menuOpen, menuId, action]);

  const selectedVersion = allVersions.find((v) => v.version === version);
  const upgradeTo = useMemo(
    () => recommendedVersion(allVersions.filter((v) => !isPrerelease(v.version)))?.version,
    [allVersions]
  );
  // Keep the options stable when the selection changes so Ant Design can reuse its index.
  const versionOptions = useMemo(() => {
    const served = allVersions.filter((v) => v.status !== "removed");
    const removed = allVersions.filter((v) => v.status === "removed");
    return [...served, ...removed].map((v) => ({
      value: v.version,
      label: (v.previewBranch ? `${v.version} (private preview)` : versionLabel(v.version)) + versionStatusSuffix(v),
    }));
  }, [allVersions]);

  const saveVersionStatus = async (status: Required<VersionStatus>) => {
    if (action !== "status" || !selectedVersion) return;
    try {
      await axiosInstance.patch(
        `${modulePath}/version/${selectedVersion.id}`,
        { data: { type: "module_version", id: selectedVersion.id, attributes: status } },
        { headers: { "Content-Type": "application/vnd.api+json" } }
      );
      // Keep tag and commit metadata from a refresh that completed during the PATCH.
      // A different row can now occupy the same version, so match only by ID.
      versionEdits.current += 1;
      setAllVersions((current) => current.map((v) => (v.id === selectedVersion.id ? { ...v, ...status } : v)));
      const current = currentSelection.current;
      if (current?.item.id !== selectedVersion.id) return;
      if ((current.item.status === "removed") !== (status.status === "removed")) {
        showVersion(current.path, current.item.version, [{ ...current.item, ...status }]);
      }
      setAction((current) => (current === "status" ? undefined : current));
      message.success(versionStatusChangeMessage(selectedVersion.version, status, "module"));
    } catch (err) {
      if (currentSelection.current?.item.id === selectedVersion.id) {
        message.error("Failed to update version: " + getErrorMessage(err));
      }
    }
  };

  // Removed versions are no longer served by the registry, so there is nothing to load for them.
  const showVersion = (path: string, selected: string, versions: ModuleVersionItem[], preferredSubmodule = "") => {
    const item = versions.find((v) => v.version === selected);
    const previous = currentSelection.current?.item;
    const restoring = previous?.status === "removed" && previous.id === item?.id;
    if (previous && previous.id !== item?.id) {
      setAction((current) => (current === "status" ? undefined : current));
    }
    currentSelection.current = item ? { item, path } : undefined;
    setVersion(selected);
    setSubmodule(selected && item?.status !== "removed" ? preferredSubmodule : "");
    setSubmodules([]);
    if (!selected || item?.status === "removed" || !registryHost) {
      detailsRequest.current?.abort();
      setDetails(null);
      setDetailsState(!selected ? "pending" : item?.status === "removed" ? "removed" : "unconfigured");
      return;
    }
    loadModuleDetails(path, selected, { preferredSubmodule, restoring });
  };

  // A list requested before the publication is stale. A list requested afterwards
  // can already contain a withdrawal, even if the verification read finishes last.
  const beginPreviewVerification = () => {
    const edit = ++versionEdits.current;
    return (preview: ModuleVersionItem) => {
      if (edit === versionEdits.current) addPreview(preview);
    };
  };

  const addPreview = (preview: ModuleVersionItem) => {
    setAllVersions((current) =>
      [...current.filter((item) => item.version !== preview.version), preview].sort((a, b) =>
        compareDefaultVersions(a.version, b.version)
      )
    );
    const current = currentSelection.current;
    if (module && (!current || (current.item.version === preview.version && archiveChanged(preview, current.item)))) {
      showVersion(module.attributes.registryPath, preview.version, [preview]);
    }
  };

  const onSelectSubmodule = (name: string) => {
    setSubmodule(name);
    loadModuleDetails(module!.attributes.registryPath, version, { submodule: name });
  };

  const applySnapshot = ({ data, included, features }: ModuleDocument) => {
    if (data.id !== id) throw new Error("The module response does not match this page.");
    const resources = included ?? [];
    const versions = resources
      .filter((item) => item.type === "module_version")
      .filter((item) => isModuleVersion(item.attributes?.version))
      .map((item) => ({ id: item.id, ...item.attributes }))
      .sort((a, b) => compareDefaultVersions(a.version, b.version));
    setModule(data);
    setFeatures(features);
    setModuleName(data.attributes.name);
    setVCSProvider(resources.find((item) => item.type === "vcs")?.attributes.vcsType);
    setAllVersions(versions);
    return versions;
  };

  const refreshVersions = (document: ModuleDocument): CheckResult => {
    const versions = applySnapshot(document);
    versionEdits.current += 1;
    const { registryPath, lastRefreshError } = document.data.attributes;
    const current = versions.find((v) => v.version === version);
    if (!current || archiveChanged(current, selectedVersion) || registryPath !== module?.attributes.registryPath) {
      setAction((current) => (current === "status" ? undefined : current));
      showVersion(registryPath, current?.version ?? defaultVersion(versions), versions, current ? submodule : "");
    }
    if (lastRefreshError) return { failed: true, message: "Could not read versions from the repository." };

    const previous = new Map(allVersions.map((v) => [v.version, v]));
    const added = versions.filter((v) => v.status !== "removed" && !previous.has(v.version));
    if (added.length) {
      return {
        message: `Found ${added.length} new version${added.length === 1 ? "" : "s"}. The registry may take time to update.`,
        version: added[0].version,
      };
    }
    const changed =
      versions.length !== allVersions.length ||
      versions.some((v) => {
        const prior = previous.get(v.version);
        return (
          archiveChanged(v, prior) || v.status !== prior?.status || v.deprecationMessage !== prior?.deprecationMessage
        );
      });
    return { message: changed ? "Version list updated." : "No version changes." };
  };

  const onDelete = () => {
    if (action !== "delete") return;
    setAction(undefined);
    axiosInstance
      .delete(modulePath)
      .then(() => {
        message.success(`Module ${moduleName} deleted`);
        navigate(`/organizations/${orgid}/registry`);
      })
      .catch((error) => {
        message.error("Failed to delete module: " + getErrorMessage(error));
      });
  };

  useEffect(() => {
    const request = new AbortController();
    const { signal } = request;
    setLoading(true);
    setError(null);
    sessionStorage.setItem(ORGANIZATION_ARCHIVE, orgid);
    readModuleDocument(axiosInstance, modulePath, { signal }, "load")
      .then((data) => {
        if (signal.aborted) return;
        const versions = applySnapshot(data);
        showVersion(data.data.attributes.registryPath, defaultVersion(versions), versions);
      })
      .catch((err) => {
        if (!signal.aborted) setError(getErrorMessage(err));
      })
      .finally(() => {
        if (!signal.aborted) setLoading(false);
      });
    return () => {
      request.abort();
      currentSelection.current = undefined;
      detailsRequest.current?.abort();
    };
  }, [orgid, modulePath]);

  // The registry unpacks the module archive and parses the HCL; the browser only renders the result.
  const loadModuleDetails = (
    path: string,
    version: string,
    { submodule = "", preferredSubmodule = "", restoring = false } = {}
  ) => {
    detailsRequest.current?.abort();
    const request = new AbortController();
    detailsRequest.current = request;
    setDetails(null);
    setDetailsState(restoring ? "restoring" : "loading");
    let retry: ReturnType<typeof setTimeout>;
    request.signal.addEventListener("abort", () => clearTimeout(retry), { once: true });
    const read = (attempt: number) => {
      if (request.signal.aborted) return;
      axiosAuxiliary
        .get<ModuleDetails>(`${window._env_.REACT_APP_REGISTRY_URI}/terraform/modules/v1/${path}/${version}/details`, {
          signal: request.signal,
          auxClass: "module-details",
          params: submodule ? { submodule } : undefined,
        })
        .then((resp) => {
          if (request.signal.aborted) return;
          if (!submodule) {
            setSubmodules(resp.data.submodules);
            // A moved tag may have changed the archive. Restore the submodule only if it still exists.
            if (preferredSubmodule && resp.data.submodules.includes(preferredSubmodule)) {
              loadModuleDetails(path, version, { submodule: preferredSubmodule });
              return;
            }
            setSubmodule("");
          }
          setDetails(resp.data);
          setDetailsState("ready");
        })
        .catch((error) => {
          if (request.signal.aborted) return;
          const delay = RESTORE_RETRY_MS[attempt];
          if (restoring && error?.response?.status === 404 && delay) {
            retry = setTimeout(() => read(attempt + 1), delay);
          } else {
            setDetailsState("failed");
          }
        });
    };
    read(0);
  };

  const attributes = module?.attributes;
  const rootAddress = attributes && registryHost ? `${registryHost}/${attributes.registryPath}` : "";
  const address = rootAddress && submodule ? `${rootAddress}//modules/${submodule}` : rootAddress;
  const snippet = `module "${moduleBlockLabel(submodule || moduleName)}" {
  source  = "${address}"
  version = "${version}"

  # Set the required inputs here.
}`;
  const credentialsSnippet = `credentials "${registryHost}" {
  token = "<your API token>"
}`;
  const sourceUrl = fixSshURL(attributes?.source);
  const sourcePath = repositoryPath(sourceUrl);

  const copy = (text: string, what: string) =>
    copyValue(text).then(
      () => message.success(`${what} copied`),
      () => message.error(`Could not copy the ${what.toLowerCase()}`)
    );

  const tabContent = (render: (d: ModuleDetails) => React.ReactNode) =>
    detailsState === "ready" && details ? (
      render(details)
    ) : (
      <span className="registry-tab-empty">
        {UNAVAILABLE[detailsState as Exclude<DetailsState, "ready">]}
        {detailsState === "failed" && attributes && selectedVersion?.status !== "removed" && (
          <Button
            type="link"
            size="small"
            onClick={() =>
              loadModuleDetails(
                attributes.registryPath,
                version,
                verifyingSubmodule ? { preferredSubmodule: submodule } : { submodule }
              )
            }
          >
            Retry module details
          </Button>
        )}
      </span>
    );

  const submoduleSelect = submodules.length > 0 && (
    <Select
      aria-label="Submodule"
      className="registry-submodule"
      value={submodule}
      onChange={onSelectSubmodule}
      options={[
        { value: "", label: "Root module" },
        ...submodules.map((name) => ({ value: name, label: `modules/${name}` })),
      ]}
      showSearch
    />
  );

  const count = (label: string, items?: unknown[]) => (items?.length ? `${label} (${items.length})` : label);

  const unavailable = [];
  if (!features?.sync) unavailable.push("version checks");
  if (!features?.preview) unavailable.push("preview publishing");
  if (!features?.share) unavailable.push("sharing");

  return (
    <PageWrapper
      title={moduleName}
      showTitle={false}
      loading={loading}
      loadingText="Loading module..."
      error={error ? { title: error.includes("permission") ? "Access denied" : "Error", message: error } : undefined}
      breadcrumbs={[
        { label: organizationName, path: "/" },
        { label: "Registry", path: `/organizations/${orgid}/registry` },
        { label: moduleName, path: `/organizations/${orgid}/registry/${id}` },
      ]}
      width="reading"
    >
      {module && attributes && (
        <div className="registry-detail">
          <header className="registry-detail-header">
            <span className="registry-detail-logo" aria-hidden="true">
              {providerIcon(attributes.provider)}
            </span>
            <div className="registry-detail-title">
              <Typography.Title level={2}>{moduleName}</Typography.Title>
              {address && (
                <span className="registry-detail-address">
                  {renderRegistryAddress(address)}
                  <Button
                    type="text"
                    size="small"
                    icon={<CopyOutlined />}
                    aria-label="Copy module address"
                    disabled={verifyingSubmodule}
                    onClick={() => copy(address, "Module address")}
                  />
                </span>
              )}
            </div>
            <div className="registry-detail-actions registry-module-controls">
              <Select
                {...versionSelectProps}
                className="registry-detail-version"
                value={version || undefined}
                disabled={!versionOptions.length}
                placeholder="No versions"
                onChange={(v) => showVersion(attributes.registryPath, v, allVersions)}
                options={versionOptions}
              />
              <Dropdown
                open={menuOpen}
                onOpenChange={setMenuOpen}
                trigger={["click"]}
                menu={{
                  id: menuId,
                  onClick: ({ domEvent }) => {
                    // Enter opens the dialog on keydown. Consume it before the browser can click the focused Close button.
                    if (domEvent.type === "keydown") domEvent.preventDefault();
                  },
                  items: [
                    ...(canManage && features?.preview
                      ? [{ key: "preview", label: "Publish preview…", onClick: () => setAction("preview") }]
                      : []),
                    ...(canManage && selectedVersion
                      ? [
                          {
                            key: "status",
                            label: (
                              <span className="registry-module-status-label">Change status of version {version}…</span>
                            ),
                            onClick: () => setAction("status"),
                          },
                        ]
                      : []),
                    ...(canManage && features?.share
                      ? [
                          {
                            key: "share",
                            label: "Share module…",
                            icon: <ShareAltOutlined aria-hidden="true" />,
                            onClick: () => setAction("share"),
                          },
                        ]
                      : []),
                    ...(canManage && (features?.preview || selectedVersion || features?.share)
                      ? [{ type: "divider" as const }]
                      : []),
                    {
                      key: "delete",
                      danger: true,
                      icon: <DeleteOutlined aria-hidden="true" />,
                      disabled: !canManage,
                      label: canManage ? (
                        "Delete module"
                      ) : (
                        <Tooltip title="You need the Manage modules permission to delete this module." placement="left">
                          <span>Delete module</span>
                        </Tooltip>
                      ),
                      onClick: () => {
                        if (canManage) setAction("delete");
                      },
                    },
                  ],
                }}
              >
                <Button
                  ref={manageButton}
                  aria-haspopup="menu"
                  aria-expanded={menuOpen}
                  aria-controls={menuOpen ? menuId : undefined}
                  onKeyDown={(event) => {
                    if (event.key === "ArrowDown") {
                      event.preventDefault();
                      setMenuOpen(true);
                    }
                  }}
                  icon={<SettingOutlined aria-hidden="true" />}
                >
                  Manage module <DownOutlined aria-hidden="true" />
                </Button>
              </Dropdown>
            </div>
          </header>

          {canManage && unavailable.length > 0 && (
            <Typography.Paragraph className="registry-detail-description" role="note">
              Reload this page after the API upgrade to use {new Intl.ListFormat("en").format(unavailable)}.
            </Typography.Paragraph>
          )}

          {attributes.description && (
            <Typography.Paragraph type="secondary" className="registry-detail-description">
              {attributes.description}
            </Typography.Paragraph>
          )}

          {attributes.lastRefreshError && (
            <div className="registry-detail-alert">
              <Alert
                type="warning"
                showIcon
                title="Could not read versions from the repository"
                description={attributes.lastRefreshError}
              />
            </div>
          )}

          {selectedVersion && (
            <div className="registry-detail-alert">
              <VersionStatusAlert version={version} status={selectedVersion} upgradeTo={upgradeTo} />
            </div>
          )}

          <div className="registry-detail-layout">
            <div className="registry-detail-main">
              <section className="registry-section" aria-labelledby="module-usage">
                <Typography.Title level={3} id="module-usage">
                  Usage
                </Typography.Title>
                {!selectedVersion ? (
                  <Typography.Paragraph type="secondary">
                    No versions published. Push a matching version tag and{" "}
                    {features?.sync ? "check for new versions." : "reload once the version is indexed."}
                  </Typography.Paragraph>
                ) : selectedVersion.status === "removed" ? (
                  <Typography.Paragraph type="secondary">
                    Version {version} is no longer served by the registry.
                    {upgradeTo ? ` Use version ${upgradeTo} instead.` : ""}
                  </Typography.Paragraph>
                ) : !registryHost ? (
                  <Typography.Paragraph type="secondary">{REGISTRY_ADDRESS_MISSING}</Typography.Paragraph>
                ) : (
                  <>
                    <Typography.Paragraph type="secondary">
                      {selectedVersion.previewBranch
                        ? "Private preview. Use this exact version to stay pinned to the reviewed commit."
                        : isPrerelease(version)
                          ? "Prerelease. Keep the exact version below when testing this module."
                          : "Add this block to your configuration and set the module’s inputs."}
                      {selectedVersion?.status === "deprecated" && upgradeTo && upgradeTo !== version
                        ? ` Version ${version} is deprecated; consider version ${upgradeTo}.`
                        : ""}
                    </Typography.Paragraph>
                    {verifyingSubmodule && (
                      <Typography.Paragraph type="secondary">
                        {detailsState === "failed"
                          ? "Retry module details to confirm the submodule before copying."
                          : "Checking the selected submodule…"}
                      </Typography.Paragraph>
                    )}
                    <pre className="registry-snippet">{snippet}</pre>
                    <Button
                      type="primary"
                      icon={<CopyOutlined aria-hidden="true" />}
                      disabled={verifyingSubmodule}
                      onClick={() => copy(snippet, "Configuration")}
                    >
                      Copy configuration
                    </Button>
                    <details className="registry-hint">
                      <summary>Using the module from the CLI</summary>
                      <p>
                        Add an API token for {registryHost} to your CLI configuration file (.terraformrc or
                        terraform.rc):
                      </p>
                      <pre className="registry-snippet registry-snippet-small">{credentialsSnippet}</pre>
                    </details>
                  </>
                )}
              </section>

              <section className="registry-section" hidden={!registryHost}>
                {narrow && submoduleSelect}
                <Tabs
                  className="registry-tabs"
                  defaultActiveKey="readme"
                  tabBarExtraContent={!narrow && submoduleSelect}
                  items={[
                    {
                      key: "readme",
                      label: "Readme",
                      children: tabContent((d) =>
                        d.readme ? (
                          <div className="registry-readme">
                            <Suspense fallback={<LoadingFallback />}>
                              <Markdown>{d.readme}</Markdown>
                            </Suspense>
                          </div>
                        ) : (
                          <span className="registry-tab-empty">This module has no README.</span>
                        )
                      ),
                    },
                    {
                      key: "inputs",
                      label: count("Inputs", details?.variables),
                      children: tabContent((d) =>
                        d.variables.length ? (
                          <>
                            <p className="registry-tab-intro">Set these variables in the module block.</p>
                            <Table
                              className="registry-table"
                              size="small"
                              tableLayout="fixed"
                              rowKey="name"
                              dataSource={d.variables}
                              pagination={{ pageSize: 50, hideOnSinglePage: true, showSizeChanger: false }}
                              columns={[
                                {
                                  title: "Name",
                                  dataIndex: "name",
                                  width: "28%",
                                  render: (name: string) => (
                                    <Typography.Text copyable className="registry-mono">
                                      {name}
                                    </Typography.Text>
                                  ),
                                },
                                { title: "Type", dataIndex: "type", width: "20%", render: machineValue },
                                { title: "Description", dataIndex: "description" },
                                { title: "Default", dataIndex: "defaultValue", width: "20%", render: machineValue },
                              ]}
                            />
                          </>
                        ) : (
                          <span className="registry-tab-empty">This module has no inputs.</span>
                        )
                      ),
                    },
                    {
                      key: "outputs",
                      label: count("Outputs", details?.outputs),
                      children: tabContent((d) =>
                        d.outputs.length ? (
                          <>
                            <p className="registry-tab-intro">This module returns these outputs.</p>
                            <Table
                              className="registry-table"
                              size="small"
                              tableLayout="fixed"
                              rowKey="name"
                              dataSource={d.outputs}
                              pagination={{ pageSize: 50, hideOnSinglePage: true, showSizeChanger: false }}
                              columns={[
                                {
                                  title: "Name",
                                  dataIndex: "name",
                                  width: "35%",
                                  render: (name: string) => (
                                    <Typography.Text copyable className="registry-mono">
                                      {name}
                                    </Typography.Text>
                                  ),
                                },
                                { title: "Description", dataIndex: "description" },
                              ]}
                            />
                          </>
                        ) : (
                          <span className="registry-tab-empty">This module has no outputs.</span>
                        )
                      ),
                    },
                    {
                      key: "resources",
                      label: count("Resources", details?.resources),
                      children: tabContent((d) =>
                        d.resources.length ? (
                          <>
                            <p className="registry-tab-intro">This module can create these resources.</p>
                            <Table
                              className="registry-table"
                              size="small"
                              tableLayout="fixed"
                              rowKey={(r) => `${r.type}.${r.name}`}
                              dataSource={d.resources}
                              pagination={{ pageSize: 50, hideOnSinglePage: true, showSizeChanger: false }}
                              columns={[
                                { title: "Type", dataIndex: "type", render: machineValue },
                                { title: "Name", dataIndex: "name", render: machineValue },
                              ]}
                            />
                          </>
                        ) : (
                          <span className="registry-tab-empty">This module defines no resources.</span>
                        )
                      ),
                    },
                  ]}
                />
              </section>
            </div>

            <aside className="registry-rail" aria-label="Module details">
              <ul className="registry-rail-facts">
                <li>
                  <span className="registry-rail-label">Version</span>
                  <code>{version || "Pending"}</code>
                </li>
                {selectedVersion?.gitTag && (
                  <li>
                    <span className="registry-rail-label">Git tag</span>
                    <code>{selectedVersion.gitTag}</code>
                  </li>
                )}
                {selectedVersion?.previewBranch && (
                  <li>
                    <span className="registry-rail-label">Preview branch</span>
                    <code>{selectedVersion.previewBranch}</code>
                  </li>
                )}
                {selectedVersion?.commit && (
                  <li>
                    <span className="registry-rail-label">Commit</span>
                    <code title={selectedVersion.commit}>
                      {selectedVersion.previewBranch ? selectedVersion.commit : selectedVersion.commit.slice(0, 12)}
                    </code>
                  </li>
                )}
                {selectedVersion?.previewSha256 && (
                  <li>
                    <span className="registry-rail-label">SHA-256</span>
                    <code>{selectedVersion.previewSha256}</code>
                  </li>
                )}
                <li>
                  <span className="registry-rail-label">Provider</span>
                  <code>{attributes.provider}</code>
                </li>
                {attributes.source && (
                  <li>
                    <span className="registry-rail-label">Source</span>
                    <span className="registry-rail-source">
                      <VcsLogo type={vcsProvider} />
                      {sourcePath ? (
                        <a href={sourceUrl} target="_blank" rel="noopener noreferrer">
                          {sourcePath}
                        </a>
                      ) : (
                        <code>{attributes.source}</code>
                      )}
                    </span>
                  </li>
                )}
                {attributes.folder && (
                  <li>
                    <span className="registry-rail-label">Folder</span>
                    <code>{attributes.folder}</code>
                  </li>
                )}
                {attributes.tagPrefix && (
                  <li>
                    <span className="registry-rail-label">Tag prefix</span>
                    <code>{attributes.tagPrefix}</code>
                  </li>
                )}
                <li>
                  <span className="registry-rail-label">Downloads</span>
                  <span>{formatCount(attributes.downloadQuantity ?? 0)}</span>
                </li>
                <li>
                  <span className="registry-rail-label">Versions</span>
                  <span>{allVersions.length}</span>
                </li>
                {features?.sync && (
                  <li>
                    <span className="registry-rail-label">Last checked</span>
                    <span title={attributes.lastRefresh ?? undefined}>
                      {attributes.lastRefresh ? relativeTime(attributes.lastRefresh) : "Not yet"}
                    </span>
                    {canManage && (
                      <ModuleVersionCheck
                        versionEdits={versionEdits}
                        path={modulePath}
                        selected={version}
                        lastRevision={attributes.refreshRevision}
                        onView={(v) => showVersion(attributes.registryPath, v, allVersions)}
                        onRefresh={refreshVersions}
                      />
                    )}
                  </li>
                )}
                {(attributes.updatedDate || attributes.createdDate) && (
                  <li>
                    <span className="registry-rail-label">{attributes.updatedDate ? "Updated" : "Published"}</span>
                    <span title={attributes.updatedDate ?? attributes.createdDate}>
                      {relativeTime(attributes.updatedDate ?? attributes.createdDate)}
                    </span>
                  </li>
                )}
              </ul>
            </aside>
          </div>
        </div>
      )}
      {action === "preview" && module && (
        <PublishPreviewModal
          module={module}
          versions={allVersions}
          organizationId={orgid}
          organizationName={organizationName}
          onClose={() => setAction(undefined)}
          onPublished={beginPreviewVerification}
          onCopy={(text) => copy(text, "Configuration")}
        />
      )}
      {selectedVersion && (
        <VersionStatusModal
          open={action === "status"}
          version={selectedVersion.version}
          kind="module"
          status={selectedVersion}
          onCancel={() => setAction(undefined)}
          onSave={saveVersionStatus}
        />
      )}
      {action === "share" && module && (
        <ShareModuleDrawer
          organizationId={orgid}
          module={module}
          versions={allVersions}
          onCopy={(text) => copy(text, "Configuration")}
          onClose={() => setAction(undefined)}
        />
      )}
      <DeleteConfirmationModal
        open={action === "delete"}
        title="Delete module"
        okText="Delete module"
        confirmValue={moduleName}
        message={
          <>
            This permanently deletes the <strong>{moduleName}</strong> module
            {allVersions.length === 1 && " and its only version"}
            {allVersions.length > 1 && ` and all ${allVersions.length} versions`} from the {organizationName} registry.
            Configurations that use {rootAddress ? <code>{rootAddress}</code> : "this module"} will fail when they next
            download it. This cannot be undone.
          </>
        }
        onConfirm={onDelete}
        onCancel={() => setAction(undefined)}
      />
    </PageWrapper>
  );
};

function fixSshURL(source: string | undefined): string {
  if (!source) return "";
  if (source.startsWith("git@")) {
    return source.replace(":", "/").replace("git@", "https://");
  } else {
    return source;
  }
}

// "https://github.com/owner/repo.git" -> "owner/repo"; empty when the source is not a URL.
function repositoryPath(url: string): string {
  try {
    return new URL(url).pathname.replace(/\.git$/, "").substring(1);
  } catch {
    return "";
  }
}

function archiveChanged(version: ModuleVersionItem, previous?: ModuleVersionItem): boolean {
  return (
    !previous ||
    version.id !== previous.id ||
    version.commit !== previous.commit ||
    version.gitTag !== previous.gitTag ||
    (version.status === "removed") !== (previous.status === "removed")
  );
}

// A prior API may still name a removed or preview version as latest. Use the current rows.
function defaultVersion(versions: ModuleVersionItem[]): string {
  return (versions.find((v) => v.status !== "removed") ?? versions[0])?.version ?? "";
}
