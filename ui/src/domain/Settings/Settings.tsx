import { useEffect, useState } from "react";
import { useParams } from "react-router-dom";
import { useOrganizationName } from "@/hooks/useOrganizationName";
import { ActionSettings } from "./Actions";
import { GeneralSettings } from "./General";
import { GlobalVariablesSettings } from "./GlobalVariables";
import "./Settings.css";
import { SSHKeysSettings } from "./SSHKeys";
import { ProviderSigningKeysSettings } from "./ProviderSigningKeys";
import { AgentSettings } from "./Agents";
import { TagsSettings } from "./Tags";
import { TeamSettings } from "./Teams";
import { FederatedCredentials } from "./FederatedCredentials";
import { OrgNotifications } from "./Notifications";
import { PolicySetsSettings } from "./PolicySets";
import { TemplatesSettings } from "./Templates";
import { VCSSettings } from "./VCS";
import { VariableCollectionsSettings } from "./VariableCollections";
import { CreateEditCollection } from "./CreateEditCollection";
import { useOrgPermissions } from "../../modules/permissions/useOrgPermissions";
import { canManageOrganizationExecutionSettings } from "../../modules/permissions/accessModel";
import { OrgAnnouncementsSettings } from "@/modules/announcements/components/OrgAnnouncementsSettings";
import PageWrapper from "@/components/layout/PageWrapper/PageWrapper";

const SETTINGS_TAB_PATHS: Record<string, string> = {
  "1": "general",
  "2": "teams",
  "3": "variables",
  "4": "vcs",
  "5": "templates",
  "6": "ssh",
  "7": "tags",
  "8": "agents",
  "9": "collection",
  "10": "actions",
  "11": "federated-credentials",
  "12": "notifications",
  "13": "policies",
  "14": "announcements",
  "15": "provider-signing-keys",
};

const SETTINGS_TAB_LABELS: Record<string, string> = {
  "1": "General",
  "2": "Teams",
  "3": "Global variables",
  "4": "VCS providers",
  "5": "Templates",
  "6": "SSH keys",
  "7": "Tags",
  "8": "Agents",
  "9": "Variable collections",
  "10": "Actions",
  "11": "Federated credentials",
  "12": "Notifications",
  "13": "Policy sets",
  "14": "Announcements",
  "15": "Provider signing keys",
};

type Props = {
  selectedTab?: string;
  vcsMode?: "new" | "edit" | "list";
  vcsId?: string;
  editorMode?: "new" | "edit";
  editorId?: string;
  collectionMode?: "list" | "new" | "edit" | "detail";
  collectionId?: string;
};

export const OrganizationSettings = ({
  selectedTab,
  vcsMode,
  vcsId,
  editorMode,
  editorId,
  collectionMode = "list",
  collectionId,
}: Props) => {
  const { orgid } = useParams();
  const organizationName = useOrganizationName(orgid);
  const [activeKey, setActiveKey] = useState(selectedTab || "1");
  const { permissions } = useOrgPermissions();

  useEffect(() => {
    if (selectedTab) {
      setActiveKey(selectedTab);
    }
  }, [selectedTab]);

  // Render appropriate content for Variable Collections tab
  const renderCollectionContent = () => {
    switch (collectionMode) {
      case "new":
        return <CreateEditCollection mode="create" managePermission={permissions.manageCollection} />;
      case "edit":
        return (
          <CreateEditCollection
            mode="edit"
            collectionId={collectionId}
            managePermission={permissions.manageCollection}
          />
        );
      case "list":
      default:
        return <VariableCollectionsSettings managePermission={permissions.manageCollection} />;
    }
  };

  const renderContent = () => {
    switch (activeKey) {
      case "1":
        return (
          <GeneralSettings
            managePermission={permissions.managePermission}
            manageExecutionPermission={canManageOrganizationExecutionSettings(permissions)}
          />
        );
      case "2":
        return (
          <TeamSettings
            key={activeKey}
            editorMode={editorMode}
            editorId={editorId}
            managePermission={permissions.managePermission}
          />
        );
      case "3":
        return <GlobalVariablesSettings managePermission={permissions.managePermission} />;
      case "4":
        return <VCSSettings vcsMode={vcsMode} vcsId={vcsId} managePermission={permissions.manageVcs} />;
      case "5":
        return (
          <TemplatesSettings
            key={activeKey}
            editorMode={editorMode}
            editorId={editorId}
            managePermission={permissions.manageTemplate}
          />
        );
      case "6":
        return <SSHKeysSettings managePermission={permissions.manageVcs} />;
      case "7":
        return <TagsSettings managePermission={permissions.manageWorkspace} />;
      case "8":
        return <AgentSettings managePermission={permissions.managePermission} />;
      case "9":
        return renderCollectionContent();
      case "10":
        return (
          <ActionSettings editorMode={editorMode} editorId={editorId} managePermission={permissions.managePermission} />
        );
      case "11":
        return (
          <FederatedCredentials
            editorMode={editorMode}
            editorId={editorId}
            managePermission={permissions.managePermission}
          />
        );
      case "12":
        return (
          <OrgNotifications
            editorMode={editorMode}
            editorId={editorId}
            managePermission={permissions.managePermission}
          />
        );
      case "13":
        return (
          <PolicySetsSettings
            editorMode={editorMode}
            editorId={editorId}
            managePermission={permissions.managePolicies || permissions.managePermission}
          />
        );
      case "14":
        return (
          <OrgAnnouncementsSettings
            manageAnnouncements={permissions.manageAnnouncements}
            isSuperUser={permissions.superUser}
          />
        );
      case "15":
        return <ProviderSigningKeysSettings managePermission={permissions.manageProvider} />;
      default:
        return (
          <GeneralSettings
            managePermission={permissions.managePermission}
            manageExecutionPermission={canManageOrganizationExecutionSettings(permissions)}
          />
        );
    }
  };

  return (
    <PageWrapper
      title="Organization settings"
      showTitle={false}
      breadcrumbs={[
        { label: organizationName ?? "", path: "/" },
        { label: "Settings", path: `/organizations/${orgid}/settings/general` },
        {
          label: SETTINGS_TAB_LABELS[activeKey] ?? "General",
          ...(editorMode || vcsMode === "new" || vcsMode === "edit" || collectionMode !== "list"
            ? { path: `/organizations/${orgid}/settings/${SETTINGS_TAB_PATHS[activeKey] ?? "general"}` }
            : {}),
        },
        ...(editorMode || vcsMode === "new" || vcsMode === "edit"
          ? [{ label: editorMode === "new" || vcsMode === "new" ? "New" : "Edit" }]
          : []),
        ...(collectionMode === "new" || collectionMode === "edit"
          ? [{ label: collectionMode === "new" ? "New" : "Edit" }]
          : []),
      ]}
    >
      {renderContent()}
    </PageWrapper>
  );
};
