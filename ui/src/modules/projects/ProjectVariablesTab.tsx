import { Alert, Button, Flex, Grid, Popconfirm, Select, Table, message } from "antd";
import { useCallback, useEffect, useRef, useState } from "react";
import { Link } from "react-router-dom";
import DisabledReason from "./DisabledReason";
import { SettingsPageHeader } from "@/components/settings/SettingsPageHeader";
import projectService, { ProjectCollection } from "./projectService";

type Props = {
  orgid: string;
  projectId: string;
  canManage: boolean;
  onCollectionsChanged?: () => void;
};

/**
 * Variable collections shared by every workspace in the project. A workspace's own variables and collections
 * attached to the workspace still win over these, and these win over organization wide collections.
 */
export default function ProjectVariablesTab({ orgid, projectId, canManage, onCollectionsChanged }: Props) {
  const { md } = Grid.useBreakpoint();
  const [collections, setCollections] = useState<ProjectCollection[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string>();
  const [toAttach, setToAttach] = useState<string>();
  const [attaching, setAttaching] = useState(false);
  // Only the newest request may fill the page, and nothing may after the tab is left.
  const latest = useRef(0);

  const load = useCallback(async () => {
    const current = ++latest.current;
    setLoading(true);
    const response = await projectService.listCollectionsForProject(orgid, projectId);
    if (current !== latest.current) return;
    if (response.isError) setError(response.error?.message ?? "Failed to load variable collections");
    else {
      setError(undefined);
      setCollections(response.data ?? []);
    }
    setLoading(false);
  }, [orgid, projectId]);

  useEffect(() => {
    load();
    return () => {
      latest.current += 1;
    };
  }, [load]);

  const attached = collections.filter((collection) => collection.referenceId);
  const available = collections.filter((collection) => !collection.referenceId);

  const attach = async () => {
    if (!toAttach || attaching) return;
    setAttaching(true);
    try {
      await projectService.attachCollectionToProject(orgid, projectId, toAttach);
      message.success("Collection attached to the project");
      setToAttach(undefined);
      onCollectionsChanged?.();
      load();
    } catch (err: any) {
      message.error(
        err?.response?.status === 403 ? "You need Manage Collections to attach a collection" : err?.message
      );
    } finally {
      setAttaching(false);
    }
  };

  const detach = async (collection: ProjectCollection) => {
    try {
      await projectService.detachCollectionFromProject(orgid, collection.id, collection.referenceId!);
      message.success("Collection detached");
      onCollectionsChanged?.();
      load();
    } catch (err: any) {
      message.error(
        err?.response?.status === 403 ? "You need Manage Collections to detach a collection" : err?.message
      );
    }
  };

  return (
    <div className="project-settings-panel">
      <SettingsPageHeader
        title="Variables"
        description="Variable collections attached here apply to every workspace in this project."
      />
      {error && <Alert type="error" showIcon title={error} className="project-overview-alert" />}
      <Flex gap={8} align="center" wrap className="project-bulk-bar">
        <DisabledReason disabled={!canManage} reason="Attaching a collection needs the Manage Collections permission.">
          <Select
            showSearch
            disabled={!canManage}
            optionFilterProp="label"
            placeholder="Attach a variable collection"
            aria-label="Collection to attach"
            style={{ width: 280, maxWidth: "100%" }}
            value={toAttach}
            onChange={setToAttach}
            options={available.map((collection) => ({ value: collection.id, label: collection.name }))}
            notFoundContent="Every collection is already attached, or none exists yet."
          />
        </DisabledReason>
        <Button type="primary" disabled={!canManage || !toAttach} loading={attaching} onClick={attach}>
          Attach
        </Button>
        <Link to={`/organizations/${orgid}/settings/collection${canManage ? "/new" : ""}`}>
          {canManage ? "Create a collection" : "View collections"}
        </Link>
      </Flex>
      {attached.length > 0 && <p className="project-table-scroll-hint">Scroll horizontally to see all columns.</p>}
      <Table<ProjectCollection>
        className="project-collections-table"
        rowKey="id"
        scroll={{ x: "max-content" }}
        loading={loading}
        dataSource={attached}
        pagination={false}
        locale={{
          emptyText: canManage
            ? "No variable collections are attached to this project."
            : "No variable collections are shown. Collections you are not allowed to read are not listed.",
        }}
        columns={[
          { title: "Collection", dataIndex: "name", key: "name" },
          { title: "Variables", dataIndex: "variableCount", key: "variableCount", width: md ? 110 : undefined },
          { title: "Priority", dataIndex: "priority", key: "priority", width: md ? 100 : undefined },
          {
            title: "",
            key: "actions",
            hidden: !canManage,
            width: md ? 110 : undefined,
            render: (_: unknown, collection: ProjectCollection) =>
              canManage ? (
                <Popconfirm
                  title="Detach this collection from the project?"
                  okText="Detach"
                  onConfirm={() => detach(collection)}
                >
                  <Button
                    type="link"
                    danger
                    aria-label={`Detach ${collection.name}`}
                    onFocus={({ currentTarget }) => {
                      if (currentTarget.matches(":focus-visible")) {
                        currentTarget.scrollIntoView({ block: "nearest", inline: "nearest" });
                      }
                    }}
                  >
                    Detach
                  </Button>
                </Popconfirm>
              ) : null,
          },
        ]}
      />
    </div>
  );
}
