import { BranchesOutlined, InboxOutlined, SearchOutlined, TagOutlined, UnorderedListOutlined } from "@ant-design/icons";
import { Button, Input, Pagination, Select, type InputRef } from "antd";
import { startTransition, useMemo, useOptimistic, useRef } from "react";
import { useSearchParams } from "react-router-dom";
import ListViewToggle from "@/components/display/ListViewToggle/ListViewToggle";
import { getStoredListViewMode } from "@/components/display/ListViewToggle/listViewPreference";
import { EmptyState } from "@/components/feedback/EmptyState";
import { useSlashToFocus } from "@/modules/projects/useSlashToFocus";
import "@/modules/workspaces/components/WorkspaceFilter.css";
import {
  compareEntries,
  matchesSearch,
  RegistryEntry,
  RegistryTab,
  ReleaseFilter,
  releaseFilter,
  sortOptions,
  sourceFilter,
} from "../registryCatalogue";
import { registryHostname } from "../registryHelpers";
import { RegistryCards, RegistryTable } from "./RegistryResults";

const PAGE_SIZES = [12, 24, 48];
const FILTERS = [
  { value: "all", label: "All", icon: <UnorderedListOutlined aria-hidden /> },
  { value: "stable", label: "Stable", icon: <TagOutlined aria-hidden /> },
  { value: "prerelease", label: "Prerelease", icon: <BranchesOutlined aria-hidden /> },
  { value: "unpublished", label: "No release", icon: <InboxOutlined aria-hidden /> },
] as const;

export default function RegistryBrowser({ tab, items }: { tab: RegistryTab; items: RegistryEntry[] }) {
  const [params, setParams] = useSearchParams();
  const searchRef = useRef<InputRef>(null);
  useSlashToFocus(searchRef);

  const modules = tab === "modules";
  // Echo keystrokes immediately while the router commits the URL. A link or
  // Back can then replace the search without a second source of truth.
  const [search, setSearch] = useOptimistic(params.get("q") ?? "");
  const normalized = search.trim().toLowerCase();
  const host = registryHostname("");
  const query = host && normalized.startsWith(`${host}/`) ? normalized.slice(host.length + 1) : normalized;
  const sorts = sortOptions(tab);
  const sort = sorts.find((option) => option.value === params.get("sort"))?.value ?? "name";
  const source = params.get("source") ?? "";
  const release = FILTERS.find((option) => option.value === params.get("release"))?.value ?? "all";
  const view = params.get("view");
  const mode = view === "compact" || view === "cards" ? view : getStoredListViewMode();
  const size = PAGE_SIZES.find((n) => String(n) === params.get("size")) ?? PAGE_SIZES[0];

  const sources = useMemo(
    () => Array.from(new Set(items.map(sourceFilter))).sort((a, b) => a.localeCompare(b)),
    [items]
  );
  const { results, counts } = useMemo(() => {
    const counts: Record<ReleaseFilter, number> = { all: 0, stable: 0, prerelease: 0, unpublished: 0 };
    const results = items.filter((item) => {
      if ((source && sourceFilter(item) !== source) || !matchesSearch(item, query)) return false;
      const status = releaseFilter(item);
      counts.all++;
      counts[status]++;
      return release === "all" || release === status;
    });
    return { results: results.sort((a, b) => compareEntries(a, b, sort)), counts };
  }, [items, query, source, release, sort]);
  const requested = Number(params.get("page"));
  const last = Math.max(1, Math.ceil(results.length / size));
  const page = Number.isSafeInteger(requested) ? Math.max(1, Math.min(requested, last)) : 1;
  const visible = results.slice((page - 1) * size, page * size);

  function update(patch: Record<string, string>, replace = true) {
    const next = new URLSearchParams(params);
    if (!("page" in patch || "view" in patch)) next.delete("page");
    for (const [key, value] of Object.entries({ q: search, ...patch })) {
      if (!value) next.delete(key);
      else next.set(key, value);
    }
    startTransition(() => {
      if ("q" in patch) setSearch(patch.q);
      setParams(next, { replace, preventScrollReset: true });
    });
  }
  const setSort = (value: string) => update({ sort: value === "name" ? "" : value });
  function clear() {
    update({ q: "", source: "", release: "" });
    searchRef.current?.focus();
  }

  return (
    <>
      <div className="registry-controls">
        <Input
          ref={searchRef}
          aria-label={`Search ${tab}`}
          placeholder={`Search ${tab}`}
          prefix={<SearchOutlined aria-hidden />}
          suffix={
            <kbd hidden={!!search} className="search-shortcut">
              /
            </kbd>
          }
          value={search}
          onChange={(event) => update({ q: event.target.value })}
          allowClear
          className="registry-search"
        />
        <Select
          aria-label={modules ? "Filter by provider" : "Filter by source"}
          className="registry-source-select"
          value={source}
          onChange={(value) => update({ source: value })}
          showSearch={modules ? { optionFilterProp: "label" } : false}
          options={[
            { value: "", label: modules ? "All providers" : "All sources" },
            ...sources.map((value) => ({ value, label: value })),
          ]}
        />
        <Select aria-label={`Sort ${tab}`} className="registry-sort" value={sort} onChange={setSort} options={sorts} />
        <div role="group" aria-label="Registry view" className="registry-view">
          <ListViewToggle value={mode} onChange={(view) => update({ view })} />
        </div>
      </div>
      <div
        className="workspace-status-pills registry-filters"
        role="group"
        aria-label={`Filter ${tab} by default release`}
      >
        {FILTERS.map((option) => (
          <button
            key={option.value}
            type="button"
            aria-pressed={option.value === release}
            className={`workspace-status-pill${option.value === release ? " workspace-status-pill--active" : ""}`}
            onClick={() => update({ release: option.value === "all" ? "" : option.value })}
          >
            {option.icon}
            {option.label}
            <span className="workspace-status-count">{counts[option.value]}</span>
          </button>
        ))}
        {(search || source || release !== "all") && results.length > 0 && (
          <Button size="small" type="link" onClick={clear}>
            Clear filters
          </Button>
        )}
      </div>
      <h2 className="registry-result-count" aria-live="polite">
        {modules ? "Modules" : "Providers"} ({results.length}){last > 1 && `, page ${page} of ${last}`}
      </h2>
      {results.length === 0 ? (
        <EmptyState description={query ? `No ${tab} match "${search.trim()}".` : `No ${tab} match these filters.`}>
          <Button onClick={clear}>Clear filters</Button>
        </EmptyState>
      ) : mode === "cards" ? (
        <RegistryCards items={visible} />
      ) : (
        <RegistryTable items={visible} sort={sort} onSort={setSort} />
      )}
      {results.length > PAGE_SIZES[0] && (
        <Pagination
          className="registry-pagination"
          current={page}
          pageSize={size}
          total={results.length}
          showSizeChanger
          pageSizeOptions={PAGE_SIZES}
          showLessItems
          responsive
          showTotal={(total, [start, end]) => (
            <span>
              {start}–{end} of {total} {tab}
            </span>
          )}
          onChange={(next, nextSize) =>
            update(
              {
                page: next === 1 || size !== nextSize ? "" : String(next),
                size: nextSize === PAGE_SIZES[0] ? "" : String(nextSize),
              },
              false
            )
          }
        />
      )}
    </>
  );
}
