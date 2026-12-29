import { SearchOutlined } from "@ant-design/icons";
import { Input, Select, Spin, Typography } from "antd";
import { Fragment, useEffect, useMemo, useState } from "react";
import { Link, useNavigate, useParams } from "react-router-dom";
import PageWrapper from "@/components/layout/PageWrapper/PageWrapper";
import { EmptyState } from "@/components/feedback/EmptyState";
import { getErrorMessage } from "@/config/axiosConfig";
import { ORGANIZATION_ARCHIVE } from "@/config/actionTypes";
import { recommendedVersion, VersionStatusAlert, versionStatusSuffix } from "@/components/modals/VersionStatusModal";
import { versionLabel, versionSelectProps } from "../../Modules/registryHelpers";
import { getDocumentation, getDocumentationPage, getProvider } from "../providerService";
import { ProviderDocumentationModel, ProviderDocumentationPageModel } from "../types";
import { latestPublishedVersion, readVersions, VersionInfo } from "../versionInfo";
import DocsMarkdown from "./DocsMarkdown";
import {
  buildDocsPath,
  defaultDocsPage,
  DOCS_KIND_LABELS,
  filterNavigation,
  groupNavigation,
  parseNavigation,
} from "./docsNav";
import "../../Modules/Module.css";
import "./ProviderDocs.css";

type Params = {
  orgid: string;
  providerid: string;
  version?: string;
  kind?: string;
  slug?: string;
};

type Props = {
  organizationName: string;
};

// A loaded value, or the error that prevented loading it.
type Loaded<T> = { value: T } | { error: string };

/** The documentation reader of a custom provider. Its address is the shareable link of a page. */
export default function ProviderDocs(props: Props) {
  const { orgid, providerid } = useParams<Params>();
  // Keep requests and cached pages scoped to one provider, including during route changes.
  return <ProviderReader key={`${orgid}/${providerid}`} {...props} />;
}

function ProviderReader({ organizationName }: Props) {
  const { orgid = "", providerid = "", version: versionParam, kind: kindParam, slug: slugParam } = useParams<Params>();
  const navigate = useNavigate();
  const [providerName, setProviderName] = useState("");
  const [versions, setVersions] = useState<VersionInfo[]>();
  const [loadError, setLoadError] = useState<string>();
  const [docs, setDocs] = useState<Record<string, Loaded<ProviderDocumentationModel | null>>>({});
  const [pages, setPages] = useState<Record<string, Loaded<ProviderDocumentationPageModel | null>>>({});
  const [filter, setFilter] = useState("");

  useEffect(() => {
    if (!orgid || !providerid) return;
    sessionStorage.setItem(ORGANIZATION_ARCHIVE, orgid);
    setLoadError(undefined);
    getProvider(orgid, providerid)
      .then((response) => {
        setProviderName(response.data.attributes.name);
        setVersions(readVersions(response.included));
      })
      .catch((error) => setLoadError("Failed to load the provider: " + getErrorMessage(error)));
  }, [orgid, providerid]);

  const defaultVersion = versions && (latestPublishedVersion(versions) ?? recommendedVersion(versions));
  const versionNumber = versionParam ?? defaultVersion?.versionNumber;
  const current = versions?.find((v) => v.versionNumber === versionNumber);
  const readable = current && current.status !== "removed";

  // The documentation of the shown version: its navigation, without any page text.
  useEffect(() => {
    if (!readable || docs[current.id]) return;
    getDocumentation(orgid, providerid, current.id)
      .then((value) => setDocs((all) => ({ ...all, [current.id]: { value } })))
      .catch((error) => setDocs((all) => ({ ...all, [current.id]: { error: getErrorMessage(error) } })));
  }, [orgid, providerid, current, readable, docs]);

  const loadedDocs = current ? docs[current.id] : undefined;
  const documentation = loadedDocs && "value" in loadedDocs ? loadedDocs.value : undefined;
  const navigation = useMemo(() => parseNavigation(documentation?.attributes.navigation), [documentation]);
  const groups = useMemo(() => groupNavigation(filterNavigation(navigation, filter)), [navigation, filter]);

  const entry = kindParam
    ? navigation.find((e) => e.kind === kindParam && (slugParam ? e.slug === slugParam : true))
    : defaultDocsPage(navigation);
  const pageKey = documentation && entry ? `${documentation.id}:${entry.kind}:${entry.slug}` : undefined;

  // One page at a time, looked up by kind and slug.
  useEffect(() => {
    if (!current || !documentation || !entry || !pageKey || pages[pageKey]) return;
    getDocumentationPage(orgid, providerid, current.id, documentation.id, entry.kind, entry.slug)
      .then((value) => setPages((all) => ({ ...all, [pageKey]: { value } })))
      .catch((error) => setPages((all) => ({ ...all, [pageKey]: { error: getErrorMessage(error) } })));
  }, [orgid, providerid, current, documentation, entry, pageKey, pages]);

  const loadedPage = pageKey ? pages[pageKey] : undefined;
  const docsPath = (version?: string, kind?: string, slug?: string) =>
    buildDocsPath(orgid, providerid, version, kind, slug);

  const versionOptions = (versions ?? [])
    .filter((v) => (v.verified && v.status !== "removed") || v.versionNumber === versionNumber)
    .map((v) => ({ value: v.versionNumber, label: versionLabel(v.versionNumber) + versionStatusSuffix(v) }));

  const otherVersions = (versions ?? []).filter(
    (v) => v.versionNumber !== versionNumber && v.documentationId && v.status !== "removed"
  );
  const offerOtherVersions = (text: string) => (
    <EmptyState description={text}>
      {otherVersions.length > 0 ? (
        <Typography.Paragraph>
          Documentation is available for:{" "}
          {otherVersions.map((v, index) => (
            <Fragment key={v.id}>
              {index > 0 && ", "}
              <Link to={docsPath(v.versionNumber)}>{versionLabel(v.versionNumber) + versionStatusSuffix(v)}</Link>
            </Fragment>
          ))}
        </Typography.Paragraph>
      ) : (
        <Typography.Paragraph type="secondary">No other version has documentation.</Typography.Paragraph>
      )}
    </EmptyState>
  );

  const renderPage = () => {
    if (!entry) {
      return (
        <div className="provider-docs-not-found">
          <Typography.Title level={3}>Page not found</Typography.Title>
          <Typography.Paragraph type="secondary">
            The documentation of version {versionNumber} has no page {kindParam}
            {slugParam ? `/${slugParam}` : ""}. It may have been renamed or exist only in another version.
          </Typography.Paragraph>
          <Link to={docsPath(versionNumber)}>Open the documentation of version {versionNumber}</Link>
        </div>
      );
    }
    if (!loadedPage) return <Spin className="provider-docs-loading" />;
    if ("error" in loadedPage) {
      return <Typography.Text type="danger">Could not load the page: {loadedPage.error}</Typography.Text>;
    }
    if (!loadedPage.value) {
      return <Typography.Text type="secondary">This page is no longer available.</Typography.Text>;
    }
    return (
      <DocsMarkdown
        content={loadedPage.value.attributes.content}
        navigation={navigation}
        orgId={orgid}
        providerId={providerid}
        version={versionNumber!}
        kind={entry.kind}
        providerName={providerName}
      />
    );
  };

  const renderReader = () => {
    if (!versions) return null;
    if (versions.length === 0 || !versionNumber) return <EmptyState description="This provider has no versions yet." />;
    if (!current) return offerOtherVersions(`Version ${versionNumber} does not exist.`);
    if (!readable)
      return offerOtherVersions(`Version ${versionNumber} has been removed. Its documentation is not shown.`);
    if (!loadedDocs) return <Spin className="provider-docs-loading" />;
    if ("error" in loadedDocs) {
      return <Typography.Text type="danger">Could not load the documentation: {loadedDocs.error}</Typography.Text>;
    }
    if (!documentation || navigation.length === 0) {
      return offerOtherVersions(`Version ${versionNumber} has no documentation.`);
    }
    return (
      <div className="provider-docs">
        <aside className="provider-docs-sidebar">
          <Input
            aria-label="Filter pages"
            placeholder="Filter pages"
            prefix={<SearchOutlined />}
            allowClear
            value={filter}
            onChange={(e) => setFilter(e.target.value)}
          />
          <nav aria-label="Documentation pages" className="provider-docs-nav">
            {groups.length === 0 && <Typography.Text type="secondary">No page matches.</Typography.Text>}
            {groups.map((group) => (
              <div key={group.kind} className="provider-docs-nav-group">
                <h3 className="provider-docs-nav-heading">{DOCS_KIND_LABELS[group.kind]}</h3>
                {group.sections.map((section) => (
                  <Fragment key={section.subcategory ?? ""}>
                    {section.subcategory && <h4 className="provider-docs-nav-subcategory">{section.subcategory}</h4>}
                    <ul>
                      {section.entries.map((e) => (
                        <li key={`${e.kind}/${e.slug}`}>
                          <Link
                            to={docsPath(versionNumber, e.kind, e.slug)}
                            aria-current={e === entry ? "page" : undefined}
                          >
                            {e.title}
                          </Link>
                        </li>
                      ))}
                    </ul>
                  </Fragment>
                ))}
              </div>
            ))}
          </nav>
        </aside>
        <article className="provider-docs-page">
          <VersionStatusAlert version={current.versionNumber} status={current} />
          {renderPage()}
        </article>
      </div>
    );
  };

  return (
    <PageWrapper
      title={providerName ? `${providerName} documentation` : "Documentation"}
      loading={!versions && !loadError}
      loadingText="Loading documentation..."
      error={loadError}
      width="full"
      breadcrumbs={[
        { label: organizationName, path: "/" },
        { label: "Registry", path: `/organizations/${orgid}/registry` },
        { label: "Providers", path: `/organizations/${orgid}/registry?tab=providers` },
        { label: providerName || "...", path: `/organizations/${orgid}/registry/providers/${providerid}` },
        { label: "Documentation" },
      ]}
      actions={
        versionOptions.length > 0 && (
          <Select
            {...versionSelectProps}
            className="provider-docs-version"
            value={versionNumber}
            options={versionOptions}
            onChange={(version: string) => {
              setFilter("");
              navigate(docsPath(version, kindParam, slugParam));
            }}
          />
        )
      }
    >
      {renderReader()}
    </PageWrapper>
  );
}
