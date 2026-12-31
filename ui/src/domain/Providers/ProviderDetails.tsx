import {
  CloudServerOutlined,
  CopyOutlined,
  DeleteOutlined,
  CloudUploadOutlined,
  DownOutlined,
  ExportOutlined,
  ReadOutlined,
  SettingOutlined,
} from "@ant-design/icons";
import { Button, Dropdown, message, Select, Tooltip, Typography } from "antd";
import { useCallback, useEffect, useRef, useState } from "react";
import { Link, useNavigate, useParams } from "react-router-dom";
import PageWrapper from "@/components/layout/PageWrapper/PageWrapper";
import DeleteConfirmationModal from "@/components/modals/DeleteConfirmationModal/DeleteConfirmationModal";
import { copyValue } from "@/modules/utils/clipboard";
import { getErrorMessage } from "@/config/axiosConfig";
import { useAbortController } from "@/hooks/useAbortableFetch";
import { ORGANIZATION_ARCHIVE } from "../../config/actionTypes";
import VersionStatusModal, {
  recommendedVersion,
  VersionStatus,
  VersionStatusAlert,
  versionStatusChangeMessage,
  versionStatusSuffix,
} from "@/components/modals/VersionStatusModal";
import { useOrgPermissions } from "@/modules/permissions/useOrgPermissions";
import {
  isPrerelease,
  parseProviderDescription,
  renderRegistryAddress,
  versionLabel,
  versionSelectProps,
} from "../Modules/registryHelpers";
import {
  deleteHostedProvider,
  deleteImplementation,
  deleteProviderCascade,
  deleteVersion,
  getProvider,
  updateVersionProtocols,
  updateVersionStatus,
} from "./providerService";
import { providerConfiguration } from "./providerConfiguration";
import { ProviderModel } from "./types";
import {
  isInstallableVersion,
  isProviderVersion,
  isPublishedVersion,
  preferredProviderVersion,
  PlatformInfo,
  readVersions,
  VersionInfo,
} from "./versionInfo";
import { buildDocsPath } from "./docs/docsNav";
import { CustomProviderTag } from "./CustomProviderTag";
import HostedVersionsTable from "./components/HostedVersionsTable";
import ProviderActivity from "./components/ProviderActivity";
import PublishVersionDrawer from "./components/PublishVersionDrawer";
import UploadDocumentationModal from "./components/UploadDocumentationModal";
import VersionProtocolsModal from "./components/VersionProtocolsModal";
import "../Modules/Module.css";
import "./HostedProvider.css";

type Props = {
  organizationName: string;
};

type Params = {
  orgid: string;
  providerid: string;
};

export const ProviderDetails = ({ organizationName }: Props) => {
  const { orgid, providerid } = useParams<Params>();
  if (!orgid || !providerid) return null;
  // Keep open drawers, version selection and pending reads scoped to this provider.
  return (
    <ProviderPage
      key={`${orgid}/${providerid}`}
      orgid={orgid}
      providerid={providerid}
      organizationName={organizationName}
    />
  );
};

const ProviderPage = ({ organizationName, orgid, providerid }: Props & Params) => {
  const navigate = useNavigate();
  const [copyNotice, copyContext] = message.useMessage();
  const [provider, setProvider] = useState<ProviderModel | null>(null);
  const [versions, setVersions] = useState<VersionInfo[]>([]);
  const [selectedVersion, setSelectedVersion] = useState<string>("");
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string>();
  const [deleting, setDeleting] = useState(false);
  const [deleteOpen, setDeleteOpen] = useState(false);
  const [statusTarget, setStatusTarget] = useState<VersionInfo | null>(null);
  // Hosted providers: the drawer is open when set; `version` is set for "Add platform".
  const [publishTarget, setPublishTarget] = useState<{ version?: VersionInfo } | null>(null);
  const [docsTarget, setDocsTarget] = useState<VersionInfo | null>(null);
  const [protocolsTarget, setProtocolsTarget] = useState<VersionInfo | null>(null);
  const [deleteVersionTarget, setDeleteVersionTarget] = useState<VersionInfo | null>(null);
  const [deletePlatformTarget, setDeletePlatformTarget] = useState<{
    version: VersionInfo;
    platform: PlatformInfo;
  } | null>(null);
  const [activityKey, setActivityKey] = useState(0);
  const { permissions } = useOrgPermissions();
  const { getSignal } = useAbortController();
  const mounted = useRef(false);

  const load = useCallback(
    (initial: boolean) => {
      // A completed write can request a refresh after navigation or while an older read is pending.
      if (!mounted.current) return;
      const signal = getSignal();
      if (initial) {
        setLoading(true);
        setError(undefined);
      }
      return getProvider(orgid, providerid, { background: !initial, signal })
        .then((response) => {
          if (signal.aborted) return;
          // Read the versions first: a response that cannot be read then shows the error, not a half-set page.
          const versionList = readVersions(response.included);
          setProvider(response.data);
          setVersions(versionList);
          setSelectedVersion((current) => {
            if (!initial && versionList.some((v) => v.versionNumber === current)) return current;
            const preferred =
              preferredProviderVersion(response.data.attributes, versionList) ??
              recommendedVersion(versionList) ??
              versionList[0];
            return preferred?.versionNumber ?? "";
          });
          if (!initial) setActivityKey((key) => key + 1);
        })
        .catch((error) => {
          if (signal.aborted) return;
          if (initial) setError("Failed to load provider details: " + getErrorMessage(error));
          else message.error("Failed to reload the provider: " + getErrorMessage(error));
        })
        .finally(() => initial && !signal.aborted && setLoading(false));
    },
    [orgid, providerid, getSignal]
  );

  // Load provider data
  useEffect(() => {
    mounted.current = true;
    sessionStorage.setItem(ORGANIZATION_ARCHIVE, orgid);
    load(true);
    return () => {
      mounted.current = false;
    };
  }, [orgid, providerid, load]);

  const reload = () => load(false);
  const hosted = !!provider?.attributes.hosted;
  const imported = !!provider?.attributes.imported;
  const providerName = provider?.attributes.name || "";
  const namespace = provider?.attributes.registryNamespace || "";
  const { text: description, source } = parseProviderDescription(provider?.attributes.description);

  const handleDelete = useCallback(() => {
    if (!orgid || !providerid) return;
    setDeleting(true);
    (hosted ? deleteHostedProvider(orgid, providerid) : deleteProviderCascade(orgid, providerid))
      .then(() => {
        message.success(`Provider ${providerName} deleted`);
        navigate(`/organizations/${orgid}/registry?tab=providers`);
      })
      .catch((error) => {
        console.error("Error deleting provider:", error);
        message.error("Failed to delete provider: " + getErrorMessage(error));
      })
      .finally(() => setDeleting(false));
  }, [orgid, providerid, providerName, navigate, hosted]);

  const selected = versions.find((v) => v.versionNumber === selectedVersion);
  const upgradeTo = recommendedVersion(
    versions.filter((v) => !isPrerelease(v.versionNumber) && isInstallableVersion({ hosted, imported }, v))
  )?.versionNumber;
  // Removed versions go last, as in the version menus elsewhere.
  const versionOptions = [
    ...versions.filter((v) => v.status !== "removed"),
    ...versions.filter((v) => v.status === "removed"),
  ].map((v) => ({
    value: v.versionNumber,
    label:
      versionLabel(v.versionNumber) +
      versionStatusSuffix(v) +
      ((imported || hosted) && v.status !== "removed" && !v.platforms.length ? " (no platforms)" : ""),
  }));

  const saveVersionStatus = async (status: Required<VersionStatus>) => {
    const target = statusTarget;
    if (!orgid || !providerid || !target) return;
    try {
      await updateVersionStatus(orgid, providerid, target.id, status);
      setVersions((list) => list.map((v) => (v.id === target.id ? { ...v, ...status } : v)));
      setStatusTarget(null);
      setActivityKey((key) => key + 1);
      message.success(versionStatusChangeMessage(target.versionNumber, status, "provider"));
    } catch (error) {
      message.error("Failed to update version: " + getErrorMessage(error));
    }
  };

  const saveProtocols = async (protocols: string) => {
    const target = protocolsTarget;
    if (!orgid || !providerid || !target) return;
    try {
      await updateVersionProtocols(orgid, providerid, target.id, protocols);
      setVersions((list) => list.map((v) => (v.id === target.id ? { ...v, protocols } : v)));
      setProtocolsTarget(null);
      message.success(`Protocol versions of ${target.versionNumber} set to ${protocols}`);
    } catch (error) {
      message.error("Failed to update the protocol versions: " + getErrorMessage(error));
    }
  };

  const removeVersion = async (target: VersionInfo) => {
    if (!orgid || !providerid) return;
    try {
      await deleteVersion(orgid, providerid, target.id);
      message.success(`Version ${target.versionNumber} deleted`);
      reload();
    } catch (error) {
      message.error("Failed to delete the version: " + getErrorMessage(error));
    }
  };

  const removePlatform = async ({ version, platform }: { version: VersionInfo; platform: PlatformInfo }) => {
    if (!orgid || !providerid) return;
    try {
      await deleteImplementation(orgid, providerid, version.id, platform.id);
      message.success(`Platform ${platform.os}/${platform.arch} of version ${version.versionNumber} deleted`);
      reload();
    } catch (error) {
      message.error("Failed to delete the platform: " + getErrorMessage(error));
    }
  };

  const configuration = providerConfiguration(organizationName, providerName, selectedVersion);

  const copy = (text: string, what: string) =>
    copyValue(text).then(
      () => copyNotice.success({ key: "copy", content: `${what} copied` }),
      () => copyNotice.error({ key: "copy", content: `Could not copy the ${what.toLowerCase()}` })
    );

  return (
    <PageWrapper
      title={providerName || "Provider"}
      showTitle={false}
      loading={loading}
      loadingText="Loading provider..."
      error={error}
      breadcrumbs={[
        { label: organizationName, path: "/" },
        { label: "Registry", path: `/organizations/${orgid}/registry` },
        { label: "Providers", path: `/organizations/${orgid}/registry?tab=providers` },
        { label: providerName || "...", path: `/organizations/${orgid}/registry/providers/${providerid}` },
      ]}
      width="reading"
    >
      {copyContext}
      {provider && (
        <div className="registry-detail">
          <header className="registry-detail-header">
            <span className="registry-detail-logo" aria-hidden="true">
              <CloudServerOutlined />
            </span>
            <div className="registry-detail-title">
              <Typography.Title level={2}>
                {providerName}
                {hosted && <CustomProviderTag />}
              </Typography.Title>
              {configuration && (
                <span className="registry-detail-address">
                  {renderRegistryAddress(configuration.address)}
                  <Button
                    type="text"
                    size="small"
                    icon={<CopyOutlined />}
                    aria-label="Copy provider address"
                    onClick={() => copy(configuration.address, "Provider address")}
                  />
                </span>
              )}
            </div>
            <div className="registry-detail-actions">
              {hosted && (
                <Tooltip
                  title={
                    permissions.manageProvider ? undefined : "You need the Manage providers permission to publish."
                  }
                >
                  <Button
                    type="primary"
                    icon={<CloudUploadOutlined />}
                    disabled={!permissions.manageProvider}
                    onClick={() => setPublishTarget({})}
                  >
                    Publish version
                  </Button>
                </Tooltip>
              )}
              {versions.length > 0 && (
                <Select
                  {...versionSelectProps}
                  className="registry-detail-version"
                  value={selectedVersion}
                  onChange={setSelectedVersion}
                  options={versionOptions}
                />
              )}
              <Dropdown
                trigger={["click"]}
                menu={{
                  items: [
                    ...(permissions.manageProvider && selected
                      ? [
                          {
                            key: "versionStatus",
                            label: `Change status of version ${selectedVersion}…`,
                            onClick: () => setStatusTarget(selected),
                          },
                          { type: "divider" as const },
                        ]
                      : []),
                    {
                      key: "delete",
                      danger: true,
                      icon: <DeleteOutlined />,
                      disabled: !permissions.manageProvider,
                      label: permissions.manageProvider ? (
                        "Delete provider"
                      ) : (
                        <Tooltip
                          title="You need the Manage providers permission to delete this provider."
                          placement="left"
                        >
                          <span>Delete provider</span>
                        </Tooltip>
                      ),
                      onClick: () => setDeleteOpen(true),
                    },
                  ],
                }}
              >
                <Button icon={<SettingOutlined />} loading={deleting}>
                  Manage provider <DownOutlined />
                </Button>
              </Dropdown>
            </div>
          </header>

          {description && (
            <Typography.Paragraph type="secondary" className="registry-detail-description">
              {description}
            </Typography.Paragraph>
          )}

          {selected && (
            <div className="registry-detail-alert">
              <VersionStatusAlert version={selected.versionNumber} status={selected} upgradeTo={upgradeTo} />
            </div>
          )}

          <div className="registry-detail-layout">
            <div className="registry-detail-main">
              <section className="registry-section" aria-labelledby="provider-usage">
                <Typography.Title level={3} id="provider-usage">
                  Usage
                </Typography.Title>
                {!configuration ? (
                  <Typography.Paragraph type="secondary" role="status">
                    The provider address will appear once the organization name loads.
                  </Typography.Paragraph>
                ) : selected?.status === "removed" ? (
                  <Typography.Paragraph type="secondary">
                    Version {selected.versionNumber} is no longer served by the registry.
                    {upgradeTo ? ` Use version ${upgradeTo} instead.` : ""}
                  </Typography.Paragraph>
                ) : selected && !isProviderVersion(selectedVersion) ? (
                  <Typography.Paragraph type="secondary">
                    This version is not a valid provider release.
                    {upgradeTo ? ` Use version ${upgradeTo} instead.` : ""}
                  </Typography.Paragraph>
                ) : (imported || (hosted && selected?.verified)) && !selected?.platforms.length ? (
                  <Typography.Paragraph type="secondary">
                    No platform packages are available for this version yet.
                    {upgradeTo ? ` Use version ${upgradeTo} instead.` : ""}
                  </Typography.Paragraph>
                ) : hosted && (!selected || !isPublishedVersion(selected)) ? (
                  <Typography.Paragraph type="secondary">
                    This version is not published. Verify the signature and upload at least one platform package.
                  </Typography.Paragraph>
                ) : (
                  <>
                    <Typography.Paragraph type="secondary">
                      {isPrerelease(selectedVersion)
                        ? "Prerelease. Keep this exact version and review the provider lock file after running "
                        : "Add this block to your configuration and run "}
                      <code className="registry-mono">terraform init</code>.
                      {selected?.status === "deprecated" && upgradeTo && upgradeTo !== selected.versionNumber
                        ? ` Version ${selected.versionNumber} is deprecated; consider version ${upgradeTo}.`
                        : ""}
                    </Typography.Paragraph>
                    <pre className="registry-snippet">{configuration.snippet}</pre>
                    <Button
                      type="primary"
                      icon={<CopyOutlined aria-hidden="true" />}
                      onClick={() => copy(configuration.snippet, "Configuration")}
                    >
                      Copy configuration
                    </Button>
                  </>
                )}
              </section>
              {hosted && (
                <>
                  <section className="registry-section" aria-labelledby="provider-versions">
                    <Typography.Title level={3} id="provider-versions">
                      Versions
                    </Typography.Title>
                    {versions.length === 0 ? (
                      <Typography.Paragraph type="secondary">
                        No version has been published yet. Choose Publish version and select the release files, or
                        publish from a release pipeline.
                      </Typography.Paragraph>
                    ) : (
                      <HostedVersionsTable
                        versions={versions}
                        canManage={permissions.manageProvider}
                        onAddPlatform={(version) => setPublishTarget({ version })}
                        onUploadDocumentation={setDocsTarget}
                        onChangeStatus={setStatusTarget}
                        onEditProtocols={setProtocolsTarget}
                        onDeleteVersion={setDeleteVersionTarget}
                        onDeletePlatform={(version, platform) => setDeletePlatformTarget({ version, platform })}
                      />
                    )}
                  </section>
                  {orgid && (
                    <section className="registry-section" aria-labelledby="provider-activity">
                      <Typography.Title level={3} id="provider-activity">
                        Activity
                      </Typography.Title>
                      <ProviderActivity orgId={orgid} providerName={providerName} refreshKey={activityKey} />
                    </section>
                  )}
                </>
              )}
            </div>

            <aside className="registry-rail" aria-label="Provider details">
              <ul className="registry-rail-facts">
                {selected && (
                  <li>
                    <span className="registry-rail-label">Version</span>
                    <code>{selected.versionNumber}</code>
                  </li>
                )}
                {selected?.protocols && (
                  <li>
                    <span className="registry-rail-label">Protocols</span>
                    <code>{selected.protocols}</code>
                  </li>
                )}
                {namespace && (
                  <li>
                    <span className="registry-rail-label">Namespace</span>
                    <span>{namespace}</span>
                  </li>
                )}
                {source && (
                  <li>
                    <span className="registry-rail-label">Source</span>
                    <a href={source.url} target="_blank" rel="noopener noreferrer">
                      {source.label}
                    </a>
                  </li>
                )}
                <li>
                  <span className="registry-rail-label">Versions</span>
                  <span>{versions.length}</span>
                </li>
              </ul>
              <section className="registry-rail-section" aria-labelledby="provider-links">
                <Typography.Title level={3} id="provider-links">
                  Helpful links
                </Typography.Title>
                <ul className="registry-rail-links">
                  {hosted && orgid && providerid && (
                    <li>
                      <Link to={buildDocsPath(orgid, providerid, selectedVersion || undefined)}>
                        <ReadOutlined aria-hidden="true" /> Documentation
                      </Link>
                    </li>
                  )}
                  {!hosted && namespace && providerName && (
                    <li>
                      <a
                        href={`https://registry.terraform.io/providers/${namespace}/${providerName}/latest/docs`}
                        target="_blank"
                        rel="noopener noreferrer"
                      >
                        Provider documentation <ExportOutlined aria-label="opens in a new tab" />
                      </a>
                    </li>
                  )}
                  <li>
                    <a
                      href="https://www.terraform.io/docs/language/providers/configuration.html"
                      target="_blank"
                      rel="noopener noreferrer"
                    >
                      Using providers <ExportOutlined aria-label="opens in a new tab" />
                    </a>
                  </li>
                  {source && (
                    <li>
                      <a href={`${source.url}/issues`} target="_blank" rel="noopener noreferrer">
                        Report an issue <ExportOutlined aria-label="opens in a new tab" />
                      </a>
                    </li>
                  )}
                </ul>
              </section>
            </aside>
          </div>
        </div>
      )}
      {statusTarget && (
        <VersionStatusModal
          open
          version={statusTarget.versionNumber}
          kind="provider"
          status={statusTarget}
          onCancel={() => setStatusTarget(null)}
          onSave={saveVersionStatus}
        />
      )}
      {hosted && orgid && providerid && (
        <>
          <PublishVersionDrawer
            open={publishTarget !== null}
            orgId={orgid}
            organizationName={organizationName}
            providerId={providerid}
            providerName={providerName}
            version={publishTarget?.version}
            onClose={() => setPublishTarget(null)}
            onPublished={reload}
          />
          {docsTarget && (
            <UploadDocumentationModal
              open
              orgId={orgid}
              organizationName={organizationName}
              providerId={providerid}
              providerName={providerName}
              version={docsTarget}
              canManage={permissions.manageProvider}
              onClose={() => setDocsTarget(null)}
              onChanged={reload}
            />
          )}
          {protocolsTarget && (
            <VersionProtocolsModal
              open
              version={protocolsTarget.versionNumber}
              protocols={protocolsTarget.protocols}
              onCancel={() => setProtocolsTarget(null)}
              onSave={saveProtocols}
            />
          )}
          <DeleteConfirmationModal
            open={deleteVersionTarget !== null}
            title="Delete version"
            okText="Delete version"
            confirmValue={deleteVersionTarget?.versionNumber ?? ""}
            message={
              <>
                This deletes version <strong>{deleteVersionTarget?.versionNumber}</strong> with its packages, checksums
                file, signature, and documentation. Workspaces that use this version will fail at <code>init</code>;
                consider deprecating it first. If this version number is published again with different content,
                configurations whose lock file recorded the old checksums fail until they update their lock file (
                <code>terraform init -upgrade</code>).
              </>
            }
            onConfirm={() => {
              if (deleteVersionTarget) removeVersion(deleteVersionTarget);
              setDeleteVersionTarget(null);
            }}
            onCancel={() => setDeleteVersionTarget(null)}
          />
          <DeleteConfirmationModal
            open={deletePlatformTarget !== null}
            title="Delete platform"
            okText="Delete platform"
            message={
              <>
                This stops offering{" "}
                <strong>
                  {deletePlatformTarget?.platform.os}/{deletePlatformTarget?.platform.arch}
                </strong>{" "}
                of version {deletePlatformTarget?.version.versionNumber}. Workspaces on that platform that use this
                version will fail at <code>init</code>. Uploading the same package again offers it again.
              </>
            }
            onConfirm={() => {
              if (deletePlatformTarget) removePlatform(deletePlatformTarget);
              setDeletePlatformTarget(null);
            }}
            onCancel={() => setDeletePlatformTarget(null)}
          />
        </>
      )}
      <DeleteConfirmationModal
        open={deleteOpen}
        title="Delete provider"
        okText="Delete provider"
        confirmValue={providerName}
        message={
          <>
            This permanently deletes <strong>{providerName}</strong> and all {versions.length} of its versions from the{" "}
            {organizationName} registry. Configurations that require{" "}
            <code>{configuration?.address ?? providerName}</code> fail on their next init.
            {hosted
              ? " Its uploaded files and documentation are deleted too. This cannot be undone."
              : provider?.attributes.imported
                ? " You can add it again from the public registry."
                : " This cannot be undone."}
          </>
        }
        onConfirm={() => {
          setDeleteOpen(false);
          handleDelete();
        }}
        onCancel={() => setDeleteOpen(false)}
      />
    </PageWrapper>
  );
};
