import { CloseOutlined, MoreOutlined } from "@ant-design/icons";
import { Button, Dropdown, Table, Tag, Tooltip } from "antd";
import { formatDateTime } from "@/modules/utils/dates";
import { formatBytes } from "../uploadErrors";
import { PlatformInfo, VersionInfo } from "../versionInfo";

type Props = {
  versions: VersionInfo[];
  canManage: boolean;
  onAddPlatform: (version: VersionInfo) => void;
  onUploadDocumentation: (version: VersionInfo) => void;
  onChangeStatus: (version: VersionInfo) => void;
  onEditProtocols: (version: VersionInfo) => void;
  onDeleteVersion: (version: VersionInfo) => void;
  onDeletePlatform: (version: VersionInfo, platform: PlatformInfo) => void;
};

const STATUS_TAGS = {
  active: { label: "Active", color: "green" },
  deprecated: { label: "Deprecated", color: "orange" },
  removed: { label: "Removed", color: "red" },
};

/** FR-023: the versions of a hosted provider with their platforms, publisher, publish time, status, and signing key. */
export default function HostedVersionsTable({
  versions,
  canManage,
  onAddPlatform,
  onUploadDocumentation,
  onChangeStatus,
  onEditProtocols,
  onDeleteVersion,
  onDeletePlatform,
}: Props) {
  const columns = [
    {
      title: "Version",
      key: "version",
      render: (_: unknown, v: VersionInfo) => (
        <>
          <code className="registry-mono">{v.versionNumber}</code>
          {!v.verified && (
            <Tooltip title="The checksums file was uploaded, but no verified signature yet. Consumers do not see this version.">
              <Tag color="gold" className="hosted-version-tag">
                Incomplete
              </Tag>
            </Tooltip>
          )}
          {v.verified && v.platforms.length === 0 && (
            <Tooltip title="Consumers see this version once a platform package is uploaded.">
              <Tag className="hosted-version-tag">No platforms</Tag>
            </Tooltip>
          )}
        </>
      ),
    },
    {
      title: "Platforms",
      key: "platforms",
      render: (_: unknown, v: VersionInfo) =>
        v.platforms.length === 0
          ? "—"
          : v.platforms.map((p) => (
              <Tag key={p.id} className="hosted-platform-tag">
                <span>
                  {p.os}/{p.arch}
                </span>
                {canManage && (
                  <Button
                    type="text"
                    size="small"
                    icon={<CloseOutlined />}
                    aria-label={`Delete platform ${p.os}/${p.arch} of version ${v.versionNumber}`}
                    onClick={() => onDeletePlatform(v, p)}
                  />
                )}
              </Tag>
            )),
    },
    {
      title: "Size",
      key: "size",
      render: (_: unknown, v: VersionInfo) =>
        v.platforms.length === 0 ? "—" : formatBytes(v.platforms.reduce((sum, p) => sum + (p.sizeBytes ?? 0), 0)),
    },
    { title: "Publisher", key: "publisher", render: (_: unknown, v: VersionInfo) => v.createdBy || "—" },
    {
      title: "Published",
      key: "published",
      render: (_: unknown, v: VersionInfo) => (v.createdDate ? formatDateTime(v.createdDate) : "—"),
    },
    {
      title: "Status",
      key: "status",
      render: (_: unknown, v: VersionInfo) => {
        const tag = STATUS_TAGS[v.status ?? "active"];
        return (
          <Tooltip title={v.deprecationMessage || undefined}>
            <Tag color={tag.color}>{tag.label}</Tag>
          </Tooltip>
        );
      },
    },
    {
      title: "Signing key",
      key: "signingKey",
      render: (_: unknown, v: VersionInfo) =>
        v.signingKeyId ? <code className="registry-mono">{v.signingKeyId}</code> : "—",
    },
    ...(canManage
      ? [
          {
            title: <span className="hosted-sr-only">Actions</span>,
            key: "actions",
            width: 56,
            render: (_: unknown, v: VersionInfo) => (
              <Dropdown
                trigger={["click"]}
                menu={{
                  items: [
                    { key: "platform", label: "Add platform", onClick: () => onAddPlatform(v) },
                    { key: "docs", label: "Upload documentation", onClick: () => onUploadDocumentation(v) },
                    { key: "status", label: "Change status…", onClick: () => onChangeStatus(v) },
                    { key: "protocols", label: "Edit protocol versions…", onClick: () => onEditProtocols(v) },
                    { type: "divider" as const },
                    { key: "delete", danger: true, label: "Delete version", onClick: () => onDeleteVersion(v) },
                  ],
                }}
              >
                <Button type="text" icon={<MoreOutlined />} aria-label={`Actions for version ${v.versionNumber}`} />
              </Dropdown>
            ),
          },
        ]
      : []),
  ];

  return (
    <Table
      rowKey="id"
      size="small"
      dataSource={versions}
      columns={columns}
      pagination={{ defaultPageSize: 10, hideOnSinglePage: true }}
      scroll={{ x: "max-content" }}
    />
  );
}
