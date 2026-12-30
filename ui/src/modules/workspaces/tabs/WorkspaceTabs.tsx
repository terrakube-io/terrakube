import { Tabs } from "antd";
import {
  Suspense,
  useCallback,
  useEffect,
  useLayoutEffect,
  useMemo,
  useRef,
  useState,
  type Dispatch,
  type SetStateAction,
} from "react";
import {
  matchRoutes,
  useLocation,
  useNavigate,
  useNavigationType,
  useParams,
  useRoutes,
  type NavigateOptions,
  type RouteObject,
} from "react-router-dom";
import ErrorBoundary from "@/components/feedback/ErrorBoundary/ErrorBoundary";
import LoadingFallback from "@/components/feedback/LoadingFallback";
import { pageKey } from "@/domain/Home/pageKey";
import { WorkspaceTabContext } from "./WorkspaceTabContext";
import {
  initialWorkspaceTabs,
  moveWorkspaceTab,
  openWorkspaceTab,
  writeWorkspaceTabs,
  type StoredTabs,
} from "./workspaceTabsStore";
import "./WorkspaceTabs.css";

type Props = {
  /** The pages of an organization's Workspaces section, relative to `/organizations/:orgid/workspaces`. */
  routes: RouteObject[];
  setWorkspaceManageState: Dispatch<SetStateAction<boolean>>;
};

type PaneProps = {
  tabKey: string;
  path: string;
  basePath: string;
  active: boolean;
  crumbSlot: HTMLElement | null;
  routes: RouteObject[];
  onTitle: (tabKey: string, title: string) => void;
  onManageState: (tabKey: string, manageState: boolean) => void;
  onNavigate: (tabKey: string, to: string, options?: NavigateOptions) => void;
};

// A page that is still loading names itself "..." (or nothing): the tab keeps the name it had, so a restored tab
// does not lose it until its page has loaded.
const isPlaceholder = (title: string) => /^[.\s]*$/.test(title);

/** One tab: the section's pages rendered at the tab's own URL, so it keeps loading while another tab is shown. */
function WorkspaceTabPane({
  tabKey,
  path,
  basePath,
  active,
  crumbSlot,
  routes,
  onTitle,
  onManageState,
  onNavigate,
}: PaneProps) {
  const tab = useMemo(
    () => ({
      active,
      crumbSlot,
      setTitle: (title: string) => onTitle(tabKey, title),
      setManageState: (manageState: boolean) => onManageState(tabKey, manageState),
      navigate: (to: string, options?: NavigateOptions) => onNavigate(tabKey, to, options),
    }),
    [active, crumbSlot, tabKey, onTitle, onManageState, onNavigate]
  );
  const element = useRoutes(routes, path);
  // Same rule as the app's pages: another workspace in this tab starts fresh, another tab of the same workspace does not.
  const matches = matchRoutes(routes, path, basePath) ?? [];
  const key = pageKey(
    matches.map((match) => ({ id: match.route.path ?? "", params: match.params, handle: match.route.handle }))
  );

  return (
    <WorkspaceTabContext.Provider value={tab}>
      <ErrorBoundary key={key} resetKey={path}>
        <Suspense fallback={<LoadingFallback />}>{element}</Suspense>
      </ErrorBoundary>
    </WorkspaceTabContext.Provider>
  );
}

/**
 * Tabs for an organization's Workspaces section, like browser tabs: each one keeps its page mounted, and a new
 * one opens on the workspace list. The tab on screen follows the browser URL, so links, the sidebar and the
 * back button move it, and switching tabs puts the URL of the chosen tab back in the address bar. Back and forward
 * to a page another tab shows switch to that tab, so they undo a tab switch instead of copying the other tab.
 */
export default function WorkspaceTabs({ routes, setWorkspaceManageState }: Props) {
  const { orgid } = useParams();
  const location = useLocation();
  const navigate = useNavigate();
  const navigationType = useNavigationType();
  const basePath = `/organizations/${orgid}/workspaces`;
  const url = location.pathname + location.search;
  const [state, setState] = useState<StoredTabs>(() => initialWorkspaceTabs(orgid!, url, () => crypto.randomUUID()));
  const [manageStates, setManageStates] = useState<Record<string, boolean>>({});
  const [crumbSlot, setCrumbSlot] = useState<HTMLDivElement | null>(null);

  // The tabs as last rendered, for a request that finishes later. Null once the section is left.
  const latest = useRef<StoredTabs | null>(null);
  useLayoutEffect(() => {
    latest.current = state;
    return () => {
      latest.current = null;
    };
  }, [state]);

  // The tab each history entry was opened in. A hidden tab can move on after a request, so its path no longer tells.
  const entryTabs = useRef(new Map<string, string>());
  useEffect(() => {
    const { tabs, activeKey } = latest.current!;
    const entryTab = entryTabs.current.get(location.key);
    const shown =
      navigationType === "POP"
        ? (tabs.find((tab) => tab.key === entryTab) ??
          // An entry from before a reload: the tab on screen if it shows the page, or else the first one that does.
          tabs.find((tab) => tab.key === activeKey && tab.path === url) ??
          tabs.find((tab) => tab.path === url))
        : undefined;
    const tabKey = shown?.key ?? activeKey;
    entryTabs.current.set(location.key, tabKey);
    setState((current) => {
      const target = current.tabs.find((tab) => tab.key === tabKey);
      if (!target || (current.activeKey === tabKey && target.path === url)) return current;
      return { tabs: moveWorkspaceTab(current.tabs, tabKey, url), activeKey: tabKey };
    });
  }, [url, location.key, navigationType]);

  useEffect(() => writeWorkspaceTabs(orgid!, state), [orgid, state]);

  // Every tab scrolls in the app's one content area: remember where each was left, and start a new one at the top.
  // antd shows the page of the chosen tab one render after `activeKey` changes; before that there is nothing to scroll.
  const root = useRef<HTMLDivElement>(null);
  const scrollTops = useRef(new Map<string, number>());
  const [shownKey, setShownKey] = useState(state.activeKey);
  useLayoutEffect(() => setShownKey(state.activeKey), [state.activeKey]);
  useLayoutEffect(() => {
    const scroller = root.current?.closest(".app-content-scroll");
    if (!scroller) return;
    const saved = scrollTops.current;
    const save = () => saved.set(shownKey, scroller.scrollTop);
    scroller.scrollTop = saved.get(shownKey) ?? 0;
    scroller.addEventListener("scroll", save, { passive: true });
    return () => scroller.removeEventListener("scroll", save);
  }, [shownKey]);

  // The sidebar shows what the person can do in the workspace on screen, not in the one that last reloaded.
  useEffect(() => {
    setWorkspaceManageState(manageStates[state.activeKey] ?? false);
  }, [manageStates, state.activeKey, setWorkspaceManageState]);

  const onTitle = useCallback(
    (tabKey: string, title: string) =>
      setState((current) =>
        !isPlaceholder(title) && current.tabs.some((tab) => tab.key === tabKey && tab.title !== title)
          ? { ...current, tabs: current.tabs.map((tab) => (tab.key === tabKey ? { ...tab, title } : tab)) }
          : current
      ),
    []
  );
  const onManageState = useCallback(
    (tabKey: string, manageState: boolean) =>
      setManageStates((current) => (current[tabKey] === manageState ? current : { ...current, [tabKey]: manageState })),
    []
  );

  const onNavigate = useCallback(
    (tabKey: string, to: string, options?: NavigateOptions) => {
      if (!latest.current?.tabs.some((tab) => tab.key === tabKey)) return;
      if (latest.current.activeKey === tabKey) {
        navigate(to, options);
      } else {
        setState((current) => ({ ...current, tabs: moveWorkspaceTab(current.tabs, tabKey, to) }));
      }
    },
    [navigate]
  );

  const show = (tabKey: string, tabs = state.tabs, replace = false) => {
    const tab = tabs.find((item) => item.key === tabKey)!;
    setState({ tabs, activeKey: tabKey });
    // Also for a tab on the same page, so Back undoes the switch.
    if (tabKey !== state.activeKey || tab.path !== url) navigate(tab.path, { replace });
  };

  const open = () => {
    const key = crypto.randomUUID();
    const tabs = openWorkspaceTab(state.tabs, { key, path: basePath }, state.activeKey);
    setManageStates((current) =>
      Object.fromEntries(Object.entries(current).filter(([tabKey]) => tabs.some((tab) => tab.key === tabKey)))
    );
    show(key, tabs);
  };

  const close = (tabKey: string) => {
    if (state.tabs.length <= 1) return;
    const index = state.tabs.findIndex((tab) => tab.key === tabKey);
    const tabs = state.tabs.filter((tab) => tab.key !== tabKey);
    setManageStates((current) => Object.fromEntries(Object.entries(current).filter(([key]) => key !== tabKey)));
    if (tabKey === state.activeKey) {
      // In place of the closed tab's entry, so going back does not bring its page into another tab.
      show((tabs[index] ?? tabs[index - 1]).key, tabs, true);
    } else {
      setState({ ...state, tabs });
    }
  };

  return (
    <div ref={root} className="workspace-tabs">
      <div ref={setCrumbSlot} className="workspace-tabs-crumbs" />
      <Tabs
        type="editable-card"
        className="workspace-tabs-bar"
        size="small"
        activeKey={state.activeKey}
        onChange={(tabKey) => show(tabKey)}
        onEdit={(tabKey, action) => (action === "add" ? open() : close(tabKey as string))}
        items={state.tabs.map((tab) => ({
          key: tab.key,
          label: tab.title || "Workspaces",
          closable: state.tabs.length > 1,
          children: (
            <WorkspaceTabPane
              tabKey={tab.key}
              path={tab.path}
              basePath={basePath}
              active={tab.key === state.activeKey}
              crumbSlot={crumbSlot}
              routes={routes}
              onTitle={onTitle}
              onManageState={onManageState}
              onNavigate={onNavigate}
            />
          ),
        }))}
      />
    </div>
  );
}
