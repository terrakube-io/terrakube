import { Alert, Button, Checkbox, Flex, Pagination, Segmented, Skeleton, Spin, Typography, message } from "antd";
import { projectOrigin, rememberWorkspaceOrigin } from "@/modules/workspaces/workspaceOrigin";
import { AppstoreOutlined, UnorderedListOutlined } from "@ant-design/icons";
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { Link, useNavigate, useSearchParams } from "react-router-dom";
import { EmptyState } from "@/components/feedback/EmptyState";
import WorkspaceTable from "@/modules/workspaces/components/WorkspaceTable/WorkspaceTable";
import WorkspaceCard from "@/modules/workspaces/components/WorkspaceCard";
import WorkspaceFilter from "@/modules/workspaces/components/WorkspaceFilter";
import EstimatedSpendRollupCard from "@/modules/workspaces/components/EstimatedSpendRollupCard";
import {
  WorkspaceCostSummary,
  WorkspaceListItem,
  WorkspacePageRequest,
  WorkspaceTagFilter,
} from "@/modules/workspaces/types";
import workspaceService from "@/modules/workspaces/workspaceService";
import { WorkspaceSortOption } from "@/modules/workspaces/utils/workspaceSort";
import {
  DriftStatusFilter,
  PolicyComplianceFilter,
  WorkspaceStatusFilter,
} from "@/modules/workspaces/utils/workspaceFilter";
import { TagModel } from "@/modules/organizations/types";
import { ErrorInformation } from "@/modules/api/types";
import { usePolling } from "@/hooks";
import { getStoredListViewMode, setStoredListViewMode } from "@/components/display/ListViewToggle/listViewPreference";
import { SettingsPageHeader } from "@/components/settings/SettingsPageHeader";
import projectService from "./projectService";
import BulkWorkspaceBar from "./BulkWorkspaceBar";
import DisabledReason from "./DisabledReason";
import MoveExistingModal from "./MoveExistingModal";
import { readChoice, readPositiveInt, withViewState } from "./projectLinks";
import { WORKSPACE_STATUS_PALETTE } from "@/modules/workspaces/utils/workspaceStatusPalette";
import "./Projects.css";

type Props = {
  orgid: string;
  projectId: string;
  projectName?: string;
  canManage?: boolean;
  /** Creating a workspace here: wider than managing the project, as the page header has it. */
  canCreate?: boolean;
  /** Removing workspaces from the project needs the organization level right to manage workspaces. */
  canRemove?: boolean;
};

const DEFAULT_PAGE_SIZE = 20;
const DEFAULT_SORT: WorkspaceSortOption = "name_asc";
const POLL_INTERVAL_MS = 10000;
const SEARCH_DEBOUNCE_MS = 300;
const STATUS_VALUES = WORKSPACE_STATUS_PALETTE.map((entry) => entry.value);
const POLICY_VALUES = Object.values(PolicyComplianceFilter) as string[];
const DRIFT_VALUES = Object.values(DriftStatusFilter) as string[];
const SORT_VALUES: WorkspaceSortOption[] = [
  "name_asc",
  "name_desc",
  "lastRun_desc",
  "lastRun_asc",
  "cost_desc",
  "cost_asc",
  "status",
  "source_asc",
  "source_desc",
  "terraformVersion_asc",
  "terraformVersion_desc",
];
const PAGE_SIZES = [10, 20, 50, 100];
// A bulk action runs one request per workspace, so what "select all" reaches has a ceiling.
const MAX_SELECT_ALL = 500;
const SELECT_ALL_FETCH_SIZE = 100;

// Tags travel in the address as "tagId" or "tagId~value", one parameter each.
function readTagFilters(params: URLSearchParams): WorkspaceTagFilter[] {
  return params
    .getAll("tag")
    .map((raw) => {
      const [tagId, ...rest] = raw.split("~");
      return { tagId, value: rest.length ? rest.join("~") : undefined };
    })
    .filter((filter) => filter.tagId);
}

/**
 * The workspaces of one project, a page at a time, with the same filters as the organization list. The project
 * filter, order and paging all run on the server, so the tab never loads the rest of the organization. The
 * parent keys it by project, so a different project starts from the first page.
 */
export default function ProjectWorkspaces({
  orgid,
  projectId,
  projectName = "this project",
  canManage = false,
  canCreate = canManage,
  canRemove = false,
}: Props) {
  const navigate = useNavigate();
  // The filters live in the address, so a filtered list can be shared, bookmarked, and linked to from a number.
  const [searchParams, setSearchParams] = useSearchParams();
  const initial = useRef(searchParams).current;
  const [selected, setSelected] = useState<WorkspaceListItem[]>([]);
  // "page": the rows ticked on the page shown. "all": every workspace the filters match, whatever page it is on.
  const [scope, setScope] = useState<"page" | "all">("page");
  const [selectingAll, setSelectingAll] = useState(false);
  const scopeRef = useRef(scope);
  scopeRef.current = scope;
  // Each change of the list or of the selection starts a new epoch, so a "select all" that is still loading is dropped.
  const selectionEpoch = useRef(0);
  const [workspaces, setWorkspaces] = useState<WorkspaceListItem[]>([]);
  const [total, setTotal] = useState(0);
  const [page, setPage] = useState(readPositiveInt(initial, "page", 1));
  const [pageSize, setPageSize] = useState(
    PAGE_SIZES.includes(readPositiveInt(initial, "size", 0)) ? readPositiveInt(initial, "size", 0) : DEFAULT_PAGE_SIZE
  );
  const [sort, setSort] = useState<WorkspaceSortOption>(readChoice(initial, "sort", SORT_VALUES, DEFAULT_SORT));
  const [search, setSearch] = useState(initial.get("q") ?? "");
  const [debouncedSearch, setDebouncedSearch] = useState(initial.get("q") ?? "");
  const [status, setStatus] = useState<string>(readChoice(initial, "status", STATUS_VALUES, WorkspaceStatusFilter.All));
  const [policyStatus, setPolicyStatus] = useState<string>(
    readChoice(initial, "policy", POLICY_VALUES, PolicyComplianceFilter.All)
  );
  const [driftStatus, setDriftStatus] = useState<string>(
    readChoice(initial, "drift", DRIFT_VALUES, DriftStatusFilter.All)
  );
  const [tagFilters, setTagFilters] = useState<WorkspaceTagFilter[]>(readTagFilters(initial));
  const [drifted, setDrifted] = useState(initial.get("drift") === "1");
  const [statusCounts, setStatusCounts] = useState<Record<string, number>>();
  const [policyCounts, setPolicyCounts] = useState<Record<string, number>>();
  const [driftCounts, setDriftCounts] = useState<Record<string, number>>();
  const [tags, setTags] = useState<TagModel[]>([]);
  // The value each default tag has in the project. A workspace's own value for it is not "from project".
  const [defaultTags, setDefaultTags] = useState<Map<string, string>>(new Map());
  // Remembered with the organization list, so a person who chose cards there finds cards here.
  const [view, setView] = useState<"rows" | "cards">(() => (getStoredListViewMode() === "cards" ? "cards" : "rows"));
  // When the list was last read, so a list that refreshes itself says so.
  const [updatedAt, setUpdatedAt] = useState<Date>();
  // A refresh that failed leaves the old rows on screen, so the list says its rows are older than they look.
  const [refreshFailed, setRefreshFailed] = useState(false);
  const [loading, setLoading] = useState(true);
  const [loaded, setLoaded] = useState(false);
  const [error, setError] = useState<ErrorInformation>();
  const [moveExisting, setMoveExisting] = useState(false);
  const [costSummary, setCostSummary] = useState<WorkspaceCostSummary | null>(null);
  const requestSequence = useRef(0);
  const costSummarySequence = useRef(0);
  const costSummaryInFlight = useRef(false);
  const loadedCountsKey = useRef("");

  useEffect(() => {
    // Only a search that differs from the applied one starts the timer, so opening the page, or a link to page 3, does
    // not fall back to page 1 a moment later.
    if (search === debouncedSearch) return;
    const handle = window.setTimeout(() => {
      setDebouncedSearch(search);
      setPage(1);
      // A new search is a new list: rows ticked in the last one, or an "all" being fetched for it, are not this one's.
      selectionEpoch.current += 1;
      setSelected([]);
      setScope("page");
      setSelectingAll(false);
    }, SEARCH_DEBOUNCE_MS);
    return () => window.clearTimeout(handle);
  }, [search, debouncedSearch]);

  useEffect(() => {
    const next = new URLSearchParams(
      withViewState(
        searchParams,
        {
          q: debouncedSearch.trim(),
          status,
          policy: policyStatus,
          drift: drifted ? "1" : driftStatus !== DriftStatusFilter.All ? driftStatus : undefined,
          sort,
          page,
          size: pageSize,
        },
        {
          status: WorkspaceStatusFilter.All,
          policy: PolicyComplianceFilter.All,
          drift: DriftStatusFilter.All,
          sort: DEFAULT_SORT,
          page: 1,
          size: DEFAULT_PAGE_SIZE,
        }
      )
    );
    // Tags are repeated parameters, so they are rewritten as a set.
    next.delete("tag");
    tagFilters.forEach((filter) => next.append("tag", filter.value ? `${filter.tagId}~${filter.value}` : filter.tagId));
    if (next.toString() !== searchParams.toString()) setSearchParams(next, { replace: true });
  }, [debouncedSearch, status, policyStatus, drifted, driftStatus, sort, page, pageSize, tagFilters]);

  useEffect(() => {
    projectService
      .listProjectDefaultTags(orgid, projectId)
      .then((defaults) => setDefaultTags(new Map(defaults.map((item) => [item.tagId, item.value ?? ""]))))
      .catch(() => setDefaultTags(new Map()));
  }, [orgid, projectId]);

  const fetchCostSummary = useCallback(
    async (fromPoll = false) => {
      if (fromPoll && costSummaryInFlight.current) return;
      const sequence = ++costSummarySequence.current;
      costSummaryInFlight.current = true;
      try {
        const response = await workspaceService.getCostSummary(orgid, projectId);
        if (sequence !== costSummarySequence.current) return;
        if (!response?.isError && response?.data) {
          setCostSummary(response.data);
        }
      } finally {
        if (sequence === costSummarySequence.current) {
          costSummaryInFlight.current = false;
        }
      }
    },
    [orgid, projectId]
  );

  useEffect(() => {
    setCostSummary(null);
    fetchCostSummary();
    return () => {
      costSummaryInFlight.current = false;
      costSummarySequence.current += 1;
    };
  }, [fetchCostSummary]);

  const request = useMemo<WorkspacePageRequest>(
    () => ({
      organizationId: orgid,
      first: pageSize,
      after: (page - 1) * pageSize,
      projectId,
      sort,
      search: debouncedSearch || undefined,
      status,
      policyStatus,
      drift: drifted,
      driftStatus,
      tagFilters,
    }),
    [orgid, projectId, page, pageSize, sort, debouncedSearch, status, policyStatus, drifted, driftStatus, tagFilters]
  );

  const countsKey = useMemo(
    () =>
      JSON.stringify({
        ...request,
        first: 0,
        after: 0,
        sort: "",
        costOnly: request.sort === "cost_desc" || request.sort === "cost_asc",
      }),
    [request]
  );

  const load = useCallback(
    async (silent = false) => {
      const includeStatusCounts = !silent && countsKey !== loadedCountsKey.current;
      const sequence = ++requestSequence.current;
      const response = await workspaceService.listWorkspacePage(request, includeStatusCounts);
      if (sequence !== requestSequence.current) return;

      if (response.isError || !response.data) {
        if (!loaded) {
          setError({
            title: "Could not load workspaces",
            message: [response.error?.status, response.error?.message].filter(Boolean).join(": ") || undefined,
          });
        } else if (!silent) {
          // A failed page or sort change must not look like success.
          message.error(response.error?.message || "Failed to load workspaces");
        } else {
          // A failed poll is not a pop-up every ten seconds, but the "Updated" stamp stops being true.
          setRefreshFailed(true);
        }
        setLoading(false);
        return;
      }

      const {
        workspaces: rows,
        pageInfo,
        statusCounts: statuses,
        policyCounts: policies,
        driftCounts: drifts,
      } = response.data;
      // The last page can disappear while it is open (workspaces moved to another project).
      if (rows.length === 0 && pageInfo.totalRecords > 0 && request.after >= pageInfo.totalRecords) {
        setPage(Math.ceil(pageInfo.totalRecords / request.first));
        return;
      }
      setWorkspaces(rows);
      setTotal(pageInfo.totalRecords);
      if (includeStatusCounts) {
        setStatusCounts(statuses);
        setPolicyCounts(policies);
        setDriftCounts(drifts);
        loadedCountsKey.current = countsKey;
      }
      // Ticked rows stay selected only while they are still on the page, unless every match was selected on purpose.
      if (scopeRef.current === "page") {
        setSelected((current) => current.filter((item) => rows.some((row) => row.id === item.id)));
      }
      setError(undefined);
      setLoaded(true);
      setLoading(false);
      setUpdatedAt(new Date());
      setRefreshFailed(false);
    },
    [request, countsKey, loaded]
  );

  useEffect(() => {
    setLoading(true);
    load();
    return () => {
      requestSequence.current += 1;
    };
    // `load` also changes once the first page arrives, which must not fetch it again.
  }, [request]);

  // The list does not refresh under a hand that is ticking rows or has a dialog open, or in a tab nobody is looking at.
  const pollingPaused = selected.length > 0 || moveExisting;
  const pausedBecause = moveExisting && selected.length === 0 ? "while a dialog is open" : "while rows are selected";
  usePolling(
    async () => {
      if (!document.hidden) await Promise.all([load(true), fetchCostSummary(true)]);
    },
    { interval: POLL_INTERVAL_MS, immediate: false, enabled: !pollingPaused }
  );

  const resetSelection = () => {
    selectionEpoch.current += 1;
    setSelected([]);
    setScope("page");
    setSelectingAll(false);
  };

  const changeSelection = (rows: WorkspaceListItem[]) => {
    // Ticking or unticking one row keeps "all" as it is, and so does any change that still leaves every match ticked.
    // Anything else, such as the header box replacing the selection with the page, is no longer every match.
    if (scope === "all") {
      const before = new Set(selected.map((row) => row.id));
      const after = new Set(rows.map((row) => row.id));
      const changed =
        [...after].filter((id) => !before.has(id)).length + [...before].filter((id) => !after.has(id)).length;
      if (rows.length === 0 || (changed !== 1 && rows.length < total)) setScope("page");
    }
    setSelected(rows);
  };

  // After a partly failed bulk action the rows that failed stay ticked, so the same action can be run on just them.
  const keepSelected = (ids: string[]) => {
    selectionEpoch.current += 1;
    setSelected((rows) => rows.filter((row) => ids.includes(row.id)));
    setScope("page");
    setSelectingAll(false);
  };

  const selectAllMatching = async () => {
    const epoch = ++selectionEpoch.current;
    setSelectingAll(true);
    try {
      // Pages are read by offset, so a workspace added or removed meanwhile can move one onto two pages: by id, once.
      const rows = new Map<string, WorkspaceListItem>();
      for (let after = 0; after < total; after += SELECT_ALL_FETCH_SIZE) {
        const response = await workspaceService.listWorkspacePage(
          { ...request, first: SELECT_ALL_FETCH_SIZE, after },
          false
        );
        if (epoch !== selectionEpoch.current) return;
        if (response.isError || !response.data) throw new Error(response.error?.message);
        response.data.workspaces.forEach((workspace) => rows.set(workspace.id, workspace));
        // A short page is the last one, whatever the total said.
        if (response.data.workspaces.length < SELECT_ALL_FETCH_SIZE) break;
      }
      setSelected([...rows.values()]);
      setScope("all");
    } catch (err: any) {
      if (epoch === selectionEpoch.current) {
        message.error(err?.message || "The matching workspaces could not be loaded");
      }
    } finally {
      if (epoch === selectionEpoch.current) setSelectingAll(false);
    }
  };

  const changeSort = (next: WorkspaceSortOption) => {
    setSort(next);
    setPage(1);
    resetSelection();
  };

  const changePage = (nextPage: number, nextSize: number) => {
    if (nextSize !== pageSize) {
      setPageSize(nextSize);
      setPage(1);
    } else {
      setPage(nextPage);
    }
    // Ticked rows belong to the page they were ticked on, so a bulk action never reaches rows that are out of sight.
    // Selecting every match was asked for by name, so it survives the move to another page.
    if (scope === "page") resetSelection();
  };

  const firstPage =
    <T,>(set: (value: T) => void) =>
    (value: T) => {
      set(value);
      setPage(1);
      resetSelection();
    };

  const costSortActive = sort.startsWith("cost_");
  const filtersActive =
    debouncedSearch !== "" ||
    status !== WorkspaceStatusFilter.All ||
    policyStatus !== PolicyComplianceFilter.All ||
    driftStatus !== DriftStatusFilter.All ||
    tagFilters.length > 0 ||
    drifted ||
    costSortActive;
  const projectIsEmpty = loaded && total === 0 && !filtersActive;
  // The whole page is ticked and more workspaces match than the page holds: offer the rest, as a mailbox does.
  const pageSelected = workspaces.length > 0 && workspaces.every((item) => selected.some((row) => row.id === item.id));
  const pageSelectedSome = workspaces.some((item) => selected.some((row) => row.id === item.id));
  const offerSelectAll =
    scope === "page" &&
    workspaces.length > 0 &&
    total > workspaces.length &&
    workspaces.every((item) => selected.some((row) => row.id === item.id));

  // Clears every filter, and the cost sorts too, which hide the workspaces that have no estimate.
  const clearFilters = () => {
    setSearch("");
    setDebouncedSearch("");
    setStatus(WorkspaceStatusFilter.All);
    setPolicyStatus(PolicyComplianceFilter.All);
    setTagFilters([]);
    setDrifted(false);
    if (costSortActive) setSort(DEFAULT_SORT);
    setPage(1);
    resetSelection();
  };

  return (
    <div className="project-settings-panel project-workspaces-panel">
      <SettingsPageHeader
        docUrl="https://docs.terrakube.io/user-guide/projects/workspace-assignment"
        title="Workspaces"
        description="Workspaces assigned to this project."
      />
      {error && !loaded ? (
        <Alert
          type="error"
          showIcon
          title={error.title}
          description={error.message}
          action={
            <Button
              size="small"
              onClick={() => {
                setLoading(true);
                load();
              }}
            >
              Try again
            </Button>
          }
        />
      ) : projectIsEmpty ? (
        <EmptyState description="No workspaces in this project.">
          <Flex gap={8} justify="center">
            <DisabledReason
              disabled={!canCreate}
              reason="Creating a workspace here needs write access to this project, or Manage Workspaces in the organization."
            >
              <Button
                type="primary"
                disabled={!canCreate}
                onClick={() => navigate(`/organizations/${orgid}/workspaces/create?projectId=${projectId}`)}
              >
                New workspace
              </Button>
            </DisabledReason>
            <DisabledReason
              disabled={!canManage}
              reason="Moving workspaces into this project needs the Admin role on it, or Manage Workspaces in the organization."
            >
              <Button disabled={!canManage} onClick={() => setMoveExisting(true)}>
                Add unassigned
              </Button>
            </DisabledReason>
          </Flex>
        </EmptyState>
      ) : (
        <>
          <WorkspaceFilter
            organizationId={orgid}
            status={status}
            onStatusChange={firstPage(setStatus)}
            policyStatus={policyStatus}
            onPolicyStatusChange={firstPage(setPolicyStatus)}
            policyCounts={policyCounts}
            driftStatus={driftStatus}
            onDriftStatusChange={firstPage(setDriftStatus)}
            driftCounts={driftCounts}
            statusCounts={statusCounts}
            search={search}
            onSearchChange={setSearch}
            tagFilters={tagFilters}
            onTagFiltersChange={firstPage(setTagFilters)}
            drifted={drifted}
            onDriftedChange={firstPage(setDrifted)}
            projectId={null}
            onProjectIdChange={() => undefined}
            groupByProject={false}
            onGroupByProjectChange={() => undefined}
            onTagsLoaded={setTags}
            sortOption={sort}
            onSortChange={firstPage(setSort)}
          />
          <Flex justify="space-between" align="center" className="project-workspaces-toolbar">
            <Segmented
              aria-label="How to list workspaces"
              value={view}
              onChange={(value) => {
                setView(value as "rows" | "cards");
                setStoredListViewMode(value === "cards" ? "cards" : "compact");
              }}
              options={[
                { value: "cards", icon: <AppstoreOutlined />, label: "Cards" },
                { value: "rows", icon: <UnorderedListOutlined />, label: "Compact" },
              ]}
            />
            <Flex gap={12} align="center">
              {updatedAt && (
                <Typography.Text type={refreshFailed ? "warning" : "secondary"} role="status">
                  {refreshFailed
                    ? `Could not refresh, showing the list from ${updatedAt.toLocaleTimeString()}. `
                    : pollingPaused
                      ? `Not refreshing ${pausedBecause}`
                      : `Updated ${updatedAt.toLocaleTimeString()}`}
                  {refreshFailed && (
                    <Button type="link" size="small" onClick={() => load(true)}>
                      Try again
                    </Button>
                  )}
                </Typography.Text>
              )}
              <DisabledReason
                disabled={!canManage}
                reason="Moving workspaces into this project needs the Admin role on it, or Manage Workspaces in the organization."
              >
                <Button disabled={!canManage} onClick={() => setMoveExisting(true)}>
                  Add unassigned
                </Button>
              </DisabledReason>
            </Flex>
          </Flex>
          {/* Always mounted, so a change of the selection is announced; the bar itself comes and goes. */}
          <span className="project-sr-only" role="status" aria-live="polite">
            {selected.length > 0
              ? `${selected.length} workspace${selected.length === 1 ? "" : "s"} selected${scope === "all" ? " across all pages" : ""}`
              : ""}
          </span>
          {canManage && (
            <BulkWorkspaceBar
              orgid={orgid}
              projectId={projectId}
              selected={selected}
              total={total}
              tags={tags}
              scope={scope}
              onSelectAll={offerSelectAll ? selectAllMatching : undefined}
              selectAllDisabledReason={
                total > MAX_SELECT_ALL
                  ? `Bulk actions reach up to ${MAX_SELECT_ALL} workspaces at a time. Narrow the filters first.`
                  : undefined
              }
              selectingAll={selectingAll}
              canRemove={canRemove}
              onClear={resetSelection}
              onKeepSelected={keepSelected}
              onDone={() => load(true)}
            />
          )}
          <EstimatedSpendRollupCard
            workspaces={workspaces}
            summary={costSummary}
            title={costSummary ? "Estimated Project Monthly Spend" : "Estimated Project Monthly Spend (Current Page)"}
            costSortActive={costSortActive}
            filtersActive={
              debouncedSearch !== "" ||
              status !== WorkspaceStatusFilter.All ||
              policyStatus !== PolicyComplianceFilter.All ||
              tagFilters.length > 0 ||
              drifted
            }
          />
          {!loaded ? (
            <div role="status" aria-busy="true" aria-label="Loading workspaces">
              {Array.from({ length: 6 }, (_, index) => (
                <Skeleton key={index} active title={false} paragraph={{ rows: 1, width: "100%" }} />
              ))}
            </div>
          ) : workspaces.length === 0 ? (
            // The same in both views: a list that matches nothing says so, and says how to get back.
            <EmptyState
              description={
                costSortActive &&
                debouncedSearch === "" &&
                status === WorkspaceStatusFilter.All &&
                policyStatus === PolicyComplianceFilter.All &&
                tagFilters.length === 0 &&
                !drifted
                  ? "No workspaces have a cost estimate yet."
                  : filtersActive
                    ? "No workspaces match these filters."
                    : "No workspaces assigned to this project yet."
              }
            >
              {filtersActive && <Button onClick={clearFilters}>Clear filters</Button>}
            </EmptyState>
          ) : view === "rows" ? (
            <Spin spinning={loading}>
              <WorkspaceTable
                organizationId={orgid}
                workspaces={workspaces}
                tags={tags}
                onSelectProject={() => undefined}
                origin={projectOrigin(orgid, projectId)}
                hideProject
                defaultTags={defaultTags}
                selection={canManage ? { selected, onChange: changeSelection } : undefined}
                sortOption={sort}
                onSortChange={changeSort}
                page={page}
                pageSize={pageSize}
                total={total}
                onPageChange={changePage}
              />
            </Spin>
          ) : (
            <Spin spinning={loading}>
              {canManage && (
                <Checkbox
                  className="projects-card-select-page"
                  checked={pageSelected}
                  indeterminate={pageSelectedSome && !pageSelected}
                  onChange={(event) =>
                    changeSelection(
                      event.target.checked
                        ? [...selected, ...workspaces.filter((item) => !selected.some((row) => row.id === item.id))]
                        : // With every match selected, unticking the page box clears the selection, as the table's header box does:
                          // taking only this page out would leave rows that are out of sight under a "this page only" label.
                          scope === "all"
                          ? []
                          : selected.filter((row) => !workspaces.some((item) => item.id === row.id))
                    )
                  }
                >
                  Select this page
                </Checkbox>
              )}
              <div className="projects-card-grid">
                {workspaces.map((item) => (
                  <div key={item.id} className="workspace-card-cell">
                    <Link
                      to={`/organizations/${orgid}/workspaces/${item.id}`}
                      aria-label={`Open workspace ${item.name}`}
                      className="workspace-card-link"
                      onClick={() => rememberWorkspaceOrigin(item.id, projectOrigin(orgid, projectId))}
                    />
                    {canManage && (
                      <Checkbox
                        className="workspace-card-select"
                        aria-label={`Select ${item.name}`}
                        checked={selected.some((row) => row.id === item.id)}
                        onChange={(event) =>
                          changeSelection(
                            event.target.checked ? [...selected, item] : selected.filter((row) => row.id !== item.id)
                          )
                        }
                      />
                    )}
                    <WorkspaceCard item={item} tags={tags} organizationId={orgid} hideProject />
                  </div>
                ))}
              </div>
              <Pagination
                className="projects-card-pagination"
                current={page}
                pageSize={pageSize}
                total={total}
                showSizeChanger
                hideOnSinglePage={total <= pageSize}
                onChange={changePage}
              />
            </Spin>
          )}
        </>
      )}
      <MoveExistingModal
        orgid={orgid}
        projectId={projectId}
        projectName={projectName}
        open={moveExisting}
        onClose={() => setMoveExisting(false)}
        onMoved={() => load(true)}
        canRemove={canRemove}
      />
    </div>
  );
}
