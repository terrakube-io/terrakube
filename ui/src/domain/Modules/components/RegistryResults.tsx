import { CloudServerOutlined, CopyOutlined, DownloadOutlined, ExportOutlined } from "@ant-design/icons";
import { App, Button, Table, Tag, Tooltip, type TableColumnsType } from "antd";
import { Link, useNavigate, useParams } from "react-router-dom";
import { copyValue } from "@/modules/utils/clipboard";
import { relativeTime } from "@/modules/utils/dates";
import { formatCount } from "@/modules/utils/formatCount";
import { CustomProviderTag } from "../../Providers/CustomProviderTag";
import { RegistryEntry, releaseFilter } from "../registryCatalogue";
import { providerIcon, registryHostname } from "../registryHelpers";

type Props = { items: RegistryEntry[] };

function entryPath(org: string, item: RegistryEntry) {
  return `/organizations/${org}/registry/${item.kind === "provider" ? "providers/" : ""}${item.id}`;
}

function entryLabel(item: RegistryEntry) {
  return item.kind === "module" ? `${item.name}/${item.provider}` : item.name;
}

function Logo({ item }: { item: RegistryEntry }) {
  return (
    <span className="registry-logo" aria-hidden>
      {item.kind === "module" ? providerIcon(item.provider) : <CloudServerOutlined />}
    </span>
  );
}

function Name({ item }: { item: RegistryEntry }) {
  const { orgid } = useParams<{ orgid: string }>();
  return (
    <div className="registry-entry-title">
      <Link to={entryPath(orgid!, item)} className="registry-entry-link" aria-label={entryLabel(item)}>
        {item.name}
      </Link>
      {item.kind === "provider" && item.origin === "Custom" && <CustomProviderTag />}
    </div>
  );
}

function Source({ item, inline = false }: { item: RegistryEntry; inline?: boolean }) {
  if (item.kind === "module") return <code className="registry-mono">{item.provider}</code>;
  if (item.repository) {
    const { label, url } = item.repository;
    const namespace = item.namespace;
    const source =
      namespace && !label.toLowerCase().startsWith(`${namespace.toLowerCase()}/`) ? `${namespace} · ${label}` : label;
    return (
      <a
        className="registry-repository"
        href={url}
        target="_blank"
        rel="noopener noreferrer"
        title={source}
        aria-label={`${source} (opens in a new tab)`}
      >
        <span>{inline && namespace ? namespace : source}</span>
        <ExportOutlined aria-hidden />
      </a>
    );
  }
  return <>{item.namespace || (item.origin === "Custom" ? "This organization" : item.origin)}</>;
}

function Version({ item }: { item: RegistryEntry }) {
  return item.version ? (
    <span className="registry-release">
      <code className="registry-mono">{item.version}</code>
      {releaseFilter(item) === "prerelease" && <Tag color="gold">Prerelease</Tag>}
      {item.kind === "provider" && item.deprecated && <Tag color="orange">Deprecated</Tag>}
    </span>
  ) : (
    <span className="registry-no-release">No release</span>
  );
}

function Usage({ item }: { item: RegistryEntry }) {
  if (item.kind === "module")
    return (
      <span title={`${item.downloads.toLocaleString()} downloads`}>
        <DownloadOutlined aria-hidden /> {formatCount(item.downloads)} downloads
      </span>
    );
  return item.version ? (
    <span>
      {item.platforms} {item.platforms === 1 ? "platform" : "platforms"}
    </span>
  ) : null;
}

function CopySource({ item }: { item: RegistryEntry }) {
  const { message } = App.useApp();
  const host = registryHostname("");
  if (!host || !item.source) return null;
  const address = `${host}/${item.source}`;
  return (
    <Tooltip title={`Copy ${address}`} trigger={["hover", "focus"]}>
      <Button
        type="text"
        className="registry-copy"
        aria-label={`Copy source address for ${entryLabel(item)}`}
        icon={<CopyOutlined />}
        onClick={() =>
          copyValue(address).then(
            () => message.success({ key: "registry-source", content: "Source address copied" }),
            () => message.error({ key: "registry-source", content: "Could not copy the source address" })
          )
        }
      />
    </Tooltip>
  );
}

export function RegistryCards({ items }: Props) {
  return (
    <ul className="registry-cards">
      {items.map((item) => (
        <li className="registry-card" key={item.id}>
          <div className="registry-card-header">
            <Logo item={item} />
            <Name item={item} />
            <CopySource item={item} />
          </div>
          <div className="registry-card-source">
            <Source item={item} />
          </div>
          {item.description && (
            <p className="registry-description" title={item.description}>
              {item.description}
            </p>
          )}
          <div className="registry-card-footer">
            <Version item={item} />
            <Usage item={item} />
          </div>
          {item.kind === "module" && item.updated && (
            <span className="registry-date">Updated {relativeTime(item.updated)}</span>
          )}
        </li>
      ))}
    </ul>
  );
}

type TableProps = Props & { sort: string; onSort: (value: string) => void };

export function RegistryTable({ items, sort, onSort }: TableProps) {
  const { orgid } = useParams<{ orgid: string }>();
  const navigate = useNavigate();
  const modules = items[0]?.kind === "module";
  const sortable = (key: string) => ({
    key,
    sorter: true,
    sortOrder: sort === key ? ("ascend" as const) : sort === "-" + key ? ("descend" as const) : null,
  });

  const columns: TableColumnsType<RegistryEntry> = [
    {
      title: "Name",
      ...sortable("name"),
      className: "registry-name-col",
      render: (_, item) => (
        <div className="registry-identity">
          <Logo item={item} />
          <div className="registry-entry">
            <Name item={item} />
            <span className="registry-inline-source">
              <Source item={item} inline />
            </span>
            {item.description && (
              <span className="registry-description" title={item.description}>
                {item.description}
              </span>
            )}
          </div>
        </div>
      ),
    },
    {
      title: modules ? "Provider" : "Source",
      ...(modules ? sortable("provider") : { key: "source" }),
      className: "registry-source-col",
      render: (_, item) => <Source item={item} />,
    },
    {
      title: "Version",
      ...sortable("version"),
      className: "registry-version-col",
      render: (_, item) => <Version item={item} />,
    },
    {
      title: modules ? "Downloads" : "Platforms",
      ...sortable(modules ? "downloads" : "platforms"),
      align: "right",
      className: "registry-usage-col",
      render: (_, item) =>
        item.kind === "module" ? (
          <span title={item.downloads.toLocaleString()}>{formatCount(item.downloads)}</span>
        ) : item.version ? (
          item.platforms
        ) : (
          "—"
        ),
    },
  ];
  if (modules)
    columns.push({
      title: "Updated",
      ...sortable("updated"),
      className: "registry-date-col",
      render: (_, item) => (item.kind === "module" && item.updated ? relativeTime(item.updated) : "—"),
    });
  columns.push({
    title: <span className="registry-result-count">Copy source</span>,
    key: "copy",
    className: "registry-copy-col",
    render: (_, item) => <CopySource item={item} />,
  });
  return (
    <Table<RegistryEntry>
      className={`registry-index-table ${modules ? "registry-module-table" : "registry-provider-table"}`}
      size="small"
      rowKey="id"
      dataSource={items}
      columns={columns}
      tableLayout="fixed"
      pagination={false}
      sortDirections={["ascend", "descend", "ascend"]}
      onChange={(_page, _filters, sorter) => {
        if (!Array.isArray(sorter) && sorter.columnKey)
          onSort(`${sorter.order === "descend" ? "-" : ""}${sorter.columnKey}`);
      }}
      onRow={(item) => ({
        onClick: (event) => {
          if ((event.target as HTMLElement).closest("a, button") || window.getSelection()?.toString()) return;
          navigate(entryPath(orgid!, item));
        },
      })}
    />
  );
}
