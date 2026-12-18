import { Flex, List, message, Pagination, Space, Typography } from "antd";
import { listOrigin, rememberWorkspaceOrigin } from "@/modules/workspaces/workspaceOrigin";
import PageWrapper from "@/components/layout/PageWrapper/PageWrapper";
import { ImportOutlined, PlusOutlined } from "@ant-design/icons";
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import WorkspaceFilter from "@/modules/workspaces/components/WorkspaceFilter";
import EstimatedSpendRollupCard from "@/modules/workspaces/components/EstimatedSpendRollupCard";
import { WorkspaceListItem, WorkspacePageInfo, WorkspacePageRequest } from "@/modules/workspaces/types";
import { JobStatus } from "@/domain/types";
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
// The most starred workspaces the group above the first page shows; "Starred only" pages through all of them.
const STARRED_GROUP_SIZE = 100;

export default function OrganizationsDetailPage({ organizationName, setOrganizationName }: Props) {
  const { id } = useParams();
  const filterState = useWorkspaceFilterState();
  const auth = useAuth();
  const collapsedGroups = useCollapsedProjectGroups(auth.user?.profile?.sub, id);
  // Stars belong to the email the API sees in the caller's token.
  const email = auth.user?.profile?.email;
  const [workspaces, setWorkspaces] = useState<WorkspaceListItem[]>([]);
  const [starred, setStarred] = useState<WorkspaceListItem[]>([]);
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
  const [debouncedSearch, setDebouncedSearch] = useState(filterState.search);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<ErrorInformation>();
  const requestSequence = useRef(0);
  const loadedOnce = useRef(false);
  const loadedCountsKey = useRef("");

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
    filterState.tagFilters,
    filterState.projectId,
    filterState.starredOnly,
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
      tagFilters: filterState.tagFilters,
      projectId: filterState.projectId,
      starredBy: filterState.starredOnly ? email : undefined,
      sort: sortOption,
    };
  }, [
    id,
    page,
    pageSize,
    debouncedSearch,
    filterState.status,
    filterState.policyStatus,
    filterState.tagFilters,
    filterState.projectId,
    filterState.starredOnly,
    email,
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

  const fetchPage = useCallback(
    async (silent = false) => {
      if (!request) return;
      const includeStatusCounts = !silent && countsKey !== loadedCountsKey.current;
      const sequence = ++requestSequence.current;
      // The starred workspaces among the ones the filters leave, above the list on its first page.
      const starredRequest =
        email && !request.starredBy && request.after === 0
          ? { ...request, starredBy: email, first: STARRED_GROUP_SIZE }
          : undefined;
      const [response, starredResponse] = await Promise.all([
        workspaceService.listWorkspacePage(request, includeStatusCounts),
        starredRequest ? workspaceService.listWorkspacePage(starredRequest, false) : undefined,
      ]);
      if (sequence !== requestSequence.current) return;

      if (response.isError || !response.data) {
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
      if (!starredResponse?.isError) setStarred(starredResponse?.data?.workspaces ?? []);
      if (response.data.organizationName) {
        sessionStorage.setItem(ORGANIZATION_NAME, response.data.organizationName);
        setOrganizationName(response.data.organizationName);
      }
      loadedOnce.current = true;
      setPageInfo(response.data.pageInfo);
      if (includeStatusCounts) {
        setStatusCounts(response.data.statusCounts);
        setPolicyCounts(response.data.policyCounts);
        loadedCountsKey.current = countsKey;
      }
      setError(undefined);
      setLoading(false);
    },
    [request, countsKey, email, setOrganizationName]
  );

  useEffect(() => {
    fetchPage();
    return () => {
      requestSequence.current += 1;
    };
  }, [fetchPage]);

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

  usePolling(() => fetchPage(true), { interval: 10000, enabled: Boolean(request), immediate: false });

  useOrganizationJobStatusSubscription({
    organizationId: id ?? "",
    enabled: Boolean(id),
    onEvent: (event) => {
      const withStatus = (current: WorkspaceListItem[]) =>
        current.map((workspace) =>
          workspace.id === event.workspaceId ? { ...workspace, lastStatus: event.status as JobStatus } : workspace
        );
      setWorkspaces(withStatus);
      setStarred(withStatus);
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
  const starredGroup = { key: "__starred__", label: "Starred", items: starred };
  const tableGroups =
    starred.length > 0
      ? [starredGroup, ...(showGrouped ? groups : [{ key: "__all__", label: "All workspaces", items: workspaces }])]
      : showGrouped
        ? groups
        : undefined;
  const refreshAfterStar = () => fetchPage(true);

  const renderCard = (item: WorkspaceListItem) => (
    <List.Item className="workspace-card-item">
      <Link
        to={`/organizations/${id}/workspaces/${item.id}`}
        aria-label={`Open workspace ${item.name}`}
        className="workspace-card-link"
        onClick={() => rememberWorkspaceOrigin(item.id, listOrigin(id!))}
      />
      <WorkspaceCard tags={tags} item={item} organizationId={id} onFavoriteChange={refreshAfterStar} />
    </List.Item>
  );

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
            search={filterState.search}
            onSearchChange={filterState.setSearch}
            tagFilters={filterState.tagFilters}
            onTagFiltersChange={filterState.setTagFilters}
            projectId={filterState.projectId}
            onProjectIdChange={filterState.setProjectId}
            groupByProject={filterState.groupByProject}
            onGroupByProjectChange={filterState.setGroupByProject}
            starredOnly={Boolean(email) && filterState.starredOnly}
            onStarredOnlyChange={email ? filterState.setStarredOnly : undefined}
          />
        )}
        <EstimatedSpendRollupCard
          workspaces={workspaces}
          title="Estimated Monthly Spend (Current Page)"
          showProjectBreakdown
          costSortActive={sortOption.startsWith("cost_")}
        />
        {listViewMode === "compact" && id && (
          <WorkspaceTable
            organizationId={id}
            workspaces={workspaces}
            groups={tableGroups}
            tags={tags}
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
            onFavoriteChange={refreshAfterStar}
          />
        )}
        {listViewMode === "cards" && (
          <>
            {starred.length > 0 && (
              <>
                <Typography.Title level={5}>Starred</Typography.Title>
                <List split={false} dataSource={starred} renderItem={renderCard} />
                <Typography.Title level={5}>All workspaces</Typography.Title>
              </>
            )}
            <List split={false} dataSource={workspaces} renderItem={renderCard} />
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
