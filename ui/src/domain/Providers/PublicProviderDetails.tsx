import { CheckCircleOutlined, CloudOutlined, CopyOutlined, ExportOutlined, PlusOutlined } from "@ant-design/icons";
import { Alert, Button, Modal, Select, Tag, Tooltip, Typography, message } from "antd";
import { useEffect, useMemo, useRef, useState } from "react";
import { useLocation, useNavigate, useParams } from "react-router-dom";
import PageWrapper from "@/components/layout/PageWrapper/PageWrapper";
import { LinkButton } from "@/components/navigation/LinkButton";
import { copyValue } from "@/modules/utils/clipboard";
import { relativeTime } from "@/modules/utils/dates";
import { formatCount } from "@/modules/utils/formatCount";
import { useOrgPermissions } from "@/modules/permissions/useOrgPermissions";
import { compareDefaultVersions, isPrerelease, versionLabel, versionSelectProps } from "../Modules/registryHelpers";
import { providerAddressHint, providerConfiguration } from "./providerConfiguration";
import {
  getProviderVersions,
  getPublicProvider,
  importPlatforms,
  importProvider,
  listProvidersForImport,
  UnconfirmedImport,
} from "./providerService";
import { ProviderModel, TerraformRegistryProviderDetails, TerraformRegistryProviderVersions } from "./types";
import { isProviderVersion } from "./versionInfo";
import "../Modules/Module.css";
import "./PublicProviderDetails.css";

type Props = {
  organizationName: string;
};

type Params = {
  orgid: string;
  namespace: string;
  name: string;
};

export const PublicProviderDetails = ({ organizationName }: Props) => {
  const { orgid, namespace, name } = useParams<Params>();
  const navigate = useNavigate();
  const location = useLocation();
  const { permissions } = useOrgPermissions();
  const [copyNotice, copyContext] = message.useMessage();

  const [latest, setLatest] = useState<TerraformRegistryProviderDetails>();
  const [details, setDetails] = useState<TerraformRegistryProviderDetails>();
  const [versions, setVersions] = useState<TerraformRegistryProviderVersions>();
  const [selectedVersion, setSelectedVersion] = useState<string>();
  const [existingProviderId, setExistingProviderId] = useState<string>();
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string>();
  const [confirmOpen, setConfirmOpen] = useState(false);
  const [importing, setImporting] = useState(false);
  const [importError, setImportError] = useState<string>();
  const pending = useRef<symbol | null>(null);

  useEffect(() => {
    if (!orgid || !namespace || !name) return;
    let stale = false;
    setLoading(true);
    setError(undefined);
    setConfirmOpen(false);
    setImporting(false);
    setImportError(undefined);
    Promise.all([
      getPublicProvider(namespace, name),
      getProviderVersions(namespace, name),
      // The page still works for users who cannot list the organization's providers.
      listProvidersForImport(orgid).catch(() => ({ data: [] as ProviderModel[] })),
    ])
      .then(([provider, versionData, existing]) => {
        if (stale) return;
        setLatest(provider);
        setDetails(provider);
        const releases = (versionData.versions ?? [])
          .filter((v) => isProviderVersion(v?.version))
          .sort((a, b) => compareDefaultVersions(a.version, b.version));
        setVersions({ versions: releases });
        setSelectedVersion(releases.find((v) => importPlatforms(v).length > 0)?.version);
        setExistingProviderId(existing.data.find((p) => p.attributes.name.toLowerCase() === name.toLowerCase())?.id);
      })
      .catch(() => !stale && setError(`Could not load ${namespace}/${name} from the public registry.`))
      .finally(() => !stale && setLoading(false));
    return () => {
      stale = true;
      pending.current = null;
    };
  }, [orgid, namespace, name]);

  // Published date and source belong to the selected version.
  useEffect(() => {
    if (!namespace || !name || !selectedVersion || !latest) return;
    if (selectedVersion === latest.version) {
      setDetails(latest);
      return;
    }
    // Ignore responses for a version the user has already switched away from.
    let stale = false;
    setDetails(undefined);
    getPublicProvider(namespace, name, selectedVersion)
      .then((d) => !stale && setDetails(d))
      .catch(() => !stale && setDetails(undefined));
    return () => {
      stale = true;
    };
  }, [namespace, name, selectedVersion, latest]);

  const versionOptions = useMemo(
    () =>
      (versions?.versions ?? []).map((v) => {
        const disabled = !importPlatforms(v).length;
        const suffix = disabled
          ? " (no supported platforms)"
          : v.version === latest?.version && !isPrerelease(v.version)
            ? " (latest)"
            : "";
        return { value: v.version, label: versionLabel(v.version) + suffix, disabled };
      }),
    [versions, latest]
  );

  const selected = versions?.versions.find((v) => v.version === selectedVersion);
  const configuration = providerConfiguration(organizationName, name, selectedVersion);

  const handleImport = async () => {
    if (
      !orgid ||
      !organizationName ||
      !namespace ||
      !name ||
      !selectedVersion ||
      !versions ||
      !permissions.manageProvider ||
      existingProviderId ||
      pending.current
    )
      return;
    const request = Symbol();
    pending.current = request;
    setImporting(true);
    setImportError(undefined);
    try {
      const description = latest?.description || (latest?.source ? `Source: ${latest.source}` : `${namespace}/${name}`);
      const { provider, missingPlatforms } = await importProvider(
        orgid,
        namespace,
        name,
        selectedVersion,
        description,
        versions
      );
      if (pending.current !== request) return;
      const added = `Provider ${namespace}/${name} ${selectedVersion} added to ${organizationName}`;
      if (missingPlatforms.length > 0) {
        message.warning(`${added} without packages for ${new Intl.ListFormat("en").format(missingPlatforms)}.`, 8);
      } else {
        message.success(added);
      }
      navigate(`/organizations/${orgid}/registry/providers/${provider.id}`);
    } catch (e) {
      if (pending.current !== request) return;
      setImportError(e instanceof Error ? e.message : "Failed to add provider");
      if (!(e instanceof UnconfirmedImport)) return;
      // A timeout can hide a successful commit. Offer the saved provider instead of adding it twice.
      const existing = await listProvidersForImport(orgid).catch(() => ({ data: [] as ProviderModel[] }));
      if (pending.current !== request) return;
      const saved = existing.data.find((p) => p.attributes.name.toLowerCase() === name.toLowerCase());
      if (saved) {
        setExistingProviderId(saved.id);
        setConfirmOpen(false);
        message.warning("This provider is already in your registry. Check its versions before trying again.");
      }
    } finally {
      if (pending.current === request) {
        pending.current = null;
        setImporting(false);
      }
    }
  };

  // The search page passes its query string so the breadcrumb returns to the same results.
  const searchQuery = (location.state as { search?: string } | null)?.search ?? "?tab=providers";
  const searchPath = `/organizations/${orgid}/registry/search${searchQuery}`;

  return (
    <PageWrapper
      title={name ?? "Provider"}
      showTitle={false}
      loading={loading}
      loadingText="Loading provider..."
      error={error}
      width="reading"
      breadcrumbs={[
        { label: organizationName, path: "/" },
        { label: "Registry", path: `/organizations/${orgid}/registry` },
        { label: "Public Registry Search", path: searchPath },
        { label: `${namespace}/${name}` },
      ]}
    >
      {copyContext}
      {latest && (
        <div className="public-provider">
          <header className="public-provider-header">
            <span className="public-provider-logo" aria-hidden="true">
              {latest.logo_url ? <img src={latest.logo_url} alt="" /> : <CloudOutlined />}
            </span>
            <div className="public-provider-title">
              <Typography.Title level={2}>{name}</Typography.Title>
              <Tag className="public-provider-tier">{latest.tier || "community"}</Tag>
              <Typography.Text type="secondary" className="public-provider-by">
                By {namespace}
              </Typography.Text>
            </div>
            {existingProviderId ? (
              <LinkButton
                to={`/organizations/${orgid}/registry/providers/${existingProviderId}`}
                icon={<CheckCircleOutlined />}
              >
                In your registry
              </LinkButton>
            ) : (
              <Tooltip
                title={
                  permissions.manageProvider ? undefined : "You need the Manage providers permission to add a provider."
                }
              >
                <Button
                  type="primary"
                  icon={<PlusOutlined aria-hidden="true" />}
                  disabled={!organizationName || !selectedVersion || !permissions.manageProvider}
                  onClick={() => {
                    setImportError(undefined);
                    setConfirmOpen(true);
                  }}
                >
                  Add to Terrakube
                </Button>
              </Tooltip>
            )}
          </header>

          {latest.description && <Typography.Paragraph type="secondary">{latest.description}</Typography.Paragraph>}

          <section className="public-provider-section">
            <Typography.Title level={4}>Provider details</Typography.Title>
            {selectedVersion && (
              <Typography.Paragraph type="secondary">
                Choose a version to see when it was published{configuration && " and copy its configuration"}.
              </Typography.Paragraph>
            )}
            <label className="public-provider-label" htmlFor="public-provider-version">
              Select version
            </label>
            <Select
              {...versionSelectProps}
              id="public-provider-version"
              className="public-provider-version"
              value={selectedVersion}
              onChange={setSelectedVersion}
              options={versionOptions}
            />

            <dl className="public-provider-facts">
              <div>
                <dt>Downloads</dt>
                <dd>{formatCount(latest.downloads)}</dd>
              </div>
              <div>
                <dt>Source</dt>
                <dd>
                  {details?.source ? (
                    <Typography.Link href={details.source} target="_blank" rel="noopener noreferrer">
                      {details.source.replace(/^https?:\/\/(www\.)?github\.com\//, "")}
                      {"\u00a0"}
                      <ExportOutlined />
                    </Typography.Link>
                  ) : (
                    "—"
                  )}
                </dd>
              </div>
              <div>
                <dt>Published</dt>
                <dd title={details?.published_at}>{relativeTime(details?.published_at) ?? "—"}</dd>
              </div>
            </dl>
          </section>

          <section className="public-provider-section" aria-labelledby="public-provider-usage">
            <Typography.Title level={4} id="public-provider-usage">
              Usage instructions
            </Typography.Title>
            {!selectedVersion ? (
              <Alert type="info" showIcon title="No supported platform packages are available for this provider." />
            ) : !configuration ? (
              <Typography.Paragraph type="secondary" role="status">
                {providerAddressHint(organizationName)}
              </Typography.Paragraph>
            ) : (
              <>
                <Typography.Paragraph type="secondary">
                  After you add the provider, use this snippet in your Terraform configuration and run{" "}
                  <Typography.Text code>terraform init</Typography.Text>.
                </Typography.Paragraph>
                <pre className="public-provider-snippet">{configuration.snippet}</pre>
                <Button
                  icon={<CopyOutlined aria-hidden="true" />}
                  onClick={() =>
                    copyValue(configuration.snippet).then(
                      () => copyNotice.success({ key: "copy", content: "Configuration copied" }),
                      () => copyNotice.error({ key: "copy", content: "Could not copy the configuration" })
                    )
                  }
                >
                  Copy configuration
                </Button>
              </>
            )}
          </section>
        </div>
      )}

      <Modal
        title={`Add provider to ${organizationName}`}
        open={confirmOpen && !!organizationName}
        onCancel={importing ? undefined : () => setConfirmOpen(false)}
        closable={!importing}
        mask={{ closable: !importing }}
        footer={[
          <Button key="add" type="primary" loading={importing} onClick={handleImport}>
            Add
          </Button>,
          <Button key="cancel" disabled={importing} onClick={() => setConfirmOpen(false)}>
            Cancel
          </Button>,
        ]}
      >
        <Typography.Paragraph strong>
          {namespace} / {name} · {selectedVersion && versionLabel(selectedVersion)}
        </Typography.Paragraph>
        <Typography.Paragraph>Terrakube imports available platforms and lists any it can’t add.</Typography.Paragraph>
        <Typography.Paragraph className="public-provider-packages">
          {selected &&
            importPlatforms(selected).map(({ os, arch }) => (
              <Tag key={os + arch}>
                {os}/{arch}
              </Tag>
            ))}
        </Typography.Paragraph>
        {importError && <Alert type="error" showIcon title={importError} />}
      </Modal>
    </PageWrapper>
  );
};
