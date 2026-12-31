import { Alert, App, Button, Flex, Spin, Tabs, Typography } from "antd";
import { ApiOutlined, AppstoreOutlined, CloudUploadOutlined, ExportOutlined, SearchOutlined } from "@ant-design/icons";
import { useEffect, useState } from "react";
import { useParams, useSearchParams } from "react-router-dom";
import PageWrapper from "@/components/layout/PageWrapper/PageWrapper";
import { EmptyState } from "@/components/feedback/EmptyState";
import { LinkButton } from "@/components/navigation/LinkButton";
import { ORGANIZATION_ARCHIVE, ORGANIZATION_NAME } from "@/config/actionTypes";
import { useOrgPermissions } from "@/modules/permissions/useOrgPermissions";
import CreateProviderModal from "../Providers/components/CreateProviderModal";
import { Catalogue, fetchCatalogue, RegistryTab } from "./registryCatalogue";
import RegistryBrowser from "./components/RegistryBrowser";
import "./Module.css";
import "./Registry.css";

type Props = {
  organizationName: string;
  setOrganizationName: React.Dispatch<React.SetStateAction<string>>;
};

export const Registry = (props: Props) => {
  const { orgid } = useParams<{ orgid: string }>();
  // Never carry a cached catalogue, an open publish dialog or pending reads across organizations.
  return orgid ? (
    <App key={orgid} component={false}>
      <RegistryPage orgid={orgid} {...props} />
    </App>
  ) : null;
};

function RegistryPage({ orgid, organizationName, setOrganizationName }: Props & { orgid: string }) {
  const [params, setParams] = useSearchParams();
  const active: RegistryTab = params.get("tab") === "providers" ? "providers" : "modules";
  const isModules = active === "modules";
  const [catalogues, setCatalogues] = useState<Partial<Record<RegistryTab, Catalogue>>>({});
  const current = catalogues[active];
  const hasCachedTab = Boolean(catalogues.modules || catalogues.providers);
  const [failed, setFailed] = useState<RegistryTab>();
  const [retry, setRetry] = useState(0);
  const [publishing, setPublishing] = useState(false);
  const { permissions } = useOrgPermissions();

  useEffect(() => {
    if (current) return;
    const request = new AbortController();
    sessionStorage.setItem(ORGANIZATION_ARCHIVE, orgid);
    setFailed(undefined);
    fetchCatalogue(orgid, active, { signal: request.signal, hasCachedTab })
      .then((result) => {
        if (request.signal.aborted) return;
        sessionStorage.setItem(ORGANIZATION_NAME, result.organization);
        setOrganizationName(result.organization);
        setCatalogues((previous) => ({ ...previous, [active]: result }));
      })
      .catch(() => {
        if (!request.signal.aborted) setFailed(active);
      });
    return () => request.abort();
  }, [active, orgid, current, hasCachedTab, setOrganizationName, retry]);

  const organization = current?.organization ?? organizationName;
  const publish = isModules
    ? permissions.manageModule && (
        <LinkButton type="primary" icon={<CloudUploadOutlined />} to={`/organizations/${orgid}/registry/create`}>
          Publish module
        </LinkButton>
      )
    : permissions.manageProvider && (
        <Button type="primary" icon={<CloudUploadOutlined />} onClick={() => setPublishing(true)}>
          Publish provider
        </Button>
      );
  const searchPublic = (type?: "primary") => (
    <LinkButton
      type={type}
      aria-label="Search public registry"
      icon={<SearchOutlined />}
      to={`/organizations/${orgid}/registry/search${isModules ? "" : "?tab=providers"}`}
    >
      <span className="registry-public-label">Search public registry</span>
      <span className="registry-public-short">Public registry</span>
    </LinkButton>
  );

  function content() {
    if (failed === active)
      return (
        <Alert
          type="error"
          showIcon
          title={`Could not load ${active}`}
          action={
            <Button size="small" onClick={() => setRetry((value) => value + 1)}>
              Try again
            </Button>
          }
        />
      );
    if (!current)
      return (
        <div className="registry-loading" role="status">
          <Spin /> Loading {active}…
        </div>
      );
    if (!current.items.length)
      return (
        <EmptyState
          description={
            isModules
              ? `There are no modules in ${organization} yet. Publish one from a Git repository, or add one from the public registry.`
              : `There are no providers in ${organization} yet. Add one from the public registry, or publish your own.`
          }
        >
          {publish || searchPublic("primary")}
        </EmptyState>
      );
    return <RegistryBrowser tab={active} items={current.items} />;
  }

  return (
    <PageWrapper
      width="full"
      title="Registry"
      subTitle={`Private modules and providers in ${organization}`}
      loading={false}
      breadcrumbs={[
        { label: organization, path: "/" },
        { label: "Registry", path: `/organizations/${orgid}/registry` },
      ]}
      actions={
        <Flex gap="small" align="center" wrap className="registry-actions">
          {searchPublic()}
          {publish}
        </Flex>
      }
    >
      <div className="registry-catalogue">
        <Tabs
          className="registry-navigation"
          activeKey={active}
          destroyOnHidden
          onChange={(key) => {
            const next = new URLSearchParams(params);
            for (const field of ["q", "source", "release", "sort", "page"]) next.delete(field);
            next.set("tab", key);
            setPublishing(false);
            setParams(next);
          }}
          tabBarExtraContent={
            <Typography.Link
              className="registry-help"
              aria-label="Registry documentation"
              href="https://docs.terrakube.io/user-guide/private-registry"
              target="_blank"
              rel="noopener noreferrer"
            >
              <span>Documentation </span>
              <ExportOutlined aria-hidden />
            </Typography.Link>
          }
          items={[
            {
              key: "modules",
              label: "Modules",
              icon: <AppstoreOutlined aria-hidden />,
              children: isModules && content(),
            },
            {
              key: "providers",
              label: "Providers",
              icon: <ApiOutlined aria-hidden />,
              children: !isModules && content(),
            },
          ]}
        />
      </div>
      {!isModules && permissions.manageProvider && (
        <CreateProviderModal
          open={publishing}
          orgId={orgid}
          organizationName={organization}
          onCancel={() => setPublishing(false)}
        />
      )}
    </PageWrapper>
  );
}
