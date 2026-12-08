import type { InputRef } from "antd";
import { useSlashToFocus } from "@/modules/projects/useSlashToFocus";
import {
  CloseOutlined,
  DeleteOutlined,
  DiffOutlined,
  DownOutlined,
  PlusOutlined,
  SearchOutlined,
} from "@ant-design/icons";
import { Button, Input, Popover, Select, Switch, Tag } from "antd";
import clsx from "classnames";
import { useEffect, useMemo, useRef, useState } from "react";
import organizationService from "@/modules/organizations/organizationService";
import { TagModel } from "@/modules/organizations/types";
import { WorkspaceTagFilter } from "@/modules/workspaces/types";
import { formatWorkspaceTag } from "../utils/workspaceTags";
import WorkspaceTagLabel from "./WorkspaceTagLabel";
import { TAG_VALUE_MAX_LENGTH } from "../utils/tagLimits";
import { WorkspaceSortOption, WORKSPACE_SORT_OPTIONS } from "../utils/workspaceSort";
import { WorkspaceStatusFilter, PolicyComplianceFilter, DriftStatusFilter } from "../utils/workspaceFilter";
import { WORKSPACE_STATUS_PALETTE } from "../utils/workspaceStatusPalette";
import "./WorkspaceFilter.css";

type Props = {
  organizationId: string;
  status: string;
  onStatusChange: (status: string) => void;
  policyStatus?: string;
  onPolicyStatusChange?: (status: string) => void;
  policyCounts?: Record<string, number>;
  driftStatus?: string;
  onDriftStatusChange?: (status: string) => void;
  driftCounts?: Record<string, number>;
  search: string;
  onSearchChange: (search: string) => void;
  tagFilters: WorkspaceTagFilter[];
  onTagFiltersChange: (tagFilters: WorkspaceTagFilter[]) => void;
  projectId: string | null;
  onProjectIdChange: (projectId: string | null) => void;
  groupByProject: boolean;
  onGroupByProjectChange: (value: boolean) => void;
  onTagsLoaded: (tags: TagModel[]) => void;
  sortOption: WorkspaceSortOption;
  onSortChange: (option: WorkspaceSortOption) => void;
  projects?: { id: string; name: string }[];
  compact?: boolean;
  statusCounts?: Record<string, number>;
  /** Offered where the list can be narrowed to the workspaces whose last drift check found changes. */
  drifted?: boolean;
  onDriftedChange?: (drifted: boolean) => void;
};

export default function WorkspaceFilter({
  organizationId,
  status,
  onStatusChange,
  policyStatus,
  onPolicyStatusChange,
  policyCounts,
  driftStatus,
  onDriftStatusChange,
  driftCounts,
  search,
  onSearchChange,
  tagFilters,
  onTagFiltersChange,
  projectId,
  onProjectIdChange,
  groupByProject,
  onGroupByProjectChange,
  onTagsLoaded,
  sortOption,
  onSortChange,
  projects = [],
  compact = false,
  statusCounts,
  drifted = false,
  onDriftedChange,
}: Props) {
  const [searchInputValue, setSearchInputValue] = useState(search);
  const searchRef = useRef<InputRef>(null);
  useSlashToFocus(searchRef);
  const [tags, setTags] = useState<TagModel[]>([]);

  // The parent can change the search without the box (a reset, a saved view, a link); the box follows it.
  useEffect(() => {
    setSearchInputValue(search);
  }, [search]);

  useEffect(() => {
    let cancelled = false;

    organizationService
      .listOrganizationTags(organizationId)
      .then((loadedTags) => {
        if (cancelled) return;
        setTags(loadedTags);
        onTagsLoaded(loadedTags);
      })
      .catch((err: unknown) => {
        console.error(err);
      });

    return () => {
      cancelled = true;
    };
    // onTagsLoaded is intentionally excluded: the parent passes a new
    // inline function on every render, which would otherwise refetch in a loop.
  }, [organizationId]);

  const tagOptions = useMemo(() => tags.map((t) => ({ label: t.name, value: t.id })), [tags]);

  const [isTagsPopoverOpen, setIsTagsPopoverOpen] = useState(false);
  const [tempTagRows, setTempTagRows] = useState<{ key: string; value: string }[]>([{ key: "", value: "" }]);

  const handleOpenChange = (newOpen: boolean) => {
    if (newOpen) {
      if (tagFilters.length > 0) {
        setTempTagRows(tagFilters.map((filter) => ({ key: filter.tagId, value: filter.value ?? "" })));
      } else {
        setTempTagRows([{ key: "", value: "" }]);
      }
    }
    setIsTagsPopoverOpen(newOpen);
  };

  // Like every other filter here, the tag filter applies as it is set: no Apply button to forget.
  const commitRows = (rows: { key: string; value: string }[]) => {
    // A row without a value matches the key whatever value it carries.
    onTagFiltersChange(
      rows.filter((row) => row.key).map((row) => ({ tagId: row.key, value: row.value.trim() || undefined }))
    );
  };

  const handleClearTags = () => {
    onTagFiltersChange([]);
    setIsTagsPopoverOpen(false);
  };

  const addFilterRow = () => {
    setTempTagRows([...tempTagRows, { key: "", value: "" }]);
  };

  // Removing the last row leaves an empty one, so the popover always has a row to fill in
  const removeFilterRow = (index: number) => {
    const newRows = tempTagRows.filter((_, current) => current !== index);
    const kept = newRows.length > 0 ? newRows : [{ key: "", value: "" }];
    setTempTagRows(kept);
    commitRows(kept);
  };

  const updateFilterRow = (index: number, field: "key" | "value", val: string) => {
    const newRows = [...tempTagRows];
    newRows[index] = { ...newRows[index], [field]: val };
    setTempTagRows(newRows);
    // A key is a choice and applies at once; a value is typed, so it applies when the box is left.
    if (field === "key") commitRows(newRows);
  };

  const tagsContent = (
    <div className="workspace-tag-filter">
      <div className="workspace-tag-filter-header" aria-hidden="true">
        <span>Tag key</span>
        <span>Value (optional)</span>
      </div>
      {tempTagRows.map((row, index) => (
        <div key={index} className="workspace-tag-filter-row">
          <Select
            showSearch
            aria-label="Tag key"
            placeholder="Select a key"
            options={tagOptions}
            optionFilterProp="label"
            value={row.key || undefined}
            onChange={(val) => updateFilterRow(index, "key", val)}
            notFoundContent="No tags in this organization"
          />
          <Input
            aria-label="Tag value"
            placeholder="Any value"
            value={row.value}
            maxLength={TAG_VALUE_MAX_LENGTH}
            onChange={(e) => updateFilterRow(index, "value", e.target.value)}
            onBlur={(event) => {
              // Remove and Clear apply the change themselves, so the blur that leads to them must not apply it first.
              const next = event.relatedTarget;
              if (next instanceof HTMLElement && next.matches(".workspace-tag-filter-clear, [data-tag-filter-remove]"))
                return;
              commitRows(tempTagRows);
            }}
            onPressEnter={() => commitRows(tempTagRows)}
          />
          <Button
            type="text"
            icon={<DeleteOutlined />}
            aria-label="Remove this tag filter"
            data-tag-filter-remove=""
            onClick={() => removeFilterRow(index)}
          />
        </div>
      ))}
      <Button type="link" icon={<PlusOutlined />} className="workspace-tag-filter-add" onClick={addFilterRow}>
        Filter by another tag
      </Button>
      <div className="workspace-tag-filter-footer">
        {tagFilters.length > 0 && (
          <Button type="link" className="workspace-tag-filter-clear" onClick={handleClearTags}>
            Clear
          </Button>
        )}
        <Button type="primary" onClick={() => setIsTagsPopoverOpen(false)}>
          Done
        </Button>
      </div>
    </div>
  );

  // A cost sort leaves out the workspaces that have no estimate, so it narrows the list like a filter does.
  const costSorted = sortOption === "cost_asc" || sortOption === "cost_desc";
  const hasActiveFilters =
    costSorted ||
    status !== WorkspaceStatusFilter.All ||
    (policyStatus && policyStatus !== PolicyComplianceFilter.All) ||
    (driftStatus && driftStatus !== DriftStatusFilter.All) ||
    tagFilters.length > 0 ||
    !!projectId ||
    drifted ||
    search.trim() !== "";
  const handleClearFilters = () => {
    setSearchInputValue("");
    onSearchChange("");
    onStatusChange(WorkspaceStatusFilter.All);
    if (onPolicyStatusChange) {
      onPolicyStatusChange(PolicyComplianceFilter.All);
    }
    if (onDriftStatusChange) {
      onDriftStatusChange(DriftStatusFilter.All);
    }
    onTagFiltersChange([]);
    setTempTagRows([{ key: "", value: "" }]);
    onProjectIdChange(null);
    onDriftedChange?.(false);
    if (costSorted) onSortChange("name_asc");
  };

  // A count that is not known yet is left out of the label, never drawn as 0.
  const withCount = (label: string, count: number | undefined) => (count === undefined ? label : `${label} (${count})`);

  const driftOptions = [
    { value: DriftStatusFilter.All, label: withCount("All drift states", driftCounts?.All) },
    { value: DriftStatusFilter.Drifted, label: withCount("Drifted", driftCounts?.drifted) },
    { value: DriftStatusFilter.Clean, label: withCount("Clean", driftCounts?.clean) },
    { value: DriftStatusFilter.Enabled, label: withCount("Drift enabled", driftCounts?.enabled) },
    { value: DriftStatusFilter.AutoPaused, label: withCount("Drift paused", driftCounts?.auto_paused) },
  ];
  const policyOptions = [
    { value: PolicyComplianceFilter.All, label: withCount("All policies", policyCounts?.All) },
    { value: PolicyComplianceFilter.Compliant, label: withCount("Compliant", policyCounts?.COMPLIANT) },
    { value: PolicyComplianceFilter.NonCompliant, label: withCount("Non-compliant", policyCounts?.NON_COMPLIANT) },
    { value: PolicyComplianceFilter.Exempted, label: withCount("Exempted", policyCounts?.EXEMPTED) },
    { value: PolicyComplianceFilter.Unknown, label: withCount("Unknown", policyCounts?.UNKNOWN) },
  ];

  // Statuses nobody is in stay out of the way; "All" and the selected one always show. Once a status has shown, it
  // stays while this list is open (at 0 if it empties), so the row does not reflow under the pointer as runs finish.
  // What was seen belongs to the list it was seen in, so another organization or project starts again.
  const [seenStatuses, setSeenStatuses] = useState<Set<string>>(new Set());
  useEffect(() => {
    setSeenStatuses(new Set());
  }, [organizationId, projectId]);
  useEffect(() => {
    if (!statusCounts) return;
    const present = WORKSPACE_STATUS_PALETTE.filter((opt) => (statusCounts[opt.value] ?? 0) > 0).map(
      (opt) => opt.value
    );
    setSeenStatuses((before) =>
      present.every((value) => before.has(value)) ? before : new Set([...before, ...present])
    );
  }, [statusCounts]);
  const visibleStatuses = WORKSPACE_STATUS_PALETTE.filter(
    (opt) =>
      opt.value === WorkspaceStatusFilter.All ||
      opt.value === status ||
      statusCounts === undefined ||
      (statusCounts[opt.value] ?? 0) > 0 ||
      seenStatuses.has(opt.value)
  );

  return (
    <div className={clsx("workspace-filter-container", { "workspace-filter-container--compact": compact })}>
      <div className="workspace-filter-controls">
        <Input
          ref={searchRef}
          aria-label="Search workspaces by name"
          placeholder="Search by name"
          prefix={<SearchOutlined />}
          suffix={searchInputValue ? undefined : <kbd className="search-shortcut">/</kbd>}
          value={searchInputValue}
          onChange={(e) => {
            setSearchInputValue(e.target.value);
            onSearchChange(e.target.value);
          }}
          allowClear
          className="workspace-search-input"
        />
        {projects.length > 0 && (
          <Select
            showSearch
            allowClear
            aria-label="Project"
            placeholder="All projects"
            value={projectId ?? undefined}
            onChange={(val) => onProjectIdChange(val ?? null)}
            optionFilterProp="label"
            options={[
              { label: "(Unassigned)", value: "__unassigned__" },
              ...projects.map((p) => ({ label: p.name, value: p.id })),
            ]}
            className="workspace-project-select"
          />
        )}
        {onPolicyStatusChange && (
          <Select
            aria-label="Policy status"
            value={policyStatus || PolicyComplianceFilter.All}
            onChange={(val) => onPolicyStatusChange(val)}
            options={policyOptions}
            className="workspace-policy-select"
            data-testid="workspace-policy-filter-select"
          />
        )}
        {onDriftStatusChange && (
          <Select
            aria-label="Drift status"
            value={driftStatus || DriftStatusFilter.All}
            onChange={(val) => onDriftStatusChange(val)}
            options={driftOptions}
            className="workspace-drift-select"
            data-testid="workspace-drift-filter-select"
          />
        )}
        <Popover
          content={tagsContent}
          trigger="click"
          open={isTagsPopoverOpen}
          onOpenChange={handleOpenChange}
          placement="bottomRight"
          arrow={false}
        >
          <Button aria-haspopup="dialog" aria-expanded={isTagsPopoverOpen} className="workspace-tags-button">
            Tags
            {tagFilters.length > 0 && <span className="workspace-tags-count">{tagFilters.length}</span>}
            <DownOutlined />
          </Button>
        </Popover>
        <Select
          aria-label="Sort by"
          value={sortOption}
          onChange={onSortChange}
          options={WORKSPACE_SORT_OPTIONS}
          className="workspace-sort-select"
        />
      </div>

      <div className="workspace-filter-status-row">
        <div className="workspace-status-pills" role="group" aria-label="Filter by status">
          {visibleStatuses.map((opt) => (
            <button
              key={opt.value}
              type="button"
              aria-pressed={status === opt.value}
              data-status={opt.value}
              className={clsx("workspace-status-pill", { "workspace-status-pill--active": status === opt.value })}
              onClick={() => onStatusChange(opt.value)}
            >
              {opt.icon}
              {opt.label}
              {statusCounts?.[opt.value] !== undefined && (
                <span className="workspace-status-count">{statusCounts[opt.value]}</span>
              )}
            </button>
          ))}
        </div>
        {/* Drift is not a status: it combines with one, so it is a group of its own. */}
        {onDriftedChange && (
          <div className="workspace-status-pills" role="group" aria-label="Also show">
            <button
              type="button"
              aria-pressed={drifted}
              className={clsx("workspace-status-pill", { "workspace-status-pill--active": drifted })}
              onClick={() => onDriftedChange(!drifted)}
            >
              <DiffOutlined aria-hidden />
              Drifted
              {statusCounts?.drifted !== undefined && (
                <span className="workspace-status-count">{statusCounts.drifted}</span>
              )}
            </button>
          </div>
        )}
        {hasActiveFilters && (
          <button type="button" className="workspace-clear-filters" onClick={handleClearFilters}>
            Clear all
          </button>
        )}
        {compact && (
          <span className="workspace-group-toggle">
            <Switch
              id="workspace-group-by-project"
              size="small"
              checked={groupByProject}
              onChange={(checked) => onGroupByProjectChange(checked)}
            />
            <label htmlFor="workspace-group-by-project">Group by project</label>
          </span>
        )}
      </div>
      {tagFilters.length > 0 && (
        <div className="workspace-active-tags" role="group" aria-label="Active tag filters">
          <span className="workspace-active-tags-label">Filtering by tag</span>
          {tagFilters.map((filter) => (
            <Tag
              key={`${filter.tagId}:${filter.value ?? ""}`}
              title={formatWorkspaceTag(filter, tags)}
              closable
              closeIcon={<CloseOutlined aria-label={`Remove the tag filter ${formatWorkspaceTag(filter, tags)}`} />}
              onClose={(e) => {
                e.preventDefault();
                onTagFiltersChange(tagFilters.filter((current) => current !== filter));
              }}
            >
              <WorkspaceTagLabel binding={filter} tags={tags} />
            </Tag>
          ))}
        </div>
      )}
    </div>
  );
}
