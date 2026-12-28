import { Button, Checkbox, Tooltip, Typography, Pagination } from "antd";
import { WorkspaceOrigin, listOrigin, rememberWorkspaceOrigin } from "@/modules/workspaces/workspaceOrigin";
import {
  FilterOutlined,
  FolderOutlined,
  LockOutlined,
  CaretUpOutlined,
  CaretDownOutlined,
  DownOutlined,
  RightOutlined,
} from "@ant-design/icons";
import { useEffect, useId, useMemo, useState, type KeyboardEvent } from "react";
import { Link } from "react-router-dom";
import { WorkspaceListItem } from "@/modules/workspaces/types";
import { TagModel } from "@/modules/organizations/types";
import WorkspaceTagChips from "@/modules/workspaces/components/WorkspaceTagChips";
import WorkspaceStatusTag from "@/components/display/WorkspaceStatusTag";
import PolicyStatusTag from "@/components/display/PolicyStatusTag";
import LastRun from "@/modules/workspaces/components/LastRun";
import IacTypeLogo from "@/modules/workspaces/components/IacTypeLogo";
import VcsLogo from "@/components/display/VcsLogo";
import getVcsNameFromUrl from "@/modules/workspaces/utils/getVcsNameFromUrl";
import getVcsTypeFromUrl from "@/modules/workspaces/utils/getVcsTypeFromUrl";
import { azureRepositoryPath } from "@/modules/workspaces/utils/runVcsLinks";
import { WorkspaceSortOption } from "@/modules/workspaces/utils/workspaceSort";
import { COST_ESTIMATION_DISCLAIMER, formatMonthlyCost } from "@/modules/workspaces/utils/costFormat";
import { relativeTime } from "@/modules/utils/dates";
import DriftTag from "@/modules/workspaces/components/DriftTag";
import "./WorkspaceTable.css";

const GROUP_PREVIEW_SIZE = 10;

export type WorkspaceGroup = {
  key: string;
  label: string;
  items: WorkspaceListItem[];
};

type Props = {
  organizationId: string;
  workspaces: WorkspaceListItem[];
  groups?: WorkspaceGroup[];
  /** Organization tags, used to turn the tag ids on each row into names. */
  tags?: TagModel[];
  onSelectProject: (projectId: string | null) => void;
  /** Where "back" leads from a workspace opened here. The organization list unless told otherwise. */
  origin?: WorkspaceOrigin;
  /** The page or the active filter already identifies the project. */
  hideProject?: boolean;
  /** Project defaults are marked in the row's tags popover. */
  defaultTags?: ReadonlyMap<string, string>;
  /** Adds a checkbox to every row and to the header, for actions on several workspaces at once. */
  selection?: { selected: WorkspaceListItem[]; onChange: (rows: WorkspaceListItem[]) => void };
  sortOption: WorkspaceSortOption;
  onSortChange: (option: WorkspaceSortOption) => void;
  page?: number;
  pageSize?: number;
  total?: number;
  onPageChange?: (page: number, pageSize: number) => void;
  /** Project groups the user has collapsed, by group key. Without `onToggleGroup` the headings stay static. */
  collapsedGroups?: ReadonlySet<string>;
  onToggleGroup?: (key: string) => void;
  /** Collapses or expands the given groups; backs "Expand all" and "Collapse all". */
  onSetGroupsCollapsed?: (keys: string[], collapsed: boolean) => void;
  /** Shows every group open, e.g. while a search is active, without touching the stored choices. */
  groupsForcedOpen?: boolean;
};

type SortSpec =
  | {
      asc: WorkspaceSortOption;
      desc: WorkspaceSortOption;
      /** Which way the first click on an unsorted column goes. Ascending unless a column reads better the other way. */
      first?: "asc" | "desc";
    }
  | { single: WorkspaceSortOption };

function activateOnKey(e: KeyboardEvent, callback: () => void) {
  if (e.key === "Enter" || e.key === " ") {
    e.preventDefault();
    callback();
  }
}

function SortableHeader({
  label,
  spec,
  sortOption,
  onSortChange,
}: {
  label: string;
  spec: SortSpec;
  sortOption: WorkspaceSortOption;
  onSortChange: (option: WorkspaceSortOption) => void;
}) {
  if ("single" in spec) {
    const active = sortOption === spec.single;
    const activate = () => onSortChange(spec.single);
    return (
      <button
        type="button"
        className={active ? "workspace-sortable-header workspace-sortable-header--active" : "workspace-sortable-header"}
        aria-label={active ? `${label}, sorted` : undefined}
        onClick={activate}
      >
        {label}
      </button>
    );
  }
  const isAsc = sortOption === spec.asc;
  const isDesc = sortOption === spec.desc;
  const startsDescending = spec.first === "desc";
  // An active column flips; an unsorted one starts the way the column reads best.
  const activate = () => onSortChange(isAsc ? spec.desc : isDesc ? spec.asc : startsDescending ? spec.desc : spec.asc);
  return (
    <button
      type="button"
      className="workspace-sortable-header"
      // A button cannot carry aria-sort, so the state is part of its name.
      aria-label={isAsc ? `${label}, sorted ascending` : isDesc ? `${label}, sorted descending` : undefined}
      onClick={activate}
    >
      {label}
      <span className="workspace-sort-carets" aria-hidden>
        <CaretUpOutlined className={isAsc ? "workspace-sort-caret--active" : undefined} />
        <CaretDownOutlined className={isDesc ? "workspace-sort-caret--active" : undefined} />
      </span>
    </button>
  );
}

// A clone URL can include credentials and query parameters. Only link to the web repository.
function repositoryLink(source?: string) {
  if (!source) return;
  try {
    const url = new URL(source);
    if (url.protocol !== "http:" && url.protocol !== "https:") return;
    const path =
      url.hostname === "dev.azure.com"
        ? "/" + azureRepositoryPath(url.pathname.split("/").filter(Boolean)).join("/")
        : url.pathname;
    const href = url.origin + path;
    return { href, label: getVcsNameFromUrl(href) || url.host };
  } catch {
    return;
  }
}

function WorkspaceRow({
  item,
  organizationId,
  onSelectProject,
  tags,
  origin,
  hideProject,
  defaultTags,
  selection,
  semantic = false,
}: {
  item: WorkspaceListItem;
  organizationId: string;
  onSelectProject: (projectId: string | null) => void;
  tags: TagModel[];
  origin: WorkspaceOrigin;
  hideProject: boolean;
  defaultTags?: ReadonlyMap<string, string>;
  selection?: Props["selection"];
  semantic?: boolean;
}) {
  const checked = !!selection?.selected.some((row) => row.id === item.id);
  const source = item.branch !== "remote-content" ? item.normalizedSource : undefined;
  const repository = repositoryLink(source);
  const engine = item.iacType === "tofu" ? "OpenTofu" : item.iacType === "terraform" ? "Terraform" : item.iacType;
  return (
    <div className="workspace-row" role={semantic ? "row" : undefined}>
      {selection && (
        <div className="workspace-col-select" role={semantic ? "cell" : undefined}>
          <Checkbox
            checked={checked}
            aria-label={`Select ${item.name}`}
            onChange={(event) =>
              selection.onChange(
                event.target.checked
                  ? [...selection.selected, item]
                  : selection.selected.filter((row) => row.id !== item.id)
              )
            }
          />
        </div>
      )}
      <div className="workspace-col-name" role={semantic ? "cell" : undefined}>
        {item.locked && <LockOutlined aria-label="Locked" className="workspace-lock-icon" />}
        <Link
          to={`/organizations/${organizationId}/workspaces/${item.id}`}
          className="workspace-row-link"
          aria-label={`Open workspace ${item.name}`}
          onClick={() => rememberWorkspaceOrigin(item.id, origin)}
        >
          <Typography.Text className="workspace-name" ellipsis title={item.name}>
            {item.name}
          </Typography.Text>
        </Link>
        <WorkspaceTagChips bindings={item.tags} tags={tags} defaultTags={defaultTags} collapsed />
        {!hideProject && item.projectName && (
          <button
            type="button"
            className="workspace-project-filter"
            aria-label={`Show only workspaces in ${item.projectName}`}
            title={item.projectName}
            onClick={() => onSelectProject(item.projectId ?? null)}
          >
            <FolderOutlined aria-hidden />
            <span>{item.projectName}</span>
          </button>
        )}
      </div>
      <div className="workspace-col-status" role={semantic ? "cell" : undefined}>
        <WorkspaceStatusTag status={item.lastStatus} />
        <DriftTag
          driftStatus={item.driftStatus}
          driftAdd={item.driftAdd}
          driftChange={item.driftChange}
          driftDestroy={item.driftDestroy}
          driftAutoPaused={item.driftAutoPaused}
        />
      </div>
      <div className="workspace-col-policy" role={semantic ? "cell" : undefined}>
        <PolicyStatusTag
          status={item.policyComplianceStatus}
          organizationId={organizationId}
          workspaceId={item.id}
          clickable
        />
      </div>
      <div className="workspace-col-run" role={semantic ? "cell" : undefined}>
        <LastRun lastRun={item.lastRun} />
      </div>
      <div className="workspace-col-version" role={semantic ? "cell" : undefined}>
        <span role="img" aria-label={engine} title={engine}>
          <IacTypeLogo type={item.iacType} />
        </span>
        <span>{item.terraformVersion ?? "—"}</span>
      </div>
      <div className="workspace-col-source" role={semantic ? "cell" : undefined}>
        {repository ? (
          <>
            <VcsLogo type={getVcsTypeFromUrl(repository.href)} size={16} />
            <Tooltip title={repository.label} trigger={["hover", "focus"]}>
              <Typography.Link
                href={repository.href}
                target="_blank"
                rel="noreferrer"
                className="workspace-source-link"
              >
                <bdi dir="ltr">{repository.label}</bdi>
              </Typography.Link>
            </Tooltip>
          </>
        ) : source ? (
          "Repository"
        ) : (
          "CLI or API"
        )}
      </div>
      <div className="workspace-col-cost" role={semantic ? "cell" : undefined}>
        <Tooltip
          title={
            item.currentMonthlyCost != null
              ? item.costUpdatedAt
                ? `${COST_ESTIMATION_DISCLAIMER} Updated ${relativeTime(item.costUpdatedAt) ?? item.costUpdatedAt}.`
                : COST_ESTIMATION_DISCLAIMER
              : `No cost estimate recorded yet. ${COST_ESTIMATION_DISCLAIMER}`
          }
        >
          <span>{formatMonthlyCost(item.currentMonthlyCost, item.costCurrency)}</span>
        </Tooltip>
      </div>
    </div>
  );
}

export default function WorkspaceTable({
  organizationId,
  workspaces,
  groups,
  tags = [],
  onSelectProject,
  origin,
  hideProject = false,
  defaultTags,
  selection,
  sortOption,
  onSortChange,
  page: controlledPage,
  pageSize: controlledPageSize,
  total,
  onPageChange,
  collapsedGroups,
  onToggleGroup,
  onSetGroupsCollapsed,
  groupsForcedOpen = false,
}: Props) {
  const listId = useId();
  const rowOrigin = origin ?? listOrigin(organizationId);
  const [internalPage, setInternalPage] = useState(1);
  const [internalPageSize, setInternalPageSize] = useState(20);
  const [expandedGroups, setExpandedGroups] = useState<Set<string>>(new Set());
  const isGrouped = !!groups;
  const collapsible = isGrouped && !!onToggleGroup;
  const isControlled = controlledPage !== undefined && controlledPageSize !== undefined && !!onPageChange;
  const page = controlledPage ?? internalPage;
  const pageSize = controlledPageSize ?? internalPageSize;

  useEffect(() => {
    if (!isControlled) {
      setInternalPage((prev) => Math.min(prev, Math.max(1, Math.ceil(workspaces.length / pageSize))));
    }
  }, [workspaces, pageSize, isControlled]);

  const pagedWorkspaces = useMemo(() => {
    if (isControlled) return workspaces;
    const start = (page - 1) * pageSize;
    return workspaces.slice(start, start + pageSize);
  }, [workspaces, page, pageSize, isControlled]);

  const toggleGroupExpanded = (key: string) => {
    setExpandedGroups((prev) => {
      const next = new Set(prev);
      if (next.has(key)) {
        next.delete(key);
      } else {
        next.add(key);
      }
      return next;
    });
  };

  return (
    <div className="workspace-list">
      {collapsible && onSetGroupsCollapsed && (
        <div className="workspace-group-controls">
          <Button
            type="link"
            size="small"
            disabled={groupsForcedOpen}
            onClick={() =>
              onSetGroupsCollapsed(
                groups!.map((group) => group.key),
                false
              )
            }
          >
            Expand all
          </Button>
          <Button
            type="link"
            size="small"
            disabled={groupsForcedOpen}
            onClick={() =>
              onSetGroupsCollapsed(
                groups!.map((group) => group.key),
                true
              )
            }
          >
            Collapse all
          </Button>
        </div>
      )}
      <div
        className={selection ? "workspace-list-body workspace-list-body--selectable" : "workspace-list-body"}
        role={isGrouped ? undefined : "table"}
        aria-label={isGrouped ? undefined : "Workspaces"}
      >
        <div className="workspace-list-header" role={isGrouped ? undefined : "row"}>
          {selection && (
            <div className="workspace-col-select" role={isGrouped ? undefined : "columnheader"}>
              <Checkbox
                aria-label="Select this page"
                checked={
                  workspaces.length > 0 &&
                  workspaces.every((item) => selection.selected.some((row) => row.id === item.id))
                }
                indeterminate={
                  selection.selected.length > 0 &&
                  !workspaces.every((item) => selection.selected.some((row) => row.id === item.id))
                }
                onChange={(event) => selection.onChange(event.target.checked ? [...workspaces] : [])}
              >
                <span className="workspace-select-page-label">Select this page</span>
              </Checkbox>
            </div>
          )}
          <div className="workspace-col-name" role={isGrouped ? undefined : "columnheader"}>
            <SortableHeader
              label="Name"
              spec={{ asc: "name_asc", desc: "name_desc" }}
              sortOption={sortOption}
              onSortChange={onSortChange}
            />
          </div>
          <div className="workspace-col-status" role={isGrouped ? undefined : "columnheader"}>
            <SortableHeader
              label="Status"
              spec={{ single: "status" }}
              sortOption={sortOption}
              onSortChange={onSortChange}
            />
          </div>
          <div className="workspace-col-policy" role={isGrouped ? undefined : "columnheader"}>
            <span>Policy</span>
          </div>
          <div className="workspace-col-run" role={isGrouped ? undefined : "columnheader"}>
            <SortableHeader
              label="Last run"
              spec={{ asc: "lastRun_asc", desc: "lastRun_desc", first: "desc" }}
              sortOption={sortOption}
              onSortChange={onSortChange}
            />
          </div>
          <div className="workspace-col-version" role={isGrouped ? undefined : "columnheader"}>
            <SortableHeader
              label="Version"
              spec={{ asc: "terraformVersion_asc", desc: "terraformVersion_desc" }}
              sortOption={sortOption}
              onSortChange={onSortChange}
            />
          </div>
          <div className="workspace-col-source" role={isGrouped ? undefined : "columnheader"}>
            <SortableHeader
              label="Source"
              spec={{ asc: "source_asc", desc: "source_desc" }}
              sortOption={sortOption}
              onSortChange={onSortChange}
            />
          </div>
          <div className="workspace-col-cost" role={isGrouped ? undefined : "columnheader"}>
            <SortableHeader
              label="Est. cost/mo"
              spec={{ asc: "cost_asc", desc: "cost_desc", first: "desc" }}
              sortOption={sortOption}
              onSortChange={onSortChange}
            />
          </div>
        </div>

        {isGrouped
          ? groups!.map((group) => {
              const isExpanded = expandedGroups.has(group.key);
              const isCollapsed = collapsible && !groupsForcedOpen && !!collapsedGroups?.has(group.key);
              const unassigned = group.key === "__unassigned__";
              const visibleItems = isControlled || isExpanded ? group.items : group.items.slice(0, GROUP_PREVIEW_SIZE);
              const hiddenCount = group.items.length - visibleItems.length;
              const panelId = `${listId}-group-${group.key}`;
              const heading = (
                <>
                  {collapsible && (isCollapsed ? <RightOutlined aria-hidden /> : <DownOutlined aria-hidden />)}
                  <span className="workspace-group-label">{group.label}</span>{" "}
                  <span className="workspace-group-count">
                    {group.items.length} workspace{group.items.length === 1 ? "" : "s"}
                    {isControlled ? " on this page" : ""}
                  </span>
                </>
              );
              return (
                <div key={group.key}>
                  <div className="workspace-group-divider">
                    {collapsible ? (
                      <button
                        type="button"
                        className="workspace-group-heading"
                        aria-expanded={!isCollapsed}
                        aria-controls={panelId}
                        aria-disabled={groupsForcedOpen || undefined}
                        title={groupsForcedOpen ? "Groups stay open while searching" : undefined}
                        onClick={() => {
                          if (!groupsForcedOpen) onToggleGroup!(group.key);
                        }}
                      >
                        {heading}
                      </button>
                    ) : (
                      heading
                    )}
                    <Button
                      type="link"
                      size="small"
                      icon={<FilterOutlined aria-hidden />}
                      aria-label={unassigned ? "Only unassigned" : `Only this project, ${group.label}`}
                      onClick={() => onSelectProject(group.key)}
                    >
                      {unassigned ? "Only unassigned" : "Only this project"}
                    </Button>
                  </div>
                  <div id={panelId}>
                    {!isCollapsed &&
                      visibleItems.map((item) => (
                        <WorkspaceRow
                          key={item.id}
                          item={item}
                          organizationId={organizationId}
                          onSelectProject={onSelectProject}
                          tags={tags}
                          origin={rowOrigin}
                          hideProject
                          defaultTags={defaultTags}
                          selection={selection}
                        />
                      ))}
                    {!isCollapsed && !isControlled && group.items.length > GROUP_PREVIEW_SIZE && (
                      <div
                        className="workspace-group-show-more"
                        role="button"
                        tabIndex={0}
                        onClick={() => toggleGroupExpanded(group.key)}
                        onKeyDown={(e) => activateOnKey(e, () => toggleGroupExpanded(group.key))}
                      >
                        {isExpanded ? "Show less" : `Show ${hiddenCount} more workspace${hiddenCount === 1 ? "" : "s"}`}
                      </div>
                    )}
                  </div>
                </div>
              );
            })
          : pagedWorkspaces.map((item) => (
              <WorkspaceRow
                key={item.id}
                item={item}
                organizationId={organizationId}
                onSelectProject={onSelectProject}
                tags={tags}
                origin={rowOrigin}
                hideProject={hideProject}
                defaultTags={defaultTags}
                selection={selection}
                semantic
              />
            ))}
      </div>

      {(!isGrouped || isControlled) && (
        <div className="workspace-list-pagination">
          <Pagination
            current={page}
            pageSize={pageSize}
            total={total ?? workspaces.length}
            showSizeChanger
            onChange={(newPage, newPageSize) => {
              if (isControlled) {
                onPageChange(newPage, newPageSize);
              } else {
                setInternalPage(newPage);
                setInternalPageSize(newPageSize);
              }
            }}
          />
        </div>
      )}
    </div>
  );
}
