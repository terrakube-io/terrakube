import { Flex, List, message, Pagination, Space } from "antd";
import { listOrigin, rememberWorkspaceOrigin } from "@/modules/workspaces/workspaceOrigin";
import PageWrapper from "@/components/layout/PageWrapper/PageWrapper";
import { ImportOutlined, PlusOutlined } from "@ant-design/icons";
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import WorkspaceFilter from "@/modules/workspaces/components/WorkspaceFilter";
import EstimatedSpendRollupCard from "@/modules/workspaces/components/EstimatedSpendRollupCard";
import {
  WorkspaceCostSummary,
  WorkspaceListItem,
  WorkspacePageInfo,
  WorkspacePageRequest,
} from "@/modules/workspaces/types";
import { DriftStatusFilter } from "@/modules/workspaces/utils/workspaceFilter";
import { Link, useParams } from "react-router-dom";
import { LinkButton } from "@/components/navigation/LinkButton";
import workspaceService from "@/modules/workspaces/workspaceService";
import { useOrganizationJobStatusSubscription, usePolling } from "@/hooks";
import { ORGANIZATION_ARCHIVE, ORGANIZATION_NAME } from "../../config/actionTypes";
import { TagModel } from "./types";
import WorkspaceCard from "@/modules/workspaces/components/WorkspaceCard";
import WorkspaceTable from "@/modules/workspaces/components/WorkspaceTable/WorkspaceTable";
import ListViewToggle from "@/components/display/ListViewToggle/ListViewToggle";
import { getStoredListViewMode, ListViewMode } from "@/components/display/ListViewToggle/listViewPreference";
import { useWorkspaceFilterState } from "@/modules/workspaces/hooks/useWorkspaceFilterState";
import { useCollapsedProjectGroups } from "@/modules/workspaces/hooks/useCollapsedProjectGroups";
import { useAuth } from "@/config/authConfig";
import {
  getStoredWorkspaceSortOption,
  setStoredWorkspaceSortOption,
  WorkspaceSortOption,
} from "@/modules/workspaces/utils/workspaceSort";
import projectService from "@/modules/projects/projectService";
import { ErrorInformation } from "@/modules/api/types";
import "./OrganizationDetailsPage.css";

type Props = {
  organizationName: string;
  setOrganizationName: React.Dispatch<React.SetStateAction<string>>;
};

const DEFAULT_PAGE_SIZE = 20;
const PAGE_POLL_MS = 10000;
const STATUS_REFRESH_MS = 2000;

export default function OrganizationsDetailPage({ organizationName, setOrganizationName }: Props) {
  const { orgid: id } = useParams();
  const filterState = useWorkspaceFilterState();
  const auth = useAuth();
  const collapsedGroups = useCollapsedProjectGroups(auth.user?.profile?.sub, id);
  const [workspaces, setWorkspaces] = useState<WorkspaceListItem[]>([]);
  const [sortOption, setSortOption] = useState<WorkspaceSortOption>(() => getStoredWorkspaceSortOption());
  const [tags, setTags] = useState<TagModel[]>([]);
  const [projects, setProjects] = useState<{ id: string; name: string }[]>([]);
  const [projectsLoaded, setProjectsLoaded] = useState(false);
  const [listViewMode, setListViewMode] = useState<ListViewMode>(() => getStoredListViewMode());
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(DEFAULT_PAGE_SIZE);
  const [pageInfo, setPageInfo] = useState<WorkspacePageInfo>({ hasNextPage: false, totalRecords: 0 });
  const [statusCounts, setStatusCounts] = useState<Record<string, number>>({});
  const [policyCounts, setPolicyCounts] = useState<Record<string, number>>({});
  const [driftCounts, setDriftCounts] = useState<Record<string, number>>({});
  const [costSummary, setCostSummary] = useState<WorkspaceCostSummary | null>(null);
  const costSummarySequence = useRef(0);
  const costSummaryInFlight = useRef(false);
  const [debouncedSearch, setDebouncedSearch] = useState(filterState.search);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<ErrorInformation>();
  const requestSequence = useRef(0);
  const lastAppliedSequence = useRef(0);
  const pageBusyUntil = useRef(0);
  const pollDeferred = useRef(false);
  const statusRefresh = useRef<number | undefined>(undefined);
  const loadedOnce = useRef(false);
  const statusRevision = useRef(0);
  const loadedCounts = useRef({ key: "", revision: 0 });

  useEffect(() => {
    const timeout = window.setTimeout(() => setDebouncedSearch(filterState.search), 300);
    return () => window.clearTimeout(timeout);
  }, [filterState.search]);

  useEffect(() => {
    setPage(1);
  }, [
    id,
    debouncedSearch,
    filterState.status,
    filterState.policyStatus,
    filterState.driftStatus,
    filterState.tagFilters,
    filterState.projectId,
    sortOption,
    pageSize,
  ]);

  const request = useMemo<WorkspacePageRequest | null>(() => {
    if (!id) return null;
    return {
      organizationId: id,
      first: pageSize,
      after: (page - 1) * pageSize,
      search: debouncedSearch,
      status: filterState.status,
      policyStatus: filterState.policyStatus,
      driftStatus: filterState.driftStatus,
      tagFilters: filterState.tagFilters,
      projectId: filterState.projectId,
      sort: sortOption,
    };
  }, [
    id,
    page,
    pageSize,
    debouncedSearch,
    filterState.status,
    filterState.policyStatus,
    filterState.driftStatus,
    filterState.tagFilters,
    filterState.projectId,
    sortOption,
  ]);

  // Facet counts only depend on the filters (and whether cost-only sorting is active), so page turns reuse them.
  const countsKey = useMemo(
    () =>
      request
        ? JSON.stringify({ ...request, first: 0, after: 0, sort: "", costOnly: request.sort.startsWith("cost_") })
        : "",
    [request]
  );

  const cancelStatusRefresh = useCallback(() => {
    window.clearTimeout(statusRefresh.current);
    statusRefresh.current = undefined;
  }, []);

  const fetchPage = useCallback(
    async (source: "navigation" | "poll" | "event" = "navigation") => {
      const silent = source !== "navigation";
      if (!request) return;
      if (silent && performance.now() < pageBusyUntil.current) {
        if (source === "poll") pollDeferred.current = true;
        return;
      }
      pollDeferred.current = false;
      cancelStatusRefresh();
      // Keep event reads cheap. The next poll picks up changed facets, including events during a count.
      const revision = statusRevision.current;
      const includeStatusCounts =
        source !== "event" &&
        (countsKey !== loadedCounts.current.key || (source === "poll" && revision !== loadedCounts.current.revision));
      const sequence = ++requestSequence.current;
      // The API client has no timeout. Let a later poll recover if this request stalls.
      pageBusyUntil.current = performance.now() + 2 * PAGE_POLL_MS;
      const response = await workspaceService.listWorkspacePage(request, includeStatusCounts).finally(() => {
        if (sequence === requestSequence.current) pageBusyUntil.current = 0;
      });
      // A newer request may still be pending. Only a newer result or navigation invalidates this one.
      if (sequence <= lastAppliedSequence.current) return;
      lastAppliedSequence.current = sequence;

      if (response.isError || !response.data) {
        const status = response.error?.statusCode ?? response.responseCode;
        if (status === 401 || status === 403) {
          cancelStatusRefresh();
          loadedOnce.current = false;
          loadedCounts.current = { key: "", revision: 0 };
          setWorkspaces([]);
          costSummarySequence.current++;
          costSummaryInFlight.current = false;
          setCostSummary(null);
        }
        if (!loadedOnce.current) {
          setError({
            title: response.error?.status || "Failed to load workspaces",
            message: response.error?.message,
          });
        } else if (!silent) {
          // Polling failures stay quiet; a failed search, filter or page change must not look like success.
          message.error(response.error?.message || "Failed to load workspaces");
        }
        setLoading(false);
        return;
      }

      setWorkspaces(response.data.workspaces);
      if (response.data.organizationName) {
        sessionStorage.setItem(ORGANIZATION_NAME, response.data.organizationName);
        setOrganizationName(response.data.organizationName);
      }
      loadedOnce.current = true;
      setPageInfo(response.data.pageInfo);
      // A status change can remove the last row on a filtered page.
      const lastPage = Math.max(1, Math.ceil(response.data.pageInfo.totalRecords / request.first));
      if (request.after >= lastPage * request.first) setPage(lastPage);
      if (includeStatusCounts) {
        setStatusCounts(response.data.statusCounts);
        setPolicyCounts(response.data.policyCounts);
        setDriftCounts(response.data.driftCounts ?? {});
        loadedCounts.current = { key: countsKey, revision };
      }
      setError(undefined);
      setLoading(false);
    },
    [request, countsKey, setOrganizationName, cancelStatusRefresh]
  );

  useEffect(() => {
    fetchPage();
    return () => {
      lastAppliedSequence.current = requestSequence.current;
      pageBusyUntil.current = 0;
      cancelStatusRefresh();
    };
  }, [fetchPage, cancelStatusRefresh]);

  const fetchCostSummary = useCallback(
    async (fromPoll = false) => {
      if (!id) return;
      if (fromPoll && costSummaryInFlight.current) return;
      const sequence = ++costSummarySequence.current;
      costSummaryInFlight.current = true;
      try {
        const response = await workspaceService.getCostSummary(id, filterState.projectId);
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
    [id, filterState.projectId]
  );

  useEffect(() => {
    setCostSummary(null);
    fetchCostSummary();
    return () => {
      costSummaryInFlight.current = false;
      costSummarySequence.current += 1;
    };
  }, [fetchCostSummary]);

  useEffect(() => {
    if (!id) return;
    sessionStorage.setItem(ORGANIZATION_ARCHIVE, id);
    setProjectsLoaded(false);

    projectService.listProjects(id).then((response) => {
      if (!response.isError && response.data) {
        setProjects(response.data.map((project) => ({ id: project.id, name: project.name })));
        setProjectsLoaded(true);
      }
    });
  }, [id, setOrganizationName]);

  // The project filter is kept in sessionStorage across organizations; drop it when it points to a
  // project that does not belong to this organization, otherwise the server-side filter matches nothing.
  useEffect(() => {
    const { projectId, setProjectId } = filterState;
    if (!projectsLoaded || !projectId || projectId === "__unassigned__") return;
    if (!projects.some((project) => project.id === projectId)) setProjectId(null);
  }, [projectsLoaded, projects, filterState.projectId]);

  usePolling(
    async () => {
      await Promise.all([fetchPage("poll"), fetchCostSummary(true)]);
    },
    {
      interval: PAGE_POLL_MS,
      enabled: Boolean(request),
      immediate: false,
    }
  );

  useOrganizationJobStatusSubscription({
    organizationId: id ?? "",
    enabled: Boolean(id),
    onEvent: ({ workspaceId }) => {
      // A job finishing can leave another job at the head of the queue. Read the workspace status from Elide.
      statusRevision.current++;
      if (document.hidden || statusRefresh.current !== undefined) return;
      if (!workspaces.some((workspace) => workspace.id === workspaceId)) return;

      // Coalesce visible changes, including events arriving while a page request is in flight.
      const refresh = () => {
        statusRefresh.current = undefined;
        if (document.hidden) return;
        if (pageBusyUntil.current) {
          statusRefresh.current = window.setTimeout(refresh, STATUS_REFRESH_MS);
        } else {
          // A busy page can miss every poll. Let the next scheduled read take its place.
          void fetchPage(pollDeferred.current ? "poll" : "event");
        }
      };
      statusRefresh.current = window.setTimeout(refresh, STATUS_REFRESH_MS);
    },
  });

  const groups = useMemo(() => {
    const map = new Map<string, { key: string; label: string; items: WorkspaceListItem[] }>();
    for (const workspace of workspaces) {
      const key = workspace.projectId ?? "__unassigned__";
      const label = workspace.projectId ? (workspace.projectName ?? "Unknown project") : "(unassigned)";
      if (!map.has(key)) {
        map.set(key, { key, label, items: [] });
      }
      map.get(key)!.items.push(workspace);
    }
    return Array.from(map.values());
  }, [workspaces]);

  const handleSortChange = (option: WorkspaceSortOption) => {
    setSortOption(option);
    setStoredWorkspaceSortOption(option);
  };

  const handlePageChange = (nextPage: number, nextPageSize: number) => {
    if (nextPageSize !== pageSize) {
      setPageSize(nextPageSize);
      return;
    }
    setPage(nextPage);
  };

  const showGrouped = listViewMode === "compact" && filterState.groupByProject && filterState.projectId === null;

  return (
    <PageWrapper
      title="Workspaces"
      subTitle={`Workspaces in the ${organizationName} organization`}
      loadingText="Loading workspaces..."
      loading={loading && workspaces.length === 0}
      error={error}
      breadcrumbs={[
        { label: organizationName, path: "/" },
        { label: "Workspaces", path: `/organizations/${id}/workspaces` },
      ]}
      actions={
        <Space wrap>
          <ListViewToggle value={listViewMode} onChange={setListViewMode} />
          <LinkButton to={`/organizations/${id}/workspaces/import`} icon={<ImportOutlined />}>
            Import workspaces
          </LinkButton>
          <LinkButton to={`/organizations/${id}/workspaces/create`} icon={<PlusOutlined />} type="primary">
            New workspace
          </LinkButton>
        </Space>
      }
    >
      <Flex vertical>
        {id && (
          <WorkspaceFilter
            organizationId={id}
            onTagsLoaded={setTags}
            sortOption={sortOption}
            onSortChange={handleSortChange}
            projects={projects}
            compact={listViewMode === "compact"}
            statusCounts={statusCounts}
            status={filterState.status}
            onStatusChange={filterState.setStatus}
            policyStatus={filterState.policyStatus}
            onPolicyStatusChange={filterState.setPolicyStatus}
            policyCounts={policyCounts}
            driftStatus={filterState.driftStatus}
            onDriftStatusChange={filterState.setDriftStatus}
            driftCounts={driftCounts}
            search={filterState.search}
            onSearchChange={filterState.setSearch}
            tagFilters={filterState.tagFilters}
            onTagFiltersChange={filterState.setTagFilters}
            projectId={filterState.projectId}
            onProjectIdChange={filterState.setProjectId}
            groupByProject={filterState.groupByProject}
            onGroupByProjectChange={filterState.setGroupByProject}
          />
        )}
        <EstimatedSpendRollupCard
          workspaces={workspaces}
          summary={costSummary}
          title={
            costSummary
              ? filterState.projectId === "__unassigned__"
                ? "Estimated Unassigned Monthly Spend"
                : filterState.projectId
                  ? "Estimated Project Monthly Spend"
                  : "Estimated Organization Monthly Spend"
              : "Estimated Monthly Spend (Current Page)"
          }
          showProjectBreakdown
          costSortActive={sortOption.startsWith("cost_")}
          filtersActive={
            debouncedSearch !== "" ||
            filterState.status !== "All" ||
            filterState.policyStatus !== "All" ||
            filterState.driftStatus !== DriftStatusFilter.All ||
            filterState.tagFilters.length > 0
          }
        />
        {listViewMode === "compact" && id && (
          <WorkspaceTable
            organizationId={id}
            workspaces={workspaces}
            groups={showGrouped ? groups : undefined}
            tags={tags}
            hideProject={filterState.projectId !== null}
            onSelectProject={filterState.setProjectId}
            sortOption={sortOption}
            onSortChange={handleSortChange}
            page={page}
            pageSize={pageSize}
            total={pageInfo.totalRecords}
            onPageChange={handlePageChange}
            collapsedGroups={collapsedGroups.collapsed}
            onToggleGroup={collapsedGroups.toggle}
            onSetGroupsCollapsed={collapsedGroups.setCollapsed}
            groupsForcedOpen={debouncedSearch.trim() !== ""}
          />
        )}
        {listViewMode === "cards" && (
          <>
            <List
              split={false}
              dataSource={workspaces}
              renderItem={(item) => (
                <List.Item className="workspace-card-item">
                  <Link
                    to={`/organizations/${id}/workspaces/${item.id}`}
                    aria-label={`Open workspace ${item.name}`}
                    className="workspace-card-link"
                    onClick={() => rememberWorkspaceOrigin(item.id, listOrigin(id!))}
                  />
                  <WorkspaceCard tags={tags} item={item} organizationId={id} />
                </List.Item>
              )}
            />
            <Pagination
              current={page}
              pageSize={pageSize}
              total={pageInfo.totalRecords}
              showSizeChanger
              onChange={handlePageChange}
            />
          </>
        )}
      </Flex>
    </PageWrapper>
  );
}
