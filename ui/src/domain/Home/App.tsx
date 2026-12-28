import { WorkspaceAddressBoundary } from "@/modules/navigation/WorkspaceAddressBoundary";
import { Layout, ConfigProvider } from "antd";
import { lazy, Suspense, useState, useEffect, useSyncExternalStore, type Dispatch, type SetStateAction } from "react";
import {
  RouterProvider,
  createBrowserRouter,
  type RouteObject,
  Outlet,
  useParams,
  useNavigate,
  useOutletContext,
  useLocation,
  useMatches,
} from "react-router-dom";
import { hasAuthParams } from "react-oidc-context";
import { useAuth } from "../../config/authConfig";
import { getBasePath } from "../../config/basePath";
import { pageKey, providerPage, workspacePage } from "./pageKey";
import { getThemeConfig } from "../../config/themeConfig";
import { ThemeProvider } from "../../context/ThemeContext";
import { useTheme } from "../../context/useTheme";
import Login from "../Login/Login";
import "./App.css";
import "./Home.css";
import AppSidebar from "@/components/layout/AppSidebar/AppSidebar";
import LoadingFallback from "@/components/feedback/LoadingFallback";
import ErrorBoundary from "@/components/feedback/ErrorBoundary/ErrorBoundary";
import { ErrorState } from "@/components/feedback/ErrorState";
import { getBackendError, subscribeBackendStatus } from "@/modules/api/backendStatus";
import { ORGANIZATION_ARCHIVE, ORGANIZATION_NAME } from "../../config/actionTypes";
import { getOrgIdFromPathname } from "../../config/orgId";
import organizationService from "@/modules/organizations/organizationService";
import { OrganizationSummaryProvider } from "@/modules/organizations/OrganizationSummaryContext";
import { useOrganizationSummaries } from "@/modules/organizations/useOrganizationSummaries";
import { useOrganizationName } from "@/hooks/useOrganizationName";
import { AnnouncementProvider } from "@/modules/announcements/AnnouncementContext";
import { AnnouncementBanner } from "@/modules/announcements/components/AnnouncementBanner";
const { Footer } = Layout;

type AppRouteContext = {
  organizationName: string;
  setOrganizationName: Dispatch<SetStateAction<string>>;
  setWorkspaceManageState: Dispatch<SetStateAction<boolean>>;
};

// Organizations
const CreateOrganization = lazy(() =>
  import("../Organizations/Create").then((module) => ({ default: module.CreateOrganization }))
);
const OrganizationsPickerPage = lazy(() => import("@/modules/organizations/OrganizationsPickerPage"));
const OrganizationsDetailPage = lazy(() => import("@/modules/organizations/OrganizationDetailsPage"));
const ProjectsPage = lazy(() => import("@/modules/projects/ProjectsPage"));
const ProjectDetailPage = lazy(() => import("@/modules/projects/ProjectDetailPage"));
const GoRedirect = lazy(() => import("@/modules/navigation/GoRedirect"));
const InboxPage = lazy(() => import("@/modules/inbox/InboxPage"));
const OrgOverviewPage = lazy(() => import("@/modules/organizations/overview/OrgOverviewPage"));
const CommandPalette = lazy(() => import("@/modules/navigation/CommandPalette"));

// Workspaces
const CreateWorkspace = lazy(() =>
  import("../Workspaces/Create").then((module) => ({ default: module.CreateWorkspace }))
);
const ImportWorkspace = lazy(() =>
  import("../Workspaces/Import").then((module) => ({ default: module.ImportWorkspace }))
);
const WorkspaceDetails = lazy(() =>
  import("../Workspaces/Details").then((module) => ({ default: module.WorkspaceDetails }))
);
const RunRedirectRoute = lazy(() =>
  import("../Workspaces/RunRedirectRoute").then((module) => ({ default: module.RunRedirectRoute }))
);

// Modules and registry
const CreateModule = lazy(() => import("../Modules/Create").then((module) => ({ default: module.CreateModule })));
const Registry = lazy(() => import("../Modules/Registry").then((module) => ({ default: module.Registry })));
const PublicRegistrySearch = lazy(() =>
  import("../Modules/PublicRegistrySearch").then((module) => ({ default: module.PublicRegistrySearch }))
);
const ProviderDetails = lazy(() =>
  import("../Providers/ProviderDetails").then((module) => ({ default: module.ProviderDetails }))
);
const PublicProviderDetails = lazy(() =>
  import("../Providers/PublicProviderDetails").then((module) => ({ default: module.PublicProviderDetails }))
);
const ProviderDocs = lazy(() => import("../Providers/docs/ProviderDocs"));
const ModuleDetails = lazy(() => import("../Modules/Details").then((module) => ({ default: module.ModuleDetails })));

// Settings
const OrganizationSettings = lazy(() =>
  import("../Settings/Settings").then((module) => ({ default: module.OrganizationSettings }))
);
const UserSettingsPage = lazy(() =>
  import("@/modules/user/UserSettingsPage").then((module) => ({ default: module.UserSettingsPage }))
);
const PlatformAnnouncementsPage = lazy(() =>
  import("@/modules/announcements/PlatformAnnouncementsPage").then((module) => ({
    default: module.PlatformAnnouncementsPage,
  }))
);

// API Docs
const ApiDocsPage = lazy(() =>
  import("@/modules/apiDocs/ApiDocsPage").then((module) => ({ default: module.ApiDocsPage }))
);

// Helper component to extract URL parameters for collection routes
const CollectionSettingsWrapper = ({ mode }: { mode: "edit" | "detail" }) => {
  const { collectionid } = useParams();
  return <OrganizationSettings selectedTab="9" collectionMode={mode} collectionId={collectionid} />;
};

const VcsEditWrapper = () => {
  const { vcsid } = useParams();
  return <OrganizationSettings selectedTab="4" vcsMode="edit" vcsId={vcsid} />;
};

const SettingsEditorWrapper = ({ selectedTab }: { selectedTab: string }) => {
  const { entityid } = useParams();
  return <OrganizationSettings selectedTab={selectedTab} editorMode="edit" editorId={entityid} />;
};

const useAppRouteContext = () => useOutletContext<AppRouteContext>();

const CreateOrganizationRoute = () => {
  const { setOrganizationName } = useAppRouteContext();
  return <CreateOrganization setOrganizationName={setOrganizationName} />;
};

const OrganizationsDetailRoute = () => {
  const { organizationName, setOrganizationName } = useAppRouteContext();
  return <OrganizationsDetailPage setOrganizationName={setOrganizationName} organizationName={organizationName} />;
};

const OrganizationsProjectsRoute = () => {
  const { organizationName, setOrganizationName } = useAppRouteContext();
  return <ProjectsPage setOrganizationName={setOrganizationName} organizationName={organizationName} />;
};

const OrganizationsProjectDetailRoute = () => {
  const { organizationName, setOrganizationName } = useAppRouteContext();
  return <ProjectDetailPage setOrganizationName={setOrganizationName} organizationName={organizationName} />;
};

const WorkspaceDetailsRoute = ({
  selectedTab,
  settingsSection,
}: {
  selectedTab?: string;
  settingsSection?: string;
}) => {
  const { setOrganizationName, setWorkspaceManageState } = useAppRouteContext();
  return (
    <WorkspaceDetails
      setOrganizationName={setOrganizationName}
      setWorkspaceManageState={setWorkspaceManageState}
      selectedTab={selectedTab}
      settingsSection={settingsSection}
    />
  );
};

const RegistryRoute = () => {
  const { organizationName, setOrganizationName } = useAppRouteContext();
  return <Registry setOrganizationName={setOrganizationName} organizationName={organizationName} />;
};

const PublicRegistrySearchRoute = () => {
  const { organizationName } = useAppRouteContext();
  return <PublicRegistrySearch organizationName={organizationName} />;
};

const PublicProviderDetailsRoute = () => {
  const { organizationName } = useAppRouteContext();
  return <PublicProviderDetails organizationName={organizationName} />;
};

const ProviderDetailsRoute = () => {
  const { organizationName } = useAppRouteContext();
  return <ProviderDetails organizationName={organizationName} />;
};

const ProviderDocsRoute = () => {
  const { organizationName } = useAppRouteContext();
  return <ProviderDocs organizationName={organizationName} />;
};

const ModuleDetailsRoute = () => {
  const { organizationName } = useAppRouteContext();
  return <ModuleDetails organizationName={organizationName} />;
};

const AppLayout = () => {
  const navigate = useNavigate();
  const location = useLocation();
  // Workspace tabs keep the page mounted; every other route change remounts it (see pageKey.ts).
  const currentPageKey = pageKey(useMatches());
  const [organizationName, setOrganizationName] = useState<string>("");
  const { organizations: orgs, loading: organizationsLoading } = useOrganizationSummaries();
  const [workspaceManageState, setWorkspaceManageState] = useState(false);
  const backendError = useSyncExternalStore(subscribeBackendStatus, getBackendError);
  const { colorScheme, themeMode } = useTheme();
  const segments = location.pathname.split("/").filter(Boolean);
  const urlOrgId = getOrgIdFromPathname(location.pathname);
  const urlOrgName = useOrganizationName(urlOrgId);
  // On organization URLs the name always belongs to the id in the URL, never to a previously visited organization.
  const currentOrgName = urlOrgId ? (urlOrgName ?? "") : organizationName;
  const noOrgContext =
    segments.length === 0 ||
    segments[0] === "settings" ||
    (segments[0] === "organizations" && (segments.length === 1 || segments[1] === "create"));

  useEffect(() => {
    if (noOrgContext) {
      sessionStorage.removeItem(ORGANIZATION_NAME);
      sessionStorage.removeItem(ORGANIZATION_ARCHIVE);
      setOrganizationName("");
    }
  }, [location.pathname, noOrgContext]);

  useEffect(() => {
    const orgId = urlOrgId;

    if (orgId) {
      const storedOrgName = sessionStorage.getItem(ORGANIZATION_NAME);
      const storedOrgId = sessionStorage.getItem(ORGANIZATION_ARCHIVE);

      if (storedOrgName && storedOrgId === orgId) {
        setOrganizationName(storedOrgName);
      } else if (!organizationsLoading) {
        const organization = orgs.find((item) => item.id === orgId);
        if (organization) {
          sessionStorage.setItem(ORGANIZATION_ARCHIVE, orgId);
          sessionStorage.setItem(ORGANIZATION_NAME, organization.name);
          setOrganizationName(organization.name);
          return;
        }
        organizationService
          .getOrganizationNameGraphQL(orgId)
          .then((orgName) => {
            if (orgName) {
              sessionStorage.setItem(ORGANIZATION_ARCHIVE, orgId);
              sessionStorage.setItem(ORGANIZATION_NAME, orgName);
              setOrganizationName(orgName);
            }
          })
          .catch((err) => {
            console.error("Failed to load organization:", err);
          });
      }
    } else {
      const storedOrgName = sessionStorage.getItem(ORGANIZATION_NAME);
      if (storedOrgName) {
        setOrganizationName(storedOrgName);
      }
    }
  }, [urlOrgId, organizationsLoading, orgs]);

  const handleOrgChange = (orgId: string) => {
    const org = orgs.find((o) => o.id === orgId);
    if (org) {
      sessionStorage.setItem(ORGANIZATION_ARCHIVE, orgId);
      sessionStorage.setItem(ORGANIZATION_NAME, org.name);
      setOrganizationName(org.name);
    }

    // Stay on the same top-level section (workspaces/registry/settings/projects)
    // under the new organization instead of always bouncing to Workspaces.
    // Deeper sub-paths (a specific workspace, run, etc.) are dropped since
    // those resource ids belong to the old organization and won't resolve
    // under the new one.
    const knownSections = ["overview", "workspaces", "registry", "settings", "projects"];
    const paths = location.pathname.split("/").filter(Boolean);
    const orgIdx = paths.indexOf("organizations");
    const section = orgIdx >= 0 ? paths[orgIdx + 2] : undefined;

    navigate(`/organizations/${orgId}/${section && knownSections.includes(section) ? section : "overview"}`);
  };

  return (
    <ConfigProvider theme={getThemeConfig(colorScheme, themeMode)}>
      <AnnouncementProvider orgId={urlOrgId}>
        <div className="app-shell">
          <AnnouncementBanner />
          <Layout className="layout mh-100">
            <AppSidebar
              organizationName={currentOrgName}
              setOrganizationName={setOrganizationName}
              organizations={orgs}
              onOrgChange={handleOrgChange}
              workspaceManageState={workspaceManageState}
            />
            <Suspense fallback={null}>
              <CommandPalette organizations={orgs} />
            </Suspense>
            <Layout className="app-content-shell">
              <div className="app-content-scroll">
                {backendError ? (
                  <ErrorState
                    status={backendError}
                    message={
                      backendError === 500
                        ? "The Terrakube API returned an unexpected error. Try again, and check the API logs if it keeps happening."
                        : "The Terrakube API is not responding. Check that the backend is running, then try again."
                    }
                    onRetry={() => window.location.reload()}
                    showHomeLink={false}
                  />
                ) : (
                  <ErrorBoundary key={currentPageKey} resetKey={location.pathname}>
                    <WorkspaceAddressBoundary>
                      <Outlet
                        context={{ organizationName: currentOrgName, setOrganizationName, setWorkspaceManageState }}
                      />
                    </WorkspaceAddressBoundary>
                  </ErrorBoundary>
                )}
                <Footer className="app-footer">
                  Terrakube {window._env_.REACT_APP_TERRAKUBE_VERSION} ©{new Date().getFullYear()}
                </Footer>
              </div>
            </Layout>
          </Layout>
        </div>
      </AnnouncementProvider>
    </ConfigProvider>
  );
};

const routes: RouteObject[] = [
  {
    path: "/",
    element: <AppLayout />,
    children: [
      {
        path: "/",
        element: <OrganizationsPickerPage />,
      },
      {
        path: "/organizations",
        element: <OrganizationsPickerPage />,
      },
      {
        path: "/organizations/create",
        element: <CreateOrganizationRoute />,
      },
      {
        path: "/inbox",
        element: <InboxPage />,
      },
      {
        // Name-based links, for places that only know names: pull requests, checks, Backstage, chat.
        path: "/go/:org/*",
        element: <GoRedirect />,
      },
      {
        path: "/organizations/:id/workspaces",
        element: <OrganizationsDetailRoute />,
      },
      {
        path: "/organizations/:id/overview",
        element: <OrgOverviewPage />,
      },
      {
        path: "/organizations/:id/projects",
        element: <OrganizationsProjectsRoute />,
      },
      {
        path: "/organizations/:orgid/projects/:id/:section?",
        element: <OrganizationsProjectDetailRoute />,
      },
      {
        path: "/workspaces/create",
        element: <CreateWorkspace />,
      },
      {
        path: "/workspaces/import",
        element: <ImportWorkspace />,
      },
      {
        path: "/organizations/:orgid/workspaces/create",
        element: <CreateWorkspace />,
      },
      {
        path: "/organizations/:orgid/workspaces/import",
        element: <ImportWorkspace />,
      },
      {
        path: "/workspaces/:id",
        element: <WorkspaceDetailsRoute />,
        handle: workspacePage,
      },
      {
        path: "/organizations/:orgid/workspaces/:id",
        element: <WorkspaceDetailsRoute />,
        handle: workspacePage,
      },
      {
        path: "/workspaces/:id/runs",
        element: <WorkspaceDetailsRoute selectedTab="2" />,
        handle: workspacePage,
      },
      {
        path: "/organizations/:orgid/workspaces/:id/runs",
        element: <WorkspaceDetailsRoute selectedTab="2" />,
        handle: workspacePage,
      },
      {
        path: "/workspaces/:id/runs/:runid",
        element: <WorkspaceDetailsRoute selectedTab="2" />,
        handle: workspacePage,
      },
      {
        path: "/organizations/:orgid/workspaces/:id/runs/:runid",
        element: <WorkspaceDetailsRoute selectedTab="2" />,
        handle: workspacePage,
      },
      {
        path: "/app/:orgName/:wsName/runs/:runid",
        element: <RunRedirectRoute />,
      },
      {
        path: "/workspaces/:id/states",
        element: <WorkspaceDetailsRoute selectedTab="3" />,
        handle: workspacePage,
      },
      {
        path: "/organizations/:orgid/workspaces/:id/states",
        element: <WorkspaceDetailsRoute selectedTab="3" />,
        handle: workspacePage,
      },
      {
        path: "/workspaces/:id/variables",
        element: <WorkspaceDetailsRoute selectedTab="4" />,
        handle: workspacePage,
      },
      {
        path: "/organizations/:orgid/workspaces/:id/variables",
        element: <WorkspaceDetailsRoute selectedTab="4" />,
        handle: workspacePage,
      },
      {
        path: "/workspaces/:id/schedules",
        element: <WorkspaceDetailsRoute selectedTab="5" />,
        handle: workspacePage,
      },
      {
        path: "/organizations/:orgid/workspaces/:id/schedules",
        element: <WorkspaceDetailsRoute selectedTab="5" />,
        handle: workspacePage,
      },
      {
        path: "/workspaces/:id/run-triggers",
        element: <WorkspaceDetailsRoute selectedTab="7" />,
        handle: workspacePage,
      },
      {
        path: "/organizations/:orgid/workspaces/:id/run-triggers",
        element: <WorkspaceDetailsRoute selectedTab="7" />,
        handle: workspacePage,
      },
      {
        path: "/workspaces/:id/settings",
        element: <WorkspaceDetailsRoute selectedTab="6" />,
        handle: workspacePage,
      },
      {
        path: "/organizations/:orgid/workspaces/:id/settings",
        element: <WorkspaceDetailsRoute selectedTab="6" />,
        handle: workspacePage,
      },
      {
        path: "/workspaces/:id/settings/general",
        element: <WorkspaceDetailsRoute selectedTab="6" settingsSection="general" />,
        handle: workspacePage,
      },
      {
        path: "/organizations/:orgid/workspaces/:id/settings/general",
        element: <WorkspaceDetailsRoute selectedTab="6" settingsSection="general" />,
        handle: workspacePage,
      },
      {
        path: "/workspaces/:id/settings/policies",
        element: <WorkspaceDetailsRoute selectedTab="6" settingsSection="policies" />,
        handle: workspacePage,
      },
      {
        path: "/organizations/:orgid/workspaces/:id/settings/policies",
        element: <WorkspaceDetailsRoute selectedTab="6" settingsSection="policies" />,
        handle: workspacePage,
      },
      {
        path: "/workspaces/:id/settings/locking",
        element: <WorkspaceDetailsRoute selectedTab="6" settingsSection="locking" />,
        handle: workspacePage,
      },
      {
        path: "/organizations/:orgid/workspaces/:id/settings/locking",
        element: <WorkspaceDetailsRoute selectedTab="6" settingsSection="locking" />,
        handle: workspacePage,
      },
      {
        path: "/workspaces/:id/settings/sshkey",
        element: <WorkspaceDetailsRoute selectedTab="6" settingsSection="sshkey" />,
        handle: workspacePage,
      },
      {
        path: "/organizations/:orgid/workspaces/:id/settings/sshkey",
        element: <WorkspaceDetailsRoute selectedTab="6" settingsSection="sshkey" />,
        handle: workspacePage,
      },
      {
        path: "/workspaces/:id/settings/webhook",
        element: <WorkspaceDetailsRoute selectedTab="6" settingsSection="webhook" />,
        handle: workspacePage,
      },
      {
        path: "/organizations/:orgid/workspaces/:id/settings/webhook",
        element: <WorkspaceDetailsRoute selectedTab="6" settingsSection="webhook" />,
        handle: workspacePage,
      },
      {
        path: "/workspaces/:id/settings/notifications",
        element: <WorkspaceDetailsRoute selectedTab="6" settingsSection="notifications" />,
        handle: workspacePage,
      },
      {
        path: "/organizations/:orgid/workspaces/:id/settings/notifications",
        element: <WorkspaceDetailsRoute selectedTab="6" settingsSection="notifications" />,
        handle: workspacePage,
      },
      {
        path: "/workspaces/:id/settings/drift",
        element: <WorkspaceDetailsRoute selectedTab="6" settingsSection="drift" />,
        handle: workspacePage,
      },
      {
        path: "/organizations/:orgid/workspaces/:id/settings/drift",
        element: <WorkspaceDetailsRoute selectedTab="6" settingsSection="drift" />,
        handle: workspacePage,
      },
      {
        path: "/workspaces/:id/settings/state-shared",
        element: <WorkspaceDetailsRoute selectedTab="6" settingsSection="state-shared" />,
        handle: workspacePage,
      },
      {
        path: "/organizations/:orgid/workspaces/:id/settings/state-shared",
        element: <WorkspaceDetailsRoute selectedTab="6" settingsSection="state-shared" />,
        handle: workspacePage,
      },
      {
        path: "/workspaces/:id/settings/team-access",
        element: <WorkspaceDetailsRoute selectedTab="6" settingsSection="team-access" />,
        handle: workspacePage,
      },
      {
        path: "/organizations/:orgid/workspaces/:id/settings/team-access",
        element: <WorkspaceDetailsRoute selectedTab="6" settingsSection="team-access" />,
        handle: workspacePage,
      },
      {
        path: "/workspaces/:id/settings/advanced",
        element: <WorkspaceDetailsRoute selectedTab="6" settingsSection="advanced" />,
        handle: workspacePage,
      },
      {
        path: "/organizations/:orgid/workspaces/:id/settings/advanced",
        element: <WorkspaceDetailsRoute selectedTab="6" settingsSection="advanced" />,
        handle: workspacePage,
      },
      {
        path: "/organizations/:orgid/registry",
        element: <RegistryRoute />,
      },
      {
        path: "/organizations/:orgid/registry/search",
        element: <PublicRegistrySearchRoute />,
      },
      {
        path: "/organizations/:orgid/registry/public/providers/:namespace/:name",
        element: <PublicProviderDetailsRoute />,
      },
      {
        path: "/organizations/:orgid/registry/create",
        element: <CreateModule />,
      },
      {
        path: "/organizations/:orgid/registry/providers/:providerid",
        element: <ProviderDetailsRoute />,
        handle: providerPage,
      },
      {
        // Switching version or page keeps the reader mounted (see pageKey.ts).
        path: "/organizations/:orgid/registry/providers/:providerid/docs/:version?/:kind?/:slug?",
        element: <ProviderDocsRoute />,
        handle: providerPage,
      },
      {
        path: "/organizations/:orgid/registry/:id",
        element: <ModuleDetailsRoute />,
      },
      {
        path: "/organizations/:orgid/settings",
        element: <OrganizationSettings />,
      },
      {
        path: "/organizations/:orgid/settings/general",
        element: <OrganizationSettings selectedTab="1" />,
      },
      {
        path: "/organizations/:orgid/settings/teams",
        element: <OrganizationSettings selectedTab="2" />,
      },
      {
        path: "/organizations/:orgid/settings/teams/new",
        element: <OrganizationSettings selectedTab="2" editorMode="new" />,
      },
      {
        path: "/organizations/:orgid/settings/teams/edit/:entityid",
        element: <SettingsEditorWrapper selectedTab="2" />,
      },
      {
        path: "/organizations/:orgid/settings/variables",
        element: <OrganizationSettings selectedTab="3" />,
      },
      {
        path: "/organizations/:orgid/settings/vcs",
        element: <OrganizationSettings selectedTab="4" />,
      },
      {
        path: "/organizations/:orgid/settings/vcs/new",
        element: <OrganizationSettings selectedTab="4" vcsMode="new" />,
      },
      {
        path: "/organizations/:orgid/settings/vcs/edit/:vcsid",
        element: <VcsEditWrapper />,
      },
      {
        path: "/organizations/:orgid/settings/vcs/new/:vcsName",
        element: <OrganizationSettings selectedTab="4" vcsMode="new" />,
      },
      {
        path: "/settings/tokens",
        element: <UserSettingsPage />,
      },
      {
        path: "/settings/theme",
        element: <UserSettingsPage />,
      },
      {
        path: "/settings/announcements",
        element: <PlatformAnnouncementsPage />,
      },
      {
        path: "/organizations/:orgid/settings/ssh",
        element: <OrganizationSettings selectedTab="6" />,
      },
      {
        path: "/organizations/:orgid/settings/provider-signing-keys",
        element: <OrganizationSettings selectedTab="15" />,
      },
      {
        path: "/organizations/:orgid/settings/tags",
        element: <OrganizationSettings selectedTab="7" />,
      },
      {
        path: "/organizations/:orgid/settings/agents",
        element: <OrganizationSettings selectedTab="8" />,
      },
      {
        path: "/organizations/:orgid/settings/federated-credentials/new",
        element: <OrganizationSettings selectedTab="11" editorMode="new" />,
      },
      {
        path: "/organizations/:orgid/settings/federated-credentials/edit/:entityid",
        element: <SettingsEditorWrapper selectedTab="11" />,
      },
      {
        path: "/organizations/:orgid/settings/federated-credentials",
        element: <OrganizationSettings selectedTab="11" />,
      },
      {
        path: "/organizations/:orgid/settings/policies/new",
        element: <OrganizationSettings selectedTab="13" editorMode="new" />,
      },
      {
        path: "/organizations/:orgid/settings/policies/edit/:entityid",
        element: <SettingsEditorWrapper selectedTab="13" />,
      },
      {
        path: "/organizations/:orgid/settings/policies",
        element: <OrganizationSettings selectedTab="13" />,
      },
      {
        path: "/organizations/:orgid/settings/announcements",
        element: <OrganizationSettings selectedTab="14" />,
      },
      {
        path: "/organizations/:orgid/settings/templates",
        element: <OrganizationSettings selectedTab="5" />,
      },
      {
        path: "/organizations/:orgid/settings/templates/new",
        element: <OrganizationSettings selectedTab="5" editorMode="new" />,
      },
      {
        path: "/organizations/:orgid/settings/templates/edit/:entityid",
        element: <SettingsEditorWrapper selectedTab="5" />,
      },
      {
        path: "/organizations/:orgid/settings/actions",
        element: <OrganizationSettings selectedTab="10" />,
      },
      {
        path: "/organizations/:orgid/settings/actions/new",
        element: <OrganizationSettings selectedTab="10" editorMode="new" />,
      },
      {
        path: "/organizations/:orgid/settings/actions/edit/:entityid",
        element: <SettingsEditorWrapper selectedTab="10" />,
      },
      {
        path: "/organizations/:orgid/settings/notifications",
        element: <OrganizationSettings selectedTab="12" />,
      },
      {
        path: "/organizations/:orgid/settings/notifications/new",
        element: <OrganizationSettings selectedTab="12" editorMode="new" />,
      },
      {
        path: "/organizations/:orgid/settings/notifications/edit/:entityid",
        element: <SettingsEditorWrapper selectedTab="12" />,
      },
      {
        path: "/organizations/:orgid/settings/collection",
        element: <OrganizationSettings selectedTab="9" />,
      },
      {
        path: "/organizations/:orgid/settings/collection/new",
        element: <OrganizationSettings selectedTab="9" collectionMode="new" />,
      },
      {
        path: "/organizations/:orgid/settings/collection/edit/:collectionid",
        element: <CollectionSettingsWrapper mode="edit" />,
      },
      {
        path: "/organizations/:orgid/settings/collection/:collectionid",
        element: <CollectionSettingsWrapper mode="detail" />,
      },
      {
        path: "*",
        element: <ErrorState status={404} message="This page does not exist or has moved." />,
      },
    ],
  },
  {
    // Full-bleed: Scalar renders its own sidebar/nav, so this route skips
    // AppLayout entirely rather than duplicating it alongside ours.
    path: "/api-docs",
    element: <ApiDocsPage />,
  },
];

// Created on the first signed-in render rather than at import: a browser router reads the URL once
// when created, and the sign-in callback only rewrites it to the page the user was opening
// (e.g. a deep link to a run) after this module has loaded.
let router: ReturnType<typeof createBrowserRouter> | undefined;
const getRouter = () => (router ??= createBrowserRouter(routes, { basename: getBasePath() }));

// Whether the page loaded on a sign-in callback URL that onSigninCallback has not yet rewritten.
let signinCallbackPending = hasAuthParams();

const App = () => {
  const auth = useAuth();

  useEffect(() => {
    const removeExpired = auth.events.addAccessTokenExpired(() => {
      auth.removeUser();
    });
    const removeSignedOut = auth.events.addUserSignedOut(() => {
      auth.removeUser();
    });
    return () => {
      removeExpired();
      removeSignedOut();
    };
  }, [auth.events, auth.removeUser]);

  // The provider reports the user as signed in before onSigninCallback rewrites the callback URL to
  // the page being opened, so wait for that rewrite (or a failed callback) before creating the router.
  // Once settled it stays settled: a later USER_LOADED clears auth.error, and a failed callback
  // leaves its parameters in the URL.
  if (signinCallbackPending && (auth.error || !hasAuthParams())) {
    signinCallbackPending = false;
  }
  if (auth.isLoading || signinCallbackPending) {
    return null;
  }

  if (!auth.isAuthenticated) {
    return <Login />;
  }

  return (
    <ThemeProvider>
      <ErrorBoundary catchGlobal>
        <Suspense fallback={<LoadingFallback />}>
          <OrganizationSummaryProvider>
            <RouterProvider router={getRouter()} />
          </OrganizationSummaryProvider>
        </Suspense>
      </ErrorBoundary>
    </ThemeProvider>
  );
};

export default App;
